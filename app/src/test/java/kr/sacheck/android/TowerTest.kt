package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class TowerTest {
    private val origin = Position(37.5, 127.0, 7, 0)
    private val sim = Line(7, "SIM 1")
    private val tags get() = CellAliases(ByteArray(32) { it.toByte() })
    private fun ref(id: Long, area: Int = 13, mnc: String = "08", rat: Rat = Rat.LTE) =
        requireNotNull(CellReference.from(rat, "450", mnc, id, area, 12))
    private val live = ref(513)
    private val alias = tags.label(Rat.LTE, "450", "08", 513)

    @Test fun splitOfNrIdAlwaysRequiresAPossibleExplicitLengthAndCanRoundTrip() {
        val nr = ref(68_719_476_734L, rat = Rat.NR)
        assertNull(nr.gnb(21))
        assertNull(nr.gnb(33))
        assertNull(live.gnb(22))
        for (bits in 22..32) {
            val (gnb, sector) = requireNotNull(nr.gnb(bits))
            assertTrue(gnb in 0 until (1L shl bits))
            assertTrue(sector in 0 until (1L shl (36 - bits)))
            assertEquals(nr.id, (gnb shl (36 - bits)) or sector)
        }
    }

    @Test fun historicalAlternativesAreVisibleButNoneBecomesTheServingTower() {
        val signal = Signal(Mode.LTE, "B3", alias, 1540)
        val db = catalog(live to 3070, ref(513, 6) to 1420)
        val q = TowerQuery.historical(Observation(sim, 42, signal, null, origin))
        val view = resolveTower(q, db.historical(signal, origin, tags), null, null)
        assertNull(view.pin)
        assertEquals(2, view.alternatives.size)
        assertTrue(view.alternatives.all { !it.areaMatched })
        assertEquals(3, view.bounds().size)
    }

    @Test fun snapshotIsLocalImmutableAndDoesNotFollowANewerSample() {
        val position = origin.copy(lat = 37.506, accuracy = 0)
        val pin = SitePin(position, PinSource.DATABASE, 21, -202101, true)
        val saved = TowerSnapshot(pin, -71, 2, null, null, 0)
        val decoded = TowerSnapshot.decode(saved.encode())
        assertEquals(saved, decoded)
        val visit = Observation(sim, 5_000, Signal(Mode.LTE, "B8", alias, 3743), null, origin, decoded)
        val archived = requireNotNull(TowerQuery.historical(visit).asRecorded())
        assertTrue(archived.saved)
        assertEquals(156, archived.ring?.metres)
        assertEquals(pin, archived.pin)
        assertNull(archived.query.reference)
        val newer = SurveySample(origin, 5_500, -80, 1)
        assertNull(TowerQuery.historical(visit, newer).asRecorded())
        val pending = saved.copy(pin = null, ta = 1, places = 3)
        assertEquals("기지국 위치 미확인", pending.copy(ta = null).caption)
        val actual = TowerQuery.historical(visit, newer.copy(snapshot = pending)).asRecorded()
        assertTrue(requireNotNull(actual).saved)
        assertNull(actual.pin)
        assertEquals(5500L, actual.query.visit.at)
        assertEquals(pending, TowerSnapshot.decode(pending.encode()))
        assertNull(TowerSnapshot.decode("x|1|bad"))
        assertNull(TowerSnapshot.decode(saved.encode().replace("DATABASE", "ONLINE")))
        assertTrue(runCatching { saved.copy(pin = pin.copy(source = PinSource.ONLINE)).encode() }.isFailure)
    }

    @Test fun snapshotRequiresConsentedFixAndFreshMatchingReport() {
        val r = state().reading
        val visit = Observation(sim, 90000, Signal(r.mode, "B3+n78", alias, 1550), null, origin)
        fun snap(v: Observation = visit, level: Recording = Recording.SURVEY, t: Long = 20000L) =
            snapshotQuery(v, r, level, t)
        assertNull(snap(level = Recording.CELLS))
        assertNull(snap(visit.copy(point = null)))
        assertNull(snap(visit.copy(point = origin.copy(age = 21))))
        assertNull(snap(visit.copy(point = origin.copy(accuracy = 36)))!!.dbm)
        assertEquals(-82, snap(visit.copy(point = origin.copy(accuracy = 35)))!!.dbm)
        assertNull(snap(visit.copy(signal = visit.signal.copy(cell = "NEW"))))
        assertNull(snap(level = Recording.PLACES)!!.distance)
        assertNull(snap(level = Recording.PLACES)!!.dbm)
        assertNull(snap(t = 26_000L)!!.distance)
        assertNull(snap(t = 26_000L)!!.dbm)
        assertNull(snapshotQuery(visit, r, Recording.SURVEY, 20_000, started = 19_600)!!.dbm)
        assertEquals(9, snap()!!.distance!!.ta)
    }
    private fun catalog(vararg entries: Pair<CellReference, Int>): CellCatalog {
        val b = ByteBuffer.allocate(24 * entries.size)
        for ((key, dy) in entries.sortedBy { it.first.domesticKey }) {
            b.putLong(requireNotNull(key.domesticKey)).putInt(requireNotNull(key.tac))
                .putInt(37_500_000 + dy).putInt(127_000_000).putShort(12).putShort(20422)
        }
        b.flip()
        return CellCatalog(b)
    }

    @Test fun currentUsesFullPlmnRadioAndCellWithoutTruncatingNrToInt() {
        val nr = ref((1L shl 35) + 513, 150000, rat = Rat.NR)
        val db = catalog(ref(513, mnc = "05") to -2200, live to 1800, nr to 1010)
        val cell = db.current(live, origin, null).pin!!
        assertTrue(cell.areaMatched)
        assertEquals(37.5018, cell.point.lat, .000001)
        assertEquals(37.50101, db.current(nr, origin, null).pin!!.point.lat, .000001)
        assertNull(db.current(ref(513, mnc = "008"), origin, null).pin)
        assertNull(db.current(ref(513, 14), origin, null).pin)
        assertNull(db.current(ref(513, 13, rat = Rat.NR), origin, null).pin)
        assertNull(nr.enb)
        assertEquals(2L, live.enb)
        assertEquals(1L, live.sector)
        assertFalse(live.toString().contains("513"))
    }

    @Test fun conflictingAreasAndUnavailableValuesDoNotSupplyAnArbitrarySite() {
        val db = catalog(live to 1390, ref(513, 6) to 1220)
        assertNull(db.current(ref(513, Int.MAX_VALUE), origin, null).pin)
        assertNull(db.current(ref(513, 33), origin, null).pin)
        assertNotNull(db.current(live, origin, null).pin)
        assertNull(CellReference.from(Rat.LTE, "450", "08", 1L shl 28, 1, 1))
        assertNull(CellReference.from(Rat.NR, "450", "08", Long.MAX_VALUE, 1, 1))
        assertNull(CellReference.from(Rat.NR, null, "08", 3, 1, 1))
        assertNull(CellReference.from(Rat.NR, "450", "8", 3, 1, 1))
        assertNull(CellReference.from(Rat.LTE, "450", "08", 5, Int.MAX_VALUE, 999)!!.pci)
        assertNull(ref(513, Int.MAX_VALUE).tac)
    }

    @Test fun historyUsesTheEntireInstallAliasNotFirstEightDigitsOrRawId() {
        val db = catalog(live to 6210)
        val signal = Signal(Mode.NSA, "B3", alias, 1540)
        assertEquals(PinSource.HISTORY, db.historical(signal, origin, tags).pin?.source)
        assertNull(db.historical(signal.copy(cell = alias!!.take(8)), origin, tags).pin)
        assertNull(db.historical(signal, origin, CellAliases(ByteArray(32))).pin)
        assertNull(db.historical(signal.copy(mode = Mode.SA), origin, tags).pin)
        assertNull(db.historical(signal, origin.copy(lat = 36.0), tags).pin)
        assertNull(catalog(live to 500, ref(513, 5) to 501).historical(signal, origin, tags).pin)
        val near = catalog(live to 137000).nearby(signal, origin, tags)
        val next = origin.copy(lat = 37.505)
        assertTrue(near.covers(signal, next))
        assertFalse(near.covers(signal.copy(cell = "ABCDEF000001"), next))
        assertFalse(near.covers(signal, origin.copy(lat = 37.8)))
        assertNull(near.at(origin).pin)
        assertNotNull(near.at(next).pin)
    }

    @Test fun approximateMacroNeedsTwoTightlyGroupedSectorsWithSameArea() {
        val a = ref(514) to 2700
        val b = ref(515) to 2900
        assertEquals(PinSource.RELATED, catalog(a, b).current(live, origin, null).pin?.source)
        assertNull(catalog(a).current(live, origin, null).pin)
        assertNull(catalog(a, ref(515) to -8900).current(live, origin, null).pin)
        assertNull(catalog(a, ref(515, 14) to 2600).current(live, origin, null).pin)
        assertNull(catalog(a, b).current(live, null, null).pin)
        assertNull(catalog(a, b).current(ref(513, rat = Rat.NR), origin, null).pin)
    }

    @Test fun oneTimingSampleIsADistanceBandAndNeverAnInventedPin() {
        val sample = SurveySample(origin, 8_500, -79, 9)
        val obs = Observation(sim, 8_505, Signal(Mode.LTE, "B3", alias, 1540), null, origin)
        val q = TowerQuery.historical(obs, sample)
        val result = resolveTower(q, Lookup(), null, null)
        val band = requireNotNull(result.ring)
        assertEquals(703, band.metres)
        assertTrue(band.inner < 703 && band.outer > 703)
        assertTrue(result.bounds().size >= 3)
        assertNull(result.pin)
        assertNull(result.separation)
        assertEquals(0, DistanceBand(origin, 0).inner)
        assertNull(TowerQuery.historical(obs.copy(signal = obs.signal.copy(mode = Mode.SA)), sample).distance)
        assertNull(catalog(live to 49000).current(live, origin, band).pin)
        assertNull(catalog(live to 190000).current(live, origin, null).pin)
        val likely = resolveTower(q, catalog(live to 6320).current(live, origin, band), null, null)
        assertTrue(likely.separation!!.startsWith("북쪽"))
        assertEquals(PinSource.UPLOAD, resolveTower(q, Lookup(),
            SitePin(origin.copy(lat = 37.506), PinSource.UPLOAD), null).pin?.source)
        val distant = Candidate(origin.copy(lat = 37.6).project(), 100, 32_000_000.0, 5)
        assertNull(resolveTower(q, Lookup(), null, distant).pin)
        val close = distant.copy(center = origin.copy(lat = 37.506).project())
        assertEquals(PinSource.ESTIMATE, resolveTower(q, Lookup(), null, close).pin?.source)
    }

    private fun state() = Live(Reading(sim, Mode.NSA, Route.MOBILE, band =
        BandReading(true, "B3+n78", alias, 1550, RadioMeasure(19_500, -82, 9), live)),
        running = true, bandSession = true, locationActive = true, fix = origin, fixAt = 20_000L)

    @Test fun liveFollowsTheDataLineAndDropsOldFixOrRegistration() {
        val state = state()
        fun current(s: Live, level: Recording = Recording.SURVEY, t: Long = 20000L) =
            TowerQuery.live(s, level, 200000, t)
        val first = requireNotNull(current(state))
        assertEquals(live, first.reference)
        assertEquals(9, first.distance?.ta)
        assertNull(current(state, Recording.BANDS))
        assertNull(current(state, Recording.CELLS)!!.phone)
        assertNull(current(state, Recording.PLACES)!!.distance)
        assertNull(current(state.copy(fixAt = 10_000L))!!.distance)
        assertNull(current(state.copy(fixAt = null))!!.phone)
        assertNull(current(state, t = 40_001L)!!.phone)
        assertNotNull(current(state, t = 40_000L)!!.phone)
        assertNull(current(state, t = 35_000)!!.distance)
        assertNull(current(state.copy(cycling = true)))
        assertNull(current(state.copy(running = false)))
        assertNull(current(state.copy(reading = state.reading.copy(mode = Mode.AIRPLANE))))
        assertFalse(first.sameRegistration(current(state.copy(reading = state.reading.copy(line = Line(8, "SIM 2"))))))
        val stale = state.copy(reading = state.reading.copy(mode = Mode.SA))
        assertNull(current(stale)!!.reference)
        assertNull(current(stale)!!.distance)
    }

    @Test fun staleAndSecondaryRegistrationsAreNotBorrowedForTheMap() {
        val primary = BandCell(Rat.LTE, listOf(3), false, 9000, alias, 1550, reference = live)
        val nr = primary.copy(rat = Rat.NR, numbers = listOf(78), secondary = true,
            reference = ref(124, rat = Rat.NR))
        assertEquals(live, servingBands(Mode.NSA, listOf(primary, nr), primary, 10000).reference)
        assertNull(servingBands(Mode.NSA, listOf(nr), null, 10000).reference)
        assertNull(servingBands(Mode.NSA, listOf(primary), null, 10000 + MAX_CELL_AGE).reference)
        val missing = primary.copy(alias = null, reference = null)
        assertNull(servingBands(Mode.LTE, listOf(primary), missing, 10000).reference)
        val changed = primary.copy(alias = "ABC", reference = ref(777))
        assertEquals(777L, servingBands(Mode.LTE, listOf(primary), changed, 10000).reference?.id)
    }
}
