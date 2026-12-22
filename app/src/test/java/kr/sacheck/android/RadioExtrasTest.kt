package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class RadioExtrasTest {
    private val line = Line(1, "SIM 1")
    private val mobile = Guard(1, 1, true, false, Route.MOBILE, true, false, true)
    private fun cell(rat: Rat, vararg bands: Int, side: Boolean = false, at: Long = 800L) =
        BandCell(rat, bands.toList(), side, at)
    private fun seen(key: String?, mode: Mode = Mode.LTE, sim: Line = line) =
        Reading(sim, mode, Route.MOBILE, block = null, band = BandReading(true, key))

    @Test fun mobileVpnRequiresOptInAndKeepsTheOtherGuards() {
        val path = transport(vpn = true, mobile = true, wifi = false, wired = false)
        assertEquals(Route.VPN_MOBILE, path)
        val g = mobile.copy(route = path)
        for (auto in listOf(true, false)) {
            assertNotNull(g.blocked(1, false, auto))
            assertNull(g.blocked(1, true, auto))
            listOf(g.copy(active = 2), g.copy(default = 2), g.copy(idle = false), g.copy(airplane = true),
                g.copy(roaming = true), g.copy(enabled = false), g.copy(connected = false))
                .forEach { assertNotNull(it.blocked(1, true, auto)) }
        }
    }

    @Test fun vpnWithHiddenRouteCanOnlyBeConfirmedManually() {
        val route = transport(true, false, false, false)
        assertEquals(Route.VPN_UNKNOWN, route)
        val g = mobile.copy(route = route)
        assertNotNull(g.blocked(1, false, false))
        assertNotNull(g.blocked(1, true, true))
        assertNull(g.blocked(1, true, false))
    }

    @Test fun wifiMixedAndWiredAlwaysPreventDataWrites() {
        val paths = listOf(transport(true,false,true,false), transport(true,true,true,false),
            transport(true,true,false,true), transport(false,false,true,false), transport(false,false,false,true))
        for (path in paths) for (auto in listOf(true,false)) {
            assertNotNull(mobile.copy(route = path).blocked(1, true, auto))
        }
    }

    @Test fun changingVpnDuringCountdownRestartsTheSafetyWait() {
        val t = FallbackTracker()
        val r = seen("B3")
        t.observe(r, 0)
        assertTrue(t.canSchedule(MINUTE, MINUTE, true))
        t.observe(r.copy(route = Route.VPN_MOBILE), MINUTE + 200)
        assertFalse(t.canSchedule(MINUTE + 5000, MINUTE, true))
        assertTrue(t.canSchedule(2 * MINUTE + 200, MINUTE, true))
        assertEquals(0L, t.lowSince)
    }

    @Test fun serviceRegistrationWinsOverOldPrimaryAndStaleSecondaries() {
        val cells = listOf(cell(Rat.LTE,3), cell(Rat.NR,78, side = true))
        assertEquals("B3+n78", servingBands(Mode.NSA, cells, null, 1500).key)
        assertTrue(servingBands(Mode.NSA, cells, null, 1500).nrSecondary)
        assertEquals("B1", servingBands(Mode.LTE, cells, cell(Rat.LTE,1), 1500).key)
        assertEquals("n78", servingBands(Mode.SA, cells, cell(Rat.NR,78), 1500).key)
        assertNull(servingBands(Mode.NSA, cells, null, 100_000).key)
        assertNull(servingBands(Mode.OFF, cells, null, 1500).key)
    }

    @Test fun noBandInventedForBrandingOrAmbiguousSims() {
        assertNull(servingBands(Mode.NSA, emptyList(), null, 900).key)
        assertNull(servingBands(Mode.NSA, listOf(cell(Rat.LTE,1),cell(Rat.LTE,3)), null,900).key)
        assertEquals("B3", servingBands(Mode.NSA, listOf(cell(Rat.LTE,3)),null,900).key)
        assertNull(servingBands(Mode.SA,listOf(cell(Rat.NR,78,side = true)),null,900).key)
        assertNull(cell(Rat.NR,0, -7, Int.MAX_VALUE).label)
        assertEquals("n77/n78",cell(Rat.NR,78,77,78).label)
    }

    @Test fun oneCombinationChangeIsOneEventDespiteModeAndCallbackChurn() {
        val t = BandTransitions()
        assertNull(t.observe(seen("B3"), 0))
        assertNull(t.observe(seen("B3", Mode.NSA), 50))
        assertNull(t.observe(seen(null, Mode.UNKNOWN), 120))
        val event = t.observe(seen("B3+n78", Mode.NSA), 230)
        assertEquals(EventType.BAND_CHANGE, event?.type)
        assertEquals("B3 → B3+n78", event?.note)
        assertNull(t.observe(seen("B3+n78", Mode.NSA), 250))
        assertEquals("B3+n78 → n78",t.observe(seen("n78", Mode.SA),300)?.note)
    }

    @Test fun noTransitionsAcrossSimsMonitoringGapsOrPowerCycles() {
        val t = BandTransitions()
        t.observe(seen("B3"), 0)
        assertNull(t.observe(seen("B8", sim = Line(2,"other")), 10))
        assertNull(t.observe(seen("B3"), 20))
        t.observe(seen(null, Mode.OFF), 21)
        assertNull(t.observe(seen("B8"), 40))
        t.observe(seen(null), 41)
        assertNull(t.observe(seen("B3"), 13_000))
        t.observe(null, 14_000)
        assertNull(t.observe(seen("n78", Mode.SA), 14_025))
    }

    @Test fun combinedLteDoesNotDoubleCountSimultaneousSecondaryBandsOrOldStats() {
        val s = Stats(0, 30_000, 1)
        s.add(Segment(line, Mode.NSA,20_000,30_000,"B3+n78"))
        s.add(Segment(line, Mode.LTE,10_000,20_000,"B3"))
        s.add(Segment(line, Mode.SA,0,10_000)) // v1.0 row with no band
        s.add(Segment(Line(2,"SIM 2"), Mode.SA,0,30_000,"n77"))
        assertEquals(30_000L,s.measured)
        assertEquals(20_000L,s.lteBased)
        assertEquals(20_000L,s.bandCovered)
        assertEquals(10_000L,s.bandEligible - s.bandCovered)
        assertEquals(mapOf("B3" to 20_000L, "n78" to 10_000L),s.bandTimes)
        assertEquals(20_000L,s.longestLow)
    }

    @Test fun dailyBandAccountingSplitsAtMidnightAndKeepsAllChangeCounts() {
        val zone = java.time.ZoneId.of("UTC")
        val s = Stats(0,87_000_000,1,zone)
        s.add(Segment(line, Mode.LTE,86_399_000,86_402_000,"B1"))
        assertEquals(1000L,s.dailyBands[0L]?.get("B1"))
        assertEquals(2000L,s.dailyBands[86_400_000L]?.get("B1"))
        val e = Event(EventType.BAND_CHANGE, Mode.LTE,note = "B1 → B8")
        repeat(46) { s.add(Record(line,8000L-it,e)) }
        s.add(Record(Line(2,"SIM 2"),50L,e))
        assertEquals(46,s.bandChanges)
        assertEquals(40,s.bandHistory.size)
    }
}
