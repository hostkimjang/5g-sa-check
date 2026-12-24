package kr.sacheck.android

enum class ReconnectMode(val label: String) {
    DATA("데이터 재연결"), RADIO("무선 재시작"), STAGED("단계별 재연결"), FLIGHT("비행기 모드");

    val first get() = when (this) {
        RADIO -> Step.RADIO
        FLIGHT -> Step.FLIGHT
        DATA, STAGED -> Step.DATA
    }
    val trial get() = when (this) {
        DATA -> null
        FLIGHT -> Step.FLIGHT
        RADIO, STAGED -> Step.RADIO
    }
    val optionalTrial get() = this == STAGED || this == FLIGHT
}

enum class Step(val label: String) {
    DATA("데이터 재연결"), RADIO("무선 재시작"), SECOND("2단계 무선 재시작"), FLIGHT("비행기 모드");
    val radio get() = this == RADIO || this == SECOND
    val needsPlan get() = radio || this == FLIGHT
}

data class SimSlot(val id: Int, val slot: Int) {
    val valid get() = id > 0 && id < Int.MAX_VALUE && slot >= 0 && slot < 8
}

/** Keep the original subscription/slot pair even if Android moves data to a different SIM. */
@ConsistentCopyVisibility
data class SimPlan private constructor(val target: SimSlot, val peers: List<SimSlot>) {
    val slots get() = listOf(target) + peers
    val encoded get() = slots.flatMap { listOf(it.id, it.slot) }.toIntArray()
    val key get() = encoded.joinToString(",")

    companion object {
        fun create(id: Int, slots: List<SimSlot>): SimPlan? {
            if (slots.isEmpty() || slots.any { !it.valid } ||
                slots.distinctBy { it.slot }.size != slots.size ||
                slots.distinctBy { it.id }.size != slots.size) return null
            val selected = slots.singleOrNull { it.id == id } ?: return null
            return SimPlan(selected, slots.filterNot { it == selected }.sortedBy { it.slot })
        }

        fun decode(id: Int, values: IntArray): SimPlan? {
            if (values.size !in 2..16 || values.size % 2 != 0) return null
            return create(id, values.toList().chunked(2).map { SimSlot(it[0], it[1]) })
        }
    }
}

/** Only step two of this exact request may bypass the configured interval, never the daily cap. */
data class FollowUp(val plan: SimPlan, val route: Route, val reservedAt: Long) {
    fun permitted(current: Reading, activePlan: SimPlan?, method: ReconnectMode,
                  autoId: Int, verified: Boolean, budget: Limit): Boolean =
        blocked(current, activePlan, method, autoId, verified, budget) == null

    /** Only the passive observation can survive a missing route. The warning, binder and
     * switch all require the original transport and strictly positive safety checks. */
    fun blocked(current: Reading, activePlan: SimPlan?, method: ReconnectMode,
                autoId: Int, verified: Boolean, budget: Limit, observing: Boolean = false): String? {
        val original = plan.target.id
        when {
            current.line.id != original || activePlan != plan -> return "데이터 회선이나 SIM 구성이 바뀌었어요."
            method != ReconnectMode.STAGED || autoId != original || !verified ->
                return "단계별 재연결 허용 상태가 바뀌었어요."
            budget.lastTry != reservedAt -> return "다른 재연결 시도가 있었어요."
            budget.remainingToday == 0 -> return "오늘 자동 재연결 한도를 모두 썼어요."
            route != Route.MOBILE && route != Route.VPN_MOBILE -> return "원래 모바일 경로를 확인할 수 없어요."
        }
        val recoveringRoute = current.route == route || current.route == Route.NONE ||
            route == Route.VPN_MOBILE && (current.route == Route.VPN_UNKNOWN || current.route == Route.MOBILE)
        if (observing && recoveringRoute && (current.mode == Mode.UNKNOWN && current.awaitingData ||
                current.mode.fallback && (current.awaitingData || current.block == null))) return null
        if (current.mode == Mode.UNKNOWN) return current.block ?: current.mode.label
        if (!current.mode.fallback) return current.mode.label
        current.block?.let { return it }
        return if (current.route != route) "연결 경로가 ${route.label}에서 ${current.route.label}(으)로 바뀌었어요." else null
    }
}

/** Waiting is deliberately distinct from permission to start the second countdown. */
internal sealed interface SecondStep {
    data object Wait : SecondStep
    data object Warn : SecondStep
    data class Cancel(val reason: String) : SecondStep
}

internal fun FallbackTracker.reviewSecond(now: Long, events: List<Event>, warning: Boolean,
                                         blocker: (observing: Boolean) -> String?): SecondStep {
    val observing = remainingObservation(now) != null
    blocker(observing && !warning)?.let { return SecondStep.Cancel(it) }
    return when {
        observing || warning -> SecondStep.Wait
        events.none { it.type == EventType.STILL_LOW } ->
            SecondStep.Cancel("1단계 후 SA 확인 결과가 불확실해요.")
        remainingSafeWait(now, COUNTDOWN)?.let { it <= 0 } != true ->
            SecondStep.Cancel("원래 모바일 경로와 보호 조건이 15초 동안 유지되지 않았어요.")
        else -> SecondStep.Warn
    }
}

