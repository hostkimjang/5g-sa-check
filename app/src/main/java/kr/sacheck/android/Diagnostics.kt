package kr.sacheck.android

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

fun MainActivity.diagnoseConnection() {
    if (diagnosing) return
    val state = live
    val r = state.reading
    val link = shizukuState()
    fun report(status: String, openManager: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val detail = buildString {
            append("Shizuku  ·  ${link.label}\n")
            if (state.running) {
                append("${r.line.label}  ·  ${r.mode.mark}\n${r.route.label}\n")
                if (r.route.vpn) append("VPN 중 재연결  ·  ${if (prefs.allowVpn) "허용" else "꺼짐"}\n")
                append("\n")
                val block = r.manualBlock ?: prefs.limit().blocked(System.currentTimeMillis(), false)
                if (block != null) append("수동  ·  $block\n")
                if (prefs.autoId == r.line.id && r.line.id >= 0) {
                    val pause = r.block ?: if (prefs.onHold(r.line.id)) "SA 복귀 대기 중"
                        else prefs.limit().blocked(System.currentTimeMillis(), true)
                    if (pause != null) append("자동  ·  $pause\n")
                }
            }
            append("\n$status\n\n진단 중에는 모바일 데이터 설정을 바꾸지 않습니다.")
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
            }, inspectOnly = true) { code ->
                diagnosing = false
                if (isFinishing || isDestroyed) return@ShizukuLink
                render()
                if (!hasWindowFocus()) return@ShizukuLink
                val status = when {
                    live.reading.line.id != r.line.id || live.reading.route != r.route ->
                        "진단 중 회선 또는 연결 경로가 바뀌었어요. 다시 확인하세요."
                    code == CycleResult.OK ->
                        "Shizuku 호출과 전화 상태 변경 권한을 확인했고 데이터 SIM을 읽었어요. 실제 데이터 전환과 SA 복귀는 별도로 확인해야 해요."
                    code == CycleResult.BLOCKED -> "기본 SIM, 활성 데이터 SIM과 모바일 데이터 켜짐을 확인해 주세요."
                    code == CycleResult.UNSUPPORTED -> CycleResult.message(code)
                    else -> "Shizuku에서 전화 서비스에 접근하지 못했어요. 앱 권한과 실행 상태를 확인하세요."
                }
                report(status, code == CycleResult.UNAVAILABLE)
            }.start()
        }
    }
}
