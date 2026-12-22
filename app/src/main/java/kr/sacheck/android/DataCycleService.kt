package kr.sacheck.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlin.system.exitProcess

/**
 * Shizuku UserService. The caller cannot pass a command, a package or a desired on/off state.
 * This process lives independently until the restore check finishes, even if the app is closed.
 */
class DataCycleService(private val app: Context) : IDataCycle.Stub() {
    private var used = false

    init {
        Thread({
            SystemClock.sleep(120_000)
            destroy()
        }, "cycle-expiry").start()
    }

    @Synchronized
    override fun inspectAirplane(subscriptionId: Int, slots: IntArray): Int =
        flight(subscriptionId, slots, null)

    @Synchronized
    override fun cycleAirplane(subscriptionId: Int, slots: IntArray, guard: IRadioGuard): Int =
        flight(subscriptionId, slots, guard)

    private fun flight(id: Int, slots: IntArray, guard: IRadioGuard?): Int {
        val plan = SimPlan.decode(id, slots) ?: return CycleResult.FLIGHT_BLOCKED
        if (used || Binder.getCallingUid() != app.applicationInfo.uid) return CycleResult.FLIGHT_BLOCKED
        used = true
        val token = Binder.clearCallingIdentity()
        try {
            val control = try {
                initializePhoneServices()
                val ctx = if (Process.myUid() == 2000) app.createPackageContext("com.android.shell", 0) else app
                SystemFlight(ctx, plan, guard)
            } catch (_: Exception) { return CycleResult.FLIGHT_UNSUPPORTED }
            if (guard != null) return runFlightCycle(control)
            return try {
                if (control.isOff() && control.inspect()) CycleResult.OK else CycleResult.FLIGHT_BLOCKED
            } catch (_: Exception) { CycleResult.FLIGHT_UNSUPPORTED }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized
    override fun inspectRadio(subscriptionId: Int, slots: IntArray): Int =
        withRadio(SimPlan.decode(subscriptionId, slots)) {
            if (it.inspect()) CycleResult.OK else CycleResult.RADIO_BLOCKED
        }

    @Synchronized
    override fun restartRadio(subscriptionId: Int, slots: IntArray, guard: IRadioGuard): Int =
        withRadio(SimPlan.decode(subscriptionId, slots), guard) { radio ->
            val result = restartRadio(radio)
            if (result == CycleResult.OK && !runCatching { radio.intact() }.getOrDefault(false))
                CycleResult.PEER_CHANGED else result
        }

    @Synchronized
    override fun restoreRadio(subscriptionId: Int, slot: Int): Int =
        withRadio(SimPlan.create(subscriptionId, listOf(SimSlot(subscriptionId, slot)))) {
            if (restoreRadio(it)) CycleResult.OK else CycleResult.VERIFY_RADIO
        }

    private fun withRadio(plan: SimPlan?, guard: IRadioGuard? = null,
                          action: (SubscriptionRadio) -> Int): Int {
        if (plan == null || used || Binder.getCallingUid() != app.applicationInfo.uid)
            return CycleResult.RADIO_BLOCKED
        used = true
        val token = Binder.clearCallingIdentity()
        try {
            val radio = try {
                initializePhoneServices()
                val context = if (Process.myUid() == 2000) app.createPackageContext("com.android.shell", 0) else app
                SubscriptionRadio(context, plan, guard)
            } catch (_: Exception) {
                return CycleResult.RADIO_UNSUPPORTED
            }
            return try {
                action(radio)
            } catch (_: Exception) {
                if (guard != null) CycleResult.VERIFY_RADIO else CycleResult.RADIO_UNSUPPORTED
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /** A separate read-only request. Never change data for a diagnostic. */
    @Synchronized
    @SuppressLint("MissingPermission")
    override fun inspect(subscriptionId: Int): Int {
        if (used || subscriptionId < 0 || Binder.getCallingUid() != app.applicationInfo.uid) {
            return CycleResult.BLOCKED
        }
        used = true
        val token = Binder.clearCallingIdentity()
        try {
            initializePhoneServices()
            val ctx = if (Process.myUid() == 2000) app.createPackageContext("com.android.shell", 0) else app
            val tm = ctx.managerFor(subscriptionId)
            if (SubscriptionManager.getActiveDataSubscriptionId() != subscriptionId ||
                SubscriptionManager.getDefaultDataSubscriptionId() != subscriptionId ||
                !tm.isDataEnabled) return CycleResult.BLOCKED
            return CycleResult.OK
        } catch (_: ReflectiveOperationException) {
            return CycleResult.UNSUPPORTED
        } catch (_: Exception) {
            return CycleResult.UNAVAILABLE
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized
    @SuppressLint("MissingPermission")
    override fun reconnect(subscriptionId: Int): Int {
        if (used || subscriptionId < 0 || Binder.getCallingUid() != app.applicationInfo.uid) {
            return CycleResult.BLOCKED
        }
        used = true
        val token = Binder.clearCallingIdentity()
        try {
            initializePhoneServices()
            val ctx = if (Process.myUid() == 2000) app.createPackageContext("com.android.shell", 0) else app
            val tm = ctx.managerFor(subscriptionId)
            return cycleOnce(object : DataSwitch {
                override fun ready(): Boolean {
                    // Wi-Fi, VPN, airplane mode and all-SIM call checks run in the app at bind
                    // completion. A UserService has no app ContentResolver. Re-read the modem
                    // and both subscription IDs here, immediately before the first write.
                    return SubscriptionManager.getActiveDataSubscriptionId() == subscriptionId &&
                        SubscriptionManager.getDefaultDataSubscriptionId() == subscriptionId &&
                        tm.isDataEnabled && !tm.isNetworkRoaming &&
                        tm.callStateForSubscription == TelephonyManager.CALL_STATE_IDLE &&
                        tm.dataState == TelephonyManager.DATA_CONNECTED &&
                        tm.dataNetworkType.rat() == Rat.LTE
                }

                override fun set(enabled: Boolean) {
                    tm.setDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER, enabled)
                }

                override fun await(enabled: Boolean): Boolean {
                    repeat(18) {
                        SystemClock.sleep(100)
                        if (tm.isDataEnabled == enabled) return true
                    }
                    return false
                }

                override fun pause() = SystemClock.sleep(1800)
            })
        } catch (_: ReflectiveOperationException) {
            return CycleResult.UNSUPPORTED
        } catch (_: Exception) {
            return CycleResult.UNAVAILABLE
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    // Shizuku starts this isolated process with app_process, without the normal Zygote
    // initialization. Supply the per-process service registry only if it is missing.
    // Some OEMs may not expose it. In that case no setting is touched.
    private fun initializePhoneServices() {
        val init = Class.forName("android.telephony.TelephonyFrameworkInitializer")
        if (init.getMethod("getTelephonyServiceManager").invoke(null) != null) return
        val manager = Class.forName("android.os.TelephonyServiceManager")
        init.getMethod("setTelephonyServiceManager", manager)
            .invoke(null, manager.getConstructor().newInstance())
    }

    @Synchronized
    override fun destroy() {
        exitProcess(0)
    }
}
