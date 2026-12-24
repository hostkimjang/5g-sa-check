package kr.sacheck.android

import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.telephony.SubscriptionManager

fun MainActivity.chooseMethod() {
    val line = live.reading.line
    if (!live.running || line.id < 0) {
        toast("먼저 실시간 감지를 시작하고 데이터 SIM을 확인하세요.")
        return
    }
    if (live.cycling || repairing) { toast("재연결이 끝난 뒤 변경하세요."); return }
    val old = prefs.method(line.id)
    val modes = ReconnectMode.entries
    AlertDialog.Builder(this).setTitle("${line.label} 재연결 방식")
        .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), old.ordinal) { d, i ->
            d.dismiss()
            val choice = modes[i]
            if (choice == old) return@setSingleChoiceItems
            val description = when (choice) {
                ReconnectMode.DATA -> "이 SIM의 모바일 데이터만 잠시 껐다 켜요."
                ReconnectMode.RADIO -> "이 SIM의 무선 전원이 꺼진 걸 확인하면 바로 다시 켜서 망에 등록해요. 데이터가 먼저 끊길 수 있어요."
                ReconnectMode.STAGED -> "1단계는 모바일 데이터를 껐다 켜요. 자동 1단계가 끝난 뒤 90초가 지나도 LTE·NSA면 15초 전에 알려요.\n\n2단계는 데이터 SIM의 무선 전원이 꺼진 걸 확인하면 바로 다시 켜요. 기기가 전원을 끄는 동안 데이터가 먼저 끊길 수 있어요. 비행기 모드는 그대로 둬요. 수동으로 시작한 경우에는 2단계도 직접 눌러야 해요."
                ReconnectMode.FLIGHT -> "휴대폰 전체의 비행기 모드를 약 3초간 켰다가 꺼요. 이 회선에서만 실행 조건을 판단하지만 모든 SIM의 연결이 끊깁니다."
            }
            val risk = when (choice) {
                ReconnectMode.FLIGHT -> "\n\n모든 SIM의 전화·문자·데이터와 핫스팟이 끊길 수 있어요. 자동 재연결은 별도로 켜야 합니다. 수동 시험은 선택이에요."
                ReconnectMode.STAGED -> "\n\n무선 재시작 때 전화·문자·데이터가 끊기며 보조 SIM도 영향을 받을 수 있어요. 자동 재연결은 별도로 켜야 합니다. 수동 시험은 선택이에요."
                ReconnectMode.DATA -> ""
                else -> "\n\n전화·문자·데이터가 잠시 끊기고 보조 SIM도 영향을 받을 수 있어요. 자동 사용 전 이 SIM 구성에서 수동 시험이 필요해요."
            }
            val consent = if (prefs.autoId == line.id) "\n\n방식을 변경하면 이 회선의 자동 재연결과 반복이 꺼져요. 새 방식으로 다시 허용하세요." else ""
            dialog(choice.label, description + risk + consent, "적용") {
                if (!live.cycling && live.reading.line.id == line.id) {
                    prefs.setMethod(line.id, choice)
                    changed()
                } else toast("회선이나 재연결 상태가 바뀌었어요.")
            }
        }.setNegativeButton("취소", null).show()
}

