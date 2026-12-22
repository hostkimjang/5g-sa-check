package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class FlightCycleTest {
    private class Port : FlightSwitch {
        var allow = true
        var pulses = 0
        var off = true
        var restored = true
        var result = FlightChange.CYCLED
        var lost = false
        var polls = 0
        var online: (Int) -> Boolean = { true }
        override fun ready() = allow
        override fun cycleAndRestore(): FlightChange {
            pulses++
            off = restored
            if (lost) error("lost helper")
            return result
        }
        override fun isOff() = off
        override fun allRegistered() = online(polls)
        override fun pause(ms: Long) { polls++ }
    }

    @Test fun existingAirplaneModeAndARevokedGuardNeverPulse() {
        for (port in listOf(Port().apply { off = false }, Port().apply { allow = false })) {
            assertEquals(CycleResult.FLIGHT_BLOCKED, runFlightCycle(port))
            assertEquals(0, port.pulses)
        }
    }

    @Test fun rejectedAndUncertainChangesCannotApproveAutomation() {
        for ((change, code) in listOf(FlightChange.NOT_STARTED to CycleResult.FLIGHT_BLOCKED,
            FlightChange.UNCERTAIN to CycleResult.VERIFY_FLIGHT, FlightChange.REJECTED to CycleResult.FLIGHT_REJECTED)) {
            val port = Port().apply { result = change }
            assertEquals(code, runFlightCycle(port))
            assertEquals(1, port.pulses)
            assertEquals(0, port.polls)
        }
        assertEquals(CycleResult.VERIFY_FLIGHT, runFlightCycle(Port().apply { lost = true }))
        assertEquals(CycleResult.VERIFY_FLIGHT, runFlightCycle(Port().apply { restored = false }))
    }

    @Test fun waitForAllSimsAndRejectTransientRegistration() {
        val slow = Port().apply { online = { it == 1 || it >= 12 } }
        assertEquals(CycleResult.OK, runFlightCycle(slow))
        assertEquals(13, slow.polls)
        assertEquals(1, slow.pulses)
        val missing = Port().apply { online = { it % 2 == 0 } }
        assertEquals(CycleResult.VERIFY_LINES, runFlightCycle(missing))
        assertEquals(60, missing.polls)
        assertEquals(1, missing.pulses)
    }

    @Test fun airplaneModeReturningWhileRegistrationIsPendingFailsClosed() {
        val port = Port().apply { online = { off = false; true } }
        assertEquals(CycleResult.VERIFY_FLIGHT, runFlightCycle(port))
        assertEquals(1, port.pulses)
    }

    private val line = Line(3, "SIM 1")
    private val lte = Reading(line, Mode.LTE, Route.MOBILE, block = null)
    private fun released(): FallbackTracker = FallbackTracker().apply {
        observe(lte, 0)
        startingAttempt()
        observe(lte.copy(mode = Mode.AIRPLANE), 2_000)
        observe(lte, 5_000)
    }

    @Test fun fastSaBeforeHelperCompletionIsOnlyCountedOnce() {
        val state = released()
        val sa = lte.copy(mode = Mode.SA)
        val events = state.observe(sa, 6_500)
        state.watchFlightResult()
        assertNull(state.remainingObservation(6_600))
        assertEquals(1_500L, events.single { it.type == EventType.AIRPLANE_SA }.duration)
        assertTrue(state.observe(sa, 9_000).isEmpty())
        assertTrue(events.none { it.type == EventType.RECOVERED || it.type == EventType.RADIO_SA })
    }

    @Test fun appFlightWindowUsesObservedOffTimeAndDoesNotFollowNewSim() {
        val state = released()
        state.watchFlightResult()
        assertEquals(80_000L, state.remainingObservation(15_000))
        assertEquals(EventType.FLIGHT_STILL_LOW, state.observe(lte, 95_000).single().type)
        assertNull(state.remainingObservation(95_000))
        val other = released()
        other.watchFlightResult()
        val events = other.observe(lte.copy(line = Line(5, "SIM 2"), mode = Mode.SA), 8_000)
        assertTrue(events.none { it.type == EventType.AIRPLANE_SA })
        assertNull(other.remainingObservation(8_000))
        assertTrue(released().observe(lte, 95_000).isEmpty())
    }

    @Test fun oneExplicitMethodNeverAddsAnAirplaneStageToEarlierMethods() {
        assertEquals(listOf(ReconnectMode.FLIGHT), ReconnectMode.entries.filter { it.first == Step.FLIGHT })
        assertFalse(Step.FLIGHT.radio)
        assertEquals(Step.RADIO, ReconnectMode.STAGED.trial)
        assertEquals(Step.FLIGHT, ReconnectMode.FLIGHT.trial)
        val stats = Stats(0L, 60_000L, null)
        stats.add(Record(line, 10_000, Event(EventType.AUTO, Mode.NSA, note = Step.FLIGHT.name)))
        stats.add(Record(line, 20_000, Event(EventType.FLIGHT_TOGGLED, Mode.LTE)))
        stats.add(Record(line, 30_000, Event(EventType.AIRPLANE_SA, Mode.SA)))
        assertEquals(1, stats.flightAttempts)
        assertEquals(1, stats.auto)
        assertEquals(1, stats.afterAirplane)
        assertEquals(0, stats.radioAttempts + stats.recovered + stats.interrupted)
    }
}
