package kr.sacheck.android

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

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
    val offerFlightSettings: Boolean = false,
    val step: Step? = null,
    val observationEnd: Long? = null,
    val waitingSecond: Boolean = false,
    val offerRadio: Boolean = false,
    val locationActive: Boolean = false,
    val locationReady: Boolean = false,
    val safeSince: Long? = null,
    val fix: Position? = null,
    val fixAt: Long? = null,
    val restoringRoute: Boolean = false
) {
    val observing get() = observationEnd != null
    override fun toString() = "Live(running=$running, mode=${reading.mode}, locationReady=$locationReady)"
}

class MonitorService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { Options(this) }
    private val alerts by lazy { Alerts(this) }
    private val journal by lazy { Journal.get(this) }
    private var radio: Radio? = null
    private val tracker = FallbackTracker()
    private var current = Reading()
    private var countingFor: Line? = null
    private var countingStep: Step? = null
    private var activeStep: Step? = null
    private var observingStep: Step? = null
    private var afterData: FollowUp? = null
    private var offerRadio = false
    private var configRevision = 0
    private var deadline = 0L
    private var cycling = false
    private var continuity: RadioContinuity? = null
    private var peerSampler: ScheduledExecutorService? = null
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
    private val locations by lazy {
        LocationSampler(this) {
            if (!exiting && !main.hasCallbacks(change)) main.postDelayed(change, 350)
        }
    }

    override fun onBind(intent: Intent?) = null

    // Best effort, read-only and outside the Shizuku OFF/ON path. Only observations
    // in the eventual request..OFF window are retained, never a subscriber number.
    private fun startTiming(plan: SimPlan) {
        val record = RadioContinuity(plan.target.id, plan.peers)
        continuity = record
        if (plan.peers.isEmpty()) return
        runCatching {
            val worker = Executors.newSingleThreadScheduledExecutor()
            peerSampler = worker
            worker.scheduleWithFixedDelay({
                for (peer in plan.peers) record.peer(peer, dataForSlot(peer), SystemClock.elapsedRealtime())
            }, 300, 1000, TimeUnit.MILLISECONDS)
        }.onFailure {
            peerSampler?.shutdownNow()
            peerSampler = null
        }
    }

    private fun stopTiming() {
        peerSampler?.shutdownNow()
        peerSampler = null
        continuity = null
    }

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
                prefs.suspendInterruptedTrial()
                promote(false)
                started = true
                prefs.monitoring = true
                val reader = Radio(this, flightChanged = { tick() }, dataConnection = { id, connected ->
                    continuity?.observe(id, connected, SystemClock.elapsedRealtime())
                }) {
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
                val manualStep = Step.entries.firstOrNull { it.name == intent.getStringExtra(STEP) }
                if (manualStep?.needsPlan == true && intent.getStringExtra(SIMS) != simPlan(id)?.key) {
                    feedback = "SIM 구성이 바뀌어 재연결을 취소했어요."
                } else if (id == current.line.id && intent.getStringExtra(ROUTE) == current.route.name &&
                    manualStep != null && manualStep != Step.SECOND) {
                    beginCycle(current, false, manualStep)
                } else feedback = "데이터 SIM이나 연결 경로가 바뀌어 취소했어요."
            }
            REFRESH -> {
                configRevision++
                cancelFollowUp("설정을 변경했어요.")
                cancelCountdown()
            }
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
        val level = if (radio?.bandsEnabled == true) prefs.recording else Recording.OFF
        locations.update(level >= Recording.PLACES)
        val fresh = try {
            radio?.sample(current.line) ?: Reading()
        } catch (_: RuntimeException) {
            Reading(reason = "망 정보를 읽지 못했어요. SIM과 권한을 확인해 주세요.")
        }
        if (fresh.line.id != current.line.id || (fresh.mode != current.mode && !fresh.mode.fallback)) {
            cancelCountdown()
            clearNotice()
            offerFlightSettings = false
            offerRadio = false
            if (fresh.line.id != current.line.id || fresh.mode == Mode.SA || fresh.mode == Mode.AIRPLANE) feedback = ""
        }
        if (current.mode == Mode.AIRPLANE && fresh.mode != Mode.AIRPLANE) feedback = ""
        current = fresh
        val previousLow = tracker.lowSince
        val events = tracker.observe(fresh, now)
        if (tracker.remainingObservation(now) == null) observingStep = null
        events.firstOrNull { it.type == EventType.INTERRUPTED || it.type == EventType.RADIO_INTERRUPTED }
            ?.let { feedback = it.description() }
        if (tracker.lowSince != null && tracker.lowSince != previousLow) feedback = ""
        journal.track(fresh, events, recording = level, position = locations.snapshot())
        if (fresh.mode == Mode.SA) prefs.releaseHold(fresh.line.id)
        events.lastOrNull { it.type in outcomes }?.let {
            prefs.observed(fresh.line.id, it.type)
            feedback = it.description()
            offerRadio = it.type == EventType.STILL_LOW && fresh.mode.fallback
            offerFlightSettings = offerRadio || (it.type == EventType.RADIO_STILL_LOW && fresh.mode.fallback)
            if (prefs.notices) notifyOnce(feedback)
        }
        val next = afterData ?: return
        if (fresh.line.id != next.plan.target.id) {
            cancelFollowUp("데이터 회선이 바뀌었어요.")
            return
        }
        if (fresh.mode == Mode.SA) {
            afterData = null
            cancelCountdown()
            return
        }
        // On a cellular VPN the modem can be back on LTE before Android restores the
        // underlying transport. Wait passively, without authorizing a switch on that path.
        val action = tracker.reviewSecond(now, events, countingStep == Step.SECOND) {
            followUpBlock(fresh, next, observing = it)
        }
        when (action) {
            is SecondStep.Cancel -> cancelFollowUp(action.reason)
            SecondStep.Warn -> {
                schedule(Step.SECOND, now)
                offerFlightSettings = false
                offerRadio = false
            }
            SecondStep.Wait -> Unit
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
            val method = prefs.method(current.line.id)
            val second = countingStep == Step.SECOND
            // The route can settle slightly after the radio does. Avoid two consecutive
            // sounds when the cancellation prompt will replace a fallback notice shortly.
            val autoSoon = canSchedule(current.line.id, now + 5000) &&
                canAttempt(current, true, method.first) == null
            val secondBlock = if (second) afterData?.let { followUpBlock(current, it) } else null
            val canAuto = if (second) afterData != null && secondBlock == null
                else autoSoon && canSchedule(current.line.id, now)
            val target = countingFor
            when {
                target != null && (!canAuto || target.id != current.line.id) -> {
                    if (second) cancelFollowUp(secondBlock ?: "데이터 회선이 바뀌었어요.") else cancelCountdown()
                }
                target != null && now >= deadline - COUNTDOWN + 1500 && !alerts.warningPresent() -> skip()
                target != null && now > deadline + 5000 -> skip()
                target != null && now >= deadline -> beginCycle(current, true, countingStep ?: return)
                target == null && canAuto -> schedule(method.first, now)
                !autoSoon && tracker.needsNotice(now, wait) && prefs.notices && alerts.canWarn() -> {
                    tracker.markNotified()
                    val text = if (tracker.leftSa) "SA 이탈 후" else "감지 시작 후"
                    notifyOnce("$text ${prefs.waitMinutes}분 이상 NSA 또는 LTE예요. 데이터 설정을 확인해 보세요.")
                }
            }
        }
        if (notice.isNotEmpty() && (now >= noticeUntil || !alerts.canWarn())) clearNotice()
        val restoring = afterData?.let {
            countingFor == null && (current.block != null || current.route != it.route)
        } == true
        val status = when {
            cycling -> "${activeStep?.label} 중"
            prefs.flightPending -> "비행기 모드 해제·모든 SIM 수신 확인 필요"
            prefs.radioPending -> "회선 복구 확인 필요 · 앱 열기"
            prefs.pendingRestore >= 0 -> "데이터 설정을 확인하세요"
            countingFor != null -> "${countingStep?.label} 예정 · 눌러서 취소"
            notice.isNotEmpty() -> notice
            restoring -> "1단계 완료 · 원래 모바일 경로 복구 대기"
            afterData != null -> "1단계 완료 · SA 확인 후 필요하면 무선 재시작 예고"
            current.mode.fallback && tracker.notified && !tracker.dismissed -> "실시간 감지 중 · SA 복귀 대기"
            else -> "실시간 감지 중"
        }
        val warning = countingFor != null || notice.isNotEmpty()
        val recording = when {
            !locations.active || warning -> ""
            prefs.recording == Recording.SURVEY -> " · 위치·신호 측정 중"
            else -> " · 위치 기록 중"
        }
        // Re-evaluate when the user changes repeat consent after the last result.
        val repeating = prefs.repeatEnabled(current.line.id) &&
            prefs.holdReason(current.line.id) == AutoHold.STILL_LOW
        val showFlight = offerFlightSettings && !repeating
        val key = "$current$status$warning$recording$showFlight"
        if (alertOnce || key != previousNotice || (now >= nextRefresh && alerts.needsRefresh())) {
            val message = status + recording
            alerts.show(alerts.ongoing(current, message, countingFor?.let { deadline }, warning, alertOnce,
                showFlight && notice.isNotBlank(), countingStep?.radio == true, countingStep == Step.FLIGHT))
            alertOnce = false
            previousNotice = key
        }
        if (now >= nextRefresh) nextRefresh = now + MINUTE
        val fix = locations.snapshot()
        live = Live(current, tracker.modeSince, tracker.lowSince, tracker.leftSa,
            tracker.dismissed, countingFor?.let { deadline }, cycling, feedback, true,
            radio?.bandsEnabled == true, showFlight, activeStep ?: countingStep ?: observingStep,
            tracker.remainingObservation(now)?.plus(now), afterData != null, offerRadio && !repeating,
            locations.active, fix != null, tracker.safeSince, fix, if (fix != null) locations.measuredAt else null,
            restoringRoute = restoring)
        var next = if (countingFor != null) 1000L else 30_000L
        fun due(ms: Long?) { if (ms != null && ms > 0) next = minOf(next, ms) }
        due(tracker.lowSince?.let { it + wait - now })
        due(tracker.remainingSafeWait(now, wait))
        due(tracker.remainingObservation(now))
        if (restoring) due(2_000)
        if (!cycling && current.mode.fallback && prefs.autoId == current.line.id &&
            prefs.holdReason(current.line.id).permits(tracker.dismissed, prefs.repeatEnabled(current.line.id))) {
            due(prefs.limit().remaining(System.currentTimeMillis(), true))
        }
        due(noticeUntil - now)
        main.postDelayed(update, next.coerceAtLeast(250))
    }

    // Recheck the same policy when starting a warning, at its deadline and after binding.
    private fun canSchedule(id: Int, now: Long) = id >= 0 && tracker.line == id && prefs.autoId == id &&
        tracker.canSchedule(now, prefs.waitMinutes * MINUTE, prefs.includeInitial,
            prefs.holdReason(id), prefs.repeatEnabled(id))

    private fun schedule(step: Step, now: Long) {
        deadline = now + COUNTDOWN
        countingFor = current.line
        countingStep = step
        tracker.markNotified()
        clearNotice()
        alertOnce = true
    }

    private fun followUpBlock(r: Reading, next: FollowUp, observing: Boolean = false): String? {
        if (exiting || !prefs.monitoring) return "실시간 감지가 중지됐어요."
        if (prefs.pendingRestore >= 0) return "이전 재연결의 복구 확인이 필요해요."
        if (!alerts.canWarn()) return "재연결 예고 알림을 표시할 수 없어요."
        if (shizukuState() != LinkState.READY) return "Shizuku 연결이나 권한을 확인하세요."
        val plan = simPlan(r.line.id)
        return next.blocked(r, plan, prefs.method(r.line.id), prefs.autoId, prefs.radioAllowed(plan),
            prefs.limit(), observing)
    }

    private fun canAttempt(r: Reading, automatic: Boolean, step: Step): String? {
        if (exiting || !prefs.monitoring || !r.mode.fallback) return "감지 상태를 확인하세요."
        (if (automatic) r.block else r.manualBlock)?.let { return it }
        if (tracker.remainingObservation(SystemClock.elapsedRealtime()) != null) return "이전 재연결 결과를 확인하고 있어요."
        if (automatic && (prefs.autoId != r.line.id || !alerts.canWarn())) return "자동 재연결 설정을 확인하세요."
        if (prefs.pendingRestore >= 0) return "이전 시도 후 데이터 설정을 확인하세요."
        if (shizukuState() != LinkState.READY) return "Shizuku 연결과 권한을 확인하세요."
        if (step == Step.SECOND) {
            val next = afterData?.takeIf { automatic } ?: return "1단계 완료 기록을 확인할 수 없어요."
            return followUpBlock(r, next)
        }
        val method = prefs.method(r.line.id)
        if (step == Step.FLIGHT && method != ReconnectMode.FLIGHT) return "비행기 모드 선택을 확인하세요."
        if (automatic && method.first != step) return "재연결 방식이 변경됐어요."
        if (automatic && method.trial != null && !prefs.approved(simPlan(r.line.id), method))
            return "현재 SIM 구성에서 ${method.label} 자동 사용을 다시 허용하세요."
        return prefs.limit().blocked(System.currentTimeMillis(), automatic)
    }

    private fun beginCycle(attempt: Reading, automatic: Boolean, step: Step) {
        if (cycling) return
        val target = attempt.line
        val method = prefs.method(target.id)
        val twoSteps = automatic && method == ReconnectMode.STAGED && step == Step.DATA
        val flight = step == Step.FLIGHT
        val plan = if (step.needsPlan || twoSteps) simPlan(target.id) else null
        val next = if (step == Step.SECOND) afterData else null
        cancelCountdown()
        canAttempt(attempt, automatic, step)?.let {
            cancelFollowUp(it)
            feedback = it
            return
        }
        if ((step.needsPlan || twoSteps) && plan == null) {
            cancelFollowUp("SIM 구성을 확인할 수 없어요.")
            feedback = "SIM 구성을 확인할 수 없어 취소했어요."
            return
        }
        afterData = null
        clearNotice()
        cycling = true
        activeStep = step
        offerFlightSettings = false
        offerRadio = false
        feedback = ""
        val flightCount = tracker.flightCount
        val saCount = tracker.saCount
        val revision = configRevision
        var reservedAt = 0L
        var startedAt = 0L
        var radioTimes: RadioTimes? = null
        fun stillSafe(): Reading? {
            if (exiting || !prefs.monitoring || revision != configRevision ||
                tracker.flightCount != flightCount || tracker.saCount != saCount ||
                !canReadPhone() || !alerts.visible() ||
                shizukuState() != LinkState.READY) return null
            val fresh = runCatching { radio?.sample() }.getOrNull() ?: return null
            if (!fresh.mode.fallback || fresh.line.id != target.id || fresh.route != attempt.route ||
                (if (automatic) fresh.block else fresh.manualBlock) != null) return null
            if (plan != null && plan != simPlan(target.id)) return null
            if (flight && prefs.method(target.id) != ReconnectMode.FLIGHT) return null
            if (automatic && (!alerts.canWarn() || prefs.autoId != target.id || method != prefs.method(target.id) ||
                    (plan != null && !prefs.approved(plan, method)))) return null
            return fresh
        }

        ShizukuLink(this, target.id, stillAllowed = {
            val fresh = stillSafe()
            val validTimer = when {
                !automatic -> true
                next != null -> fresh != null && followUpBlock(fresh, next) == null
                else -> canSchedule(target.id, SystemClock.elapsedRealtime())
            }
            if (!validTimer || fresh == null ||
                (next == null && canAttempt(fresh, automatic, step) != null)) {
                false
            } else {
                val slot = if (step.radio) requireNotNull(plan).target.slot else -1
                val reserved = prefs.reserve(target.id, automatic, slot, flight)
                if (reserved) {
                    reservedAt = prefs.limit().lastTry
                    startedAt = SystemClock.elapsedRealtime()
                    if (step.radio && plan != null) startTiming(plan)
                    tracker.startingAttempt()
                    val event = Event(if (automatic) EventType.AUTO else EventType.MANUAL, fresh.mode,
                        note = if (twoSteps) ReconnectMode.STAGED.name else step.name)
                    journal.track(current, listOf(event), target)
                }
                reserved
            }
        }, plan = plan?.takeIf { step.needsPlan }, flight = flight, radioTiming = { radioTimes = it }, allowRadioOff = {
            reservedAt > 0 && prefs.pendingRestore == target.id &&
                (if (flight) prefs.flightPending else prefs.radioPending && prefs.pendingSlot == plan?.target?.slot) &&
                stillSafe() != null
        }) { response ->
            cycling = false
            activeStep = null
            val now = SystemClock.elapsedRealtime()
            val timing = radioTimes?.takeIf { it.request >= startedAt }?.let { continuity?.measured(it, now) }
            stopTiming()
            val restoredPlan = if (step.needsPlan && response == CycleResult.OK) simPlan(target.id) else null
            val code = when {
                response != CycleResult.OK -> response
                step.radio && restoredPlan == null -> CycleResult.LINE_UNCONFIRMED
                step.radio && restoredPlan != plan -> CycleResult.PLAN_CHANGED
                !flight -> response
                airplane() || tracker.flightCount - flightCount > 1 -> CycleResult.VERIFY_FLIGHT
                restoredPlan != plan -> CycleResult.VERIFY_LINES
                else -> response
            }
            val success = code == CycleResult.OK
            val interrupted = !flight && success && (tracker.flightCount != flightCount || airplane())
            val uncertain = code == CycleResult.VERIFY_DATA || code == CycleResult.VERIFY_RADIO ||
                code == CycleResult.VERIFY_FLIGHT || code == CycleResult.VERIFY_LINES
            val reserved = reservedAt > 0
            if (automatic && !reserved && !success && tracker.line == target.id && current.mode.fallback) {
                // An unavailable helper must not start another countdown every 15 seconds.
                tracker.skip()
                prefs.hold(target.id, AutoHold.UNVERIFIED)
            }
            val stopped = prefs.autoId == target.id && (uncertain || step.needsPlan && reserved && !success)
            if (uncertain || stopped)
                prefs.setAuto(Line.NONE)
            if (reserved && step.needsPlan) {
                if (!success || interrupted || restoredPlan != plan) prefs.markTest(null, flight)
                else if (!automatic) prefs.markTest(plan, flight)
            }
            if (reserved && !uncertain) prefs.confirmed()

            val origin = if (automatic) "자동" else "수동"
            feedback = when {
                !success -> CycleResult.message(code)
                flight -> "$origin 비행기 모드 해제와 모든 SIM의 망 등록을 확인했어요."
                step.radio -> "$origin 무선 재시작 뒤 망 재등록을 확인했어요. 90초 동안 SA를 확인해요."
                else -> "$origin 재연결로 데이터를 다시 켰어요. 90초간 SA를 확인합니다."
            }
            val type = when {
                interrupted -> if (step.radio) EventType.RADIO_INTERRUPTED else EventType.INTERRUPTED
                success && flight -> EventType.FLIGHT_TOGGLED
                success -> if (step.radio) EventType.RADIO_TOGGLED else EventType.TOGGLED
                code == CycleResult.PEER_CHANGED -> EventType.RADIO_PEER_LOSS
                else -> EventType.FAILED
            }
            if (step.radio && stopped) {
                val sawSa = timing != null && current.line.id == target.id && current.mode == Mode.SA &&
                    tracker.saCount > saCount && tracker.flightCount == flightCount && !airplane()
                feedback = (if (sawSa) "SA를 감지했어요. " else "") + "자동 재연결을 중지했어요. $feedback"
            }
            val event = Event(type, attempt.mode, if (reserved) now - startedAt else 0, feedback)
                .withRadioTiming(timing.takeUnless { interrupted })
            if (interrupted) feedback = event.description()
            if (reserved) journal.track(if (exiting) null else current, listOf(event), target)
            if (!exiting && tracker.line == target.id && reserved) {
                tracker.skip()
                if (success && flight) {
                    tracker.watchFlightResult()
                    observingStep = Step.FLIGHT
                } else if (success && !interrupted) {
                    tracker.awaitResult(now, automatic, step.radio)
                    observingStep = step
                    if (twoSteps && plan != null && revision == configRevision && tracker.saCount == saCount) {
                        afterData = FollowUp(plan, attempt.route, reservedAt)
                        feedback = "1단계 완료 · 모바일 데이터를 다시 켰어요."
                    }
                }
            }
            if (exiting && uncertain) alerts.restoreWarning(feedback, step.radio, flight)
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
        countingStep = null
    }

    private fun cancelFollowUp(reason: String) {
        val next = afterData ?: return
        afterData = null
        if (countingStep == Step.SECOND) cancelCountdown()
        val target = next.plan.target
        if (current.line.id != target.id) {
            journal.track(current, listOf(Event(EventType.FOLLOW_UP_CANCELLED, Mode.UNKNOWN, note = reason)),
                Line(target.id, "SIM ${target.slot + 1}"))
        } else if (current.mode != Mode.SA && current.mode != Mode.AIRPLANE) {
            val event = Event(EventType.FOLLOW_UP_CANCELLED, current.mode, note = reason)
            journal.track(current, listOf(event))
            feedback = event.description()
        }
    }

    private fun skip() {
        afterData = null
        offerRadio = false
        offerFlightSettings = false
        cancelCountdown()
        tracker.skip()
        prefs.hold(current.line.id, AutoHold.SKIPPED)
        feedback = "이번 재연결을 건너뛰었어요."
        journal.track(current, listOf(Event(EventType.SKIPPED, current.mode)))
    }

    private fun shutdown(message: String = "") {
        exiting = true
        locations.stop()
        prefs.monitoring = false
        if (message.isNotBlank()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        exiting = true
        stopTiming()
        main.removeCallbacksAndMessages(null)
        locations.stop()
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
        const val STEP = "step"
        const val SIMS = "sims"
        const val VISIBLE_START = "from_visible_activity"
        private val outcomes = setOf(EventType.RECOVERED, EventType.STILL_LOW, EventType.UNVERIFIED,
            EventType.AIRPLANE_SA, EventType.FLIGHT_STILL_LOW, EventType.FLIGHT_UNVERIFIED,
            EventType.RADIO_SA, EventType.RADIO_STILL_LOW, EventType.RADIO_UNVERIFIED)
        var live: Live = Live()
            private set
    }
}
