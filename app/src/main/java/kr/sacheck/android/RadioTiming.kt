package kr.sacheck.android

import java.util.Locale

/** Clocks on both sides of the binder use elapsedRealtime. Never persist the time
 * since boot, the binder arguments, or the SIM id in the timing payload. */
internal data class RadioTimes(val request: Long, val detached: Long, val online: Long) {
    fun validAt(now: Long) = request >= 0 && detached in request..online &&
        online <= now && online - request <= MAX_CYCLE_MS
}

private const val MAX_CYCLE_MS = 90_000L

internal enum class PeerData(val wire: String, val label: String) {
    CONNECTED("C", "연결됨"), DISCONNECTED("D", "연결 끊김"), OTHER("O", "전환·일시 중지")
}

internal data class PeerReading(val slot: Int, val sinceRequest: Long, val state: PeerData) {
    val label get() = "보조 SIM ${slot + 1}  ·  요청 ${radioSeconds(sinceRequest)} 후 데이터 ${state.label}"
}

/** The TelephonyCallback may skip either edge, especially while switching SIMs.
 * If so, do not substitute the operation's total duration for a data outage. */
internal class RadioContinuity(private val target: Int, peers: List<SimSlot> = emptyList()) {
    private var down: Long? = null
    private var up: Long? = null
    private var ambiguous = false
    private val readings = peers.filter { it.valid && it.id != target }.associateWith { mutableListOf<Pair<Long, PeerData?>>() }

    // Binder supplies the OFF interval only after restoration. Keep a bounded, transient
    // list so that a later reading cannot be mistaken for the peer state during OFF.
    @Synchronized fun peer(sim: SimSlot, state: PeerData?, at: Long) {
        val list = readings[sim] ?: return
        if (list.size < 100 && at >= 0) list.add(at to state)
    }

    fun observe(id: Int, connected: Boolean, at: Long) {
        if (id != target) return
        if (connected) {
            if (down != null && up == null) up = at
        } else {
            if (up != null) ambiguous = true
            if (down == null) down = at
        }
    }

    @Synchronized fun measured(times: RadioTimes, now: Long): RadioTiming? {
        if (!times.validAt(now)) return null
        val start = down?.takeIf { !ambiguous && it in times.request..times.detached }
        val end = up
        val gap = if (start != null && end != null && end in times.detached..now &&
            end > start && end - start <= MAX_CYCLE_MS) end - start else null
        val before = start?.takeIf { end == null || gap != null }?.minus(times.request)
        val peers = readings.mapNotNull { (sim, samples) ->
            // Direct state reads can briefly trail a callback. Only report two
            // consecutive matching samples within the measured OFF interval.
            val last = samples.indexOfLast { it.first in times.request..times.detached }
            if (last < 1) return@mapNotNull null
            val (at, state) = samples[last]
            val (previous, prior) = samples[last - 1]
            if (state == null || state != prior || previous < times.request || at - previous !in 500L..1750L)
                return@mapNotNull null
            PeerReading(sim.slot, at - times.request, state)
        }
        return RadioTiming(times.detached - times.request, times.online - times.detached, gap, before, peers)
    }
}

