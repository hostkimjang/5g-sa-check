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

    private val sims = requireNotNull(SimPlan.decode(7, intArrayOf(7, 0, 8, 1)))
    private val next = FollowUp(sims, Route.VPN_MOBILE, 76_000L)
    private val restoring = Guard(7, 7, true, false, Route.VPN_UNKNOWN, true, false, false)
    private fun Guard.read() = lte.copy(route = route, block = blocked(7, true),
        awaitingData = awaitingData(7, true))
    private fun block(r: Reading, observing: Boolean) =
        next.blocked(r, sims, ReconnectMode.STAGED, 7, true, Limit(76_000, 1), observing)

    @Test fun dualSimVpnCanRecoverBeforeSecondWarningWithoutGrantingAnEarlyReset() {
        val t = dropped()
        t.startingAttempt()
        t.observe(lte.copy(mode = Mode.OFF), 77_000)
        t.awaitResult(80_000, automatic = true)
        fun review(r: Reading, time: Long, warning: Boolean = false) =
            t.reviewSecond(time, t.observe(r, time), warning) { block(r, it) }
        assertEquals(SecondStep.Wait, review(restoring.read().copy(mode = Mode.UNKNOWN), 80_000))
        for ((i, path) in listOf(Route.VPN_UNKNOWN, Route.NONE, Route.MOBILE, Route.VPN_MOBILE).withIndex()) {
            val r = restoring.copy(route = path).read()
            val time = 80_000L + i * 6_000L
            assertEquals(SecondStep.Wait, review(r, time))
            assertNull(block(r, observing = true))
            assertNotNull(block(r, observing = false))
            assertNull(t.safeSince)
            assertNotNull(t.remainingObservation(time))
        }
        assertEquals(SecondStep.Wait, review(lte, 100_000))
        assertFalse(t.canSchedule(169_999, MINUTE, true))
        assertEquals(SecondStep.Warn, review(nsa, 170_000))
        assertEquals(SecondStep.Wait, review(nsa, 180_000, warning = true))
        assertNull(block(nsa, observing = false)) // Recheck just before the binder call.
        assertTrue(t.remainingSafeWait(170_000, COUNTDOWN)!! <= 0)
        assertTrue(review(restoring.read(), 185_000, warning = true) is SecondStep.Cancel)
    }

    @Test fun neverWarnIfVpnIsStillMissingTooLateOrTheResultWasNotObserved() {
        for (restoreAt in listOf(155_000L, 155_001L, 170_001L)) {
            val t = dropped()
            t.awaitResult(80_000, true)
            t.observe(restoring.read(), 81_000)
            if (restoreAt < 170_000L) t.observe(lte, restoreAt)
            val r = if (restoreAt <= 170_000L) lte else restoring.copy(route = Route.MOBILE, connected = true).read()
            val action = t.reviewSecond(170_000, t.observe(r, 170_000), false) { block(r, it) }
            if (restoreAt == 155_000L) assertEquals(SecondStep.Warn, action) else assertTrue(action is SecondStep.Cancel)
        }
        val t = dropped()
        t.awaitResult(80_000, true)
        val stale = t.reviewSecond(180_001, t.observe(lte, 180_001), false) { block(lte, it) }
        assertTrue(stale is SecondStep.Cancel)
        assertTrue(Event(EventType.AUTO, Mode.LTE, note = ReconnectMode.STAGED.name).description().contains("1단계"))
        assertTrue(Event(EventType.AUTO, Mode.LTE, note = Step.SECOND.name).description().contains("2단계"))
    }

    @Test fun aCallDuringTheSecondWarningPreventsTheRadioRequest() {
        val t = dropped()
        t.awaitResult(80_000, true)
        assertEquals(SecondStep.Warn, t.reviewSecond(170_000, t.observe(lte, 170_000), false) { block(lte, it) })
        val inCall = restoring.copy(route = Route.VPN_MOBILE, connected = true, idle = false).read()
        val result = t.reviewSecond(182_000, t.observe(inCall, 182_000), true) { block(inCall, it) }
        assertTrue(result is SecondStep.Cancel && result.reason.contains("통화"))
        assertNull(t.safeSince)
        assertFalse(next.permitted(inCall, sims, ReconnectMode.STAGED, 7, true, Limit(76_000, 1)))
    }

    @Test fun theWaitingExceptionDoesNotIncludeCallsRoamingWifiConfigurationOrLostConsent() {
        for (invalid in listOf(restoring.copy(idle = false), restoring.copy(active = 8),
            restoring.copy(default = 8), restoring.copy(airplane = true), restoring.copy(roaming = true),
            restoring.copy(enabled = false), restoring.copy(route = Route.WIFI),
            restoring.copy(route = Route.VPN_MIXED), restoring.copy(route = Route.VPN_WIFI))) {
            assertFalse(invalid.awaitingData(7, true))
            assertNotNull(block(invalid.read(), true))
            assertNotNull(block(invalid.read().copy(mode = Mode.UNKNOWN), true))
        }
        assertFalse(restoring.awaitingData(7, false))
        assertNotNull(block(lte.copy(mode = Mode.OFF), true))
        assertNotNull(block(sa, true))
        assertNotNull(next.blocked(restoring.read(), null, ReconnectMode.STAGED, 7, true, Limit(76_000, 1), true))
        assertNotNull(next.blocked(restoring.read(), sims, ReconnectMode.STAGED, 7, false, Limit(76_000, 1), true))
        assertNotNull(next.blocked(restoring.read(), sims, ReconnectMode.STAGED, 7, true, Limit(76_000, 3), true))
        val stopped = Event(EventType.FOLLOW_UP_CANCELLED, Mode.LTE, note = "통화 중")
        assertTrue(stopped.description().contains("통화 중"))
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
