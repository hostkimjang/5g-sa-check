package kr.sacheck.android

import java.util.Locale

/** Clocks on both sides of the binder use elapsedRealtime. Never persist the time
 * since boot, the binder arguments, or the SIM id in the timing payload. */
internal data class RadioTimes(val request: Long, val detached: Long, val online: Long) {
    fun validAt(now: Long) = request >= 0 && detached in request..online &&
        online <= now && online - request <= MAX_CYCLE_MS
}

private const val MAX_CYCLE_MS = 90_000L

/** The TelephonyCallback may skip either edge, especially while switching SIMs.
 * If so, do not substitute the operation's total duration for a data outage. */
internal class RadioContinuity(private val target: Int) {
    private var down: Long? = null
    private var up: Long? = null
    private var ambiguous = false

    fun observe(id: Int, connected: Boolean, at: Long) {
        if (id != target) return
        if (connected) {
            if (down != null && up == null) up = at
        } else {
            if (up != null) ambiguous = true
            if (down == null) down = at
        }
    }

    fun measured(times: RadioTimes, now: Long): RadioTiming? {
        if (!times.validAt(now)) return null
        val start = down
        val end = up
        val gap = if (!ambiguous && start != null && end != null &&
            start in times.request..times.detached && end in times.detached..now &&
            end > start && end - start <= MAX_CYCLE_MS) end - start else null
        return RadioTiming(times.detached - times.request, times.online - times.detached, gap)
    }
}

internal data class RadioTiming(val offMs: Long, val reconnectMs: Long, val gapMs: Long?) {
    val totalMs get() = offMs + reconnectMs
    val summary get() = "꺼짐 확인 ${radioSeconds(offMs)} · 이후 복구 ${radioSeconds(reconnectMs)}"
    val gapLabel get() = gapMs?.let { "데이터 연결 공백 약 ${radioSeconds(it)}" } ?: "데이터 연결 공백 미측정"

    // v1 uses the existing event note. Legacy free-text notes have no timing payload.
    fun encode() = "radio1|$offMs|$reconnectMs|${gapMs ?: ""}"
    companion object {
        fun decode(value: String): RadioTiming? {
            if (!value.startsWith("radio1|") || value.length > 40) return null
            val fields = value.split('|')
            if (fields.size != 4) return null
            val off = fields[1].toLongOrNull()?.takeIf { it in 0..MAX_CYCLE_MS } ?: return null
            val on = fields[2].toLongOrNull()?.takeIf { it in 0..(MAX_CYCLE_MS - off) } ?: return null
            val gap = if (fields[3].isEmpty()) null else
                fields[3].toLongOrNull()?.takeIf { it in 1..MAX_CYCLE_MS } ?: return null
            return RadioTiming(off, on, gap)
        }
    }
}

internal fun radioSeconds(ms: Long): String =
    if (ms < 100) "0.1초 미만" else String.format(Locale.KOREA, "%.1f초", ms / 1000.0)

internal fun Event.withRadioTiming(timing: RadioTiming?): Event =
    if (timing == null) this else copy(note = note + "\n" + timing.encode())

internal val Event.radioTiming: RadioTiming?
    get() = when (type) {
        EventType.RADIO_TOGGLED, EventType.RADIO_PEER_LOSS, EventType.FAILED ->
            RadioTiming.decode(note.substringAfterLast('\n', ""))
        else -> null
    }
