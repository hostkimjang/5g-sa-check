package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

class SurveyTest {
    private val center = Position(37.5759, 126.9768, 5, 0)
    private val lte = SurveyKey(1, "AA", 1575, Rat.LTE)
    private val nr = SurveyKey(1, "BB", 630000, Rat.NR)
    private val line = Line(1, "TEST")

    private fun position(x: Double, y: Double) = center.copy(lat = center.lat + y / METRES_PER_DEGREE,
        lon = center.lon + x / (METRES_PER_DEGREE * cos(Math.toRadians(center.lat))))

    private fun point(x: Double, y: Double, power: Int = -90) =
        SurveySample(position(x, y), 1L, power, (hypot(x, y) / LTE_TA_METRES).roundToInt())

    private fun points() = listOf(point(-220.0, -125.0), point(70.0, -260.0), point(152.0, -24.0),
        point(92.0, 112.0, -74), point(-90.0, 240.0), point(-360.0, 80.0))

    @Test fun triangulatedAreaCoversSyntheticSourceUsingOnlyQuantizedRanges() {
        val samples = points()
        val result = analyzeSurvey(lte, samples[2].point, samples)
        val area = requireNotNull(result.candidate) { result.reason }
        val truth = center.project()
        val distance = hypot(area.center.offset(truth), area.center.y - truth.y) * area.metresPerWorld
        assertTrue("offset $distance m", distance < 45)
        assertTrue(area.radius in 100..500)
        assertTrue(area.radius >= distance)
        assertEquals(6, area.used)
        assertEquals(3, result.strongest)
    }

    @Test fun rangeQuantizationAndRotationDoNotCreateFalsePrecision() {
        for (i in 0..23) {
            val samples = (0..7).map {
                val angle = Math.PI * (it / 4.0 + i / 12.0)
                val radius = 125.0 + ((i * 53 + it * 89) % 470)
                point(radius * cos(angle), radius * sin(angle))
            }
            val estimate = requireNotNull(analyzeSurvey(lte, samples.last().point, samples).candidate)
            val truth = center.project()
            val error = hypot(estimate.center.offset(truth), estimate.center.y - truth.y) * estimate.metresPerWorld
            assertTrue(error <= estimate.radius)
        }
    }

    @Test fun aFixedLocationStraightRoadOrInconsistentTimingCannotLocateACell() {
        val fixed = List(15) { point(it.toDouble(), 1.0) }
        assertEquals(1, analyzeSurvey(lte, center, fixed).samples.size)
        val road = List(8) { point(it * 70.0, it * 70.0 + 3) }
        for (cases in listOf(fixed, road, points().take(3), points().map { it.copy(ta = 0) },
            points().mapIndexed { i, p -> if (i % 2 == 0) p.copy(ta = 100) else p },
            points().map { it.copy(ta = null) })) {
            val result = analyzeSurvey(lte, center, cases)
            assertNull(result.candidate)
            assertTrue(result.reason.isNotBlank())
        }
    }

    @Test fun aSingleLargeDelayedSignalDoesNotDominateTheOtherFive() {
        val readings = points().toMutableList()
        readings[0] = readings[0].copy(ta = 55)
        val estimate = requireNotNull(analyzeSurvey(lte, center, readings).candidate)
        assertEquals(5, estimate.used)
    }