internal data class RadioTiming(
    val offMs: Long, val reconnectMs: Long, val gapMs: Long?,
    val requestToDownMs: Long? = null, val peers: List<PeerReading> = emptyList()
) {
    val totalMs get() = offMs + reconnectMs
    val nearTenSeconds get() = offMs in 9_000..11_000
    val downToOffMs get() = requestToDownMs?.let { offMs - it }
    val offToUpMs get() = downToOffMs?.let { gapMs?.minus(it) }
    val summary get() = "꺼짐 확인 ${radioSeconds(offMs)} · 이후 복구 ${radioSeconds(reconnectMs)}"
    val gapLabel get() = gapMs?.let { "데이터 연결 공백 약 ${radioSeconds(it)}" } ?: "데이터 연결 공백 미측정"
    val diagnosis get() = when {
        offMs >= 5_000 && offMs >= reconnectMs * 1.5 ->
            if ((downToOffMs ?: 0) >= offMs * .6) "데이터가 끊긴 뒤 전원 꺼짐 확인까지 오래 걸렸어요."
            else if ((requestToDownMs ?: 0) >= offMs * .6) "데이터 끊김 알림을 받기까지 오래 걸렸어요."
            else "무선 전원 꺼짐을 확인하는 구간이 길었어요."
        reconnectMs >= 5_000 && reconnectMs >= offMs * 1.5 -> "전원이 꺼진 뒤 데이터 복구까지 오래 걸렸어요."
        else -> "두 구간의 시간을 비교해 보세요."
    }
    val breakdown get() = buildList {
        requestToDownMs?.let { add("요청 → 데이터 끊김 알림" to it) }
        downToOffMs?.let { add("끊김 알림 → 꺼짐 확인" to it) }
        offToUpMs?.let { add("꺼짐 확인 → 복구 알림" to it) }
    }
    val explanation get() = buildString {
        if (requestToDownMs == null) append("끊김 시점을 확인하지 못해 꺼짐 전 구간을 나눌 수 없어요. ")
        else if (gapMs == null) append("복구 알림이 없어 전체 공백은 계산하지 않았어요. ")
        if (nearTenSeconds) append("약 10초가 걸려도 Android가 무엇을 기다렸는지는 알 수 없어요. ")
        if (peers.isNotEmpty()) append("보조 SIM은 꺼짐 확인 전 두 번 연속 관측한 상태예요. 지연 원인은 알 수 없어요. ")
        append("시스템 확인과 알림 수신 시각은 다를 수 있어요.")
    }

    // Both formats use only relative durations and optional slot numbers. No subscriber IDs.
    fun encode(): String {
        val core = "$offMs|$reconnectMs|${gapMs ?: ""}"
        if (requestToDownMs == null && peers.isEmpty()) return "radio1|$core"
        val samples = peers.joinToString(",") { "${it.slot}:${it.sinceRequest}:${it.state.wire}" }
        return "radio2|$core|${requestToDownMs ?: ""}|$samples"
    }
    companion object {
        fun decode(value: String): RadioTiming? {
            if (value.length > 128) return null
            val fields = value.split('|')
            val extended = fields.size == 6 && fields[0] == "radio2"
            if (!extended && (fields.size != 4 || fields[0] != "radio1" || value.length > 40)) return null
            val off = fields[1].toLongOrNull()?.takeIf { it in 0..MAX_CYCLE_MS } ?: return null
            val on = fields[2].toLongOrNull()?.takeIf { it in 0..(MAX_CYCLE_MS - off) } ?: return null
            val gap = if (fields[3].isEmpty()) null else
                fields[3].toLongOrNull()?.takeIf { it in 1..MAX_CYCLE_MS } ?: return null
            if (!extended) return RadioTiming(off, on, gap)
            val before = if (fields[4].isEmpty()) null else
                fields[4].toLongOrNull()?.takeIf { it in 0..off } ?: return null
            if (gap != null && (before == null || gap < off - before)) return null
            val peers = if (fields[5].isEmpty()) emptyList() else fields[5].split(',').map { token ->
                val parts = token.split(':')
                if (parts.size != 3) return null
                val slot = parts[0].toIntOrNull()?.takeIf { it in 0..7 } ?: return null
                val at = parts[1].toLongOrNull()?.takeIf { it in 0..off } ?: return null
                val state = PeerData.entries.firstOrNull { it.wire == parts[2] } ?: return null
                PeerReading(slot, at, state)
            }
            if (peers.size > 7 || peers.distinctBy { it.slot }.size != peers.size ||
                before == null && peers.isEmpty()) return null
            return RadioTiming(off, on, gap, before, peers)
        }
    }
}

internal fun radioSeconds(ms: Long): String =
    if (ms in 1..99) "0.1초 미만" else String.format(Locale.KOREA, "%.1f초", ms / 1000.0)

internal fun Event.withRadioTiming(timing: RadioTiming?): Event =
    if (timing == null) this else copy(note = note + "\n" + timing.encode())

internal val Event.radioTiming: RadioTiming?
    get() = when (type) {
        EventType.RADIO_TOGGLED, EventType.RADIO_PEER_LOSS, EventType.FAILED ->
            RadioTiming.decode(note.substringAfterLast('\n', ""))
        else -> null
    }
