package kr.sacheck.android

import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.widget.LinearLayout

fun MainActivity.requestAuto(expectedId: Int, dataOnly: Boolean = false) {
    val r = live.reading
    when {
        prefs.autoId >= 0 -> toast("허용 회선을 다시 확인하세요.")
        live.cycling || repairing -> toast("재연결이 끝난 뒤 확인하세요.")
        !live.running || r.line.id < 0 -> toast("실시간 감지를 켜고 데이터 SIM을 확인하세요.")
        r.line.id != expectedId -> toast("데이터 SIM이 바뀌었어요. 다시 확인하세요.")
        prefs.pendingRestore >= 0 -> verifyRestore()
        shizukuState() != LinkState.READY -> dialog("Shizuku 연결이 필요해요",
            "Shizuku를 실행하고 이 앱에 권한을 허용하세요. 재부팅 뒤에는 Shizuku를 다시 시작해야 할 수 있어요.",
            "Shizuku 연결") { linkShizuku() }
        !alerts.canWarn() -> dialog("재연결 예고 알림이 필요해요", "‘SA 복귀 및 재연결 안내’ 알림을 켜 주세요.", "알림 설정") {
            open(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, Alerts.ALERT))
        }
        SubscriptionManager.getDefaultDataSubscriptionId() != r.line.id ||
            SubscriptionManager.getActiveDataSubscriptionId() != r.line.id ->
            toast("기본 SIM과 실제 데이터 SIM이 같을 때만 설정할 수 있어요.")
        else -> autoConsent(r, dataOnly)
    }
}

