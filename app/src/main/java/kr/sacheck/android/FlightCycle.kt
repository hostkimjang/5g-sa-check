package kr.sacheck.android

/** One device-wide cycle. There is deliberately no "enable and leave on" operation. */
internal enum class FlightChange { CYCLED, NOT_STARTED, REJECTED, UNCERTAIN }

internal interface FlightSwitch {
    fun ready(): Boolean
    fun cycleAndRestore(): FlightChange
    fun isOff(): Boolean
    fun allRegistered(): Boolean
    fun pause(ms: Long)
}

internal fun runFlightCycle(port: FlightSwitch): Int {
    if (!runCatching { port.isOff() && port.ready() }.getOrDefault(false))
        return CycleResult.FLIGHT_BLOCKED
    val result = runCatching { port.cycleAndRestore() }.getOrDefault(FlightChange.UNCERTAIN)
    if (result == FlightChange.NOT_STARTED) return CycleResult.FLIGHT_BLOCKED
    if (result == FlightChange.UNCERTAIN || !runCatching { port.isOff() }.getOrDefault(false))
        return CycleResult.VERIFY_FLIGHT
    if (result == FlightChange.REJECTED) return CycleResult.FLIGHT_REJECTED

    // Registration on either SIM can lag the global switch. Require two positive
    // snapshots, never a transient reading cached from before the toggle.
    var consecutive = 0
    repeat(60) {
        port.pause(500)
        consecutive = if (runCatching { port.allRegistered() }.getOrDefault(false)) consecutive + 1 else 0
        if (consecutive >= 2) return if (runCatching { port.isOff() }.getOrDefault(false))
            CycleResult.OK else CycleResult.VERIFY_FLIGHT
    }
    return if (runCatching { port.isOff() }.getOrDefault(false)) CycleResult.VERIFY_LINES
        else CycleResult.VERIFY_FLIGHT
}
