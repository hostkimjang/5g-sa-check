package kr.sacheck.android

import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.widget.LinearLayout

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
    monitor.setting("대기 시간", "알림과 자동 재연결에 적용합니다.", value = "${prefs.waitMinutes}분") {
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
    automatic.label("데이터 재연결", 18, ink, 700)
    automatic.setting("Shizuku", "재연결할 때만 필요한 선택 기능입니다.", value = link.label) {
        linkShizuku()
    }
    automatic.setting("재연결 진단", if (diagnosing) "회선을 확인하고 있어요…" else "데이터를 끄지 않고 권한과 회선을 확인해요.") {
        diagnoseConnection()
    }
    automatic.setting("VPN 사용 중 재연결 허용",
        "모바일 데이터에 연결된 VPN에서 허용해요. Wi-Fi에서는 계속 보류합니다.", prefs.allowVpn) {
        if (prefs.allowVpn) {
            prefs.allowVpn = false
            changed()
        } else dialog("VPN 사용 중에도 허용할까요?",
            "모바일 데이터를 껐다 켤 때 VPN 연결도 잠시 끊길 수 있습니다. VPN 설정은 바꾸지 않아요.\n\n자동 재연결을 켠 회선에도 적용합니다. VPN 아래 연결 경로를 알 수 없으면 수동 확인만 가능해요. Wi-Fi·통화·로밍 중에는 시도하지 않습니다.", "허용") {
            prefs.allowVpn = true
            changed()
        }
    }
    automatic.divider(0)
    val enabled = prefs.autoId >= 0
    automatic.setting("자동 재연결", if (enabled) "허용 회선  ${prefs.autoLabel}" else
        "SA에서 이탈한 뒤 데이터를 한 번 껐다 켜요.", enabled) {
        when {
            enabled -> { prefs.setAuto(Line.NONE); changed() }
            !live.running || r.line.id < 0 -> toast("실시간 감지를 켜고 데이터 SIM을 확인하세요.")
            prefs.pendingRestore >= 0 -> verifyRestore()
            link != LinkState.READY -> dialog("Shizuku 연결이 필요해요",
                "Shizuku를 실행하고 이 앱에 권한을 허용하세요. 재부팅 뒤에는 Shizuku를 다시 시작해야 할 수 있어요.",
                "Shizuku 연결") { linkShizuku() }
            !alerts.canWarn() -> dialog("재연결 예고 알림이 필요해요", "‘SA 복귀 및 재연결 안내’ 알림을 켜 주세요.", "알림 설정") {
                open(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, Alerts.ALERT))
            }
            SubscriptionManager.getDefaultDataSubscriptionId() != r.line.id ->
                toast("기본 SIM과 실제 데이터 SIM이 같을 때만 설정할 수 있어요.")
            else -> dialog("${r.line.label}에서 자동 재연결",
                "SA를 벗어나 NSA·LTE가 ${prefs.waitMinutes}분 이상 지속되면 15초 전에 알리고 데이터를 껐다 켭니다.\n\n게임, 다운로드, 핫스팟 연결이 끊길 수 있습니다. 진행 중인 작업이 중요할 때는 꺼 두세요. SA 복귀는 보장되지 않습니다.\n\n이탈당 한 번, 30분 간격으로 하루 최대 3회 시도합니다. 통화 중이거나 데이터 SIM이 달라지면 시도하지 않습니다.",
                "이 회선만 허용") {
                if (live.reading.line.id == r.line.id && shizukuState() == LinkState.READY) {
                    prefs.setAuto(r.line)
                    changed()
                } else toast("회선이나 권한이 바뀌었어요. 다시 확인하세요.")
            }
        }
    }
    if (enabled) {
        automatic.setting("처음부터 NSA·LTE여도 시도", "이 감지 세션에서 SA를 본 적이 없어도 시도해요.", prefs.includeInitial) {
            if (prefs.includeInitial) {
                prefs.includeInitial = false
                changed()
            } else dialog("시작부터 NSA·LTE인 경우도 포함",
                "SA가 지원되지 않는 장소에서도 데이터가 끊길 수 있습니다. SA에 돌아오기 전에는 자동으로 반복하지 않습니다.", "포함") {
                prefs.includeInitial = true
                changed()
            }
        }
    }
    automatic.label("기본 데이터 SIM과 실제 회선이 같을 때만 시도합니다. Wi-Fi, 통화, 로밍 중에는 보류해요. 15초 전 알림에서 취소할 수 있어요.", 13, muted, top = 8)
    if (prefs.pendingRestore >= 0) {
        automatic.setting("데이터 켜짐 확인 필요", "확인할 때까지 재연결을 보류합니다.", tint = danger) { verifyRestore() }
    }
    val bands = left.card()
    bands.label("주파수 밴드", 17, ink, 700)
    bands.setting("밴드 기록", "LTE와 5G의 밴드 번호, 변경 시각을 기록해요. 정확한 위치 권한이 필요합니다.", prefs.bands) { toggleBands() }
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
    info.label("통신사 5G 표시는 실제 5G 보조 연결과 다를 수 있어요. 이 앱은 SA 등록을 확인하며, 슬라이싱이나 부스터 적용 여부는 알 수 없습니다.", 14, muted, top = 11)
    info.label("회선별 모드, 선택한 밴드 기록과 변경 시각을 최근 30일 범위로 기기에 보관합니다. 전화번호, 좌표와 기지국 ID는 저장하지 않아요.", 14, muted, top = 10)
    info.setting("통계 및 기록 삭제", tint = danger) {
        dialog("모든 회선 기록을 삭제할까요?", "통계와 최근 기록은 복구할 수 없습니다. 재연결 안전 한도와 설정은 유지합니다.", "삭제") {
            journal.clear { toast(if (it) "기록을 삭제했어요." else "삭제하지 못했어요.") }
        }
    }
}
