package kr.sacheck.android

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

fun MainActivity.diagnoseConnection() {
    if (diagnosing || repairing) return
    val state = live
    val r = state.reading
    val link = shizukuState()
    val plan = if (r.line.id >= 0) simPlan(r.line.id) else null
    val mode = prefs.method(r.line.id)
    val flight = mode == ReconnectMode.FLIGHT
    val trial = mode.trial ?: Step.RADIO
    fun report(status: String, openManager: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val detail = buildString {
            append("Shizuku  ·  ${link.label}\n")
            val budget = prefs.limit()
            append("자동 재연결  ·  간격 ${budget.intervalMinutes}분 · 하루 최대 ${budget.dailyCap}회\n")
            append("${budget.usage}\n")
            if (state.running) {
                append("${r.line.label}  ·  ${r.mode.mark}\n${r.route.label}\n")
                append("재연결 방식  ·  ${prefs.method(r.line.id).label}\n")
                append("활성 SIM  ·  ${plan?.slots?.size?.let { "${it}개" } ?: "확인 불가"}\n")
                append("${trial.label} 시험  ·  ${if (prefs.tested(plan, flight)) "망 재등록 확인" else "미확인"}\n")
                if (flight) append("비행기 모드는 모든 SIM의 통신에 영향을 줍니다.\n")
                r.band.label?.let { append("접속 셀 밴드  ·  $it\n") }
                if (r.mode.fallback) {
                    append(if (r.band.nrSecondary) "NR 보조 셀이 보고됐어요. SA 가능 여부는 알 수 없어요.\n"
                        else "현재 LTE 기반이에요. 주변 SA 접속 가능 여부는 알 수 없어요.\n")
                }
                if (r.route.vpn) append("VPN 중 재연결  ·  ${if (prefs.allowVpn) "허용" else "꺼짐"}\n")
                append("\n")
                val block = if (state.observing) "이전 시도 결과 확인 중" else
                    r.manualBlock ?: prefs.limit().blocked(System.currentTimeMillis(), false)
                if (block != null) append("수동  ·  $block\n")
                if (prefs.autoId == r.line.id && r.line.id >= 0) {
                    val reason = when {
                        r.block != null -> r.block
                        state.cycling -> "재연결 중이에요."
                        state.countdownEnd != null -> "재연결 예고 중이에요."
                        state.waitingSecond -> "데이터 재연결 뒤 90초간 SA 관측 중이에요. 이후 2단계가 예고될 수 있어요."
                        state.observing -> "이전 재연결 결과를 확인하고 있어요."
                        prefs.flightPending -> "비행기 모드 해제와 모든 SIM 수신을 확인하세요."
                        prefs.radioPending -> "회선 복구를 확인하세요."
                        prefs.pendingRestore >= 0 -> "데이터 켜짐을 확인하세요."
                        mode.trial != null && !prefs.approved(plan, mode) ->
                            "현재 SIM 구성에서 ${mode.label} 자동 사용을 다시 허용하세요."
                        link != LinkState.READY -> "Shizuku를 확인하세요."
                        !alerts.canWarn() -> "재연결 안내 알림을 켜 주세요."
                        state.dismissed || prefs.onHold(r.line.id) -> "이번 시도는 끝났어요. SA에 돌아올 때까지 다시 시도하지 않아요."
                        !state.leftSa && !prefs.includeInitial -> "SA 이탈을 기다리고 있어요."
                        else -> prefs.limit().blocked(System.currentTimeMillis(), true)
                            ?: "안전 조건이 ${prefs.waitMinutes}분간 유지되면 재연결을 예고해요."
                    }
                    append("자동  ·  $reason\n")
                } else if (mode.optionalTrial) {
                    append("자동  ·  꺼짐. ${mode.label}을 그대로 허용할 수 있어요. 시험은 선택이에요.\n")
                } else if (mode.trial != null && !prefs.tested(plan, flight)) {
                    append("자동  ·  ${trial.label} 시험 후 허용하세요. 데이터만 허용할 수도 있어요.\n")
                } else if (r.mode.fallback) append("자동  ·  이 회선에서 꺼져 있어요.\n")
            }
            append("\n$status\n\n진단 중에는 데이터 설정이나 무선 전원을 바꾸지 않아요.")
        }
        val message = AlertDialog.Builder(this).setTitle("재연결 진단").setMessage(detail)
            .setPositiveButton("닫기", null)
        if (openManager) message.setNeutralButton("Shizuku 열기") { _, _ -> openShizukuManager() }
        message.show()
    }
    when {
        link != LinkState.READY -> report("Shizuku를 실행한 뒤 앱으로 돌아와 권한을 허용하세요. 이미 거절했다면 Shizuku의 인증된 앱 관리에서 확인하세요.", true)
        !state.running || r.line.id < 0 -> report("먼저 실시간 감지를 시작하고 데이터 SIM이 잡힐 때까지 기다려 주세요.")
        state.cycling || state.countdownEnd != null -> report("재연결이나 예고가 끝난 뒤 다시 확인하세요.")
        else -> {
            val permission = runCatching {
                Shizuku.checkRemotePermission(Manifest.permission.MODIFY_PHONE_STATE)
            }.getOrNull()
            if (permission != PackageManager.PERMISSION_GRANTED) {
                report(if (permission == null) "Shizuku의 실행 권한을 확인하지 못했어요. 앱 인증 상태를 확인하세요."
                    else "이 기기의 Shizuku 실행 계정에 전화 상태 변경 권한이 없어요. 데이터 설정을 이용하세요.", true)
                return
            }
            diagnosing = true
            render()
            ShizukuLink(applicationContext, r.line.id, stillAllowed = {
                !isDestroyed && !isFinishing && live.running && live.reading.line.id == r.line.id
            }, inspectOnly = true, plan = plan, flight = flight) { code ->
                diagnosing = false
                if (isFinishing || isDestroyed) return@ShizukuLink
                render()
                if (!hasWindowFocus()) return@ShizukuLink
                val status = when {
                    live.reading.line.id != r.line.id || live.reading.route != r.route ->
                        "진단 중 회선 또는 연결 경로가 바뀌었어요. 다시 확인하세요."
                    flight && plan == null -> "활성 SIM 구성을 확인할 수 없어요."
                    flight && code == CycleResult.OK -> "비행기 모드 꺼짐과 각 SIM의 망 등록을 확인했어요. 전환 가능 여부는 수동 시험으로 확인하세요."
                    flight -> CycleResult.message(code)
                    code == CycleResult.OK && plan != null ->
                        "Shizuku 권한, 회선별 제어 기능과 망 등록을 읽었어요. 실제 제어 가능 여부는 LTE·NSA일 때 수동 시험으로 확인하세요."
                    code == CycleResult.OK -> "데이터 SIM을 읽었어요. 무선 재시작은 SIM 구성을 확인할 수 있을 때 시험하세요."
                    code == CycleResult.RADIO_UNSUPPORTED -> CycleResult.message(code)
                    code == CycleResult.RADIO_BLOCKED -> "회선별 무선 상태를 확인할 수 없어요. 기본 데이터 SIM, 모든 SIM의 망 등록과 통화 상태를 확인하세요."
                    code == CycleResult.BLOCKED -> "기본 SIM, 활성 데이터 SIM과 모바일 데이터 켜짐을 확인해 주세요."
                    code == CycleResult.UNSUPPORTED -> CycleResult.message(code)
                    else -> "Shizuku에서 전화 서비스에 접근하지 못했어요. 앱 권한과 실행 상태를 확인하세요."
                }
                report(status, code == CycleResult.UNAVAILABLE)
            }.start()
        }
    }
}
