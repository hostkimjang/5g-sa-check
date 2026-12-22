package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class NetworkTest {
    private fun read(mode: Mode, id: Int = 1, block: String? = null) =
        Reading(Line(id, "SIM $id"), mode, Route.MOBILE, block = block)
    private fun detect(rat: Rat, badge: Badge, display: Rat = rat) =
        classify(true, false, true, rat, display, badge)

    @Test fun nrIsSaEvenWhenBrandingSaysAdvanced() {
        assertEquals(Mode.SA, detect(Rat.NR, Badge.FIVE_G))
        assertEquals(Mode.SA, detect(Rat.NR, Badge.MISSING))
    }

    @Test fun nsaRequiresLteAndAFiveGBadge() {
        assertEquals(Mode.NSA, detect(Rat.LTE, Badge.FIVE_G))
        assertEquals(Mode.LTE, detect(Rat.LTE, Badge.OTHER))
        assertEquals(Mode.OTHER, detect(Rat.OTHER, Badge.FIVE_G))
    }

    @Test fun staleDisplayDoesNotInventAConnection() {
        assertEquals(Mode.UNKNOWN, detect(Rat.UNKNOWN, Badge.FIVE_G, Rat.LTE))
        assertEquals(Mode.UNKNOWN, detect(Rat.LTE, Badge.MISSING))
        assertEquals(Mode.UNKNOWN, detect(Rat.LTE, Badge.FIVE_G, Rat.NR))
    }

    @Test fun explicitOffAndMissingSimOverrideRadio() {
        assertEquals(Mode.AIRPLANE, classify(false,true,false,Rat.NR,Rat.NR,Badge.OTHER))
        assertEquals(Mode.NO_SIM, classify(false,false,true,Rat.NR,Rat.NR,Badge.OTHER))
        assertEquals(Mode.OFF, classify(true,false,false,Rat.NR,Rat.NR,Badge.OTHER))
    }

    @Test fun nsaToLteDoesNotRestartTimerAndOneDropMeansOneReturn() {
        val tracker = FallbackTracker()
        tracker.observe(read(Mode.SA), 0)
        val loss = tracker.observe(read(Mode.NSA), 2000)
        assertEquals(1, loss.count { it.type == EventType.LOSS })
        val lte = tracker.observe(read(Mode.LTE), 40_000)
        assertFalse(lte.any { it.type == EventType.LOSS })
        assertFalse(tracker.canSchedule(61_999, MINUTE, false))
        assertTrue(tracker.canSchedule(62_000, MINUTE, false))
        val back = tracker.observe(read(Mode.SA), 72_000)
        assertEquals(70_000L, back.single { it.type == EventType.BACK }.duration)
        assertFalse(tracker.needsNotice(800_000, MINUTE))
    }

    @Test fun initialLteNotifiesOnceButDefaultAutoRequiresPriorSa() {
        val t = FallbackTracker()
        t.observe(read(Mode.LTE), 1000)
        assertFalse(t.needsNotice(60_999, MINUTE))
        assertTrue(t.needsNotice(61_000, MINUTE))
        t.markNotified()
        assertFalse(t.needsNotice(120_000, MINUTE))
        assertFalse(t.canSchedule(120_000, MINUTE, false))
        assertTrue(t.canSchedule(120_000, MINUTE, true))
    }

    @Test fun singleDismissalSurvivesNsaLteFlappingAndDataCycle() {
        val t = FallbackTracker()
        t.observe(read(Mode.SA), 0)
        t.observe(read(Mode.NSA), 1000)
        t.skip()
        t.observe(read(Mode.OFF), 64_000)
        t.observe(read(Mode.LTE), 67_000)
        assertFalse(t.canSchedule(129_000, MINUTE, true))
        t.observe(read(Mode.SA), 130_000)
        t.observe(read(Mode.LTE), 135_000)
        assertTrue(t.canSchedule(200_000, MINUTE, false))
    }

    @Test fun longOutageBreaksTheChain() {
        val t = FallbackTracker()
        t.observe(read(Mode.SA), 0)
        t.observe(read(Mode.LTE), 1000)
        t.observe(read(Mode.AIRPLANE), 5000)
        val events = t.observe(read(Mode.SA), 65_000)
        assertFalse(events.any { it.type == EventType.BACK })
        assertNull(t.lowSince)
    }

    @Test fun switchingTheDataSimForgetsEveryPriorTimer() {
        val t = FallbackTracker()
        t.observe(read(Mode.SA), 0)
        t.observe(read(Mode.NSA), 1000)
        t.awaitResult(60_000)
        t.observe(read(Mode.LTE,2), 80_000)
        assertFalse(t.leftSa)
        assertFalse(t.canSchedule(80_000, MINUTE, true))
        assertNull(t.remainingObservation(80_000))
        assertFalse(t.observe(read(Mode.SA,2), 90_000).any { it.type == EventType.BACK })
    }

    @Test fun unsafePeriodRestartsSafeTimerButPreservesObservedDrop() {
        val t = FallbackTracker()
        t.observe(read(Mode.SA), 0)
        t.observe(read(Mode.NSA), 1000)
        t.observe(read(Mode.NSA, block = "통화"), 70_000)
        assertFalse(t.canSchedule(70_000, MINUTE, false))
        t.observe(read(Mode.LTE), 90_000)
        assertFalse(t.canSchedule(149_999, MINUTE, false))
        assertTrue(t.canSchedule(150_000, MINUTE, false))
        assertEquals(1000L, t.lowSince)
    }

    @Test fun briefSaReturnDuringBindingInvalidatesTheOldCountdown() {
        val t = FallbackTracker()
        t.observe(read(Mode.SA), 0)
        t.observe(read(Mode.LTE), 1000)
        assertTrue(t.canSchedule(76_000, MINUTE, true))
        t.observe(read(Mode.SA), 76_100)
        t.observe(read(Mode.LTE), 76_900)
        assertFalse(t.canSchedule(77_000, MINUTE, true))
        assertTrue(t.canSchedule(136_900, MINUTE, true))
    }

    @Test fun onlyAnObservedSaWithinTheWindowCounts() {
        fun outcome(at: Long, mode: Mode): List<EventType> {
            val t = FallbackTracker()
            t.observe(read(Mode.LTE), 0)
            t.awaitResult(1000)
            return t.observe(read(mode), at + 1000).map { it.type }
        }
        assertTrue(EventType.RECOVERED in outcome(90_000, Mode.SA))
        assertTrue(EventType.UNVERIFIED in outcome(90_001, Mode.SA))
        assertTrue(EventType.STILL_LOW in outcome(90_000, Mode.NSA))
        assertTrue(EventType.UNVERIFIED in outcome(90_000, Mode.UNKNOWN))
        assertTrue(EventType.UNVERIFIED in outcome(150_000, Mode.SA))
    }

    @Test fun airplaneModeEndsDataObservationThenStartsAnIndependentClock() {
        for (auto in listOf(false, true)) {
            val t = FallbackTracker()
            t.observe(read(Mode.SA), 0)
            t.observe(read(Mode.LTE), 1000)
            t.awaitResult(6000, auto)
            val first = t.observe(read(Mode.AIRPLANE), 21_000)
            assertEquals(1, first.count { it.type == EventType.INTERRUPTED })
            assertNull(t.remainingObservation(21_000))
            assertTrue(t.observe(read(Mode.AIRPLANE), 22_000).isEmpty())
            t.observe(read(Mode.UNKNOWN), 23_000)
            val sa = t.observe(read(Mode.SA), 26_000)
            assertEquals(3000L, sa.single { it.type == EventType.AIRPLANE_SA }.duration)
            assertFalse(sa.any { it.type == EventType.RECOVERED })
            assertEquals(1, sa.count { it.type == EventType.BACK })
            assertTrue(t.observe(read(Mode.SA), 97_000).isEmpty())
        }
    }

    @Test fun flightMayHideTheSimButMustNeverCreditADifferentSim() {
        fun after(sim: Int, time: Long): List<EventType> {
            val t = FallbackTracker()
            t.observe(read(Mode.LTE), 1000)
            t.awaitResult(2000)
            val start = t.observe(read(Mode.AIRPLANE, -1), 10_000)
            assertTrue(start.any { it.type == EventType.INTERRUPTED })
            t.observe(read(Mode.NO_SIM, -1), 12_000)
            return t.observe(read(Mode.SA, sim), time).map { it.type }
        }
        assertTrue(EventType.AIRPLANE_SA in after(1, 102_000))
        assertFalse(EventType.AIRPLANE_SA in after(2, 15_000))
        assertFalse(EventType.AIRPLANE_SA in after(1, 102_001))
    }

    @Test fun aNewDataCycleSupersedesTheEarlierFlightObservation() {
        val t = FallbackTracker()
        t.observe(read(Mode.LTE), 0)
        t.observe(read(Mode.AIRPLANE), 1000)
        t.observe(read(Mode.LTE), 3500)
        t.awaitResult(45_000, automatic = true)
        val sa = t.observe(read(Mode.SA), 51_000)
        assertTrue(sa.none { it.type == EventType.AIRPLANE_SA })
        val result = sa.single { it.type == EventType.RECOVERED }
        assertEquals(6000L, result.duration)
        assertEquals("자동", result.note)
    }

    @Test fun aBandReportAloneDoesNotTriggerOrBypassAnAutomaticAttempt() {
        val tracker = FallbackTracker()
        tracker.observe(read(Mode.SA), 0)
        val nsa = read(Mode.NSA).copy(band = BandReading(true, "B3+n78"))
        tracker.observe(nsa, 1000)
        assertFalse(tracker.canSchedule(59_000, MINUTE, false))
        tracker.observe(read(Mode.LTE).copy(band = BandReading(true, "B8")), 60_000)
        assertTrue(tracker.canSchedule(61_000, MINUTE, false))
        tracker.skip()
        tracker.observe(nsa, 100_000)
        assertFalse(tracker.canSchedule(170_000, MINUTE, true))
    }

    @Test fun allGuardsMustPassOnTheSameSubscription() {
        val g = Guard(7,7,true,false,Route.MOBILE,true,false,true)
        assertNull(g.blocked(7))
        assertNotNull(g.blocked(8))
        val cases = listOf(g.copy(active = 8), g.copy(default = 8), g.copy(enabled = false),
            g.copy(airplane = true), g.copy(idle = false), g.copy(roaming = true),
            g.copy(connected = false)) + Route.entries.filterNot { it == Route.MOBILE }.map { g.copy(route = it) }
        cases.forEach { assertNotNull(it.toString(), it.blocked(7)) }
    }

    @Test fun cooldownPersistsAndBackwardClocksDontGrantAnotherAttempt() {
        val l = Limit(100_000, 1)
        assertNotNull(l.blocked(0, true))
        assertNotNull(l.blocked(100_000 + AUTO_COOLDOWN - 1, true))
        assertNull(l.blocked(100_000 + AUTO_COOLDOWN, true))
        assertNotNull(Limit(1000, 3).blocked(5_000_000, true))
        assertNull(Limit(1000, 3).blocked(5_000_000, false))
        assertNotNull(l.blocked(159_999, false))
    }
}
