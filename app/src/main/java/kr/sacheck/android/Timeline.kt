package kr.sacheck.android

import java.time.Instant
import java.time.ZoneId

data class ObservationMark(val at: Long, val lineId: Int, val signal: Signal,
                           val placed: Boolean, val transition: Boolean)

// Keep excluded states distinct even though none of them have a duration group.
private fun Mode.sameLane(other: Mode) = this == other || (fallback && other.fallback)

/** One local day, newest first. The 5G display alone never starts a new LTE·NSA run. */
class Timeline(private val from: Long, private val to: Long, day: Long?, private val zone: ZoneId) {
    private var selected = day?.takeIf { it in from..to }
    private val today = dayStart(to, 1, zone)
    val start get() = selected ?: today
    private var exclusiveEnd = boundary(start)
    val end get() = minOf(to, exclusiveEnd - 1)
    private fun boundary(start: Long) = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        .plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    private val entries = mutableListOf<Segment>()
    val runs: List<Segment> get() = entries
    var truncated = false
        private set
    val recent = mutableListOf<Observation>()
    val marks = mutableListOf<ObservationMark>()
    var cellChanges = 0
    var channelChanges = 0
    var observed = 0
    var placed = 0

    fun add(span: Segment) {
        if (span.start >= to || span.end <= from || span.start >= span.end) return
        if (selected == null) {
            selected = dayStart(minOf(to, span.end) - 1, 1, zone)
            exclusiveEnd = boundary(start)
        }
        val a = maxOf(start, span.start, from)
        val b = minOf(exclusiveEnd, span.end, to)
        if (a >= b) return
        val next = entries.lastOrNull()
        if (next != null && next.line == span.line && next.mode.sameLane(span.mode) &&
            next.band == span.band && next.start == b) {
            entries[entries.lastIndex] = next.copy(start = a)
        } else if (entries.size < 2880) entries.add(span.copy(start = a, end = b))
        else truncated = true
    }

    fun at(time: Long): Int = entries.indexOfFirst { time >= it.start && time < it.end }

    /** Never jump to a different SIM or use a future fix for an earlier interval. */
    fun markAt(time: Long): ObservationMark? {
        val span = entries.getOrNull(at(time)) ?: return null
        return marks.firstOrNull { it.at in span.start..time && it.lineId == span.line.id &&
            it.signal.mode.sameLane(span.mode) && it.signal.band == span.band }
    }

    fun add(observation: Observation) {
        observed++
        if (observation.cellChanged) cellChanges++
        if (observation.channelChanged) channelChanges++
        if (observation.point != null) placed++
        if (marks.size < 2880) marks.add(ObservationMark(observation.at, observation.line.id,
            observation.signal, observation.point != null, observation.cellChanged || observation.channelChanged))
        if (recent.size < HISTORY_LIMIT) recent.add(observation)
    }
}
