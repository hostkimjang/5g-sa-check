package kr.sacheck.android

import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.widget.LinearLayout

fun MainActivity.confirmInitial() {
    val id = prefs.autoId
    val repeat = prefs.repeatEnabled(id)
    val scope = if (repeat) "SA 복귀까지 반복이 켜져 있어 하루 한도까지 여러 번 끊길 수 있어요."
        else "한 차례 시도하고 SA에 돌아올 때까지 쉬어요."
    dialog("시작부터 NSA·LTE인 경우도 포함",
        "${prefs.autoLabel}에서 SA가 지원되지 않는 장소에서도 재연결을 시도해요. $scope", "포함") {
        if (id < 0 || id != prefs.autoId || repeat != prefs.repeatEnabled(id)) {
            toast("자동 재연결 설정이 바뀌었어요. 다시 확인하세요.")
        } else {
            prefs.includeInitial = true
            changed()
        }
    }
}

fun MainActivity.changeRepeat() {
    val id = prefs.autoId
    if (prefs.repeatEnabled(id)) {
        prefs.setRepeat(id, false)
        changed()
        return
    }
    val mode = prefs.method(id)
    val plan = if (id >= 0 && mode.trial != null) simPlan(id) else null
    fun eligible() = id >= 0 && id == prefs.autoId && live.running && id == live.reading.line.id &&
        !live.cycling && live.countdownEnd == null && !repairing && prefs.pendingRestore < 0 &&
        shizukuState() == LinkState.READY && alerts.canWarn() && prefs.method(id) == mode &&
        SubscriptionManager.getDefaultDataSubscriptionId() == id &&
        SubscriptionManager.getActiveDataSubscriptionId() == id &&
        (mode.trial == null || (simPlan(id) == plan && prefs.approved(plan, mode)))

    if (!eligible()) {
        toast("감지 중인 허용 회선에서 예고나 재연결이 끝난 뒤 재연결 진단을 확인하세요.")
        return
    }
    val budget = prefs.limit()
    val legacy = prefs.holdReason(id) == AutoHold.LEGACY
    val scope = when {
        legacy -> "이전 버전에서 보류한 기록이 있어요. 허용하면 그 보류를 해제해요."
        prefs.holdReason(id) == AutoHold.SKIPPED -> "이미 건너뛴 이번 이탈은 SA에 돌아올 때까지 계속 쉬어요."
        prefs.holdReason(id) == AutoHold.UNVERIFIED && !live.observing ->
            "이전 결과가 불확실해 이번 이탈은 SA에 돌아올 때까지 쉬어요."
        !live.leftSa && live.reading.mode.fallback && !prefs.includeInitial ->
            "지금처럼 시작부터 LTE·NSA여도 시도하려면 ‘처음부터 NSA·LTE여도 시도’도 켜세요."
        else -> "예고를 건너뛰면 이번 이탈의 반복도 멈춰요."
    }
    val risk = when (mode) {
        ReconnectMode.DATA -> "데이터와 VPN, 핫스팟 연결이 여러 번 끊길 수 있어요."
        ReconnectMode.RADIO -> "전화·문자·데이터가 여러 번 끊기고 보조 SIM도 영향을 받을 수 있어요."
        ReconnectMode.FLIGHT -> "매번 모든 SIM의 전화·문자·데이터가 끊겨요."
        ReconnectMode.STAGED -> "매번 데이터부터 시작하고, 필요하면 무선 재시작까지 각 1회로 세요. 전화·문자·데이터가 끊기고 보조 SIM도 영향을 받을 수 있어요."
    }
    dialog("SA 복귀까지 반복할까요?",
        "${prefs.autoLabel} · ${mode.label}\n\n수동·자동 재연결 90초 뒤에도 LTE·NSA면 다시 시도해요. " +
            "마지막 시도 후 최소 ${budget.intervalMinutes}분과 안전 대기 시간이 지나면 15초 전에 알려 드려요. " +
            "하루 최대 ${budget.dailyCap}회이며 통화 중에는 보류해요.\n\n$risk\n\n$scope",
        if (legacy) "보류 해제 후 반복" else "반복 허용") {
        if (eligible() && (prefs.holdReason(id) == AutoHold.LEGACY) == legacy &&
            prefs.setRepeat(id, true, resumeLegacy = legacy)) {
            changed()
            toast("${prefs.autoLabel}에서 SA 복귀까지 반복을 켰어요.")
        } else toast("회선이나 재연결 상태가 바뀌었어요. 다시 확인하세요.")
    }
}

