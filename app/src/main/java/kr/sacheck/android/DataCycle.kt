package kr.sacheck.android

/** A narrow contract, always bound to the same subscription for the whole operation. */
interface DataSwitch {
    fun ready(): Boolean
    fun set(enabled: Boolean)
    fun await(enabled: Boolean): Boolean
    fun pause()
}

object CycleResult {
    const val OK = 0
    const val BLOCKED = 1
    const val REJECTED = 2
    const val VERIFY_DATA = 3
    const val UNAVAILABLE = 4
    const val UNSUPPORTED = 5
    const val VERIFY_RADIO = 6
    const val RADIO_BLOCKED = 7
    const val RADIO_REJECTED = 8
    const val PEER_CHANGED = 9
    const val RADIO_UNSUPPORTED = 10
    const val FLIGHT_BLOCKED = 11
    const val FLIGHT_REJECTED = 12
    const val VERIFY_FLIGHT = 13
    const val VERIFY_LINES = 14
    const val FLIGHT_UNSUPPORTED = 15
    const val PLAN_CHANGED = 16
    const val CALL_CHANGED = 17
    const val LINE_UNCONFIRMED = 18

    fun message(code: Int): String = when (code) {
        OK -> "데이터를 다시 켰어요. 90초간 SA 확인 중입니다."
        UNSUPPORTED -> "이 기기에서 전화 서비스를 열 수 없어요. 데이터 설정을 이용하세요."
        BLOCKED -> "회선 또는 통화 상태가 바뀌어 취소했어요."
        REJECTED -> "기기에서 데이터 변경을 허용하지 않았어요."
        VERIFY_DATA -> "데이터가 켜졌는지 확인하지 못했어요. 지금 데이터 설정을 확인하세요."
        VERIFY_RADIO -> "회선 복구를 확인하지 못했어요. 원래 SIM의 무선 전원과 망 등록을 확인하세요."
        RADIO_BLOCKED -> "회선 구성, 망 등록이나 통화 상태가 바뀌어 무선 재시작을 보류했어요."
        RADIO_REJECTED -> "망 등록 해제를 확인하지 못했어요. 회선은 다시 연결돼 있습니다."
        PEER_CHANGED -> "재시작 중 보조 SIM의 수신이나 통화 대기 상태를 계속 확인할 수 없었어요. 두 SIM을 확인하세요."
        PLAN_CHANGED -> "재연결 뒤 SIM 구성이나 데이터 회선이 달라졌어요. SIM 관리자를 확인하세요."
        CALL_CHANGED -> "재연결 뒤 데이터 SIM이 통화 대기 상태가 아니에요."
        LINE_UNCONFIRMED -> "재연결 뒤 원래 데이터 회선과 SIM 상태를 확인하지 못했어요. 재연결 진단을 확인하세요."
        RADIO_UNSUPPORTED -> "이 기기에서는 회선별 무선 제어를 확인할 수 없어요. 데이터 재연결을 이용하세요."
        FLIGHT_BLOCKED -> "비행기 모드를 바꾸지 않았어요. 모든 SIM의 등록·통화 상태와 기본 데이터 회선을 확인하세요."
        FLIGHT_REJECTED -> "비행기 모드가 켜진 것을 확인하지 못했어요. 현재는 꺼져 있어요."
        VERIFY_FLIGHT -> "비행기 모드 해제를 확인할 수 없어요. 빠른 설정에서 끄고 모든 SIM을 확인하세요."
        VERIFY_LINES -> "비행기 모드는 꺼졌지만 모든 SIM의 망 등록을 확인하지 못했어요. 각 회선의 수신을 확인하세요."
        FLIGHT_UNSUPPORTED -> "이 기기에서 비행기 모드 제어를 확인할 수 없어요. 데이터 재연결을 이용하세요."
        else -> "Shizuku 실행 상태와 권한을 확인하세요."
    }
}

/** A failed/late acknowledgement of OFF still requires restoring the original ON setting. */
fun cycleOnce(port: DataSwitch): Int {
    if (!runCatching { port.ready() }.getOrDefault(false)) return CycleResult.BLOCKED
    var offObserved: Boolean
    var onObserved = false
    try {
        port.set(false)
        offObserved = port.await(false)
        if (offObserved) port.pause()
    } catch (_: Exception) {
        offObserved = false
    } finally {
        for (attempt in 1..3) {
            try {
                port.set(true)
                onObserved = port.await(true)
                if (onObserved) break
            } catch (_: Exception) {
                // A denied write can leave data on. Check before declaring an outage.
                onObserved = runCatching { port.await(true) }.getOrDefault(false)
                if (onObserved) break
            }
        }
    }
    return when {
        !onObserved -> CycleResult.VERIFY_DATA
        !offObserved -> CycleResult.REJECTED
        else -> CycleResult.OK
    }
}
