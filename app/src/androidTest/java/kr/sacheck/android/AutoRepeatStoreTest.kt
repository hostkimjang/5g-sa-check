package kr.sacheck.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class AutoRepeatStoreTest {
    private val line = Line(7, "SIM 1")
    private val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 0), SimSlot(8, 1))))

    private fun withIsolatedSettings(test: (Context) -> Unit) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "repeat_policy_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        try { test(isolated) } finally { ctx.deleteSharedPreferences(file) }
    }

    @Test fun stagedVpnRecoveryUsesTheOriginalApprovalAndReservesOnlyTheDataSim() =
        withIsolatedSettings { ctx ->
            val p = Options(ctx)
            p.setMethod(line.id, ReconnectMode.STAGED)
            assertTrue(p.setAuto(line, plan, confirmedMode = ReconnectMode.STAGED))
            p.allowVpn = true
            p.setAutoLimit(AutoLimit.DAILY, 2)
            val tracker = FallbackTracker()
            val ready = Guard(7, 7, true, false, Route.VPN_MOBILE, true, false, true)
            fun read(g: Guard) = Reading(line, Mode.LTE, g.route, block = g.blocked(7, p.allowVpn),
                awaitingData = g.awaitingData(7, p.allowVpn))
            tracker.observe(read(ready).copy(mode = Mode.SA), 0)
            tracker.observe(read(ready), 1_000)
            assertTrue(tracker.canSchedule(61_000, MINUTE, false))
            assertTrue(p.reserve(7, automatic = true))
            tracker.startingAttempt()
            tracker.observe(read(ready).copy(mode = Mode.OFF), 77_000)
            p.confirmed()
            tracker.awaitResult(80_000, automatic = true)
            val first = FollowUp(plan, ready.route, p.limit().lastTry)
            fun checkAt(time: Long, guard: Guard, warning: Boolean = false): SecondStep {
                val r = read(guard)
                val events = tracker.observe(r, time)
                events.forEach { p.observed(7, it.type) }
                val saved = Options(ctx)
                return tracker.reviewSecond(time, events, warning) { observing ->
                    first.blocked(r, plan, saved.method(7), saved.autoId,
                        saved.radioAllowed(plan), saved.limit(), observing)
                }
            }
            assertEquals(SecondStep.Wait, checkAt(80_000, ready.copy(route = Route.VPN_UNKNOWN, connected = false)))
            assertEquals(SecondStep.Wait, checkAt(91_000, ready.copy(route = Route.MOBILE)))
            assertEquals(SecondStep.Wait, checkAt(95_000, ready))
            assertEquals(SecondStep.Warn, checkAt(170_000, ready))
            assertEquals(1, p.limit().attemptsToday)
            assertEquals(SecondStep.Wait, checkAt(185_000, ready, warning = true))
            assertTrue(p.reserve(7, automatic = true, radioSlot = first.plan.target.slot))
            assertTrue(p.radioPending)
            assertFalse(p.flightPending)
            assertEquals(7, p.pendingRestore)
            assertEquals(0, p.pendingSlot)
            p.confirmed()
            assertEquals(2, Options(ctx).limit().attemptsToday)
            assertFalse(p.reserve(7, automatic = true))
        }

    @Test fun optInIsPerAuthorizationAndDoesNotGrantANewMethod() = withIsolatedSettings { ctx ->
        val prefs = Options(ctx)
        assertFalse(prefs.setRepeat(7, true))
        prefs.setMethod(7, ReconnectMode.STAGED)
        assertTrue(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.STAGED))
        assertFalse(prefs.repeatEnabled(7))
        assertFalse(prefs.setRepeat(8, true))
        assertTrue(prefs.setRepeat(7, true))
        val restored = Options(ctx)
        assertTrue(restored.repeatEnabled(7))
        assertFalse(restored.repeatEnabled(8))
        assertTrue(restored.approved(plan, ReconnectMode.STAGED))
        assertFalse(restored.approved(SimPlan.create(7, listOf(SimSlot(7, 0))), ReconnectMode.STAGED))
        restored.setMethod(7, ReconnectMode.FLIGHT)
        assertFalse(restored.repeatEnabled(7))
        assertEquals(-1, restored.autoId)
        assertTrue(restored.setAuto(line, plan, confirmedMode = ReconnectMode.FLIGHT))
        assertFalse(restored.repeatEnabled(7))
        assertTrue(restored.setRepeat(7, true))
        assertTrue(restored.setAuto(Line.NONE))
        assertFalse(Options(ctx).repeatEnabled(7))
    }

    @Test fun aCrashOrFailedTrialCannotRearmTheLastAttempt() = withIsolatedSettings { ctx ->
        val prefs = Options(ctx)
        assertTrue(prefs.setAuto(line))
        assertTrue(prefs.setRepeat(7, true))
        assertTrue(prefs.reserve(7, automatic = true))
        val interrupted = Options(ctx)
        assertEquals(7, interrupted.pendingRestore)
        assertFalse(interrupted.setRepeat(7, true))
        interrupted.confirmed()
        interrupted.observed(7, EventType.UNVERIFIED)
        assertEquals(AutoHold.UNVERIFIED, Options(ctx).holdReason(7))
        assertFalse(interrupted.holdReason(7).permits(false, interrupted.repeatEnabled(7)))
        assertTrue(interrupted.reserve(7, automatic = false))
        interrupted.confirmed()
        interrupted.observed(7, EventType.STILL_LOW)
        assertEquals(AutoHold.STILL_LOW, Options(ctx).holdReason(7))
        assertEquals(1, interrupted.limit().attemptsToday)
        assertTrue(interrupted.setRepeat(7, false))
        assertFalse(interrupted.holdReason(7).permits(false, interrupted.repeatEnabled(7)))
    }

    @Test fun oldHoldsNeedExplicitConsentAndNewSkipsSurviveManualAttempts() = withIsolatedSettings { ctx ->
        val prefs = Options(ctx)
        assertTrue(prefs.setAuto(line))
        ctx.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().putBoolean("hold7", true).apply()
        assertEquals(AutoHold.LEGACY, prefs.holdReason(7))
        assertTrue(prefs.setRepeat(7, true))
        assertFalse(prefs.holdReason(7).permits(false, true))
        assertTrue(prefs.setRepeat(7, true, resumeLegacy = true))
        assertEquals(AutoHold.RESUMED, prefs.holdReason(7))
        assertTrue(prefs.holdReason(7).permits(false, true))
        prefs.hold(7, AutoHold.SKIPPED)
        assertTrue(prefs.setRepeat(7, false))
        assertTrue(prefs.setRepeat(7, true, resumeLegacy = true))
        assertTrue(prefs.reserve(7, automatic = false))
        prefs.confirmed()
        prefs.observed(7, EventType.RADIO_STILL_LOW)
        val restored = Options(ctx)
        assertEquals(AutoHold.SKIPPED, restored.holdReason(7))
        assertFalse(restored.holdReason(7).permits(false, true))
        restored.releaseHold(8)
        assertTrue(restored.onHold(7))
        restored.releaseHold(7)
        assertEquals(AutoHold.NONE, Options(ctx).holdReason(7))
        assertTrue(restored.repeatEnabled(7))
        assertEquals(0, restored.limit().attemptsToday)
    }
}