fun MainActivity.settings(left: LinearLayout, right: LinearLayout) {
    val link = shizukuState()
    val r = live.reading
    val monitor = left.card(0)
    monitor.label("상단바와 알림", 18, ink, 700)
    monitor.setting("실시간 감지", "현재 데이터를 쓰는 SIM을 따라갑니다.", live.running) {
        if (live.running) askStop() else startMonitoring()
    }
    monitor.setting("재부팅 후 감지 재개", "감지 중이던 경우에만 다시 시작해요.", prefs.boot) {
        prefs.boot = !prefs.boot
        changed()
    }
    monitor.setting("SA 복귀 대기 알림", "NSA·LTE가 지속될 때 한 번 알려드려요.", prefs.notices) {
        prefs.notices = !prefs.notices
        changed()
    }
    monitor.setting("대기 시간", "NSA·LTE가 이 시간만큼 이어지면 알리거나 재연결을 예고해요.", value = "${prefs.waitMinutes}분") {
        val options = listOf(1,3,5,10,15,30)
        AlertDialog.Builder(this).setTitle("NSA·LTE 대기 시간").setSingleChoiceItems(
            options.map { "${it}분" }.toTypedArray(), options.indexOf(prefs.waitMinutes)
        ) { d, i ->
            prefs.waitMinutes = options[i]
            d.dismiss()
            changed()
        }.show()
    }
    monitor.setting("시스템 알림 설정", "아이콘이 안 보이면 알림 허용과 상태 표시줄 설정을 확인하세요.") {
        open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    val automatic = right.card(if (wide) 0 else 14)
    val mode = prefs.method(r.line.id)
    val plan = if (r.line.id >= 0) simPlan(r.line.id) else null
    val flight = mode == ReconnectMode.FLIGHT
    val tested = prefs.tested(plan, flight)
    automatic.label("재연결", 18, ink, 700)
    automatic.setting("Shizuku", "재연결할 때만 필요한 선택 기능입니다.", value = link.label) {
        linkShizuku()
    }
    automatic.setting("재연결 진단", if (diagnosing) "회선을 확인하고 있어요…" else "데이터를 끄지 않고 권한과 회선을 확인해요.") {
        diagnoseConnection()
    }
    automatic.setting("재연결 방식", if (r.line.id >= 0) r.line.label else "감지를 켜고 회선을 선택해요.",
        value = mode.label) { chooseMethod() }
    if (prefs.pendingRestore >= 0 && !live.cycling) {
        automatic.setting(when {
            prefs.flightPending -> "비행기 모드 해제·수신 확인 필요"
            prefs.radioPending -> "회선 복구 확인 필요"
            else -> "데이터 켜짐 확인 필요"
        },
            if (repairing) "무선 전원과 재등록을 확인하고 있어요." else "확인할 때까지 재연결을 보류합니다.",
            tint = danger) { verifyRestore() }
    }
    val trial = mode.trial ?: Step.RADIO
    automatic.setting("${trial.label} 시험",
        when {
            live.cycling -> "재연결이 끝난 뒤 확인해 주세요."
            tested -> "망 재등록을 확인했어요. 자동 허용 전 각 SIM의 전화 수신도 확인하세요."
            flight -> "LTE·NSA에서 약 3초간 켰다 꺼요. 모든 SIM의 전화·문자·데이터가 끊겨요."
            else -> "LTE·NSA에서 이 SIM의 전화·문자·데이터가 잠시 끊겨요."
        }, value = when {
            tested -> "확인됨"
            mode.optionalTrial -> "선택"
            mode.trial != null -> "시험 필요"
            else -> "수동"
        }) { reconnect(trial) }
    if (mode != ReconnectMode.DATA || tested) {
        automatic.label(when {
            plan == null -> "SIM 구성을 확인할 수 없어 ${trial.label} 시험을 보류해요."
            flight -> "모든 SIM에 적용 · 활성 ${plan.slots.size}개 회선의 망 등록을 확인해요. 해제가 안 되면 빠른 설정에서 직접 꺼 주세요."
            plan.peers.isEmpty() -> "활성 SIM 한 개를 확인했어요. SIM 구성이 바뀌면 다시 허용하세요."
            else -> "보조 SIM 보호 켜짐 · 다른 SIM의 등록 상태를 함께 확인해요. 수신 유지는 보장되지 않아요."
        }, 13, muted, top = 6)
    }
    automatic.setting("VPN 사용 중 재연결 허용",
        "모바일 데이터에 연결된 VPN에서 허용해요. Wi-Fi에서는 계속 보류합니다.", prefs.allowVpn) {
        if (prefs.allowVpn) {
            prefs.allowVpn = false
            changed()
        } else dialog("VPN 사용 중에도 허용할까요?",
            "재연결 중에는 VPN도 잠시 끊길 수 있습니다. VPN 설정은 바꾸지 않아요.\n\n자동 재연결을 켠 회선에도 적용합니다. VPN 아래 연결 경로를 알 수 없으면 수동 확인만 가능해요. Wi-Fi·통화·로밍 중에는 시도하지 않습니다.", "허용") {
            prefs.allowVpn = true
            changed()
        }
    }
    automatic.divider(0)
    val enabled = prefs.autoId >= 0
    automatic.setting("자동 재연결", when {
        enabled && r.line.id == prefs.autoId && mode.trial != null && !prefs.approved(plan, mode) ->
            "구성이 달라 보류 중이에요. 껐다가 ${mode.label}을 다시 허용하세요."
        enabled && r.line.id == prefs.autoId && flight -> "${prefs.autoLabel} 기준 · 모든 SIM이 끊겨요."
        enabled && r.line.id == prefs.autoId && mode == ReconnectMode.STAGED ->
            "${prefs.autoLabel} · 데이터 재연결 후 필요하면 무선 재시작"
        enabled -> "허용 회선  ${prefs.autoLabel}"
        mode == ReconnectMode.RADIO && !tested -> "무선 재시작 시험이 필요해요. 데이터만 자동 허용할 수도 있어요."
        flight -> "SA 이탈 후 휴대폰 전체의 비행기 모드를 켰다 꺼요."
        mode == ReconnectMode.STAGED -> "데이터 재연결 90초 뒤에도 LTE·NSA면 무선 재시작을 예고해요."
        mode == ReconnectMode.RADIO -> "SA에서 이탈한 뒤 무선 전원을 재시작해요."
        else -> "SA에서 이탈한 뒤 데이터를 한 번 껐다 켜요."
    }, enabled) {
        if (enabled) { prefs.setAuto(Line.NONE); changed() }
        else requestAuto(r.line.id)
    }
    val budget = prefs.limit()
    val repeating = prefs.repeatEnabled(prefs.autoId)
    if (enabled) {
        automatic.setting("SA 복귀까지 반복", if (repeating)
            "90초 뒤에도 LTE·NSA면 간격과 하루 한도 안에서 다시 예고해요."
        else "지금은 한 번 이탈할 때 한 차례만 시도해요.", repeating) {
            changeRepeat()
        }
    }
    automatic.setting("자동 재연결 간격", "수동 포함 마지막 시도부터 다음 예고까지의 최소 시간이에요.",
        value = "${budget.intervalMinutes}분") { editLimit(AutoLimit.INTERVAL) }
    automatic.setting("하루 최대 횟수", budget.usage,
        value = "${budget.dailyCap}회") { editLimit(AutoLimit.DAILY) }
    if (enabled) {
        automatic.setting("처음부터 NSA·LTE여도 시도", "이 감지 세션에서 SA를 본 적이 없어도 시도해요.", prefs.includeInitial) {
            if (prefs.includeInitial) {
                prefs.includeInitial = false
                changed()
            } else confirmInitial()
        }
    }
    automatic.label("기본 데이터 SIM과 실제 회선이 같을 때만 시도합니다. Wi-Fi, 통화, 로밍 중에는 보류해요. 15초 전 알림에서 취소할 수 있어요.", 13, muted, top = 8)
    val bands = left.card()
    bands.label("주파수 밴드", 17, ink, 700)
    val level = prefs.recording
    bands.setting("밴드 기록", "LTE·5G 밴드와 변경 시각을 기록해요. 끄면 셀과 위치 기록도 멈춰요.", prefs.bands) {
        toggleRecording(Recording.BANDS)
    }
    bands.setting("접속 셀·채널 기록", "주 접속 셀의 코드와 채널 번호를 기록해요. 끄면 위치 기록도 멈춰요.",
        level >= Recording.CELLS) { toggleRecording(Recording.CELLS) }
    bands.setting("지도용 위치 기록", "첫 관측과 신호 변화 때 휴대폰 위치와 당시 기지국 추정 결과를 저장해요.",
        level >= Recording.PLACES) { toggleRecording(Recording.PLACES) }
    bands.setting("이동 중 신호 측정", "신호 세기와 5G 품질을 저장해요. 최근 30일의 이동·전환 기록으로 기지국 위치를 추정해요.",
        level == Recording.SURVEY) { toggleRecording(Recording.SURVEY) }
    if (level >= Recording.PLACES && live.bandSession) {
        bands.label(locationStatus(live), 13, accent, 600, 5)
    }
    if (prefs.bands && !live.bandSession) {
        val message = when {
            !preciseGranted() -> "정확한 위치 권한을 허용해 주세요."
            !locationEnabled() -> "휴대폰 위치 기능을 켜 주세요."
            else -> "실시간 감지를 켜고 앱을 열어 주세요."
        }
        bands.setting("밴드 기록 재개", message) { resumeBands() }
    }
    val manual = left.card()
    manual.label("연결 설정 바로가기", 17, ink, 700)
    manual.setting("모바일 데이터", "데이터를 껐다가 다시 켜 보세요.") { open(internetSettings()) }
    manual.setting("비행기 모드", "두 SIM과 통화가 모두 끊길 수 있어요.") {
        open(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS))
    }
    val info = right.card()
    info.label("측정과 개인정보", 17, ink, 700)
    info.label("안드로이드의 데이터 망 유형으로 SA를 판정해요. 5G 아이콘만으로는 보조 셀 연결, 슬라이싱이나 부스터 적용 여부를 확인할 수 없어요.", 14, muted, top = 11)
    info.label("기록은 기기에 30일 보관해요. 접속 셀의 원래 ID는 저장하지 않아요. 지도용 위치 기록을 켜면 좌표를 저장하고, 지도를 열면 OpenStreetMap에 IP 주소와 지도 영역이 전달돼요. 전파누리에는 직접 조회할 때만 승인키와 검색 조건을 보내요.", 14, muted, top = 10)
    info.label("기지국은 기기 안에서 대조해요. OpenCellID 직접 조회를 선택하고 확인하면 현재 셀의 망·통신사·TAC·ID와 본인 API 키가 한 번 전송돼요.", 14, muted, top = 8)
    info.setting("셀·위치 기록 삭제", "신호 측정, 5G 셀 묶음, 기지국 추정과 추가한 무선국도 지워요. 밴드와 모드 통계는 유지해요.", tint = danger) { eraseRecords(true) }
    info.setting("통계 및 기록 삭제", tint = danger) {
        eraseRecords(false)
    }
}

fun locationStatus(state: Live) = when {
    !state.locationActive -> "위치 공급자를 확인할 수 없어요."
    !state.locationReady -> "정확도 100m 이내의 위치를 기다리고 있어요."
    else -> "지도용 위치 기록 중"
}
