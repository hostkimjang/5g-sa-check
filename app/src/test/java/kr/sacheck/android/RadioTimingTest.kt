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
        val partial = requireNotNull(sample.measured(times, 20_000))
        assertEquals(unknown.copy(requestToDownMs = 2000), partial)
        assertEquals(8000L, partial.downToOffMs)
        assertNull(partial.gapMs)
        assertNull(partial.offToUpMs)
        assertEquals(partial, RadioTiming.decode(partial.encode()))
        sample.observe(7, false, 13_000)
        sample.observe(7, true, 19_000)
        sample.observe(7, true, 19_100)
        assertEquals(timing.copy(requestToDownMs = 2000), sample.measured(times, 20_000))
        sample.observe(7, false, 19_200)
        assertEquals(unknown, sample.measured(times, 20_000))
    }

    @Test fun onlyBoundPeerSamplesInsideRequestToOffAreReportedWithoutSubscriptionIds() {
        val peer = SimSlot(17531, 1)
        val probe = RadioContinuity(725, listOf(peer))
        probe.observe(725, false, 5200)
        probe.observe(725, true, 18000)
        probe.peer(peer, PeerData.CONNECTED, 4900)
        probe.peer(peer.copy(id = 1234), PeerData.OTHER, 5300)
        probe.peer(peer.copy(slot = 3), PeerData.OTHER, 5500)
        assertTrue(probe.measured(times, 20000)!!.peers.isEmpty())
        probe.peer(peer, PeerData.DISCONNECTED, 7300)
        probe.peer(peer, PeerData.CONNECTED, 13400)
        assertTrue(probe.measured(times, 20000)!!.peers.isEmpty())
        probe.peer(peer, PeerData.CONNECTED, 14400)
        probe.peer(peer, PeerData.DISCONNECTED, 18200)
        val data = requireNotNull(probe.measured(times, 20000))
        assertEquals(200L, data.requestToDownMs)
        assertEquals(9800L, data.downToOffMs)
        assertEquals(3000L, data.offToUpMs)
        assertEquals(4500L, data.reconnectMs)
        assertEquals(listOf(PeerReading(1, 9400, PeerData.CONNECTED)), data.peers)
        assertTrue(data.diagnosis.contains("끊긴 뒤"))
        assertTrue(data.explanation.contains("약 10초"))
        assertEquals("radio2|10000|4500|12800|200|1:9400:C", data.encode())
        assertEquals(data, RadioTiming.decode(data.encode()))
        assertEquals(3, data.breakdown.size)
    }

    @Test fun noEdgesAndReorderedCallbacksCannotFillInMissingData() {
        val peer = SimSlot(10, 0)
        val probe = RadioContinuity(8, listOf(peer))
        probe.peer(peer, PeerData.DISCONNECTED, 5010)
        probe.peer(peer, PeerData.DISCONNECTED, 6010)
        val noEdges = requireNotNull(probe.measured(times, 20000))
        assertNull(noEdges.gapMs)
        assertTrue(noEdges.breakdown.isEmpty())
        assertEquals(noEdges, RadioTiming.decode(noEdges.encode()))
        probe.observe(8, false, 6000)
        probe.observe(8, true, 7000)
        assertEquals(noEdges, probe.measured(times, 20000))
        probe.peer(peer, null, 7010)
        assertTrue(probe.measured(times, 20000)!!.peers.isEmpty())
        probe.peer(peer, PeerData.CONNECTED, 8010)
        probe.peer(peer, PeerData.DISCONNECTED, 9010)
        assertTrue(probe.measured(times, 20000)!!.peers.isEmpty())
        probe.peer(peer, PeerData.DISCONNECTED, 12000)
        assertTrue(probe.measured(times, 20000)!!.peers.isEmpty())
        assertTrue(RadioTiming(550, 8100, null).diagnosis.contains("복구까지"))
        assertTrue(RadioTiming(10000, 2900, null, 9000).diagnosis.contains("알림을 받기"))
        assertTrue(timing.breakdown.isEmpty())
        for (s in listOf("radio2|9000|1000|500|10|", "radio2|9000|1000||9001|",
                "radio2|9000|1000|||8:10:D", "radio2|9000|1000|||1:9001:O",
                "radio2|9000|1000|||1:11:C,1:5:D", "radio2|9000|1000|||1:10:Z",
                "radio2|9000|1000|10000||1:10:D", "radio2|9000|1000|||")) assertNull(RadioTiming.decode(s))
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
        assertEquals(3, stats.timedRestarts)
        assertEquals(3, stats.tenSecondRestarts)
        for (off in listOf(8999L, 9000L, 11000L, 11001L)) {
            add(7, 4100, RadioTiming(off, 2500, null))
        }
        assertEquals(7, stats.timedRestarts)
        assertEquals(5, stats.tenSecondRestarts)
        assertEquals(2, stats.gapCount)
    }
}
