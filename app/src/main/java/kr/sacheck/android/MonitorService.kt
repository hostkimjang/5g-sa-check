package kr.sacheck.android

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast

data class Live(
    val reading: Reading = Reading(),
    val modeSince: Long = 0,
    val lowSince: Long? = null,
    val leftSa: Boolean = false,
    val dismissed: Boolean = false,
    val countdownEnd: Long? = null,
    val cycling: Boolean = false,
    val feedback: String = "",
    val running: Boolean = false,
    val bandSession: Boolean = false,
    val offerFlightSettings: Boolean = false
)

class MonitorService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { Options(this) }
    private val alerts by lazy { Alerts(this) }
    private val journal by lazy { Journal.get(this) }
    private var radio: Radio? = null
    private val tracker = FallbackTracker()
    private var current = Reading()
    private var countingFor: Line? = null
    private var deadline = 0L
    private var cycling = false
    private var exiting = false
    private var feedback = ""
    private var offerFlightSettings = false
    private var notice = ""
    private var noticeUntil = 0L
    private var alertOnce = false
    private var previousNotice = ""
    private var started = false
    private var nextRefresh = 0L
    private val update = Runnable { tick() }
    private val change = Runnable { tick() }

    override fun onBind(intent: Intent?) = null

    private fun promote(bands: Boolean) {
        var type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        if (bands) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        startForeground(Alerts.ONGOING_ID, alerts.ongoing(current, "실시간 감지 중"), type)
        previousNotice = ""
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cmd = intent?.action
        if (cmd == STOP || !canReadPhone() || !alerts.visible() ||
            (!started && (cmd != null || (intent == null && !prefs.monitoring)))) {
            shutdown()
            return START_NOT_STICKY
        }
        if (!started) {
            try {
                promote(false)
                started = true
                prefs.monitoring = true
                val reader = Radio(this, flightChanged = { tick() }) {
                    if (!exiting && !main.hasCallbacks(change)) main.postDelayed(change, 350)
                }
                radio = reader
                reader.start()
            } catch (_: RuntimeException) {
                shutdown("감지를 시작할 수 없어요. 전화와 알림 권한을 확인하세요.")
                return START_NOT_STICKY
            }
        }
        // Only add the location service type from a visible activity. Boot and sticky
        // restarts keep the basic status indicator without requesting background location.
        if (intent?.getBooleanExtra(VISIBLE_START, false) == true) {
            val enable = prefs.bands && canReadBands()
            if (radio?.bandsEnabled != enable) {
                try {
                    promote(enable)
                    radio?.bandsEnabled = enable
                } catch (_: RuntimeException) {
                    radio?.bandsEnabled = false
                    Toast.makeText(this, "밴드 기록을 시작하지 못했어요. 위치 설정을 확인하세요.", Toast.LENGTH_LONG).show()
                }
            }
        }
        when (cmd) {
            SKIP -> if (countingFor != null) skip()
            MANUAL -> {
                val id = intent.getIntExtra(TARGET, -1)
                sample()
                if (id == current.line.id && intent.getStringExtra(ROUTE) == current.route.name)
                    beginCycle(current, false)
                else feedback = "데이터 SIM이나 연결 경로가 바뀌어 취소했어요."
            }
            REFRESH -> cancelCountdown()
        }
        tick()
        return START_STICKY
    }

    private fun sample() {
        val now = SystemClock.elapsedRealtime()
        if (radio?.bandsEnabled == true && (!prefs.bands || !canReadBands())) {
            radio?.bandsEnabled = false
            runCatching { promote(false) }
        }
        val fresh = try {
            radio?.sample(current.line) ?: Reading()
        } catch (_: RuntimeException) {
            Reading(reason = "망 정보를 읽지 못했어요. SIM과 권한을 확인해 주세요.")
        }
        if (fresh.line.id != current.line.id || (fresh.mode != current.mode && !fresh.mode.fallback)) {
            cancelCountdown()
            clearNotice()
            offerFlightSettings = false
            if (fresh.line.id != current.line.id || fresh.mode == Mode.SA || fresh.mode == Mode.AIRPLANE) feedback = ""
        }
        if (current.mode == Mode.AIRPLANE && fresh.mode != Mode.AIRPLANE) feedback = ""
        current = fresh
        val previousLow = tracker.lowSince
        val events = tracker.observe(fresh, now)
        events.firstOrNull { it.type == EventType.INTERRUPTED }?.let { feedback = it.description() }
        if (tracker.lowSince != null && tracker.lowSince != previousLow) feedback = ""
        journal.track(fresh, events)
        if (fresh.mode == Mode.SA) prefs.releaseHold(fresh.line.id)
        events.lastOrNull { it.type in outcomes }?.let {
            feedback = it.description()
            offerFlightSettings = it.type == EventType.STILL_LOW && fresh.mode.fallback
            if (prefs.notices) notifyOnce(feedback)
        }
    }

    private fun tick() {
        if (exiting) return
        main.removeCallbacks(update)
        main.removeCallbacks(change)
        if (!canReadPhone() || !alerts.visible()) {
            shutdown("권한과 상단바 알림 설정을 확인하세요.")
            return
        }
        sample()
        val now = SystemClock.elapsedRealtime()
        val wait = prefs.waitMinutes * MINUTE
        if (!cycling && current.mode.fallback) {
            // The route can settle slightly after the radio does. Avoid two consecutive
            // sounds when the cancellation prompt will replace a fallback notice shortly.
            val autoSoon = current.line.id == prefs.autoId && !prefs.onHold(current.line.id) &&
                tracker.canSchedule(now + 5000, wait, prefs.includeInitial) && canAttempt(current, true) == null
            val canAuto = autoSoon && tracker.canSchedule(now, wait, prefs.includeInitial)
            val target = countingFor
            when {
                target != null && (!canAuto || target.id != current.line.id) -> cancelCountdown()
                target != null && now >= deadline - COUNTDOWN + 1500 && !alerts.warningPresent() -> skip()
                target != null && now > deadline + 5000 -> skip()
                target != null && now >= deadline -> beginCycle(current, true)
                target == null && canAuto -> {
                    deadline = now + COUNTDOWN
                    countingFor = current.line
                    tracker.markNotified()
                    clearNotice()
                    alertOnce = true
                }
                !autoSoon && tracker.needsNotice(now, wait) && prefs.notices && alerts.canWarn() -> {
                    tracker.markNotified()
                    val text = if (tracker.leftSa) "SA 이탈 후" else "감지 시작 후"
                    notifyOnce("$text ${prefs.waitMinutes}분 이상 NSA 또는 LTE예요. 데이터 설정을 확인해 보세요.")
                }
            }
        }
        if (notice.isNotEmpty() && (now >= noticeUntil || !alerts.canWarn())) clearNotice()
        val status = when {
            cycling -> "모바일 데이터 재연결 중"
            prefs.pendingRestore >= 0 -> "데이터 설정을 확인하세요"
            countingFor != null -> "재연결 예정 · 눌러서 취소"
            notice.isNotEmpty() -> notice
            current.mode.fallback && tracker.notified && !tracker.dismissed -> "실시간 감지 중 · SA 복귀 대기"
            else -> "실시간 감지 중"
        }
        val warning = countingFor != null || notice.isNotEmpty()
        val key = "$current$status$warning"
        if (alertOnce || key != previousNotice || (now >= nextRefresh && alerts.needsRefresh())) {
            alerts.show(alerts.ongoing(current, status, countingFor?.let { deadline }, warning, alertOnce,
                offerFlightSettings && notice.isNotBlank()))
            alertOnce = false
            previousNotice = key
        }
        if (now >= nextRefresh) nextRefresh = now + MINUTE
        live = Live(current, tracker.modeSince, tracker.lowSince, tracker.leftSa,
            tracker.dismissed, countingFor?.let { deadline }, cycling, feedback, true,
            radio?.bandsEnabled == true, offerFlightSettings)
        var next = if (countingFor != null) 1000L else 30_000L
        fun due(ms: Long?) { if (ms != null && ms > 0) next = minOf(next, ms) }
        due(tracker.lowSince?.let { it + wait - now })
        due(tracker.remainingSafeWait(now, wait))
        due(tracker.remainingObservation(now))
        due(noticeUntil - now)
        main.postDelayed(update, next.coerceAtLeast(250))
    }

    private fun canAttempt(r: Reading, automatic: Boolean): String? {
        if (exiting || !prefs.monitoring || !r.mode.fallback) return "감지 상태를 확인하세요."
        (if (automatic) r.block else r.manualBlock)?.let { return it }
        if (tracker.remainingObservation(SystemClock.elapsedRealtime()) != null) return "이전 재연결 결과를 확인하고 있어요."
        if (automatic && (prefs.autoId != r.line.id || !alerts.canWarn())) return "자동 재연결 설정을 확인하세요."
        if (prefs.pendingRestore >= 0) return "이전 시도 후 데이터 설정을 확인하세요."
        if (shizukuState() != LinkState.READY) return "Shizuku 연결과 권한을 확인하세요."
        return prefs.limit().blocked(System.currentTimeMillis(), automatic)
    }

    private fun beginCycle(attempt: Reading, automatic: Boolean) {
        if (cycling) return
        cancelCountdown()
        canAttempt(attempt, automatic)?.let { feedback = it; return }
        clearNotice()
        cycling = true
        offerFlightSettings = false
        feedback = ""
        val target = attempt.line
        val flightCount = tracker.flightCount
        var reserved = false
        ShizukuLink(this, target.id, stillAllowed = {
            val fresh = runCatching { radio?.sample() }.getOrNull()
            val validTimer = !automatic || (tracker.line == target.id && !prefs.onHold(target.id) &&
                tracker.canSchedule(SystemClock.elapsedRealtime(), prefs.waitMinutes * MINUTE, prefs.includeInitial))
            if (!validTimer || tracker.flightCount != flightCount || fresh == null ||
                fresh.line.id != target.id || fresh.route != attempt.route ||
                canAttempt(fresh, automatic) != null) {
                false
            } else {
                reserved = prefs.reserve(target.id, automatic)
                if (reserved) {
                    tracker.skip()
                    val event = Event(if (automatic) EventType.AUTO else EventType.MANUAL, fresh.mode)
                    journal.track(current, listOf(event), target)
                }
                reserved
            }
        }) { code ->
            cycling = false
            if (reserved && code != CycleResult.VERIFY_DATA) prefs.confirmed()
            if (code == CycleResult.VERIFY_DATA) prefs.setAuto(Line.NONE)
            feedback = CycleResult.message(code)
            val success = code == CycleResult.OK
            if (success) feedback = (if (automatic) "자동" else "수동") + " 재연결로 데이터를 다시 켰어요. 90초간 SA를 확인합니다."
            val interrupted = success && (tracker.flightCount != flightCount || airplane())
            val type = when {
                interrupted -> EventType.INTERRUPTED
                success -> EventType.TOGGLED
                else -> EventType.FAILED
            }
            val event = Event(type, attempt.mode, note = feedback)
            if (interrupted) feedback = event.description()
            journal.track(if (exiting) null else current, listOf(event), target)
            if (!exiting && tracker.line == target.id) {
                tracker.skip()
                if (success && !interrupted) tracker.awaitResult(SystemClock.elapsedRealtime(), automatic)
            }
            if (exiting && code == CycleResult.VERIFY_DATA) alerts.restoreWarning(feedback)
            else if (!exiting && !success) notifyOnce(feedback)
            if (!exiting) tick()
        }.start()
    }

    private fun notifyOnce(message: String) {
        if (!alerts.canWarn()) return
        notice = message
        noticeUntil = SystemClock.elapsedRealtime() + MINUTE
        alertOnce = true
    }

    private fun clearNotice() {
        notice = ""
        noticeUntil = 0
        alertOnce = false
    }

    private fun cancelCountdown() {
        if (countingFor != null) clearNotice()
        countingFor = null
    }

    private fun skip() {
        cancelCountdown()
        tracker.skip()
        prefs.hold(current.line.id)
        feedback = "이번 재연결을 건너뛰었어요."
        journal.track(current, listOf(Event(EventType.SKIPPED, current.mode)))
    }

    private fun shutdown(message: String = "") {
        exiting = true
        prefs.monitoring = false
        if (message.isNotBlank()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        exiting = true
        main.removeCallbacksAndMessages(null)
        radio?.close()
        radio = null
        journal.track(null)
        live = Live()
        super.onDestroy()
    }

    companion object {
        const val STOP = "kr.sacheck.STOP"
        const val SKIP = "kr.sacheck.SKIP"
        const val MANUAL = "kr.sacheck.MANUAL"
        const val REFRESH = "kr.sacheck.REFRESH"
        const val TARGET = "target"
        const val ROUTE = "route"
        const val VISIBLE_START = "from_visible_activity"
        private val outcomes = setOf(EventType.RECOVERED, EventType.STILL_LOW, EventType.UNVERIFIED, EventType.AIRPLANE_SA)
        var live: Live = Live()
            private set
    }
}
