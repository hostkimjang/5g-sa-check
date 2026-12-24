package kr.sacheck.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.concurrent.TimeUnit

/**
 * Only instantiated in Shizuku's UserService. The public data switch is independent.
 * Never use setRadioPower, a modem reboot or a global fallback. Some framework APIs
 * accepting a subId still iterate all phones (AOSP requestRadioPowerOffForReason).
 */
@SuppressLint("MissingPermission")
internal class SubscriptionRadio(
    private val context: Context,
    private val plan: SimPlan,
    private val gate: IRadioGuard? = null
) : RadioSwitch {
    private val target = plan.target
    private val manager = context.managerFor(target.id)
    private val api = Class.forName("com.android.internal.telephony.ITelephony")
    private val service = requireNotNull(Class.forName("com.android.internal.telephony.ITelephony\$Stub")
        .getMethod("asInterface", IBinder::class.java)
        .invoke(null, Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "phone")))
    private val setPower = api.getMethod("setRadioForSubscriber", Integer.TYPE, java.lang.Boolean.TYPE)
    private val readPower = api.getMethod("getRadioPowerState", Integer.TYPE,
        String::class.java, String::class.java)

    private fun mapped(line: SimSlot) =
        line.valid && SubscriptionManager.getSlotIndex(line.id) == line.slot

    private fun power(line: SimSlot): Int {
        check(mapped(line))
        return readPower.invoke(service, line.slot, context.packageName, null) as Int
    }

    // UserService is not a normal app process and might not have a ContentResolver.
    // A fixed, read-only query also works when the app dies during restoration.
    private fun flightOff(): Boolean {
        val query = ProcessBuilder("/system/bin/settings", "get", "global", "airplane_mode_on").start()
        return try {
            query.waitFor(2, TimeUnit.SECONDS) && query.exitValue() == 0 &&
                query.inputStream.bufferedReader().use { it.readLine()?.trim() == "0" }
        } finally {
            query.destroy()
        }
    }

    private fun idle(tm: TelephonyManager) = tm.callStateForSubscription == TelephonyManager.CALL_STATE_IDLE

    override fun peersReady(): Boolean = plan.peers.all { other ->
        val tm = context.managerFor(other.id)
        power(other) == POWER_ON && idle(tm) && tm.state().registered(packet = false)
    }

    private fun sameSims() = context.simPlan(target.id) == plan &&
        SubscriptionManager.getActiveDataSubscriptionId() == target.id &&
        SubscriptionManager.getDefaultDataSubscriptionId() == target.id

    fun inspect(): Boolean = flightOff() && sameSims() && idle(manager) &&
        !manager.isNetworkRoaming && targetOnline() && peersReady()

    override fun ready(): Boolean = inspect() && manager.dataNetworkType.rat() == Rat.LTE &&
        gate?.allowOff() == true && mapped(target)

    override fun targetOff(): Boolean {
        if (power(target) != POWER_OFF) return false
        val state = manager.state()
        return state.state == ServiceState.STATE_POWER_OFF && !state.registered(packet = true)
    }

    override fun targetOnline(): Boolean = power(target) == POWER_ON &&
        manager.state().registered(packet = true) && manager.isDataEnabled &&
        manager.dataState == TelephonyManager.DATA_CONNECTED

    override fun turnOff() = setPower.invoke(service, target.id, false) == true

    override fun turnOn() {
        // Restore only the original subscription even after a DDS change. Do not override
        // the user's airplane mode or power up a different SIM now occupying this slot.
        check(flightOff() && mapped(target))
        setPower.invoke(service, target.id, true)
    }

    override fun registration(): RadioRegistration {
        val current = context.simPlan(target.id)
        val default = SubscriptionManager.getDefaultDataSubscriptionId()
        val active = SubscriptionManager.getActiveDataSubscriptionId()
        return when {
            !peersReady() -> RadioRegistration.PEER_LOST
            !idle(manager) -> RadioRegistration.BUSY
            current == null || !SubscriptionManager.isValidSubscriptionId(default) ->
                RadioRegistration.UNAVAILABLE
            current != plan || default != target.id -> RadioRegistration.PLAN_CHANGED
            !targetOnline() -> RadioRegistration.DATA_LOST
            !SubscriptionManager.isValidSubscriptionId(active) -> RadioRegistration.ACTIVE_PENDING
            active != target.id -> RadioRegistration.PLAN_CHANGED
            else -> RadioRegistration.READY
        }
    }
    override fun pause(ms: Long) = SystemClock.sleep(ms)
    override fun elapsed() = SystemClock.elapsedRealtime()

    private companion object {
        const val POWER_OFF = 0
        const val POWER_ON = 1
    }
}