fun MainActivity.confirmRadio(reading: Reading, vpn: String) {
    val id = reading.line.id
    val plan = simPlan(id)
    if (plan == null) { toast("SIM 구성을 확인할 수 없어 무선 재시작을 보류해요."); return }
    val peers = if (plan.peers.isEmpty()) "현재 활성 SIM이 한 개입니다." else {
        val names = plan.peers.joinToString { "SIM ${it.slot + 1}" }
        "$names 등록 상태도 확인해요. 기기에 따라 보조 SIM도 잠시 끊길 수 있어요."
    }
    val title = if (prefs.tested(plan)) "무선 전원을 재시작할까요?" else "무선 재시작 시험"
    val repeat = if (prefs.repeatEnabled(id)) "\n\n90초 뒤에도 LTE·NSA면 설정한 조건에 따라 새 자동 재연결을 예고할 수 있어요." else ""
    dialog(title, "${reading.line.label}의 무선 전원을 껐다 켜서 망에 다시 등록해요. 비행기 모드는 변경하지 않아요.\n\n" +
        "전화·문자·데이터·핫스팟이 끊길 수 있습니다. 긴급 연락을 기다리거나 통화 중이라면 취소하세요. $peers\n\n" +
        "${vpn}복구가 안 되면 SIM 관리자를 확인하거나 휴대폰을 다시 시작하세요. SA 복귀는 보장되지 않아요.$repeat",
        "한 번 재시작") {
        if (!live.running || live.countdownEnd != null || live.cycling ||
            live.reading.line.id != id || simPlan(id) != plan) {
            toast("회선이나 재연결 상태가 바뀌어 취소했어요.")
        } else {
            command(MonitorService.MANUAL, id, reading.route, Step.RADIO, plan.key)
            go(0)
        }
    }
}

fun MainActivity.confirmFlight(reading: Reading, vpn: String) {
    val id = reading.line.id
    val plan = simPlan(id)
    if (plan == null || prefs.method(id) != ReconnectMode.FLIGHT) {
        toast("비행기 모드 선택과 SIM 구성을 다시 확인하세요.")
        return
    }
    val slots = plan.slots.sortedBy { it.slot }.joinToString(" · ") { "SIM ${it.slot + 1}" }
    val policy = when {
        prefs.repeatEnabled(id) -> "90초 뒤에도 LTE·NSA면 설정한 조건에 따라 다시 예고할 수 있어요."
        prefs.autoId == id -> "이번 시도 후에는 SA에 돌아올 때까지 자동 시도를 쉬어요."
        else -> "자동 재연결은 따로 허용해야 해요."
    }
    dialog("비행기 모드 시험", "휴대폰 전체에 적용됩니다. $slots 모두에서 전화·문자·데이터가 잠시 끊깁니다. 중요한 연락을 기다리는 중에는 취소하세요.\n\n" +
        "${vpn}약 3초 뒤 비행기 모드를 끄고 모든 회선의 망 등록을 확인해요. $policy SA 복귀는 보장되지 않아요.\n\n" +
        "해제가 안 되면 빠른 설정에서 비행기 모드를 직접 끄세요.", "한 번 켰다 끄기") {
        if (!live.running || live.countdownEnd != null || live.cycling || live.observing ||
            live.reading.line.id != id || simPlan(id) != plan || prefs.method(id) != ReconnectMode.FLIGHT ||
            prefs.pendingRestore >= 0 || airplane()) {
            toast("회선이나 재연결 상태가 바뀌어 취소했어요.")
        } else {
            command(MonitorService.MANUAL, id, reading.route, Step.FLIGHT, plan.key)
            go(0)
        }
    }
}

