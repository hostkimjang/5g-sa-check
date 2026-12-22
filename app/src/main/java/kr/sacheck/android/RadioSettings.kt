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
                ReconnectMode.RADIO -> "이 SIM의 무선 전원을 껐다 켜서 망에 다시 등록해요."
                ReconnectMode.STAGED -> "먼저 데이터를 다시 연결해요. 90초 뒤에도 NSA·LTE라면 자동 모드는 15초 예고 후 무선 전원을 재시작하고, 수동 모드는 2단계 버튼을 보여 줘요."
            }
            val risk = if (choice != ReconnectMode.DATA)
                "\n\n전화·문자·데이터가 잠시 끊기고 보조 SIM도 영향을 받을 수 있어요. 자동 사용 전 이 SIM 구성에서 수동 시험이 필요해요." else ""
            val consent = if (prefs.autoId == line.id) "\n\n방식을 변경하면 이 회선의 자동 재연결이 꺼져요. 새 방식으로 다시 허용하세요." else ""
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
    dialog(title, "${reading.line.label}의 무선 전원을 껐다 켜서 망에 다시 등록해요. 비행기 모드는 변경하지 않아요.\n\n" +
        "전화·문자·데이터·핫스팟이 끊길 수 있습니다. 긴급 연락을 기다리거나 통화 중이라면 취소하세요. $peers\n\n" +
        "${vpn}복구가 안 되면 SIM 관리자를 확인하거나 휴대폰을 다시 시작하세요. SA 복귀는 보장되지 않아요.",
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

fun MainActivity.autoConsent(r: Reading) {
    val line = r.line
    val mode = prefs.method(line.id)
    val budget = prefs.limit()
    val plan = if (mode == ReconnectMode.DATA) null else simPlan(line.id)
    if (mode != ReconnectMode.DATA && !prefs.tested(plan)) {
        dialog("무선 재시작 시험이 필요해요", "이 SIM 구성에서 직접 한 번 시험하고 망 등록과 보조 SIM 수신 상태를 확인한 뒤 자동 재연결을 켜 주세요. LTE·NSA일 때 시험할 수 있어요.",
            "시험 안내") { reconnect(Step.RADIO) }
        return
    }
    val what = when (mode) {
        ReconnectMode.DATA -> "15초 전에 알리고 모바일 데이터를 껐다 켜요."
        ReconnectMode.RADIO -> "15초 전에 알리고 무선 전원을 재시작해요."
        ReconnectMode.STAGED -> "15초 예고 후 데이터를 다시 연결해요. 90초 뒤에도 NSA·LTE면 다시 15초 전에 알리고 무선 전원을 재시작해요. 두 단계가 각각 하루 한도에 포함됩니다."
    }
    val risk = when {
        plan == null -> "게임, 다운로드, VPN, 핫스팟 연결이 끊길 수 있어요."
        plan.peers.isNotEmpty() -> "전화·문자·데이터가 끊기며 보조 SIM도 영향을 받을 수 있어요. 수동 시험에서 두 회선의 수신 상태가 정상인지 확인한 경우에만 허용하세요."
        else -> "전화·문자·데이터가 끊길 수 있어요. 수동 시험 뒤 회선이 정상적으로 돌아온 경우에만 허용하세요."
    }
    dialog("${line.label}에서 자동 재연결",
        "SA를 벗어나 NSA·LTE가 ${prefs.waitMinutes}분 이상 지속되면 $what\n\n$risk SA 복귀는 보장되지 않습니다.\n\n" +
            "이탈당 한 차례, 자동 동작은 하루 최대 ${budget.dailyCap}회입니다. 수동 시험을 포함한 마지막 시도에서 ${budget.intervalMinutes}분이 지난 뒤 새 자동 시도를 시작해요. 통화 중에는 보류합니다.",
        "이 회선만 허용") {
        if (live.reading.line.id == line.id && shizukuState() == LinkState.READY &&
            prefs.method(line.id) == mode && !live.cycling && prefs.pendingRestore < 0 &&
            SubscriptionManager.getDefaultDataSubscriptionId() == line.id &&
            SubscriptionManager.getActiveDataSubscriptionId() == line.id &&
            (plan == null || (prefs.tested(plan) && simPlan(line.id) == plan))) {
            prefs.setAuto(line, plan)
            changed()
        } else toast("회선이나 권한이 바뀌었어요. 다시 확인하세요.")
    }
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
