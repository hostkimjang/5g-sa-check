package kr.sacheck.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import rikka.shizuku.Shizuku

enum class LinkState(val label: String) {
    STOPPED("실행 필요"), OLD("업데이트 필요"), DENIED("권한 필요"), READY("연결됨")
}

fun shizukuState(): LinkState = runCatching {
    when {
        !Shizuku.pingBinder() -> LinkState.STOPPED
        Shizuku.getVersion() < 13 -> LinkState.OLD
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> LinkState.DENIED
        else -> LinkState.READY
    }
}.getOrDefault(LinkState.STOPPED)

/** One short-lived binding per attempt. Recheck the UI consent and the SIM after binding. */
internal class ShizukuLink(
    ctx: Context, private val target: Int, private val stillAllowed: () -> Boolean,
    private val inspectOnly: Boolean = false,
    private val plan: SimPlan? = null,
    private val flight: Boolean = false,
    private val restoreOnly: Boolean = false,
    private val allowRadioOff: (() -> Boolean)? = null,
    private val radioTiming: ((RadioTimes) -> Unit)? = null,
    private val result: (Int) -> Unit
) : ServiceConnection {
    private val main = Handler(Looper.getMainLooper())
    private var finished = false
    private var sent = false
    private val serviceTag = when {
        flight -> if (inspectOnly) "flight_check" else "flight_cycle"
        restoreOnly -> "radio_restore"
        inspectOnly -> "inspect_radio"
        plan != null -> "radio_cycle"
        else -> "data_cycle"
    }
    private val args = Shizuku.UserServiceArgs(ComponentName(ctx, DataCycleService::class.java))
        .tag(serviceTag).processNameSuffix(serviceTag).daemon(true).version(5)
    private fun interrupted() = when {
        !sent || inspectOnly -> CycleResult.UNAVAILABLE
        flight -> CycleResult.VERIFY_FLIGHT
        plan != null -> CycleResult.VERIFY_RADIO
        else -> CycleResult.VERIFY_DATA
    }
    private val timeout = Runnable { finish(interrupted()) }

    @Volatile private var timing: RadioTimes? = null
    private val gate = object : IRadioGuard.Stub() {
        override fun onRadioTiming(request: Long, detached: Long, online: Long) {
            if (plan != null && !flight && !inspectOnly && !restoreOnly) {
                timing = RadioTimes(request, detached, online)
            }
        }

        override fun allowOff(): Boolean {
            // Read the app's route (including per-app VPNs) and latest settings on the
            // service's main looper. Restoration must never depend on this callback.
            val latch = CountDownLatch(1)
            var approved = false
            main.post {
                approved = !finished && runCatching { allowRadioOff?.invoke() == true }.getOrDefault(false)
                latch.countDown()
            }
            return latch.await(2500, TimeUnit.MILLISECONDS) && approved
        }
    }

    fun start() {
        main.postDelayed(timeout, 12_000)
        try {
            Shizuku.bindUserService(args, this)
        } catch (_: Exception) {
            finish(CycleResult.UNAVAILABLE)
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        main.post {
            if (finished || sent) return@post
            if (shizukuState() != LinkState.READY || !stillAllowed()) {
                finish(CycleResult.BLOCKED)
                return@post
            }
            sent = true
            main.removeCallbacks(timeout)
            main.postDelayed(timeout, if (plan != null && !inspectOnly) 90_000 else 20_000)
            Thread({
                val code = try {
                    val port = IDataCycle.Stub.asInterface(binder)
                    when {
                        plan != null && plan.target.id != target -> CycleResult.BLOCKED
                        flight && (plan == null || restoreOnly) -> CycleResult.FLIGHT_BLOCKED
                        flight && plan != null -> if (inspectOnly) port.inspectAirplane(target, plan.encoded)
                            else port.cycleAirplane(target, plan.encoded, gate)
                        restoreOnly && plan != null -> port.restoreRadio(target, plan.target.slot)
                        restoreOnly -> CycleResult.BLOCKED
                        inspectOnly && plan != null -> port.inspectRadio(target, plan.encoded)
                        inspectOnly -> port.inspect(target)
                        plan != null -> port.restartRadio(target, plan.encoded, gate)
                        else -> port.reconnect(target)
                    }
                } catch (_: Exception) { interrupted() }
                main.post { finish(code) }
            }, "data-cycle-client").start()
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        main.post { finish(interrupted()) }
    }

    private fun finish(code: Int) {
        if (finished) return
        finished = true
        main.removeCallbacks(timeout)
        // A timeout must not kill a helper that may still be restoring power.
        runCatching { Shizuku.unbindUserService(args, this,
            code != CycleResult.VERIFY_RADIO && code != CycleResult.VERIFY_FLIGHT) }
        timing?.let { radioTiming?.invoke(it) }
        result(code)
    }
}
