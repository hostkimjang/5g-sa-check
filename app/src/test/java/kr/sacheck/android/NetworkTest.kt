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
        val before = t.saCount
        t.observe(read(Mode.LTE), 1000)
        assertTrue(t.canSchedule(76_000, MINUTE, true))
        t.observe(read(Mode.SA), 76_100)
        t.observe(read(Mode.SA), 76_200)
        t.observe(read(Mode.LTE), 76_900)
        assertEquals(before + 1, t.saCount)
        assertFalse(t.canSchedule(77_000, MINUTE, true))
        assertTrue(t.canSchedule(136_900, MINUTE, true))
    }

    @Test fun naturalReturnExcludesDataOffFlightModeAndStartedAttempts() {
        for (action in listOf("none", "data", "flight", "radio", "skip")) {
            val t = FallbackTracker()
            t.observe(read(Mode.SA), 0)
            t.observe(read(Mode.NSA), 1000)
            when (action) {
                "data" -> t.observe(read(Mode.OFF), 2000)
                "flight" -> t.observe(read(Mode.AIRPLANE), 2000)
                "radio" -> t.startingAttempt()
                "skip" -> t.skip()
            }
            t.observe(read(Mode.LTE), 3000)
            val back = t.observe(read(Mode.SA), 4000).single { it.type == EventType.BACK }
            assertEquals(action, action == "none" || action == "skip", back.note == UNASSISTED)
        }
    }

    @Test fun radioWindowStartsAfterReregistrationAndNeverCountsAsDataSuccess() {
        fun result(mode: Mode, time: Long): Event {
            val t = FallbackTracker()
            t.observe(read(Mode.SA), 0)
            t.observe(read(Mode.LTE), 1000)
            t.startingAttempt()
            t.observe(read(Mode.UNKNOWN), 3000)
            t.awaitResult(7000, automatic = true, radio = true)
            assertEquals(89_000L, t.remainingObservation(8000))
            val events = t.observe(read(mode), 7000 + time)
            assertTrue(events.none { it.type == EventType.RECOVERED || it.note == UNASSISTED })
            assertNull(t.remainingObservation(7000 + time))
            return events.single { it.note == "자동" }
        }
        assertTrue(result(Mode.SA, 10).description().contains("재등록 직후"))
        assertEquals(EventType.RADIO_SA, result(Mode.SA, OBSERVE_AFTER).type)
        assertEquals(EventType.RADIO_UNVERIFIED, result(Mode.SA, OBSERVE_AFTER + 1).type)
        assertEquals(EventType.RADIO_STILL_LOW, result(Mode.NSA, OBSERVE_AFTER).type)
        assertEquals(EventType.RADIO_STILL_LOW, result(Mode.LTE, OBSERVE_AFTER).type)
        assertEquals(EventType.RADIO_UNVERIFIED, result(Mode.OFF, OBSERVE_AFTER).type)
    }

    @Test fun airplaneOrNewSimEndsTheRadioObservation() {
        for (flight in listOf(true, false)) {
            val t = FallbackTracker()
            t.observe(read(Mode.LTE), 0)
            t.awaitResult(1000, radio = true)
            val events = t.observe(if (flight) read(Mode.AIRPLANE) else read(Mode.NSA, 2), 2000)
            assertEquals(flight, events.any { it.type == EventType.RADIO_INTERRUPTED })
            assertNull(t.remainingObservation(2000))
            val sa = t.observe(read(Mode.SA), 5000)
            assertEquals(flight, sa.any { it.type == EventType.AIRPLANE_SA })
            assertTrue(sa.none { it.type == EventType.RADIO_SA || it.type == EventType.RECOVERED })
        }
    }

    @Test fun automaticCountdownRespectsAnEarlierManualTrialAndShowsTimeLeft() {
        val t = Limit(1234, 0)
        assertEquals(30 * MINUTE, t.remaining(1234, true))
        assertEquals(3, t.dailyCap)
        assertEquals(MINUTE, t.remaining(1234, false))
        assertTrue(t.blocked(1234 + 30 * MINUTE - 1, true)!!.contains("1초"))
        assertNull(t.blocked(1234 + 30 * MINUTE, true))
        assertNull(t.blocked(1234 + MINUTE, false))
        assertEquals(0L, Limit(0, 0).remaining(4000, true))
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
        assertNotNull(l.blocked(100_000 + 30 * MINUTE - 1, true))
        assertNull(l.blocked(100_000 + 30 * MINUTE, true))
        assertNotNull(Limit(1000, 3).blocked(5_000_000, true))
        assertNull(Limit(1000, 3).blocked(5_000_000, false))
        assertNotNull(l.blocked(159_999, false))
    }

    @Test fun automaticIntervalUsesTheSavedMinutesButManualStillWaitsOneMinute() {
        for (minutes in listOf(1, 7, 30, 95, 1440)) {
            val budget = Limit(4000, 0, intervalMinutes = minutes)
            val due = 4000 + minutes * MINUTE
            assertEquals(1L, budget.remaining(due - 1, true))
            assertNotNull(budget.blocked(due - 1, true))
            assertNull(budget.blocked(due, true))
            assertNotNull(budget.blocked(3999, true))
            assertNull(budget.blocked(4000 + MINUTE, false))
        }
    }

    @Test fun loweringOrRaisingTheCapPreservesUsageAndDoesNotBlockManualRequests() {
        val used = Limit(1, 5, dailyCap = 5)
        for (max in listOf(1, 4, 5)) {
            val limit = used.copy(dailyCap = max)
            assertEquals(0, limit.remainingToday)
            assertEquals("오늘 5회 사용 · 0회 남음", limit.usage)
            assertTrue(limit.blocked(50 * MINUTE, true)!!.contains("한도 ${max}회"))
            assertNull(limit.blocked(50 * MINUTE, false))
        }
        assertEquals(2, used.copy(dailyCap = 7).remainingToday)
        assertNull(used.copy(dailyCap = 7).blocked(50 * MINUTE, true))
    }

    @Test fun customLimitInputRejectsOutOfRangeAndMalformedValues() {
        for (input in listOf("", " ", "0", "1441", "-1", "1.2", "1회", "9999999999999")) {
            assertNull(input, AutoLimit.parse(input))
        }
        assertEquals(1, AutoLimit.parse("1"))
        assertEquals(9, AutoLimit.parse(" 09 "))
        assertEquals(1440, AutoLimit.parse("1440"))
        assertEquals(30, AutoLimit.INTERVAL.valueOrDefault(0))
        assertEquals(3, AutoLimit.DAILY.valueOrDefault(1441))
    }
}