fun MainActivity.autoConsent(r: Reading, dataOnly: Boolean = false) {
    val line = r.line
    val selected = prefs.method(line.id)
    val mode = if (dataOnly) ReconnectMode.DATA else selected
    val budget = prefs.limit()
    val plan = if (mode == ReconnectMode.DATA) null else simPlan(line.id)
    val trial = mode.trial
    if (mode.optionalTrial && plan == null) {
        dialog("활성 SIM 확인 필요", "${mode.label}을 허용하려면 현재 SIM 구성을 확인해야 해요. SIM 관리자를 확인한 뒤 다시 시도하세요.", "SIM 설정") {
            open(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        }
        return
    }
    if (trial != null && !mode.optionalTrial && !prefs.tested(plan)) {
        val why = when {
            plan == null -> "현재 SIM 구성을 읽지 못했어요. SIM 관리자를 확인한 뒤 다시 시도하세요."
            else -> "${mode.label}에는 무선 재시작이 포함돼요. LTE·NSA에서 먼저 시험하고 보조 SIM 수신도 확인해 주세요."
        }
        val current = if (plan != null && r.mode == Mode.SA) " 지금은 SA라서 시험할 수 없어요." else ""
        val prompt = AlertDialog.Builder(this).setTitle("${trial.label} 시험이 필요해요")
            .setMessage("$why$current\n\n시험 없이 쓰려면 ‘데이터만’을 선택하세요. 다음 화면에서 허용하면 데이터 재연결로 바뀝니다.")
            .setNeutralButton("데이터만") { _, _ ->
                if (prefs.method(line.id) == selected) requestAuto(line.id, dataOnly = true)
                else toast("재연결 방식이 바뀌었어요. 다시 확인하세요.")
            }
            .setNegativeButton("취소", null)
        if (plan != null && r.mode.fallback) prompt.setPositiveButton("시험 안내") { _, _ ->
            if (live.reading.line.id == line.id && simPlan(line.id) == plan && prefs.method(line.id) == selected)
                reconnect(trial)
            else toast("회선이나 재연결 방식이 바뀌었어요. 다시 확인하세요.")
        }
        prompt.show()
        return
    }
    val what = when (mode) {
        ReconnectMode.DATA -> "15초 전에 알리고 모바일 데이터를 껐다 켜요."
        ReconnectMode.RADIO -> "15초 전에 알리고 무선 전원을 재시작해요."
        ReconnectMode.STAGED -> "1단계는 15초 예고 후 모바일 데이터를 껐다 켜요. 90초 뒤에도 LTE·NSA이고 원래 경로가 15초 이상 안정적이면 다시 15초 전에 알려요. 2단계는 데이터 SIM의 무선 전원을 껐다 켜서 망에 다시 등록해요. 각 단계가 하루 한도에 포함됩니다."
        ReconnectMode.FLIGHT -> "15초 전에 알리고 휴대폰 전체의 비행기 모드를 약 3초간 켰다 꺼요."
    }
    val risk = when {
        mode == ReconnectMode.FLIGHT -> "모든 SIM의 전화·문자·데이터가 함께 끊깁니다. 해제되지 않으면 빠른 설정에서 직접 끄세요."
        mode == ReconnectMode.STAGED -> "무선 재시작 때 전화·문자·데이터가 끊기고 보조 SIM도 영향을 받을 수 있어요."
        plan == null -> "게임, 다운로드, VPN, 핫스팟 연결이 끊길 수 있어요."
        plan.peers.isNotEmpty() -> "전화·문자·데이터가 끊기며 보조 SIM도 영향을 받을 수 있어요. 수동 시험에서 두 회선의 수신 상태가 정상인지 확인한 경우에만 허용하세요."
        else -> "전화·문자·데이터가 끊길 수 있어요. 수동 시험 뒤 회선이 정상적으로 돌아온 경우에만 허용하세요."
    }
    val switching = if (dataOnly) "${selected.label} 대신 데이터 재연결로 변경합니다. 무선 전원과 비행기 모드는 바꾸지 않아요.\n\n" else ""
    val authorize = when {
        dataOnly -> "데이터만 허용"
        mode == ReconnectMode.FLIGHT -> "비행기 모드 자동 허용"
        mode == ReconnectMode.STAGED -> "단계별 자동 허용"
        else -> "이 회선만 허용"
    }
    val title = if (mode.optionalTrial) "${mode.label} 자동 사용" else "${line.label}에서 자동 재연결"
    val lead = if (mode.optionalTrial) "${line.label} 기준 · 수동 시험은 선택이에요.\n\n" else switching
    val initial = if (r.mode.fallback && !live.leftSa)
        "\n\n지금처럼 처음부터 LTE·NSA일 때도 시도하려면 허용 후 ‘처음부터 NSA·LTE여도 시도’를 켜세요." else ""
    dialog(title,
        "${lead}SA를 벗어나 NSA·LTE가 ${prefs.waitMinutes}분 이상 지속되면 $what\n\n$risk SA 복귀는 보장되지 않습니다.\n\n" +
            "기본은 이탈당 한 차례, 하루 최대 ${budget.dailyCap}회입니다. 수동 포함 마지막 시도 후 최소 ${budget.intervalMinutes}분 뒤 다음 예고가 가능해요. 통화 중에는 보류해요. 반복은 별도로 허용하세요.$initial",
        authorize) {
        if (live.running && live.reading.line.id == line.id && shizukuState() == LinkState.READY &&
            prefs.method(line.id) == selected && !live.cycling && !repairing && prefs.pendingRestore < 0 &&
            prefs.autoId < 0 && alerts.canWarn() &&
            SubscriptionManager.getDefaultDataSubscriptionId() == line.id &&
            SubscriptionManager.getActiveDataSubscriptionId() == line.id &&
            (plan == null || simPlan(line.id) == plan) && prefs.setAuto(line, plan, dataOnly, confirmedMode = mode)) {
            changed()
            toast("${line.label} · ${mode.label} 자동 사용을 켰어요.")
        } else toast("회선이나 권한이 바뀌었어요. 다시 확인하세요.")
    }
}

fun MainActivity.checkFlightRestore() {
    AlertDialog.Builder(this).setTitle("비행기 모드와 모든 SIM 확인")
        .setMessage("빠른 설정에서 비행기 모드를 끈 뒤 각 SIM의 전화·문자·데이터를 확인하세요. 정상 수신을 확인하면 경고를 닫을 수 있어요. 자동 재연결은 꺼지며 사용하려면 다시 허용해야 해요.")
        .setNegativeButton("취소", null)
        .setNeutralButton("설정 열기") { _, _ -> open(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)) }
        .setPositiveButton("수신 확인 완료") { _, _ ->
            if (!live.cycling && prefs.flightPending &&
                Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, -1) == 0) {
                prefs.finishRepair()
                changed()
            } else toast("비행기 모드를 끄고 복구가 끝난 뒤 확인하세요.")
        }.show()
}

