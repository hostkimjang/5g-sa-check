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