    @Test fun nrNeverUsesLteDistanceAndNsaUsesTheLteAnchor() {
        assertNull(analyzeSurvey(nr, center, points()).candidate)
        val info = RadioMeasure.from(Rat.NR, 1, -102, 8)
        assertNull(info?.ta)
        assertEquals(8, info?.nrIndex)
        assertEquals(-102, info?.dbm)
        assertNull(RadioMeasure.from(Rat.LTE, 3, Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(RadioMeasure.from(Rat.NR, 3, 0, 0))
        assertEquals(0, RadioMeasure.from(Rat.LTE, 3, -120, 0)?.ta)
        assertEquals(lte, SurveyKey.from(line, Signal(Mode.NSA, "B3+n78", "AA", 1575)))
        assertNull(SurveyKey.from(line, Signal(Mode.LTE, "B3", null, 1575)))
    }

    private fun nrSamples(spacing: Int): List<SurveySample> = (0..9).map {
        val angle = it * .6283
        val distance = 185.0 + (it * 149 % 485)
        val unit = 78.071 * 15 / spacing
        SurveySample(position(cos(angle) * distance, sin(angle) * distance), it.toLong(), -90, null,
            (distance / unit).roundToInt())
    }

    @Test fun nrIndexGeometryMustChooseOneScaleAndCoverTheSyntheticSite() {
        for (spacing in listOf(15, 30, 60, 120)) {
            val points = nrSamples(spacing)
            val result = analyzeSurvey(nr, points[0].point, points)
            val zone = requireNotNull(result.candidate) { "$spacing ${result.reason}" }
            val source = center.project()
            assertTrue(zone.nr && zone.radius in 150..500 && zone.used >= 6)
            assertTrue(hypot(zone.center.offset(source), zone.center.y - source.y) * zone.metresPerWorld <= zone.radius)
            assertNull(analyzeSurvey(lte, center, points).candidate)
        }
    }

    @Test fun rejectMissingAndContradictoryNrIndicesOrPoorSurveyGeometry() {
        val points = nrSamples(30)
        assertNull(RadioMeasure.from(Rat.NR, 10, -98, 3847)?.nrIndex)
        assertNull(RadioMeasure.from(Rat.NR, 10, -98, Int.MAX_VALUE)?.nrIndex)
        assertEquals(3846, RadioMeasure.from(Rat.NR, 10, -98, 3846)?.nrIndex)
        for (invalid in listOf(points.take(5), points.map { it.copy(nrIndex = 5) },
            points.map { it.copy(nrIndex = 0) }, points.map { it.copy(point = center) },
            points.mapIndexed { i, s -> s.copy(point = position(i * 50.0, 0.0)) },
            points.mapIndexed { i, s -> s.copy(nrIndex = if (i % 2 == 0) 3600 else s.nrIndex) })) {
            val result = analyzeSurvey(nr, center, invalid)
            assertNull(result.candidate)
            assertTrue(result.reason.isNotBlank())
        }
    }

    @Test fun powerEstimatesRequireEnoughLocationsDifferentBearingsAndAClearGradient() {
        val points = nrSamples(30).mapIndexed { i, s ->
            val distance = s.point.distanceFrom(center)
            val level = (-70 - 32 * kotlin.math.log10(distance / 100) + (i % 3 - 1)).roundToInt()
            s.copy(dbm = level, nrIndex = null)
        }
        for (key in listOf(lte, nr)) {
            val result = analyzeSurvey(key, points.first().point, points)
            val zone = requireNotNull(result.candidate) { result.reason }
            assertTrue(zone.powerOnly && zone.radius >= 250)
            assertEquals(0, result.withTa)
            val source = center.project()
            assertTrue(hypot(zone.center.offset(source), zone.center.y - source.y) * zone.metresPerWorld <= zone.radius)
        }
        val intermittent = points.mapIndexed { i, s -> if (i == 2) s.copy(nrIndex = 11) else s }
        val byStrength = analyzeSurvey(nr, center, intermittent)
        assertEquals(1, byStrength.withTa)
        assertTrue(requireNotNull(byStrength.candidate).powerOnly)
        val two = analyzeSurvey(nr, center, points.take(2))
        assertEquals(2, two.withPower)
        assertNull(two.candidate)
        assertTrue(two.reason.contains("6곳"))
        for (invalid in listOf(points.take(7), points.map { it.copy(dbm = -71) },
            points.mapIndexed { i, s -> s.copy(point = position(i * 50.0, i * 50.0)) },
            points.mapIndexed { i, s -> s.copy(dbm = if (i % 2 == 0) -65 else -115) })) {
            assertNull(analyzeSurvey(nr, center, invalid).candidate)
        }
    }

    @Test fun ssQualityRejectsUnavailableReadingsAndDoesNotLeakIntoLte() {
        assertNull(NrQuality.from(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(NrQuality.from(-44, -24))
        assertNull(NrQuality.from(21, 41))
        assertEquals(NrQuality(-43, 40), NrQuality.from(-43, 40))
        val quality = NrQuality.from(-11, 17)
        assertEquals(quality, RadioMeasure.from(Rat.NR, 12, -74, null, quality)?.quality)
        assertNull(RadioMeasure.from(Rat.LTE, 12, -74, 2, quality)?.quality)
        val pin = SitePin(Position(37.517411, 127.051004, 0, 0), PinSource.ESTIMATE, 10,
            radius = 350, powerOnly = true)
        val saved = TowerSnapshot(pin, -74, null, 112, quality, 11)
        assertEquals(saved, TowerSnapshot.decode(saved.encode()))
    }

    @Test fun staleOrSecondaryReportsNeverSupplyThePrimaryMeasurement() {
        val primary = BandCell(Rat.LTE, listOf(3), false, 50_000, "AA", 1575, RadioMeasure(50_000, -95, 2))
        val secondary = BandCell(Rat.NR, listOf(78), true, 50_000, "BB", 630000, RadioMeasure(50_000, -75, null))
        val registration = primary.copy(measure = null)
        fun pick(list: List<BandCell>, now: Long = 54_000) =
            servingBands(Mode.NSA, list, registration, now).measure
        assertEquals(primary.measure, pick(listOf(primary, secondary)))
        assertNull(pick(listOf(secondary)))
        assertNull(pick(listOf(primary), 62_001))
        assertNull(pick(listOf(primary.copy(alias = "AB"))))
        assertNull(pick(listOf(primary.copy(channel = 1500))))
        assertNull(pick(listOf(primary, primary.copy(alias = "AB"))))
    }

    @Test fun mobilityMeasurementsRequireSeparateConsentAndFreshNearbyTimestamps() {
        val recorder = SurveyRecorder()
        fun sample(time: Long, fix: Position = center, at: Long = time, level: Recording = Recording.SURVEY) =
            recorder.observe(Reading(line, Mode.LTE, Route.MOBILE, band =
                BandReading(true, "B3", "AA", 1575, RadioMeasure(at, -88, 3))), level, fix, time, time)
        assertNull(sample(10_000, level = Recording.PLACES))
        assertNull(sample(20_000, at = 19_990))
        assertNull(sample(25_000, center.copy(accuracy = 36)))
        assertNull(sample(40_000, center.copy(age = 7)))
        assertNull(sample(45_000, at = 32_000))
        assertNotNull(sample(50_000))
        assertNull(sample(53_000, position(55.0, 0.0)))
        assertNull(sample(70_000, position(10.0, 0.0)))
        assertNotNull(sample(80_000, position(90.0, 0.0)))
        assertNull(sample(90_000, position(200.0, 0.0), level = Recording.CELLS))
    }

    @Test fun ordinaryTransitionHistoryDoesNotGrowWithMovementSamples() {
        val transitions = ObservationTracker()
        val r = Reading(line, Mode.SA, band = BandReading(true, "n78", "BB", 630000))
        assertNotNull(transitions.observe(r, Recording.SURVEY, center, 1, 1))
        for (i in 1L..10L)
            assertNull(transitions.observe(r.copy(band = r.band.copy(measure = RadioMeasure(i, -80, null))),
                Recording.SURVEY, position(80.0 * i, 150.0), i, i))
    }

    @Test fun aNewDayAndRemoteAreaAreReachableWithoutCountingFakeHandovers() {
        val tracker = ObservationTracker()
        val r = Reading(line, Mode.SA, band = BandReading(true, "n78", "BB", 630000))
        val midnight = dayStart(1700000000000, 1)
        assertNotNull(tracker.observe(r, Recording.SURVEY, center, midnight - 1500, 10))
        val next = tracker.observe(r, Recording.SURVEY, center, midnight + 3000, 4510)
        assertEquals("위치 확인", next?.title)
        assertEquals(false, next?.cellChanged)
        val far = requireNotNull(tracker.observe(r, Recording.SURVEY, position(9500.0, 0.0),
            midnight + 300000, 301510))
        assertFalse(far.cellChanged || far.channelChanged || far.bandChanged)
        assertTrue(analyzeSurvey(nr, far.point!!, points()).samples.isEmpty())
    }
}
