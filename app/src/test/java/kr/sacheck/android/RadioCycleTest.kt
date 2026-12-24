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
        var registrationAt: (Long) -> RadioRegistration = { RadioRegistration.READY }
        var offAt = 250L
        var onAt = 0L
        var writeRejected = false
        var failAfterOff = false
        var restoreErrors = 0
        var pauseFailure = false
        override fun ready() = allow
        override fun peersReady(): Boolean {
            // Trigger a single bad sample even if the polling cadence changes.
            if (peerDownAt?.let { now >= it } != true) return true
            peerDownAt = null
            return false
        }
        override fun registration() = registrationAt(now)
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
            if (pauseFailure && on == 0) throw InterruptedException()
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
        assertTrue(p.onTimes.first() in 250L..349L)
        assertTrue(p.now >= 20_000)
        val delayed = Port().apply { peerDownAt = 250; offAt = 11_000 }
        assertEquals(CycleResult.PEER_CHANGED, restartRadio(delayed))
        assertTrue(delayed.onTimes.first() in 250L..349L)
        assertEquals(2, delayed.onTimes.size)
        assertEquals(11_000L, delayed.onTimes.last())
        assertEquals(1, delayed.off)
    }
    @Test fun noAdditionalSleepBetweenConfirmedPowerOffAndRestore() {
        for (millis in listOf(0L, 1, 99, 100, 250, 10_000, 10_051, 19_900, 19_999, 20_000)) {
            val port = Port().apply { offAt = millis; onAt = millis + 3200 }
            var times: RadioTimes? = null
            assertEquals(CycleResult.OK, restartRadio(port) { times = it })
            assertEquals(1, port.off)
            val requestOn = port.onTimes.single()
            assertTrue("detached after $millis ms, ON at $requestOn", requestOn in millis..millis + 99)
            assertEquals(requestOn, times?.detached)
            assertEquals(0L, times?.request)
            assertEquals(port.now, times?.online)
            assertTrue(port.now >= port.onAt)
        }
    }
    @Test fun timingFailureNeverChangesTheOutcomeOrDelaysRestoration() {
        for (problem in listOf(false, true)) {
            val port = Port().apply { offAt = 1000; onAt = 4000; if (problem) peerDownAt = 500 }
            var at = -1L
            val result = restartRadio(port) {
                at = port.now
                throw IllegalStateException("timing observer unavailable")
            }
            assertEquals(if (problem) CycleResult.PEER_CHANGED else CycleResult.OK, result)
            assertEquals(4000L, at)
            assertEquals(1000L, port.onTimes.last())
        }
    }
    @Test fun onlyMissingActiveIdMaySettleAfterConnectionWithoutAnotherPowerWrite() {
        val recovered = Port().apply {
            offAt = 100
            onAt = 1600
            registrationAt = { if (it < 2200) RadioRegistration.ACTIVE_PENDING else RadioRegistration.READY }
        }
        var measured: RadioTimes? = null
        assertEquals(CycleResult.OK, restartRadio(recovered) { measured = it })
        assertEquals(1600L, measured?.online)
        assertEquals(2200L, recovered.now)
        assertEquals(listOf(100L), recovered.onTimes)
        val missing = Port().apply { registrationAt = { RadioRegistration.ACTIVE_PENDING } }
        assertEquals(CycleResult.LINE_UNCONFIRMED, restartRadio(missing))
        assertEquals(missing.onTimes.single() + 2000, missing.now)
    }
    @Test fun registrationProblemsAreDistinctAndNeverRetryTheReset() {
        for ((problem, code) in listOf(RadioRegistration.PEER_LOST to CycleResult.PEER_CHANGED,
            RadioRegistration.PLAN_CHANGED to CycleResult.PLAN_CHANGED,
            RadioRegistration.DATA_LOST to CycleResult.VERIFY_RADIO,
            RadioRegistration.BUSY to CycleResult.CALL_CHANGED,
            RadioRegistration.UNAVAILABLE to CycleResult.LINE_UNCONFIRMED)) {
            val port = Port().apply {
                registrationAt = { if (it == onTimes.first()) RadioRegistration.ACTIVE_PENDING else problem }
            }
            assertEquals(code, restartRadio(port))
            assertEquals(1, port.off)
            assertEquals(port.onTimes.single() + 200, port.now)
        }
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