fun MainActivity.repairRadio() {
    val id = prefs.pendingRestore
    val slot = prefs.pendingSlot
    val plan = SimPlan.create(id, listOf(SimSlot(id, slot))) ?: return
    val label = "SIM ${slot + 1}"
    val pending = { prefs.pendingRestore == id && prefs.pendingSlot == slot }
    AlertDialog.Builder(this).setTitle("$label 회선 복구")
        .setMessage("무선 전원과 망 등록을 확인하지 못했어요. 원래 회선의 전원만 켜고 다시 확인합니다. 비행기 모드에서는 시도하지 않아요.\n\n문제가 계속되면 설정 → 연결 → SIM 관리자에서 해당 SIM을 확인하거나 휴대폰을 다시 시작하세요.")
        .setNeutralButton("연결 설정") { _, _ -> open(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
        .setNegativeButton("직접 확인") { _, _ ->
            dialog("직접 복구를 확인했나요?", "해당 회선이 정상으로 돌아왔거나 SIM을 제거했을 때만 경고를 닫으세요. 자동 재연결은 꺼져 있습니다.", "확인 완료") {
                if (!live.cycling && pending()) {
                    prefs.finishRepair()
                    changed()
                }
            }
        }
        .setPositiveButton("전원 복구") { _, _ ->
            when {
                !pending() || live.cycling || repairing -> toast("회선 상태를 다시 확인하세요.")
                airplane() -> toast("비행기 모드를 해제한 뒤 시도하세요.")
                shizukuState() != LinkState.READY -> linkShizuku()
                else -> {
                    repairing = true
                    render()
                    ShizukuLink(applicationContext, id, stillAllowed = {
                        pending() && !live.cycling && !airplane()
                    }, plan = plan, restoreOnly = true) { result ->
                        repairing = false
                        if (result == CycleResult.OK && pending()) {
                            prefs.finishRepair()
                            journal.track(live.reading.takeIf { live.running },
                                listOf(Event(EventType.RADIO_RESTORED, live.reading.mode)), Line(id, label))
                            toast("회선의 전원과 데이터망 등록을 확인했어요.")
                            changed()
                        } else {
                            toast("망 등록을 확인하지 못했어요. SIM 관리자에서 확인하세요.")
                            render()
                        }
                    }.start()
                }
            }
        }.show()
}
