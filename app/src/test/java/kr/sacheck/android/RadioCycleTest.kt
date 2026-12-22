package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class RadioCycleTest {
    private val pair = SimPlan.create(7, listOf(SimSlot(7, 1), SimSlot(9, 0)))!!
    private val current = Reading(Line(7, "SIM 2"), Mode.LTE, Route.MOBILE, block = null)

    @Test fun selectionBindsIdsToSlotsNotListOrder() {
        assertEquals(pair, SimPlan.decode(7, intArrayOf(9, 0, 7, 1)))
        assertEquals(pair, SimPlan.decode(7, pair.encoded))
        assertEquals(SimSlot(7, 1), pair.target)
        assertEquals(listOf(SimSlot(9, 0)), pair.peers)
        assertNotEquals(pair.key, SimPlan.decode(9, pair.encoded)?.key)
        assertNotEquals(pair.key, SimPlan.decode(7, intArrayOf(7,0,9,1))?.key)
        assertNotEquals(pair.key, SimPlan.decode(7, intArrayOf(7,1))?.key)
    }
    @Test fun missingUnknownDuplicateOrDefaultSubscriptionNeverAccepted() {
        for (values in listOf(intArrayOf(), intArrayOf(7), intArrayOf(9,0),
            intArrayOf(7,-1), intArrayOf(7,0,8,0), intArrayOf(7,1,7,0),
            intArrayOf(7,0,Int.MAX_VALUE,1), intArrayOf(7,0,0,1))) {
            assertNull(SimPlan.decode(7, values))
        }
    }

    private class Port : RadioSwitch {
        var now = 0L
        var off = 0
        var on = 0
        val onTimes = mutableListOf<Long>()
        var allow = true
        var peerDownAt: Long? = null
        var offAt = 250L
        var onAt = 0L
        var writeRejected = false
        var failAfterOff = false
        var restoreErrors = 0
        var pauseFailure = false
        override fun ready() = allow
        override fun peersReady() = peerDownAt?.let { now != it } ?: true
        override fun targetOff() = now >= offAt && off != 0
        override fun targetOnline() = on > restoreErrors && now >= onAt
        override fun turnOff(): Boolean {
            off++
            if (failAfterOff) throw SecurityException()
            return !writeRejected
        }
        override fun turnOn() {
            on++
            onTimes.add(now)
            if (on <= restoreErrors) throw IllegalStateException()
        }
        override fun elapsed() = now
        override fun pause(ms: Long) {
            if (pauseFailure && ms == 260L) throw InterruptedException()
            now += ms
        }
    }

    @Test fun readyAndSiblingRegistrationBothRequiredBeforeAnyWrite() {
        for (port in listOf(Port().apply { allow = false }, Port().apply { peerDownAt = 0 })) {
            assertEquals(CycleResult.RADIO_BLOCKED, restartRadio(port))
            assertEquals(0, port.off + port.on)
        }
    }
    @Test fun offHasToBeObservedAndOnHasToBeVerified() {
        val p = Port().apply { offAt = 11_000; onAt = 14_000 }
        assertEquals(CycleResult.OK, restartRadio(p))
        assertEquals(1, p.off)
        assertEquals(1, p.on)
        assertTrue(p.now >= 14_000)
    }
    @Test fun falseReplyDelayedOffOrInterruptionStillRestores() {
        for (port in listOf(Port().apply { writeRejected = true },
            Port().apply { failAfterOff = true }, Port().apply { offAt = Long.MAX_VALUE },
            Port().apply { pauseFailure = true })) {
            assertEquals(CycleResult.RADIO_REJECTED, restartRadio(port))
            assertEquals(1, port.off)
            assertEquals(1, port.on)
        }
    }
    @Test fun peerLossDuringOffOrReconnectIsRecordedEvenWhenTransient() {
        for (time in listOf(250L,510L,1550L,2050L)) {
            val p = Port().apply { peerDownAt = time; onAt = 2500 }
            assertEquals(CycleResult.PEER_CHANGED, restartRadio(p))
            assertEquals(1, p.on)
        }
    }
    @Test fun aPeerLossRequestsOnImmediatelyAndWatchesForALateDetach() {
        val p = Port().apply { peerDownAt = 250; offAt = Long.MAX_VALUE }
        assertEquals(CycleResult.PEER_CHANGED, restartRadio(p))
        assertEquals(250L, p.onTimes.first())
        assertTrue(p.now >= 20_000)
        val delayed = Port().apply { peerDownAt = 250; offAt = 11_000 }
        assertEquals(CycleResult.PEER_CHANGED, restartRadio(delayed))
        assertEquals(listOf(250L, 11_000L), delayed.onTimes)
        assertEquals(1, delayed.off)
    }
    @Test fun onlyRadioModeStartsWithTheRadio() {
        assertEquals(Step.DATA, ReconnectMode.DATA.first)
        assertEquals(Step.DATA, ReconnectMode.STAGED.first)
        assertEquals(Step.RADIO, ReconnectMode.RADIO.first)
        assertTrue(Step.SECOND.radio)
    }
    @Test fun onlyOnRetriesAndAStuckRadioDemandsExplicitRepair() {
        val port = Port().apply { restoreErrors = 2 }
        assertEquals(CycleResult.OK, restartRadio(port))
        assertEquals(3, port.on)
        assertEquals(1, port.off)
        val blocked = Port().apply { restoreErrors = 4 }
        assertEquals(CycleResult.VERIFY_RADIO, restartRadio(blocked))
        assertEquals(3, blocked.on)
        assertEquals(1, blocked.off)
        assertTrue(restoreRadio(blocked))
        assertEquals(1, blocked.off)
    }
    @Test fun repairsNeverRequestAnotherShutdown() {
        val p = Port()
        assertTrue(restoreRadio(p))
        assertEquals(0,p.off)
    }
    @Test fun followUpRequiresExactlyTheReservedAttemptAndFreshAuthorization() {
        val next = FollowUp(pair, Route.MOBILE, 343L)
        fun ok(r: Reading = current, sims: SimPlan? = pair, mode: ReconnectMode = ReconnectMode.STAGED,
               id: Int = 7, verified: Boolean = true, limit: Limit = Limit(343L, 2)) =
            next.permitted(r, sims, mode, id, verified, limit)
        assertTrue(ok())
        assertTrue(ok(current.copy(mode = Mode.NSA)))
        assertFalse(ok(sims = null))
        assertFalse(ok(sims = SimPlan.decode(7, intArrayOf(7,1))))
        assertFalse(ok(current.copy(line = Line(9, "SIM 1"))))
        assertFalse(ok(current.copy(mode = Mode.SA)))
        assertFalse(ok(current.copy(block = "통화 중")))
        assertFalse(ok(current.copy(route = Route.VPN_MOBILE)))
        assertFalse(ok(id = -1))
        assertFalse(ok(verified = false))
        assertFalse(ok(mode = ReconnectMode.DATA))
        assertFalse(ok(mode = ReconnectMode.RADIO))
        assertFalse(ok(limit = Limit(343L, 3)))
        assertFalse(ok(limit = Limit(343L, 1, dailyCap = 1)))
        assertTrue(ok(limit = Limit(343L, 1, intervalMinutes = 1440, dailyCap = 2)))
        assertTrue(ok(limit = Limit(343L, 3, dailyCap = 4)))
        assertFalse(ok(limit = Limit(343L, 4, dailyCap = 4)))
        assertFalse(ok(limit = Limit(344L, 1)))
    }
}
