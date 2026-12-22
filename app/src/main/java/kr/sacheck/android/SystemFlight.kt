package kr.sacheck.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.telephony.AccessNetworkConstants
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.concurrent.TimeUnit

@SuppressLint("MissingPermission")
internal fun TelephonyManager.state(): ServiceState = requireNotNull(
    if (Build.VERSION.SDK_INT >= 33) getServiceState(TelephonyManager.INCLUDE_LOCATION_DATA_NONE)
    else serviceState
)

@Suppress("DEPRECATION")
internal fun ServiceState.registered(packet: Boolean) = networkRegistrationInfoList.any {
    it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN &&
        (!packet || it.domain and NetworkRegistrationInfo.DOMAIN_PS != 0) &&
        (if (Build.VERSION.SDK_INT >= 34) it.isNetworkRegistered else it.isRegistered)
}

/** Only used by the authorized Shizuku UserService. No ITelephony power control required. */
@SuppressLint("MissingPermission")
internal class SystemFlight(
    private val context: Context,
    private val plan: SimPlan,
    private val gate: IRadioGuard?
) : FlightSwitch {
    private val id = plan.target.id
    private val primary = context.managerFor(id)

    private fun matches() = SubscriptionManager.getActiveDataSubscriptionId() == id &&
        SubscriptionManager.getDefaultDataSubscriptionId() == id && context.simPlan(id) == plan

    override fun allRegistered() = matches() && primary.isDataEnabled &&
        primary.dataState == TelephonyManager.DATA_CONNECTED && plan.slots.all {
            context.managerFor(it.id).state().registered(packet = it.id == id)
        }

    fun inspect() = allRegistered() && plan.slots.all {
        val tm = context.managerFor(it.id)
        tm.callStateForSubscription == TelephonyManager.CALL_STATE_IDLE && !tm.isNetworkRoaming
    }

    override fun ready() = inspect() && primary.dataNetworkType.rat() == Rat.LTE &&
        gate?.allowOff() == true && matches()

    override fun pause(ms: Long) = SystemClock.sleep(ms)

    override fun isOff(): Boolean {
        val query = ProcessBuilder("/system/bin/cmd", "connectivity", "airplane-mode").start()
        return try {
            query.waitFor(3, TimeUnit.SECONDS) && query.exitValue() == 0 &&
                query.inputStream.bufferedReader().use { it.readText().trim() == "disabled" }
        } finally { query.destroy() }
    }

    override fun cycleAndRestore(): FlightChange {
        // This fixed child owns both directions. Do not destroy it if the app process,
        // the binding, or the wireless debugging connection goes away during the pulse.
        val child = ProcessBuilder("/system/bin/sh", "-c", PULSE)
            .redirectOutput(java.io.File("/dev/null")).redirectError(java.io.File("/dev/null")).start()
        if (!child.waitFor(42, TimeUnit.SECONDS)) return FlightChange.UNCERTAIN
        return when (child.exitValue()) {
            0 -> FlightChange.CYCLED
            10 -> FlightChange.NOT_STARTED
            11 -> FlightChange.REJECTED
            else -> FlightChange.UNCERTAIN
        }
    }

    private companion object {
        // All command arguments are constants. Arm cleanup only after the last OFF check.
        // A command can time out after the system accepted it. Always request OFF then.
        val PULSE = """
            flight() { /system/bin/timeout 3 /system/bin/cmd connectivity airplane-mode "${'$'}@"; }
            restore() {
                for attempt in 1 2 3; do
                    flight disable
                    /system/bin/sleep 0.5
                    [ "${'$'}(flight)" = disabled ] && return 0
                done
                return 1
            }
            [ "${'$'}(flight)" = disabled ] || exit 10
            trap 'restore' EXIT
            trap 'exit 12' HUP INT TERM
            status=11
            if flight enable && [ "${'$'}(flight)" = enabled ]; then
                /system/bin/sleep 3
                status=0
            fi
            if ! restore; then status=12; fi
            trap - EXIT
            exit "${'$'}status"
        """.trimIndent()
    }
}
