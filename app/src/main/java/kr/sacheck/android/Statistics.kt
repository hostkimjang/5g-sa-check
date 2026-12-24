package kr.sacheck.android

import java.time.Instant
import java.time.ZoneId

fun dayStart(now: Long, days: Int, zone: ZoneId = ZoneId.systemDefault()): Long =
    Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays((days - 1).toLong())
        .atStartOfDay(zone).toInstant().toEpochMilli()

data class Segment(val line: Line, val mode: Mode, val start: Long, val end: Long, val band: String? = null)
data class Record(val line: Line, val at: Long, val event: Event, val located: Boolean = false)

const val HISTORY_LIMIT = 40
const val HISTORY_PREVIEW = 5
private const val HISTORY_PAGE_SIZE = 10

// Copy the currently filtered records once so incoming events cannot shift a page while it is open.
fun <T> List<T>.historyPages() = take(HISTORY_LIMIT).chunked(HISTORY_PAGE_SIZE)

/** Duration groups are independent of the carrier's 5G indicator. Keep raw modes in the journal. */
internal enum class ConnectionGroup(val title: String, val colorMode: Mode) {
    SA("SA", Mode.SA),
    LTE_NSA("LTE·NSA", Mode.LTE),
    OTHER("기타", Mode.OTHER);

    fun duration(times: Map<Mode, Long>): Long = when (this) {
        SA -> times[Mode.SA] ?: 0L
        LTE_NSA -> (times[Mode.LTE] ?: 0L) + (times[Mode.NSA] ?: 0L)
        OTHER -> times[Mode.OTHER] ?: 0L
    }
}

internal val Mode.group: ConnectionGroup? get() = when (this) {
    Mode.SA -> ConnectionGroup.SA
    Mode.LTE, Mode.NSA -> ConnectionGroup.LTE_NSA
    Mode.OTHER -> ConnectionGroup.OTHER
    else -> null
}

internal val Mode.statsLabel get() = group?.title ?: mark
internal val Mode.statsColorMode get() = group?.colorMode ?: this

