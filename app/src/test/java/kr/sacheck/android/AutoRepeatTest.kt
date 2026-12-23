package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class AutoRepeatTest {
    private val lte = Reading(Line(7, "SIM 1"), Mode.LTE, Route.VPN_MOBILE, block = null)
    private val nsa = lte.copy(mode = Mode.NSA)
    private val sa = lte.copy(mode = Mode.SA)
    private fun dropped() = FallbackTracker().apply {
        observe(sa, 0)
        observe(lte, 1_000)
    }

    @Test fun manualAndAutomaticCyclesNeedAConfirmedMissEvenWithAOneMinuteInterval() {
        for (automatic in listOf(false, true)) {
            val t = dropped()
            val budget = Limit(76_000, 2, intervalMinutes = 1, dailyCap = 30)
            t.startingAttempt()
            t.observe(lte.copy(mode = Mode.OFF), 77_000)
            t.observe(nsa, 80_000)
            t.awaitResult(80_000, automatic)
            val held = AutoHold.NONE.reserved()
            assertEquals(28, budget.remainingToday)
            assertNull(budget.blocked(140_000, true))
            assertFalse(t.canSchedule(140_000, MINUTE, false, held, true))
            assertFalse(t.canSchedule(169_999, MINUTE, false, AutoHold.STILL_LOW, true))
            val result = t.observe(lte, 170_000).single { it.type == EventType.STILL_LOW }
            val ready = held.observed(result.type)
            assertEquals(AutoHold.STILL_LOW, ready)
            assertTrue(t.dismissed)
            assertFalse(t.canSchedule(170_000, MINUTE, false, ready, false))
            assertTrue(t.canSchedule(170_000, MINUTE, false, ready, true))
            assertFalse(t.canSchedule(170_000 + COUNTDOWN, MINUTE, false, AutoHold.SKIPPED, true))
            assertEquals(1_000L, t.lowSince)
        }
    }

    @Test fun theStagedSecondStepDoesNotBypassTheCapOrOpenAnotherCycleWhileChecking() {
        val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 0), SimSlot(8, 1))))
        val data = FollowUp(plan, lte.route, 76_000)
        val budget = Limit(76_000, 29, intervalMinutes = 10, dailyCap = 30)
        val t = dropped()
        t.startingAttempt()
        t.awaitResult(80_000, automatic = true)
        val first = t.observe(lte, 170_000).single()
        val ready = AutoHold.UNVERIFIED.observed(first.type)
        assertNotNull(budget.blocked(170_000, true))
        assertTrue(data.permitted(lte, plan, ReconnectMode.STAGED, 7, true, budget))
        t.startingAttempt()
        t.awaitResult(195_000, automatic = true, radio = true)
        assertFalse(t.canSchedule(255_000, MINUTE, false, ready, true))
        val second = t.observe(lte, 285_000).single()
        assertEquals(EventType.RADIO_STILL_LOW, second.type)
        assertTrue(t.canSchedule(285_000, MINUTE, false, ready.reserved().observed(second.type), true))
        val used = budget.copy(attemptsToday = 30, lastTry = 185_000)
        assertFalse(data.permitted(lte, plan, ReconnectMode.STAGED, 7, true, used))
        assertNotNull(used.blocked(900_000, true))
        assertEquals(Step.DATA, ReconnectMode.STAGED.first)
    }

    @Test fun flightRepeatsCountFromTheObservedOffEdgeAndStopOnSa() {
        val t = dropped()
        t.startingAttempt()
        t.observe(lte.copy(mode = Mode.AIRPLANE), 77_000)
        t.observe(lte, 80_000)
        t.watchFlightResult()
        assertFalse(t.canSchedule(169_999, MINUTE, false, AutoHold.STILL_LOW, true))
        val miss = t.observe(lte, 170_000).single()
        assertEquals(EventType.FLIGHT_STILL_LOW, miss.type)
        val ready = AutoHold.UNVERIFIED.observed(miss.type)
        assertTrue(t.canSchedule(170_000, MINUTE, false, ready, true))
        t.observe(sa, 171_000)
        assertFalse(t.canSchedule(185_000, MINUTE, false, ready, true))
        t.observe(lte, 172_000)
        assertFalse(t.canSchedule(185_000, MINUTE, false, AutoHold.NONE, true))
        assertTrue(t.canSchedule(232_000, MINUTE, false, AutoHold.NONE, true))
    }

    @Test fun unknownResultFailedOperationOrExplicitSkipCannotRepeat() {
        val valid = setOf(EventType.STILL_LOW, EventType.RADIO_STILL_LOW, EventType.FLIGHT_STILL_LOW)
        EventType.entries.forEach { type ->
            assertEquals(type.name, type in valid, AutoHold.NONE.reserved().observed(type).permits(true, true))
            assertFalse(AutoHold.SKIPPED.reserved().observed(type).permits(false, true))
        }
        val t = dropped()
        t.startingAttempt()
        t.awaitResult(80_000, automatic = true)
        val late = t.observe(lte, 190_000).single()
        assertEquals(EventType.UNVERIFIED, late.type)
        assertFalse(t.canSchedule(500_000, MINUTE, true, AutoHold.UNVERIFIED.observed(late.type), true))
        assertFalse(t.canSchedule(500_000, MINUTE, true, AutoHold.LEGACY, true))
    }

    @Test fun theInitialOptInAndStableSafetyWindowStillApplyToRetries() {
        val t = FallbackTracker()
        t.observe(lte, 0)
        val ready = AutoHold.STILL_LOW
        assertFalse(t.canSchedule(MINUTE, MINUTE, false, ready, true))
        assertTrue(t.canSchedule(MINUTE, MINUTE, true, ready, true))
        t.observe(lte.copy(block = "통화 중"), 65_000)
        assertFalse(t.canSchedule(180_000, MINUTE, true, ready, true))
        t.observe(nsa, 190_000)
        t.observe(lte.copy(route = Route.MOBILE), 200_000)
        assertEquals(200_000L, t.safeSince)
        assertFalse(t.canSchedule(259_999, MINUTE, true, ready, true))
        assertTrue(t.canSchedule(260_000, MINUTE, true, ready, true))
        t.observe(lte.copy(line = Line(8, "SIM 2")), 270_000)
        assertFalse(t.canSchedule(335_000, MINUTE, false, ready, true))
    }

    @Test fun timeUntilWarningUsesTheLaterGateWithoutAddingThem() {
        val budget = Limit(1_000, 2, intervalMinutes = 3, dailyCap = 30)
        assertEquals(2 * MINUTE, budget.untilWarning(61_000, 10_000, 20_000, MINUTE))
        assertEquals(50_000L, budget.untilWarning(181_000, 10_000, 20_000, MINUTE))
        assertEquals(0L, budget.untilWarning(200_000, 10_000, 70_000, MINUTE))
        assertEquals(181_000L, budget.untilWarning(0, 10_000, 70_000, MINUTE))
    }
}
