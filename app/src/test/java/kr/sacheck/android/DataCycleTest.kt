package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class DataCycleTest {
    private class Fake : DataSwitch {
        val writes = mutableListOf<Boolean>()
        var canStart = true
        var denied = false
        var disableReadback = true
        var pauseFails = false
        var onAt = 1
        var paused = false
        override fun ready() = canStart
        override fun set(enabled: Boolean) {
            writes.add(enabled)
            if (denied) throw SecurityException()
        }
        override fun await(enabled: Boolean) =
            if (enabled) writes.count { it } >= onAt else disableReadback
        override fun pause() {
            paused = true
            if (pauseFails) throw InterruptedException()
        }
    }

    @Test fun refusedBeforeOffMeansNoWritesAtAll() {
        val f = Fake().apply { canStart = false }
        assertEquals(CycleResult.BLOCKED, cycleOnce(f))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun successfulCycleAlwaysEndsWithOnReadback() {
        val f = Fake()
        assertEquals(CycleResult.OK, cycleOnce(f))
        assertEquals(listOf(false, true), f.writes)
        assertTrue(f.paused)
    }

    @Test fun missingOffAckStillSendsOnAndDoesNotClaimSuccess() {
        val f = Fake().apply { disableReadback = false }
        assertEquals(CycleResult.REJECTED, cycleOnce(f))
        assertEquals(listOf(false,true), f.writes)
        assertFalse(f.paused)
    }

    @Test fun permissionDeniedAndInterruptionBothAttemptRestoration() {
        listOf(Fake().apply { denied = true }, Fake().apply { pauseFails = true }).forEach { f ->
            assertEquals(CycleResult.REJECTED, cycleOnce(f))
            assertEquals(listOf(false,true), f.writes)
        }
    }

    @Test fun unconfirmedOnRetriesOnlyOnThenRaisesWarning() {
        val f = Fake().apply { onAt = 4 }
        assertEquals(CycleResult.VERIFY_DATA, cycleOnce(f))
        assertEquals(listOf(false, true, true, true), f.writes)
        val delayed = Fake().apply { onAt = 2 }
        assertEquals(CycleResult.OK, cycleOnce(delayed))
        assertEquals(listOf(false, true, true), delayed.writes)
    }
}
