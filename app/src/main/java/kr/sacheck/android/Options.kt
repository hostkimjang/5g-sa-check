package kr.sacheck.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.LocalDate

class Options(ctx: Context) {
    private val p = ctx.getSharedPreferences("monitor", Context.MODE_PRIVATE)
    var monitoring: Boolean
        get() = p.getBoolean("running", false)
        set(value) = p.edit().putBoolean("running", value).apply()
    var boot: Boolean
        get() = p.getBoolean("boot", false)
        set(value) = p.edit().putBoolean("boot", value).apply()
    var notices: Boolean
        get() = p.getBoolean("notices", true)
        set(value) = p.edit().putBoolean("notices", value).apply()
    var allowVpn: Boolean
        get() = p.getBoolean("vpn_reconnect", false)
        set(value) = p.edit().putBoolean("vpn_reconnect", value).apply()
    var bands: Boolean
        get() = p.getBoolean("record_bands", false)
        set(value) = p.edit().putBoolean("record_bands", value).apply()
    var waitMinutes: Int
        get() = p.getInt("wait", 3).coerceIn(1, 30)
        set(value) = p.edit().putInt("wait", value).apply()
    var includeInitial: Boolean
        get() = p.getBoolean("initial", false)
        set(value) = p.edit().putBoolean("initial", value).apply()
    val autoId: Int get() = p.getInt("auto", -1)
    val autoLabel: String get() = p.getString("label", "").orEmpty()
    fun setAuto(line: Line) {
        p.edit().putInt("auto", line.id).putString("label", line.label)
            .putBoolean("initial", false).apply()
    }

    val pendingRestore: Int get() = p.getInt("pending", -1)
    fun confirmed() = p.edit().remove("pending").apply()

    fun onHold(id: Int) = p.getBoolean("hold$id", false)
    fun hold(id: Int) = p.edit().putBoolean("hold$id", true).apply()
    fun releaseHold(id: Int) {
        if (onHold(id)) p.edit().remove("hold$id").apply()
    }

    fun limit(): Limit = Limit(
        p.getLong("last", 0),
        if (p.getString("day", "") == LocalDate.now().toString()) p.getInt("tries", 0) else 0
    )

    // Called before sending the request. A crash must not cause a second automatic attempt.
    fun reserve(id: Int, automatic: Boolean): Boolean {
        val next = p.edit().putLong("last", System.currentTimeMillis())
            .putInt("pending", id).putBoolean("hold$id", true)
        if (automatic) next.putInt("tries", limit().attemptsToday + 1)
            .putString("day", LocalDate.now().toString())
        return next.commit()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = Options(context)
        if (prefs.boot && prefs.monitoring && context.canReadPhone() && Alerts(context).visible()) {
            runCatching { context.startForegroundService(Intent(context, MonitorService::class.java)) }
                .onFailure { prefs.monitoring = false }
        }
    }
}
