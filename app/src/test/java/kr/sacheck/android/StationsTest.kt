package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class StationsTest {
    private val tags = CellAliases(ByteArray(32) { it.toByte() })
    private val cell = requireNotNull(tags.label(Rat.NR, "450", "08", 1234567))
    private val phone = Position(37.57, 126.98, 6, 0)
    private val record = Observation(Line(2, "SIM 2 · KT"), 500L, Signal(Mode.SA, "n78", cell, 637000), null, phone)
    private val near = Station(37_570_201, 126_980_000, 2, "공원", SiteSource.PARK)

    @Test fun onlyFullLocalCodeMatchesAndNoPermitOrOperatorNumberSurvives() {
        val file = "lat,lon,service,operator,frequency_hz,mcc,mnc,cell_id\n" +
            "37.5754,126.982,5G,KT,3555000000,450,08,1234567\n" +
            "37.5711,126.982,5G,KT,3555000000,450,08,1234568"
        val loaded = readStations(file, tags)
        assertEquals(2, loaded.size)
        assertFalse(loaded[0].toString().contains("1234567"))
        assertEquals(cell, loaded.first().cell)
        assertEquals(2, readStations(file.replace("5G", "NR"), tags).size)
        val layer = matchStations(record, null, sequenceOf(near) + loaded)
        assertEquals(2, layer.total)
        assertTrue(layer.nearby[0].sameCode && layer.nearby[0].sameFrequency && layer.nearby[0].sameOperator)
        assertFalse(layer.nearby[1].sameCode)
        assertEquals(0, matchStations(record.copy(signal = record.signal.copy(cell = cell.take(8))),
            null, loaded.asSequence()).total)
        assertEquals(0, matchStations(record, null, readStations(file, CellAliases(ByteArray(32))).asSequence()).total)
    }

    @Test fun nsaSelectsOnlyLteIgnoringTheSecondaryAndRejectsContradictions() {
        val data = sequenceOf(near, near.copy(mask = 1, latE6 = 37_570_011, operator = Operator.SK),
            near.copy(mask = 1, latE6 = 37_571_010, operator = Operator.KT, frequencyHz = 1842500000),
            near.copy(mask = 3, latE6 = 37_751_000))
        val nsa = record.copy(signal = Signal(Mode.NSA, "B3+n78", "ABC", 1575))
        val station = matchStations(nsa, null, data).nearby.single()
        assertEquals(1, station.station.mask)
        assertTrue(station.sameFrequency && station.sameOperator)
        assertFalse(station.sameCode)
        assertEquals(0, matchStations(nsa.copy(signal = nsa.signal.copy(mode = Mode.UNKNOWN)), null, data).total)
        assertFalse(matchStations(record, null, data).nearby.single().sameFrequency)
    }

    @Test fun estimatesChangeRankingButHaveNoInfluenceOnCellIdentity() {
        val far = near.copy(latE6 = 37_581_201)
        val finish = far.point.project()
        val hint = Candidate(finish, 150, 31_000_000.0, 8, nr = true)
        val data = sequenceOf(near, far, far.copy(source = SiteSource.PIN))
        val layer = matchStations(record, hint, data)
        assertEquals(2, layer.total)
        assertTrue(layer.nearby.first().inside)
        assertEquals(0, layer.nearby.first().centerDistance)
        assertFalse(layer.nearby.any { it.sameCode })
        assertEquals(near, matchStations(record, null, data).nearby.first().station)
        assertEquals(0, matchStations(record.copy(point = phone.copy(lat = 36.5)), null, data).total)
    }

    @Test fun inputIsBoundedAndInvalidRowsAreRejectedAsAWhole() {
        val first = "\uFEFFlat,lon,service\r\n37.57,126.98,LTE\r\n"
        assertEquals(1, readStations(first, null).size)
        for (text in listOf(first + "126,37,4G", first + "NaN,127,5G", first + "37.5,126.9,2G",
            first + "37.5,126.9,4G,unused", "lat,lon,service,cell_id\n37.5,126.9,5G,23341",
            "lat,lon,service,mcc,mnc,cell_id\n37.5,126.9,5G,450,08,68719476736",
            "lat,lon,service,operator\n37.5,126.9,5G,typo", "lat,lon,service,lon\n37.5,126.9,5G,126.9"))
            assertThrows(StationInputError::class.java) { readStations(text, tags) }
        assertThrows(StationInputError::class.java) { ByteArrayInputStream(ByteArray(129)).stationText(128) }
        val many = (0..49).map { near.copy(latE6 = near.latE6 + it * 22) }
        val layer = matchStations(record, null, many.asSequence())
        assertEquals(50, layer.total)
        assertEquals(MAX_NEARBY, layer.nearby.size)
        assertTrue(layer.nearby.zipWithNext().all { (a,b) -> a.distance <= b.distance })
    }

    @Test fun mapProjectionRoundTripsPinsInKorea() {
        val click = phone.project().coordinates()
        assertEquals(phone.lat, click.lat, 1e-7)
        assertEquals(phone.lon, click.lon, 1e-7)
        assertEquals(Station.park("37570201\t126980000\t2\t공원"), near)
        val samples = listOf(phone.project(), near.point.project())
        assertEquals(16, MapFrame.fit(samples, 1.0, 1.0).zoom)
        assertEquals(18, MapFrame.fit(samples, 1.0, 1.0, MapFrame.MAX_ZOOM).zoom)
        assertThrows(IllegalArgumentException::class.java) { Station.park("126980000\t37570201\t1\t공원") }
    }

    @Test fun pickerUsesOneNewestVisitPerSimRatFullCellCodeAndChannel() {
        val other = record.signal.copy(cell = cell.take(8) + "FAFA")
        val lte = record.signal.copy(mode = Mode.LTE, band = "B3", channel = 1575)
        val visits = listOf(record, record.copy(at = 498), record.copy(point = null),
            record.copy(signal = other), record.copy(line = Line(1, "SIM 1 · KT")),
            record.copy(signal = record.signal.copy(channel = 637100)),
            record.copy(signal = lte), record.copy(signal = lte.copy(mode = Mode.NSA)),
            record.copy(signal = lte.copy(cell = null)), record.copy(signal = other.copy(channel = null)))
        assertEquals(listOf(0, 3, 4, 5, 6), surveyTargets(visits))
    }
}