class Stats(val from: Long, val to: Long, val filter: Int?, zone: ZoneId = ZoneId.systemDefault(),
            val timeline: Timeline? = null) {
    val daily = linkedMapOf<Long, MutableMap<Mode, Long>>()
    private val starts = mutableListOf<Long>()

    init {
        var day = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(to).atZone(zone).toLocalDate()
        while (day <= lastDay) {
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            daily[start] = mutableMapOf()
            starts.add(start)
            day = day.plusDays(1)
        }
    }
    val times = mutableMapOf<Mode, Long>()
    val recent = mutableListOf<Record>()
    val bandTimes = mutableMapOf<String, Long>()
    val dailyBands = mutableMapOf<Long, MutableMap<String, Long>>()
    val bandHistory = mutableListOf<Record>()
    var bandChanges = 0
        private set
    var bandCovered = 0L
        private set
    val lteBased get() = ConnectionGroup.LTE_NSA.duration(times)
    val bandEligible get() = (times[Mode.SA] ?: 0L) + lteBased
    val lines = linkedMapOf<Int, Line>()
    var losses = 0
    var returns = 0
    var returnMs = 0L
    var auto = 0
    var manual = 0
    var recovered = 0
    var unassisted = 0
    var radioAttempts = 0
    internal var latestRadio: Record? = null
        private set
    var gapCount = 0
        private set
    private var gapTotalMs = 0L
    var timedRestarts = 0
        private set
    var tenSecondRestarts = 0
        private set
    val meanRadioGap get() = if (gapCount > 0) gapTotalMs / gapCount else null
    var flightAttempts = 0
    var afterRadio = 0
    var peerAlerts = 0
    var interrupted = 0
    var afterAirplane = 0
    var failed = 0
    var stayed = 0
    var unverified = 0
    var longestLow = 0L
        private set
    private var lowStart = Long.MIN_VALUE
    private var lowLine = -1
    private var lowMs = 0L
    val measured get() = times.filterKeys { it.counts }.values.sum()
    val excluded get() = times.values.sum() - measured
    val average get() = if (returns > 0) returnMs / returns else null

    fun add(s: Segment) {
        val startAt = maxOf(s.start, from)
        val endAt = minOf(s.end, to)
        val duration = endAt - startAt
        if (duration <= 0) return
        if (s.line.id >= 0) lines.putIfAbsent(s.line.id, s.line)
        val included = filter == null || s.line.id == filter
        // Journal supplies live and stored spans newest first. Join only adjacent readings
        // on the same SIM, including NSA ↔ LTE handovers and the periodic DB checkpoints.
        if (included && s.mode.fallback) {
            lowMs = if (lowLine == s.line.id && endAt == lowStart) lowMs + duration else duration
            lowStart = startAt
            lowLine = s.line.id
            longestLow = maxOf(longestLow, lowMs)
        } else lowMs = 0
        if (!included) return
        timeline?.add(s)
        times[s.mode] = (times[s.mode] ?: 0) + duration
        if (s.mode.counts) {
            // Concurrent primary and secondary bands each get their observed time.
            // Count the wall-clock interval only once for coverage and mode percentages.
            val labels = s.band?.takeIf { s.mode != Mode.OTHER }?.split('+')
                ?.filter { it.isNotBlank() }?.distinct().orEmpty()
            if (labels.isNotEmpty()) bandCovered += duration
            fun addBands(bucket: MutableMap<String, Long>, dt: Long) {
                labels.forEach { bucket[it] = (bucket[it] ?: 0L) + dt }
            }
            addBands(bandTimes, duration)
            var end = to
            for (index in starts.indices.reversed()) {
                val start = starts[index]
                if (s.end > start) {
                    val dt = minOf(s.end, end) - maxOf(s.start, start, from)
                    val bucket = daily.getValue(start)
                    if (dt > 0) {
                        bucket[s.mode] = (bucket[s.mode] ?: 0) + dt
                        if (labels.isNotEmpty()) addBands(dailyBands.getOrPut(start) { mutableMapOf() }, dt)
                    }
                }
                if (s.start >= start) break
                end = start
            }
        }
    }

    // Records arrive newest first. Only the recent list is bounded, not the totals.
    fun add(r: Record) {
        if (r.at !in from..to) return
        if (r.line.id >= 0) lines.putIfAbsent(r.line.id, r.line)
        if (filter != null && r.line.id != filter) return
        if (recent.size < HISTORY_LIMIT && r.event.type != EventType.LOSS) recent.add(r)
        r.event.radioTiming?.let { timing ->
            if (latestRadio == null) latestRadio = r
            timedRestarts++
            if (timing.nearTenSeconds) tenSecondRestarts++
            timing.gapMs?.let { gap ->
                gapTotalMs += gap
                gapCount++
            }
        }
        when (r.event.type) {
            EventType.BAND_CHANGE -> {
                bandChanges++
                if (bandHistory.size < HISTORY_LIMIT) bandHistory.add(r)
            }
            EventType.LOSS -> losses++
            EventType.BACK -> {
                returns++
                returnMs += r.event.duration
                if (r.event.note == UNASSISTED) unassisted++
            }
            EventType.MANUAL, EventType.AUTO -> {
                if (r.event.type == EventType.AUTO) auto++ else manual++
                if (r.event.note == Step.RADIO.name || r.event.note == Step.SECOND.name) radioAttempts++
                if (r.event.note == Step.FLIGHT.name) flightAttempts++
            }
            EventType.FAILED -> failed++
            EventType.RECOVERED -> recovered++
            EventType.INTERRUPTED, EventType.RADIO_INTERRUPTED -> interrupted++
            EventType.RADIO_SA -> afterRadio++
            EventType.RADIO_PEER_LOSS -> { peerAlerts++; failed++ }
            EventType.AIRPLANE_SA -> {
                afterAirplane++
                if (r.event.duration < 0) interrupted++ // reclassified v1.1.0 result
            }
            EventType.STILL_LOW, EventType.RADIO_STILL_LOW, EventType.FLIGHT_STILL_LOW -> stayed++
            EventType.UNVERIFIED, EventType.RADIO_UNVERIFIED, EventType.FLIGHT_UNVERIFIED -> unverified++
            else -> Unit
        }
    }
}

