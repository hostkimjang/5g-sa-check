package kr.sacheck.android

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class StatisticsTest {
    @Test fun recentPreviewAndPagesStayBoundedWithoutTruncatingCounters() {
        val stats = Stats(0, MINUTE, 1)
        repeat(100) {
            stats.add(Record(Line(2, "SIM 2"), 55_000L - it, Event(EventType.MANUAL, Mode.LTE)))
            stats.add(Record(Line(1, "SIM 1"), 54_000L - it, Event(EventType.LOSS, Mode.NSA)))
            stats.add(Record(Line(1, "SIM 1"), 53_000L - it, Event(EventType.AUTO, Mode.NSA)))
        }
        assertEquals(100, stats.auto)
        assertEquals(100, stats.losses)
        assertEquals(0, stats.manual)
        assertEquals(40, stats.recent.size)
        assertEquals(5, stats.recent.take(HISTORY_PREVIEW).size)
        val pages = stats.recent.historyPages()
        assertEquals(listOf(10, 10, 10, 10), pages.map { it.size })
        assertEquals((0..39).map { 53_000L - it }, pages.flatten().map { it.at })
        stats.recent.clear()
        assertEquals(40, pages.flatten().size)
        assertTrue(stats.recent.historyPages().isEmpty())
    }

    @Test fun bandHistoryOnlyAddsAnotherPageWhenNeeded() {
        val stats = Stats(0, MINUTE, null)
        for (i in 1..41) {
            stats.add(Record(Line(7, "SIM 1"), 50_000L - i,
                Event(EventType.BAND_CHANGE, Mode.SA, note = "B3 → n78")))
            val pages = stats.bandHistory.historyPages()
            assertEquals(i, stats.bandChanges)
            assertEquals((i.coerceAtMost(40) + 9) / 10, pages.size)
            assertEquals(stats.bandHistory, pages.flatten())
        }
    }

    @Test fun statsDistinguishTwoStageRadioDataFlightAndLegacyReturnsPerSim() {
        val stats = Stats(0, MINUTE, 1)
        fun record(type: EventType, note: String = "", sim: Int = 1) {
            stats.add(Record(Line(sim, "SIM $sim"), 200, Event(type, Mode.SA, note = note)))
        }
        record(EventType.AUTO, Step.DATA.name)
        record(EventType.STILL_LOW)
        record(EventType.AUTO, Step.SECOND.name)
        record(EventType.RADIO_SA, "자동")
        record(EventType.RADIO_SA, "수동", 2)
        record(EventType.MANUAL, Step.RADIO.name)
        record(EventType.RADIO_PEER_LOSS)
        record(EventType.MANUAL) // v1.1 data-only attempt
        record(EventType.RECOVERED)
        record(EventType.RADIO_INTERRUPTED)
        record(EventType.AIRPLANE_SA)
        record(EventType.BACK)
        record(EventType.BACK, UNASSISTED)
        record(EventType.BACK, UNASSISTED, 2)
        assertEquals(2, stats.auto)
        assertEquals(2, stats.manual)
        assertEquals(2, stats.radioAttempts)
        assertEquals(1, stats.afterRadio)
        assertEquals(1, stats.afterAirplane)
        assertEquals(1, stats.interrupted)
        assertEquals(1, stats.recovered)
        assertEquals(1, stats.stayed)
        assertEquals(1, stats.peerAlerts)
        assertEquals(1, stats.failed)
        assertEquals(2, stats.returns)
        assertEquals(1, stats.unassisted)
    }

    private val seoul = ZoneId.of("Asia/Seoul")
    private val midnight = Instant.parse("2026-12-21T15:00:00Z").toEpochMilli()
    private val a = Line(8, "SIM 1")
    private val b = Line(9, "SIM 2")

    @Test fun durationGroupsCoverEveryCountedModeExactlyOnce() {
        val mixed = Mode.entries.associateWith { (it.ordinal + 1) * MINUTE }
        assertEquals(Mode.entries.filter { it.counts }, Mode.entries.filter { it.group != null })
        assertEquals("LTE·NSA", Mode.LTE.statsLabel)
        assertEquals(Mode.LTE.group, Mode.NSA.group)
        assertEquals(Mode.LTE.statsColorMode, Mode.NSA.statsColorMode)
        for (mode in Mode.entries) {
            val one = mapOf(mode to MINUTE)
            assertEquals(listOfNotNull(mode.group), ConnectionGroup.entries.filter { it.duration(one) > 0L })
        }
        assertEquals(mixed.filterKeys { it.counts }.values.sum(), ConnectionGroup.entries.sumOf { it.duration(mixed) })
        assertEquals(0L, ConnectionGroup.LTE_NSA.duration(emptyMap()))
    }

    @Test fun oldLteAndNsaRowsAreCombinedPerDayWithoutLosingRawModes() {
        val s = Stats(midnight - 7 * MINUTE, midnight + 9 * MINUTE, a.id, seoul)
        fun span(mode: Mode, start: Int, end: Int, line: Line = a) =
            s.add(Segment(line, mode, midnight + start * MINUTE, midnight + end * MINUTE))
        span(Mode.AIRPLANE, 8, 9)
        span(Mode.OTHER, 7, 8)
        span(Mode.SA, 6, 7)
        span(Mode.LTE, 4, 6)
        span(Mode.NSA, -2, 4)
        span(Mode.LTE, -5, -2)
        // There is only one active data SIM at a time, including before the switch to SIM 1.
        span(Mode.NSA, -7, -5, b)
        assertEquals(5 * MINUTE, s.times[Mode.LTE])
        assertEquals(6 * MINUTE, s.times[Mode.NSA])
        assertEquals(listOf(5 * MINUTE, 6 * MINUTE), s.daily.values.map(ConnectionGroup.LTE_NSA::duration))
        assertEquals(11 * MINUTE, s.lteBased)
        assertEquals(11 * MINUTE, s.longestLow)
        assertEquals(13 * MINUTE, s.measured)
        assertEquals(MINUTE, s.excluded)
        assertEquals(0, s.losses)
        assertEquals(0, s.returns)
    }

    @Test fun todayIsLocalAndClipsEarlierIntervals() {
        assertEquals(midnight, dayStart(midnight + MINUTE, 1, seoul))
        assertEquals(midnight - 6L * 24 * 60 * MINUTE, dayStart(midnight + MINUTE, 7, seoul))
        val s = Stats(midnight, midnight + MINUTE, null, seoul)
        s.add(Segment(a, Mode.SA, midnight - MINUTE, midnight + 20_000))
        s.add(Segment(a, Mode.NSA, midnight + 20_000, midnight + 2 * MINUTE))
        s.add(Segment(a, Mode.LTE, midnight, midnight))
        assertEquals(MINUTE, s.measured)
        assertEquals(20_000L, s.times[Mode.SA])
        assertEquals(40_000L, s.times[Mode.NSA])
    }

    @Test fun stackedDailyColumnsSplitASingleIntervalAtMidnight() {
        val s = Stats(midnight - MINUTE, midnight + MINUTE, null, seoul)
        s.add(Segment(a, Mode.LTE, midnight - 8000, midnight + 32_000))
        assertEquals(40_000L, s.measured)
        assertEquals(listOf(8000L,32_000L), s.daily.values.map { it.getValue(Mode.LTE) })
    }

    @Test fun longestIncludesLiveStuckLteAndMergesCheckpointsAcrossNsa() {
        val s = Stats(midnight, midnight + 12 * MINUTE, null, seoul)
        s.add(Segment(a, Mode.LTE, midnight + 10 * MINUTE, midnight + 13 * MINUTE))
        s.add(Segment(a, Mode.LTE, midnight + 5 * MINUTE, midnight + 10 * MINUTE))
        s.add(Segment(a, Mode.NSA, midnight - MINUTE, midnight + 5 * MINUTE))
        assertEquals(12 * MINUTE, s.longestLow)
        assertNull(s.average)
    }

    @Test fun longestNeverJoinsDifferentSimsGapsOrDisabledData() {
        for (filter in listOf(null, a.id, b.id)) {
            val s = Stats(0, 20_000, filter, seoul)
            s.add(Segment(a, Mode.LTE, 17_000, 20_000))
            s.add(Segment(b, Mode.NSA, 13_000, 17_000))
            s.add(Segment(a, Mode.NSA, 10_000, 13_000))
            s.add(Segment(a, Mode.OFF, 9_000, 10_000))
            s.add(Segment(a, Mode.LTE, 6_000, 9_000))
            s.add(Segment(a, Mode.LTE, 2_000, 5_000))
            assertEquals(if (filter == a.id) 3000L else 4000L, s.longestLow)
        }
    }

    @Test fun offAndUnknownDoNotDiluteSaShareAndFilterKeepsOtherSimAvailable() {
        val s = Stats(0, 10_000, 8)
        s.add(Segment(a, Mode.SA, 0, 1000))
        s.add(Segment(a, Mode.OFF, 1000, 4000))
        s.add(Segment(a, Mode.UNKNOWN, 4000, 5500))
        s.add(Segment(b, Mode.LTE, 5500, 10_000))
        s.add(Record(b, 6000, Event(EventType.LOSS, Mode.LTE)))
        assertEquals(1000L, s.measured)
        assertEquals(4500L, s.excluded)
        assertEquals(2, s.lines.size)
        assertEquals(0, s.losses)
        assertNull(s.average)
    }

    @Test fun togglesAreNotRecoveriesAndHistoryLimitDoesNotChangeTotals() {
        val s = Stats(1, 9000, null)
        fun record(type: EventType, ms: Long = 0) = s.add(Record(a, 200, Event(type, Mode.SA, ms)))
        repeat(45) { record(EventType.LOSS); record(EventType.MODE) }
        record(EventType.AUTO)
        record(EventType.MANUAL)
        record(EventType.TOGGLED)
        assertEquals(0, s.recovered)
        record(EventType.RECOVERED)
        record(EventType.BACK, 1000)
        record(EventType.BACK, 3000)
        assertEquals(1, s.recovered)
        assertEquals(45, s.losses)
        assertEquals(40, s.recent.size)
        assertEquals(2000L, s.average)
        assertEquals(1, s.manual)
        assertEquals(1, s.auto)
    }

    @Test fun distinguishDataOnlyFlightAndLegacyResultsWithoutDoubleCounting() {
        val s = Stats(0, MINUTE, a.id, seoul)
        fun note(event: Event) = s.add(Record(a, 20_000, event))
        note(Event(EventType.INTERRUPTED, Mode.AIRPLANE))
        note(Event(EventType.AIRPLANE_SA, Mode.SA, 3500))
        val old = Event(EventType.RECOVERED, Mode.SA, 20_000)
        val adjusted = old.afterRecordedFlight()
        assertFalse(adjusted.description().contains("20초"))
        assertFalse(adjusted.description().contains("1초 미만"))
        assertTrue(Event(EventType.AIRPLANE_SA, Mode.SA, 890).description().contains("1초 미만"))
        assertTrue(Event(EventType.RECOVERED, Mode.SA, 1000).description().endsWith("1초"))
        note(adjusted)
        assertEquals(0, s.recovered)
        assertEquals(2, s.interrupted)
        assertEquals(2, s.afterAirplane)
        note(old)
        assertEquals(1, s.recovered)
        note(Event(EventType.STILL_LOW, Mode.LTE).afterRecordedFlight())
        assertEquals(0, s.stayed)
        assertEquals(3, s.interrupted)
    }

    @Test fun emptyAndCrossBoundaryEventsAreNotAddedTwice() {
        val s = Stats(1000, 5000, null)
        s.add(Record(a, 999, Event(EventType.AUTO, Mode.LTE)))
        s.add(Record(a, 5001, Event(EventType.AUTO, Mode.LTE)))
        assertTrue(s.recent.isEmpty())
        assertEquals(0, s.auto)
        assertEquals("0초", formatDuration(-100))
        assertEquals("1분 3초", formatDuration(63_000))
        assertEquals("2시간 5분", formatDuration(125 * MINUTE))
    }
}
