package kr.sacheck.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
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
    // The old band-only preference must never enable cell aliases or location on upgrade.
    var recording: Recording
        get() = when {
            !p.getBoolean("record_bands", false) -> Recording.OFF
            !p.getBoolean("record_cells", false) -> Recording.BANDS
            p.getBoolean("record_places", false) -> Recording.PLACES
            else -> Recording.CELLS
        }
        set(value) = p.edit().putBoolean("record_bands", value >= Recording.BANDS)
            .putBoolean("record_cells", value >= Recording.CELLS)
            .putBoolean("record_places", value == Recording.PLACES).apply()
    val bands get() = recording >= Recording.BANDS
    var waitMinutes: Int
        get() = p.getInt("wait", 3).coerceIn(1, 30)
        set(value) = p.edit().putInt("wait", value).apply()
    var includeInitial: Boolean
        get() = p.getBoolean("initial", false)
        set(value) = p.edit().putBoolean("initial", value).apply()
    val autoId: Int get() = p.getInt("auto", -1)
    val autoLabel: String get() = p.getString("label", "").orEmpty()
    fun setAuto(line: Line, plan: SimPlan? = null) {
        p.edit().putInt("auto", line.id).putString("label", line.label)
            .putString("auto_sims", plan?.key)
            .putBoolean("initial", false).apply()
    }

    fun method(id: Int): ReconnectMode {
        val saved = p.getString("method$id", null)
        return ReconnectMode.entries.firstOrNull { it.name == saved } ?: ReconnectMode.DATA
    }

    /** A previous data-only approval never authorizes a radio cycle. */
    fun setMethod(id: Int, mode: ReconnectMode) {
        if (id < 0 || method(id) == mode) return
        if (autoId == id) setAuto(Line.NONE)
        p.edit().putString("method$id", mode.name).apply()
    }

    // No phone numbers, SIM serials or network identifiers. A different subscription/slot
    // combination or firmware build invalidates the manual test for automation.
    private fun proof(plan: SimPlan) = "${Build.VERSION.INCREMENTAL}/${plan.key}"
    fun tested(plan: SimPlan?) = plan != null && p.getString("trial", null) == proof(plan)
    fun markTest(plan: SimPlan?) {
        // A fresh trial for another configuration cannot re-enable an old approval.
        if (!tested(plan) && p.contains("auto_sims")) setAuto(Line.NONE)
        p.edit().putString("trial", plan?.let(::proof)).apply()
    }
    fun radioAllowed(plan: SimPlan?) = plan != null && tested(plan) &&
        autoId == plan.target.id && p.getString("auto_sims", null) == plan.key

    val pendingRestore: Int get() = p.getInt("pending", -1)
    val pendingSlot: Int get() = p.getInt("pending_slot", -1)
    val radioPending get() = pendingRestore >= 0 && pendingSlot >= 0
    fun confirmed() = p.edit().remove("pending").remove("pending_slot").apply()
    fun finishRepair() {
        if (!radioPending) return
        setAuto(Line.NONE)
        markTest(null)
        confirmed()
    }

    fun onHold(id: Int) = p.getBoolean("hold$id", false)
    fun hold(id: Int) = p.edit().putBoolean("hold$id", true).apply()
    fun releaseHold(id: Int) {
        if (onHold(id)) p.edit().remove("hold$id").apply()
    }

    fun autoLimit(setting: AutoLimit): Int =
        setting.valueOrDefault(p.getInt(setting.key, setting.defaultValue))

    fun setAutoLimit(setting: AutoLimit, value: Int) {
        require(value in AutoLimit.range)
        p.edit().putInt(setting.key, value).apply()
    }

    fun limit(day: LocalDate = LocalDate.now()): Limit = Limit(
        p.getLong("last", 0),
        if (p.getString("day", "") == day.toString()) p.getInt("tries", 0) else 0,
        autoLimit(AutoLimit.INTERVAL), autoLimit(AutoLimit.DAILY)
    )

    // Called before sending the request. A crash must not cause a second automatic attempt.
    fun reserve(id: Int, automatic: Boolean, radioSlot: Int = -1): Boolean {
        if (id < 0 || pendingRestore >= 0) return false
        val day = LocalDate.now()
        val budget = limit(day)
        if (automatic && budget.remainingToday == 0) return false
        val next = p.edit().putLong("last", System.currentTimeMillis())
            .putInt("pending", id).putInt("pending_slot", radioSlot).putBoolean("hold$id", true)
        if (automatic) next.putInt("tries", budget.attemptsToday + 1)
            .putString("day", day.toString())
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
