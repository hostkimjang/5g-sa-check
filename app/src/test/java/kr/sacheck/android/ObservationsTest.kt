package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ObservationsTest {
    private val sim = Line(1, "SIM 1")
    private val here = Position(37.57, 126.98, 12, 1)
    private val tag = CellAliases(ByteArray(32) { it.toByte() })
    private fun read(band: String? = "B3", cell: String? = "A", channel: Int? = 1500,
                     mode: Mode = Mode.LTE) = Reading(sim, mode, band = BandReading(true, band, cell, channel))

    @Test fun aliasesHaveAnOperatorAndRatScopeAndRejectUnavailableValues() {
        val a = tag.label(Rat.LTE, "450", "08", 1234)
        assertEquals(12, a?.length)
        assertEquals(a, tag.label(Rat.LTE, "450", "08", 1234))
        assertNotEquals(a, tag.label(Rat.NR, "450", "08", 1234))
        assertNotEquals(a, tag.label(Rat.LTE, "450", "05", 1234))
        assertNotEquals(a, CellAliases(ByteArray(32)).label(Rat.LTE, "450", "08", 1234))
        assertNull(tag.label(Rat.LTE, "450", "08", Int.MAX_VALUE.toLong()))
        assertNull(tag.label(Rat.NR, "450", "08", Long.MAX_VALUE))
        assertNull(tag.label(Rat.NR, null, "08", 123))
        assertNull(tag.label(Rat.NR, "450", null, 123))
        assertNull(tag.label(Rat.LTE, "450", "08", -1))
    }

    @Test fun onlyPrimaryCellCanSupplyTheAliasAndChannel() {
        val a = BandCell(Rat.LTE, listOf(3), false, 5, "A", 1500)
        val b = a.copy(alias = "B")
        val secondary = BandCell(Rat.NR, listOf(78), true, 6, "n", 620000)
        val normal = servingBands(Mode.NSA, listOf(a, secondary), a, 10)
        assertEquals(BandReading(true, "B3+n78", "A", 1500), normal)
        assertEquals(BandReading(true, "B3", "B", 1500), servingBands(Mode.NSA, listOf(a, secondary), b, 10))
        assertNull(servingBands(Mode.NSA, listOf(a, b, secondary), null, 10).alias)
        assertNull(servingBands(Mode.NSA, listOf(a), null, 100_000).alias)
        assertNull(servingBands(Mode.SA, listOf(secondary), null, 10).channel)
        assertEquals("A", servingBands(Mode.LTE, emptyList(), a.copy(numbers = emptyList()), 10).alias)
    }

    @Test fun noCollectionWithoutConsentAndNoRetroactiveGeotagging() {
        val t = ObservationTracker()
        for (level in listOf(Recording.OFF, Recording.BANDS)) assertNull(t.observe(read(), level, here, 10, 10))
        val cell = t.observe(read(), Recording.CELLS, here, 11, 11)!!
        assertNull(cell.point)
        assertNull(t.observe(read(), Recording.CELLS, here, 12, 12))
        val first = t.observe(read(), Recording.PLACES, null, 20, 20)!!
        assertNull(first.point)
        val added = t.observe(read(), Recording.PLACES, here, 23, 23)!!
        assertEquals(23L, added.at)
        assertEquals("위치 확인", added.title)
        assertNotNull(added.point)
        assertNull(first.point)
        assertNull(t.observe(read(), Recording.PLACES, here.copy(lat = 37.58), 30, 30))
        assertNull(t.observe(read(), Recording.CELLS, here, 31, 31)!!.point)
    }

    @Test fun discardInaccurateStaleOrInvalidFixesButKeepTheChange() {
        val t = ObservationTracker()
        val invalid = listOf(here.copy(accuracy = 101), here.copy(age = 21), here.copy(lat = Double.NaN),
            here.copy(lon = -181.0), here.copy(age = -1), here.copy(accuracy = 0))
        val valid = here.copy(accuracy = 100, age = 20)
        assertEquals(valid, t.observe(read(), Recording.PLACES, valid, 1, 1)?.point)
        invalid.forEachIndexed { i, bad ->
            val v = t.observe(read(cell = "B$i"), Recording.PLACES, bad, 10L+i, 10L+i)!!
            assertTrue(v.cellChanged)
            assertNull(v.point)
        }
    }

    @Test fun sameBandCanMoveToAnotherCellAndSameCellCanChangeBandsOrChannels() {
        val t = ObservationTracker()
        fun see(r: Reading) = t.observe(r, Recording.PLACES, here, 10, 10)
        assertEquals("첫 관측", see(read())!!.title)
        assertEquals(listOf("셀"), see(read(cell = "B"))!!.changes)
        assertEquals(listOf("채널"), see(read(cell = "B", channel = 1501))!!.changes)
        val bandOnly = see(read("B3+n78", "B", 1501))!!
        assertEquals("B3 → B3 + n78", bandOnly.bandPath)
        assertTrue(bandOnly.bandChanged)
        assertFalse(bandOnly.cellChanged)
        val badge = see(read("B3+n78", "B", 1501, Mode.NSA))!!
        assertEquals(listOf("5G 표시"), badge.changes)
        assertEquals("5G 표시 변경", badge.title)
        assertEquals(Mode.NSA, badge.signal.mode)
        assertEquals(Mode.LTE, badge.before?.mode)
        val sa = see(read("n78", "N", 620000, Mode.SA))!!
        assertEquals(listOf("셀", "밴드", "채널", "모드"), sa.changes)
        assertEquals("EARFCN 1501 → NR-ARFCN 620000", sa.channelPath)
    }

    @Test fun simSwitchPowerCycleAndLongGapsAreNotHandovers() {
        val t = ObservationTracker()
        fun see(r: Reading?, now: Long) = t.observe(r, Recording.CELLS, null, now, now)
        see(read(), 0)
        assertNull(see(read(null, null, null, Mode.UNKNOWN), 1))
        assertTrue(see(read(cell = "C"), 3)!!.cellChanged)
        assertNull(see(read(null, null, null), 4))
        assertNull(see(read(), 12_005)!!.before)
        assertNull(see(read(cell = "D").copy(line = Line(2, "SIM 2")), 13_000)!!.before)
        assertNull(see(read(mode = Mode.AIRPLANE), 14_000))
        assertNull(see(read(), 15_000)!!.before)
        see(null, 16_000)
        assertNull(see(read(cell = "X"), 17_000)!!.before)
    }

    @Test fun plotMergesCheckpointsAndLeavesUnobservedTimeEmpty() {
        val utc = ZoneId.of("UTC")
        val trace = Timeline(0, 3000, null, utc)
        val stats = Stats(0, 3000, 1, utc, trace)
        stats.add(Segment(sim, Mode.LTE, 2400, 3600, "B3"))
        stats.add(Segment(sim, Mode.LTE, 1900, 2400, "B3"))
        stats.add(Segment(Line(2, "SIM 2"), Mode.LTE, 1000, 1900, "B3"))
        stats.add(Segment(sim, Mode.LTE, 400, 1000, "B3"))
        stats.add(Segment(sim, Mode.SA, -200, 400, "n78"))
        assertEquals(3, trace.runs.size)
        assertEquals(0, trace.at(2999))
        assertEquals(-1, trace.at(3000))
        assertEquals(0, trace.at(1900))
        assertEquals(-1, trace.at(1000))
        assertEquals(1, trace.at(999))
        assertEquals(2, trace.at(0))
        assertEquals(2100L, stats.measured)
    }

    @Test fun displayOnlyChangesShareOneLaneAndKeepTheRightMapFixForEachTime() {
        val trace = Timeline(0, 900, null, ZoneId.of("UTC"))
        trace.add(Segment(sim, Mode.NSA, 600, 900, "B3"))
        trace.add(Segment(sim, Mode.LTE, 300, 600, "B3"))
        trace.add(Segment(sim, Mode.NSA, 0, 300, "B3"))
        val merged = trace.runs.single()
        assertEquals(ConnectionGroup.LTE_NSA, merged.mode.group)
        assertEquals(0L, merged.start)
        assertEquals(900L, merged.end)
        val first = Signal(Mode.NSA, "B3", "A", 1550)
        val second = first.copy(mode = Mode.LTE, cell = "B")
        trace.add(Observation(sim, 600, first, second, null))
        trace.add(Observation(sim, 300, second, first, here))
        trace.add(Observation(sim, 100, first, null, here))
        assertNull(trace.markAt(99))
        assertEquals(first, trace.markAt(299)?.signal)
        assertEquals(second, trace.markAt(300)?.signal)
        assertTrue(trace.markAt(599)!!.placed)
        assertFalse(trace.markAt(600)!!.placed)
        assertEquals(2, trace.cellChanges)
        assertEquals(0, trace.channelChanges)
    }

    @Test fun groupChangesNeverBridgeSimBandTimeOrExcludedStateBoundaries() {
        val trace = Timeline(0, 1000, null, ZoneId.of("UTC"))
        trace.add(Segment(sim, Mode.SA, 900, 1000, "n78"))
        trace.add(Segment(sim, Mode.NSA, 800, 900, "B3+n78"))
        trace.add(Segment(sim, Mode.LTE, 700, 800, "B3"))
        trace.add(Segment(Line(2, "SIM 2"), Mode.NSA, 600, 700, "B3"))
        trace.add(Segment(sim, Mode.LTE, 500, 600, "B3"))
        trace.add(Segment(sim, Mode.NSA, 300, 400, "B3"))
        trace.add(Segment(sim, Mode.OFF, 200, 300))
        trace.add(Segment(sim, Mode.UNKNOWN, 100, 200))
        trace.add(Segment(sim, Mode.LTE, 0, 100, "B3"))
        assertEquals(9, trace.runs.size)
        assertEquals(-1, trace.at(450))
        assertEquals("B3+n78", trace.runs[trace.at(800)].band)
        assertEquals("B3", trace.runs[trace.at(799)].band)
        assertEquals(2, trace.runs[trace.at(650)].line.id)
        trace.add(Observation(sim, 350, Signal(Mode.NSA, "B3", "A", 1550), null, here))
        assertNull(trace.markAt(550))
    }

    @Test fun daySelectionUsesLocalMidnightAcrossDstAndTotalsIncludeTheWholePeriod() {
        val zone = ZoneId.of("America/New_York")
        val start = Instant.parse("2026-03-08T05:00:00Z").toEpochMilli()
        val to = start + 26*60*MINUTE
        val trace = Timeline(start, to, start, zone)
        val stats = Stats(start, to, null, zone, trace)
        stats.add(Segment(sim, Mode.SA, start, to))
        assertEquals(23*60*MINUTE, trace.runs.single().end - start)
        assertEquals(26*60*MINUTE, stats.measured)
    }

    @Test fun channelFrequenciesRespectPrimaryBandsAndRasterBoundaries() {
        fun freq(band: String?, channel: Int?, mode: Mode = Mode.SA) =
            Signal(mode, band, null, channel).frequencyLabel
        assertEquals("1842.5 MHz", freq("B3+n78", 1575, Mode.NSA))
        assertEquals("950 MHz", freq("B8", 3700, Mode.LTE))
        assertEquals("2110 MHz", freq("B1", 0, Mode.LTE))
        assertEquals("1879.9 MHz", freq("B3", 1949, Mode.LTE))
        assertEquals("3510 MHz", freq("n78", 634000))
        assertEquals("3799.995 MHz", freq("n77/n78", 653333))
        assertEquals("2496.015 MHz", freq("n41", 499203))
        assertNull(freq("n41", 499201))
        assertNull(freq("n78", 653334))
        assertNull(freq("B42", 103, Mode.LTE))
        assertNull(freq("n41", 9000))
        assertNull(freq("B3+n78", 634000, Mode.NSA))
        assertNull(freq(null, 634000))
        assertNull(freq("B3", null, Mode.LTE))
    }

    @Test fun timelineMarkerUsesTheCurrentLineAndDoesNotBorrowLocations() {
        val trace = Timeline(0, 1000, null, ZoneId.of("UTC"))
        trace.add(Segment(sim, Mode.SA, 700, 1000, "n78"))
        trace.add(Segment(sim, Mode.LTE, 1, 700, "B3"))
        val a = Signal(Mode.LTE, "B3", "A", 1500)
        val b = a.copy(cell = "B")
        trace.add(Observation(Line(2,"SIM 2"), 600, b, null, here))
        trace.add(Observation(sim, 400, b, a, null))
        trace.add(Observation(sim, 100, a, null, here))
        assertEquals(1, trace.cellChanges)
        assertEquals(0, trace.channelChanges)
        assertNull(trace.markAt(99))
        assertEquals("A", trace.markAt(399)!!.signal.cell)
        assertTrue(trace.markAt(100)!!.placed)
        assertFalse(trace.markAt(650)!!.placed)
        assertNull(trace.markAt(700))
    }

    @Test fun mapProjectionHandlesMeridianPolesAndAnchoredZoom() {
        assertEquals(World(.5,.5), Position(0.0,0.0,1,1).project())
        assertEquals(0.0, here.copy(lat = 90.0).project().y, 1e-6)
        val a = World(.9999,.5)
        val b = World(.0001,.5)
        val frame = MapFrame.fit(listOf(a,b), 1.0, 1.0)
        assertTrue(frame.zoom >= 12)
        assertEquals(.0002, a.offset(b), 1e-7)
        val enlarged = frame.zoomAt(frame.zoom+1, .5, 0.0)
        assertEquals(.5/(1 shl (frame.zoom+1)), frame.center.offset(enlarged.center), 1e-7)
        assertEquals("https://tile.openstreetmap.org/3/5/4.png", Tile(3,5,4).url)
        assertTrue(runCatching { Tile(6,18,-1) }.isFailure)
    }
}
