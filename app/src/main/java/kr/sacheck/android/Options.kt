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
            !p.getBoolean("record_places", false) -> Recording.CELLS
            p.getBoolean("survey", false) -> Recording.SURVEY
            else -> Recording.PLACES
        }
        set(value) = p.edit().putBoolean("record_bands", value >= Recording.BANDS)
            .putBoolean("record_cells", value >= Recording.CELLS)
            .putBoolean("record_places", value >= Recording.PLACES)
            .putBoolean("survey", value == Recording.SURVEY).apply()
    val bands get() = recording >= Recording.BANDS
    var waitMinutes: Int
        get() = p.getInt("wait", 3).coerceIn(1, 30)
        set(value) = p.edit().putInt("wait", value).apply()
    var includeInitial: Boolean
        get() = p.getBoolean("initial", false)
        set(value) = p.edit().putBoolean("initial", value).apply()
    val autoId: Int get() = p.getInt("auto", -1)
    val autoLabel: String get() = p.getString("label", "").orEmpty()
    fun setAuto(line: Line, plan: SimPlan? = null, dataOnly: Boolean = false,
                confirmedMode: ReconnectMode? = null): Boolean {
        val choice = if (dataOnly || line.id < 0) ReconnectMode.DATA else method(line.id)
        if (confirmedMode != null && choice != confirmedMode) return false
        if (line.id >= 0) {
            if (pendingRestore >= 0) return false
            if (choice.trial != null) {
                if (plan?.target?.id != line.id) return false
                // Direct consent belongs to the selected method and the exact SIM layout.
                // It must never create a successful manual test record.
                val direct = choice.optionalTrial && confirmedMode == choice
                if (!direct && !tested(plan, choice == ReconnectMode.FLIGHT)) return false
            }
        }
        val edit = p.edit().putInt("auto", line.id).putString("label", line.label)
            .putString("auto_sims", plan?.key?.takeIf { choice.trial != null })
            .putString("auto_scope", plan?.takeIf { choice.trial != null }?.let { consent(it, choice) })
            .putBoolean("auto_flight", choice == ReconnectMode.FLIGHT)
            .putBoolean("initial", false)
            .remove("repeat_auto")
        // Change the method only after explicit data-only consent, in the same edit.
        if (dataOnly && line.id >= 0) edit.putString("method${line.id}", ReconnectMode.DATA.name)
        edit.apply()
        return true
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
    private fun consent(plan: SimPlan, mode: ReconnectMode) = "${mode.name}/${proof(plan)}"
    private fun trialKey(flight: Boolean) = if (flight) "flight_trial" else "trial"
    fun tested(plan: SimPlan?, flight: Boolean = false) =
        plan != null && p.getString(trialKey(flight), null) == proof(plan)
    fun markTest(plan: SimPlan?, flight: Boolean = false) {
        // A fresh trial for another configuration cannot re-enable an old approval.
        if (p.contains("auto_sims") && p.getBoolean("auto_flight", false) == flight &&
            (plan == null || !approved(plan, method(autoId))))
            setAuto(Line.NONE)
        p.edit().putString(trialKey(flight), plan?.let(::proof)).apply()
    }
    fun radioAllowed(plan: SimPlan?): Boolean {
        val selected = method(autoId)
        return selected.trial == Step.RADIO && approved(plan, selected)
    }
    fun approved(plan: SimPlan?, mode: ReconnectMode): Boolean {
        val flight = mode == ReconnectMode.FLIGHT
        if (plan == null || mode.trial == null || method(plan.target.id) != mode ||
            p.getBoolean("auto_flight", false) != flight || autoId != plan.target.id ||
            p.getString("auto_sims", null) != plan.key) return false
        // v1.4 and earlier stored the tested build with the manual trial.
        val scope = p.getString("auto_scope", null) ?: return tested(plan, flight)
        return scope == consent(plan, mode) && (mode.optionalTrial || tested(plan, flight))
    }

    val pendingRestore: Int get() = p.getInt("pending", -1)
    val pendingSlot: Int get() = p.getInt("pending_slot", -1)
    val flightPending get() = pendingRestore >= 0 && p.getBoolean("pending_flight", false)
    val radioPending get() = pendingRestore >= 0 && pendingSlot >= 0 && !flightPending
    fun confirmed() = p.edit().remove("pending").remove("pending_slot").remove("pending_flight").apply()
    // Only call at a cold start or after the user verifies recovery, never while
    // the current process is still waiting for a cycle to finish.
    fun suspendInterruptedTrial() {
        if (!radioPending && !flightPending) return
        if (autoId >= 0) setAuto(Line.NONE)
        if (p.contains(trialKey(flightPending))) markTest(null, flightPending)
    }
    fun finishRepair() {
        if (!radioPending && !flightPending) return
        suspendInterruptedTrial()
        confirmed()
    }

    fun repeatEnabled(id: Int) = id >= 0 && autoId == id && p.getBoolean("repeat_auto", false)

    /** Separate opt-in, automatically revoked with the underlying line/method approval. */
    fun setRepeat(id: Int, enabled: Boolean, resumeLegacy: Boolean = false): Boolean {
        if (id < 0 || id != autoId || (enabled && pendingRestore >= 0)) return false
        val edit = p.edit().putBoolean("repeat_auto", enabled)
        // Earlier versions did not distinguish a skip from a completed trial. Only an
        // explicit restart of this old hold may remove it. Never clear a current skip.
        if (enabled && resumeLegacy && holdReason(id) == AutoHold.LEGACY)
            edit.putString("hold_reason$id", AutoHold.RESUMED.name)
        edit.apply()
        return true
    }

    fun onHold(id: Int) = p.getBoolean("hold$id", false)
    fun holdReason(id: Int): AutoHold {
        if (!onHold(id)) return AutoHold.NONE
        val value = p.getString("hold_reason$id", null) ?: return AutoHold.LEGACY
        return when (value) {
            AutoHold.STILL_LOW.name -> AutoHold.STILL_LOW
            AutoHold.RESUMED.name -> AutoHold.RESUMED
            AutoHold.SKIPPED.name -> AutoHold.SKIPPED
            else -> AutoHold.UNVERIFIED
        }
    }
    fun hold(id: Int, reason: AutoHold) {
        require(id >= 0 && reason != AutoHold.NONE && reason != AutoHold.LEGACY)
        p.edit().putBoolean("hold$id", true).putString("hold_reason$id", reason.name).apply()
    }
    fun observed(id: Int, type: EventType) {
        val previous = holdReason(id)
        val next = previous.observed(type)
        if (next != previous) hold(id, next)
    }
    fun releaseHold(id: Int) {
        if (onHold(id)) p.edit().remove("hold$id").remove("hold_reason$id").apply()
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
    fun reserve(id: Int, automatic: Boolean, radioSlot: Int = -1, flight: Boolean = false): Boolean {
        if (id < 0 || pendingRestore >= 0 || (flight && radioSlot >= 0)) return false
        val day = LocalDate.now()
        val budget = limit(day)
        if (automatic && budget.remainingToday == 0) return false
        val next = p.edit().putLong("last", System.currentTimeMillis())
            .putBoolean("pending_flight", flight)
            .putInt("pending", id).putInt("pending_slot", radioSlot).putBoolean("hold$id", true)
            .putString("hold_reason$id", holdReason(id).reserved().name)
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
