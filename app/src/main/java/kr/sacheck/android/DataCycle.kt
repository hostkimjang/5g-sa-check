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

    fun message(code: Int): String = when (code) {
        OK -> "데이터를 다시 켰어요. 90초간 SA 확인 중입니다."
        UNSUPPORTED -> "이 기기에서 전화 서비스를 열 수 없어요. 데이터 설정을 이용하세요."
        BLOCKED -> "회선 또는 통화 상태가 바뀌어 취소했어요."
        REJECTED -> "기기에서 데이터 변경을 허용하지 않았어요."
        VERIFY_DATA -> "데이터가 켜졌는지 확인하지 못했어요. 지금 데이터 설정을 확인하세요."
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