fun Event.afterRecordedFlight(): Event = when (type) {
    EventType.RECOVERED -> copy(type = EventType.AIRPLANE_SA, duration = -1)
    EventType.STILL_LOW, EventType.UNVERIFIED -> copy(type = EventType.INTERRUPTED)
    else -> this
}

fun Event.description(): String = when (type) {
    EventType.BAND_CHANGE -> "밴드  $note"
    EventType.MODE -> when (mode) {
        Mode.SA -> "SA · 5G 단독 모드"
        Mode.NSA -> "${mode.statsLabel} · 5G 표시 있음"
        Mode.LTE -> "${mode.statsLabel} · 5G 표시 없음"
        else -> mode.label
    }
    EventType.LOSS -> "SA 이탈"
    EventType.BACK -> (if (note == UNASSISTED) "자연 복귀 추정" else "SA 복귀") + " · ${formatDuration(duration)} 소요"
    EventType.AUTO, EventType.MANUAL -> {
        val origin = if (type == EventType.AUTO) "자동" else "수동"
        val method = if (note == ReconnectMode.STAGED.name) "1단계 데이터 재연결"
            else Step.entries.firstOrNull { it.name == note }?.label ?: "데이터 재연결"
        "$origin $method 시도"
    }
    EventType.TOGGLED -> "데이터 다시 켬 · SA 확인 시작"
    EventType.FLIGHT_TOGGLED -> "비행기 모드 해제 · 모든 SIM 망 등록 확인"
    EventType.FLIGHT_STILL_LOW -> "비행기 모드 해제 90초 뒤에도 ${mode.mark}"
    EventType.FLIGHT_UNVERIFIED -> "비행기 모드 해제 뒤 SA 확인 불가"
    EventType.FAILED -> if (radioTiming != null) note.substringBefore('\n') else "재연결 실패 · $note"
    EventType.RECOVERED -> "${note.ifBlank { "데이터" }} 재연결 뒤 SA 관측 · ${observationDelay(duration)}"
    EventType.STILL_LOW -> "${note.ifBlank { "데이터" }} 재연결 90초 뒤에도 ${mode.mark}"
    EventType.INTERRUPTED -> "비행기 모드로 데이터 재연결 결과 확인 중단"
    EventType.AIRPLANE_SA -> "비행기 모드 해제 뒤 SA 관측" +
        if (duration < 0) "" else " · ${observationDelay(duration)}"
    EventType.UNVERIFIED -> "재연결 결과 확인 불가"
    EventType.SKIPPED -> "재연결 건너뜀"
    EventType.RADIO_TOGGLED -> radioTiming?.let { "무선 재등록 확인 · ${radioSeconds(it.totalMs)}" }
        ?: "무선 재시작 · 망 재등록 확인 · ${observationDelay(duration)}"
    EventType.RADIO_SA -> if (duration < 1000) "$note 무선 재시작 · 망 재등록 직후 SA 확인"
        else "$note 무선 재시작 · 재등록 ${formatDuration(duration)} 뒤 SA 확인"
    EventType.RADIO_STILL_LOW -> "$note 무선 재시작 · 재등록 90초 뒤에도 ${mode.mark}"
    EventType.RADIO_UNVERIFIED -> "무선 재시작 뒤 SA 확인 불가"
    EventType.RADIO_INTERRUPTED -> "비행기 모드로 무선 재시작 결과 확인 중단"
    EventType.RADIO_RESTORED -> "원래 회선의 무선 전원과 등록 확인"
    EventType.RADIO_PEER_LOSS -> if (radioTiming != null) note.substringBefore('\n')
        else "회선 구성 또는 보조 SIM 등록 변동 · 자동 재연결 중지"
    EventType.FOLLOW_UP_CANCELLED -> if (note.isBlank()) "조건이 바뀌어 2단계 무선 재시작 취소"
        else "2단계 무선 재시작 취소 · $note"
}

private fun observationDelay(ms: Long) = if (ms < 1000) "1초 미만" else formatDuration(ms)

fun formatDuration(ms: Long): String {
    val sec = ms.coerceAtLeast(0L) / 1000
    return when {
        sec >= 3600 -> "${sec / 3600}시간 ${sec / 60 % 60}분"
        sec >= 60 -> "${sec / 60}분 ${sec % 60}초"
        else -> "${sec}초"
    }
}
