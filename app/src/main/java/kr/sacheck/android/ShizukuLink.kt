package kr.sacheck.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
class ShizukuLink(
    ctx: Context, private val target: Int, private val stillAllowed: () -> Boolean,
    private val inspectOnly: Boolean = false,
    private val result: (Int) -> Unit
) : ServiceConnection {
    private val main = Handler(Looper.getMainLooper())
    private var finished = false
    private var sent = false
    private val serviceTag = if (inspectOnly) "inspect_radio" else "data_cycle"
    private val args = Shizuku.UserServiceArgs(ComponentName(ctx, DataCycleService::class.java))
        .tag(serviceTag).processNameSuffix(serviceTag).daemon(true).version(2)
    private fun interrupted() = if (sent && !inspectOnly) CycleResult.VERIFY_DATA else CycleResult.UNAVAILABLE
    private val timeout = Runnable { finish(interrupted()) }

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
            main.postDelayed(timeout, 20_000)
            Thread({
                val code = try {
                    val port = IDataCycle.Stub.asInterface(binder)
                    if (inspectOnly) port.inspect(target) else port.reconnect(target)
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
        runCatching { Shizuku.unbindUserService(args, this, true) }
        result(code)
    }
}