/** A write is always bound to one immutable target. No global or peer power API is exposed. */
interface RadioSwitch {
    fun ready(): Boolean
    fun peersReady(): Boolean
    fun targetOff(): Boolean
    fun targetOnline(): Boolean
    fun turnOff(): Boolean
    fun turnOn()
    fun pause(ms: Long)
    fun elapsed(): Long
    /** Read-only confirmation after the target is already online. */
    fun registration(): RadioRegistration
}

enum class RadioRegistration {
    READY, ACTIVE_PENDING, PLAN_CHANGED, PEER_LOST, DATA_LOST, BUSY, UNAVAILABLE
}

// The modem may acknowledge the request before starting a graceful detach. AOSP waits
// up to ten seconds just for data teardown. Observe actual power and registration too.
private const val OFF_WAIT = 20_000L
private const val ON_WAIT = 12_000L
private const val OFF_POLL = 100L

private inline fun RadioSwitch.waitFor(timeout: Long, poll: Long = 250, condition: () -> Boolean): Boolean {
    val start = elapsed()
    while (true) {
        if (condition()) return true
        val remaining = timeout - (elapsed() - start)
        if (remaining <= 0) return false
        pause(minOf(remaining, poll))
    }
}

/** The active-data ID may still be invalid just after DATA_CONNECTED. Only that
 * missing ID gets a short read-only recheck. A different SIM or peer loss is final. */
private fun RadioSwitch.verifyRegistration(): Int {
    val start = elapsed()
    while (true) {
        when (runCatching { registration() }.getOrDefault(RadioRegistration.UNAVAILABLE)) {
            RadioRegistration.READY -> return CycleResult.OK
            RadioRegistration.PLAN_CHANGED -> return CycleResult.PLAN_CHANGED
            RadioRegistration.PEER_LOST -> return CycleResult.PEER_CHANGED
            RadioRegistration.DATA_LOST -> return CycleResult.VERIFY_RADIO
            RadioRegistration.BUSY -> return CycleResult.CALL_CHANGED
            RadioRegistration.UNAVAILABLE -> return CycleResult.LINE_UNCONFIRMED
            RadioRegistration.ACTIVE_PENDING -> {
                if (elapsed() - start >= 2_000L) return CycleResult.LINE_UNCONFIRMED
                pause(200)
            }
        }
    }
}

/** An ON-only repair is also usable after an app crash. A failed OFF acknowledgement is
 * ambiguous, so restore even if the binder died or the target never reported POWER_OFF. */
fun restoreRadio(port: RadioSwitch): Boolean =
    restoreRadio(port, attempts = 3, settle = false) {}

private fun restoreRadio(port: RadioSwitch, attempts: Int, settle: Boolean, observe: () -> Unit): Boolean {
    repeat(attempts) {
        runCatching { port.turnOn() }
        val online = runCatching {
            val earliest = port.elapsed() + if (settle) 2500 else 0
            port.waitFor(ON_WAIT) {
                observe()
                port.elapsed() >= earliest && runCatching { port.targetOnline() }.getOrDefault(false)
            }
        }.getOrDefault(false)
        if (online) return true
    }
    return false
}

internal fun restartRadio(port: RadioSwitch, timed: (RadioTimes) -> Unit = {}): Int {
    if (!runCatching { port.peersReady() && port.ready() }.getOrDefault(false)) {
        return CycleResult.RADIO_BLOCKED
    }
    var peersOk = true
    fun checkPeers() {
        if (!runCatching { port.peersReady() }.getOrDefault(false)) peersOk = false
    }
    var restored: Boolean
    var detached = false
    var accepted = false
    var earlyRestore = false
    val requested = port.elapsed()
    var offAt = 0L
    try {
        accepted = runCatching { port.turnOff() }.getOrDefault(false)
        port.waitFor(OFF_WAIT, OFF_POLL) {
            checkPeers()
            detached = runCatching { port.targetOff() }.getOrDefault(false)
            if (detached) offAt = port.elapsed()
            if (!peersOk && !detached && !earlyRestore) {
                // ON can be a no-op while a delayed OFF is still pending. Request
                // recovery immediately but keep watching for a late detach.
                earlyRestore = true
                runCatching { port.turnOn() }
            }
            detached
        }
    } catch (_: Exception) {
        detached = false
    } finally {
        // No dwell, IPC back to the UI or further polling between detachment
        // and the ON-only restoration path. Its slot/airplane checks still apply.
        restored = restoreRadio(port, if (earlyRestore) 2 else 3, !detached, ::checkPeers)
    }
    if (!restored) return CycleResult.VERIFY_RADIO
    val onlineAt = port.elapsed()
    checkPeers()
    val result = when {
        !peersOk -> CycleResult.PEER_CHANGED
        !accepted || !detached -> CycleResult.RADIO_REJECTED
        else -> port.verifyRegistration()
    }
    // Reporting is best effort. It must never delay a power write or change its result.
    if (detached) runCatching { timed(RadioTimes(requested, offAt, onlineAt)) }
    return result
}