/** Fixed explanations do not poll the modem or notification manager every second. */
private fun MainActivity.reconnectReason(state: Live): String? {
    val r = state.reading
    val id = r.line.id
    val mode = prefs.method(id)
    val hold = prefs.holdReason(id)
    val repeating = prefs.repeatEnabled(id)
    return when {
        state.cycling -> "해당 회선이 다시 연결되는지 확인하고 있어요."
        prefs.flightPending -> "비행기 모드 해제와 모든 SIM 수신을 확인하세요."
        prefs.radioPending -> "회선 복구를 확인하세요."
        prefs.pendingRestore >= 0 -> "데이터 켜짐을 확인하세요."
        state.countdownEnd != null -> "예고를 건너뛰면 SA에 돌아올 때까지 자동 시도를 쉬어요."
        state.restoringRoute -> "1단계 전과 같은 모바일 경로를 기다려요. 경로를 확인하기 전에는 무선을 끄지 않아요."
        state.waitingSecond -> "90초 확인을 마칠 때까지 원래 연결이 15초 이상 유지되고 LTE·NSA가 계속되면 2단계를 예고해요."
        state.observing -> if (repeating) "90초 동안 SA 복귀를 확인한 뒤 다음 시도를 판단해요."
            else "이전 재연결 결과를 확인하고 있어요."
        r.mode == Mode.SA -> "SA 연결 중이에요. LTE·NSA로 바뀌면 대기를 시작해요."
        !r.mode.fallback -> "LTE·NSA 연결을 확인한 뒤 시도해요."
        r.route.canOptIn && !prefs.allowVpn -> "VPN 사용 중 재연결이 꺼져 있어요. 복귀 설정에서 허용할 수 있어요."
        prefs.autoId >= 0 && prefs.autoId != id -> "자동 재연결은 ${prefs.autoLabel}에서만 허용했어요."
        prefs.autoId != id -> if (prefs.notices) "${prefs.waitMinutes}분 이상 이어지면 한 번 알려드려요."
            else "SA 복귀 알림이 꺼져 있어요."
        r.block != null -> r.block
        !alerts.canWarn() -> "재연결 안내 알림을 켜 주세요."
        mode.trial != null && !prefs.approved(simPlan(id), mode) ->
            "현재 SIM 구성에서 ${mode.label} 자동 사용을 다시 허용하세요."
        shizukuState() != LinkState.READY -> "Shizuku 연결과 권한을 확인하세요."
        hold == AutoHold.SKIPPED -> "이번 예고를 건너뛰었어요. SA로 돌아올 때까지 자동 시도를 쉬어요."
        hold == AutoHold.UNVERIFIED -> "이전 시도 결과를 확인하지 못해 SA에 돌아올 때까지 자동 시도를 쉬어요."
        hold == AutoHold.LEGACY -> "이전 버전에서 보류했어요. SA 복귀를 기다리거나 반복을 허용하세요."
        !hold.permits(state.dismissed, repeating) -> "이번 이탈의 시도가 끝났어요. 반복을 켜야 SA 복귀 전에도 다시 시도해요."
        !state.leftSa && !prefs.includeInitial -> "이번 감지에서 SA 이탈을 기다려요. 지금부터 시도하려면 ‘처음부터 NSA·LTE여도 시도’를 켜세요."
        else -> null
    }
}

// Home and diagnostics use the same elapsed-time and wall-time gates as the service.
fun MainActivity.reconnectHint(): String {
    val state = live
    val budget = prefs.limit()
    val nowWall = System.currentTimeMillis()
    if (budget.remainingToday == 0) return requireNotNull(budget.blocked(nowWall, true))
    val since = state.safeSince ?: return "안전 조건을 확인하고 있어요."
    val remaining = budget.untilWarning(nowWall, since, SystemClock.elapsedRealtime(), prefs.waitMinutes * MINUTE)
    return if (remaining > 0) "다음 예고까지 ${formatDuration(remaining + 999)} · 예고 후 15초 뒤 시도해요."
        else "자동 재연결 예고 전 조건을 확인하고 있어요."
}

fun MainActivity.reconnectSummary(state: Live): String = reconnectReason(state) ?: reconnectHint()

fun MainActivity.reconnectStatus(detail: LinearLayout) {
    val state = live
    val r = state.reading
    val id = r.line.id
    val enabled = id >= 0 && prefs.autoId == id
    val repeating = prefs.repeatEnabled(id)
    val hold = prefs.holdReason(id)
    detail.divider(15)
    if (enabled) {
        val scope = if (repeating) "SA 복귀까지 반복" else "이탈당 한 번"
        detail.label("자동 재연결 · $scope", 14, accent, 650, 13)
    }
    val reason = reconnectReason(state)
    val status = detail.label(reason ?: reconnectHint(), 14, muted, top = if (enabled) 5 else 13)
    if (reason == null) cooldown = status
    if (state.cycling || state.countdownEnd != null || state.observing || prefs.pendingRestore >= 0) return
    when {
        r.route.canOptIn && !prefs.allowVpn ->
            detail.put(action("복귀 설정", Glyph.SETTINGS) { go(2) }, top = 12)
        enabled && !repeating && (hold == AutoHold.LEGACY || hold == AutoHold.STILL_LOW || hold == AutoHold.RESUMED) ->
            detail.put(action("SA 복귀까지 반복", Glyph.REFRESH) { changeRepeat() }, top = 12)
        enabled && !state.leftSa && !prefs.includeInitial && hold.permits(state.dismissed, repeating) ->
            detail.put(action("처음부터 NSA·LTE여도 시도", Glyph.SETTINGS) { confirmInitial() }, top = 12)
    }
}
