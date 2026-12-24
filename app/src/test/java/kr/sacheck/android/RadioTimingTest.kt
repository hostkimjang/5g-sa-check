package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test

class RadioTimingTest {
    private val times = RadioTimes(5_000, 15_000, 19_500)
    private val timing = RadioTiming(10_000, 4_500, 12_000)

    @Test fun modemWaitDoesNotBecomeAMadeUpOutage() {
        val sample = RadioContinuity(7)
        val unknown = timing.copy(gapMs = null)
        assertEquals(unknown, sample.measured(times, 20_000))
        sample.observe(7, false, 7_000)
        sample.observe(8, true, 15_001)
        assertEquals(unknown, sample.measured(times, 20_000))
        sample.observe(7, false, 13_000)
        sample.observe(7, true, 19_000)
        sample.observe(7, true, 19_100)
        assertEquals(timing, sample.measured(times, 20_000))
        sample.observe(7, false, 19_200)
        assertEquals(unknown, sample.measured(times, 20_000))
    }

    @Test fun staleOrReorderedTimestampsAreExcluded() {
        val sample = RadioContinuity(7)
        sample.observe(7, false, 4_000)
        sample.observe(7, true, 17_000)
        assertNull(sample.measured(times, 20_000)?.gapMs)
        assertNull(sample.measured(times, 19_000))
        assertNull(sample.measured(times.copy(request = 15_001), 20_000))
        assertNull(sample.measured(times.copy(detached = 19_800), 20_000))
        assertNull(sample.measured(times.copy(online = 100_000), 120_000))
        assertNull(sample.measured(times.copy(request = -1), 20_000))
    }

    @Test fun historyStoresOnlyDurationsAndKeepsLegacyMessages() {
        val event = Event(EventType.RADIO_TOGGLED, Mode.LTE, 16_500, "완료")
        val result = event.withRadioTiming(timing)
        assertEquals("완료\nradio1|10000|4500|12000", result.note)
        assertEquals(timing, result.radioTiming)
        assertTrue(result.description().contains("14.5초"))
        assertTrue(event.description().contains("16초"))
        assertNull(event.radioTiming)
        assertEquals(timing.copy(gapMs = null), event.withRadioTiming(timing.copy(gapMs = null)).radioTiming)
        for (kind in listOf(EventType.FAILED, EventType.RADIO_PEER_LOSS)) {
            val warning = event.copy(type = kind, note = "보호 중지").withRadioTiming(timing)
            assertEquals(timing, warning.radioTiming)
            assertEquals("보호 중지", warning.description())
        }
        for (bad in listOf("", "radio1|3|5", "radio1|-3|5|", "radio1|30000|70000|",
                "radio1|3|5|0", "radio1|3|5|abc", "radio2|3|5|1", "radio1|3|5|1|2")) {
            assertNull(RadioTiming.decode(bad))
        }
    }

    @Test fun averageUsesOnlyObservedGapsInTheSelectedPeriodAndLine() {
        val stats = Stats(1000, 5000, 7)
        fun add(id: Int, at: Long, value: RadioTiming?) = stats.add(
            Record(Line(id, "SIM"), at, Event(EventType.RADIO_TOGGLED, Mode.LTE).withRadioTiming(value)))
        add(7, 6000, timing)
        add(8, 4900, timing)
        add(7, 4800, null)
        add(7, 4700, timing.copy(gapMs = null))
        assertNull(stats.meanRadioGap)
        assertEquals(4700L, stats.latestRadio?.at)
        add(7, 4600, timing)
        add(7, 4500, timing.copy(gapMs = 8000))
        assertEquals(2, stats.gapCount)
        assertEquals(10_000L, stats.meanRadioGap)
    }
}
