package kr.sacheck.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

class NrLearningTest {
    private val key = SurveyKey(1, "0123456789AB", 630000, Rat.NR)
    private val origin = Position(37.5, 127.0, 5, 0)
    private fun offset(x: Double, y: Double) = origin.copy(lat = origin.lat + y / METRES_PER_DEGREE,
        lon = origin.lon + x / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat))))

    private fun arc(angle: Int = 120, direction: Int = 0, baseline: Int = -70): List<SurveySample> {
        val radii = listOf(130, 410, 190, 330, 100, 270, 460, 160, 350, 90, 230, 400)
        return radii.mapIndexed { i, radius ->
            val t = Math.toRadians(direction + angle * (i / 11.0 - .5))
            val p = offset(radius * cos(t), radius * sin(t))
            SurveySample(p, i.toLong(), (baseline - 32 * log10(radius / 100.0)).roundToInt(), null)
        }
    }

    private fun learn(data: List<SurveySample>, vararg adjacent: List<SurveySample>) =
        analyzeNrHistory(key, data.first().point, SurveyHistory(data, neighbours = adjacent.toList()))

    @Test fun oneSidedRoutesCanSuggestABroadAreaOutsideTheTrackInEveryOrientation() {
        for (degrees in listOf(120, 180)) for (rotation in 0 until 360 step 15) {
            val data = arc(degrees, rotation)
            val old = analyzeSurvey(key, data.first().point, data)
            assertNull(old.candidate)
            val improved = learn(data)
            val zone = requireNotNull(improved.candidate) { "arc $degrees heading $rotation" }
            assertTrue(zone.provisional && zone.powerOnly && zone.nr && zone.radius >= 450)
            assertTrue(zone.center.coordinates().distanceFrom(origin) < 55)
            if (rotation == 0 && degrees == 120) assertTrue(zone.center.coordinates().lon < data.minOf { it.point.lon })
        }
        val surround = arc(270)
        assertFalse(requireNotNull(learn(surround).candidate).provisional)
    }

    @Test fun smallSamplesNeedMovementAndAStrongGradientAndNeverImplyAnExactLocation() {
        val data = arc()
        assertNull(learn(data.take(3)).candidate)
        assertNotNull(learn(data.take(3)).learning?.trend)
        assertNull(learn(data.take(3).map { it.copy(dbm = -80) }).learning?.trend)
        val candidate = requireNotNull(learn(listOf(0, 1, 6, 9).map { data[it] }).candidate)
        assertTrue(candidate.provisional && candidate.radius >= 650)
        val query = TowerQuery(Observation(Line(1, "test"), 1, Signal(Mode.SA, "n78", key.cell, key.channel), null, origin))
        val result = resolveTower(query, Lookup(), null, candidate)
        assertNull(result.coordinates)
        assertNull(result.separation)
        assertTrue(result.pin!!.provisional)
        assertTrue(result.title.contains("넓은 후보"))
        val snap = TowerSnapshot(result.pin, -85, null, null, null, 4)
        val copy = requireNotNull(TowerSnapshot.decode(snap.encode()))
        assertTrue(copy.pin!!.provisional)
        assertNull(TowerSnapshot.decode(snap.encode().dropLast(1) + "2"))
    }

    @Test fun separateCellLevelsMustIndependentlyFitBeforeSupportingASharedSite() {
        val a = arc()
        val b = arc(direction = 120, baseline = -83)
        val c = arc(direction = 240, baseline = -65)
        val result = learn(a, b, c)
        val site = requireNotNull(result.candidate)
        assertEquals(3, site.sectors)
        assertFalse(site.provisional)
        assertEquals(36, site.used)
        assertEquals(24, result.learning!!.supporting.size)
        assertEquals(12, result.samples.size)
        assertTrue(site.center.coordinates().distanceFrom(origin) < 50)
        assertEquals(1, learn(a, b.map { it.copy(dbm = -75) }).candidate!!.sectors)
        assertEquals(1, learn(a, a).candidate!!.sectors)
        assertNull(learn(a.take(2), b, c).candidate)
        val snap = TowerSnapshot(SitePin(origin, PinSource.ESTIMATE, 36, radius = 350,
            powerOnly = true, sectors = 3), -78, null, null, null, 12)
        assertEquals(3, TowerSnapshot.decode(snap.encode())?.pin?.sectors)
        assertNull(TowerSnapshot.decode(snap.encode().dropLast(1) + "4"))
    }

    @Test fun badGeometryOrUnusableQualityCannotCreateAPin() {
        val data = arc()
        val straight = data.mapIndexed { i, s -> s.copy(point = offset(i * 50.0, 0.0)) }
        val fixed = data.map { it.copy(point = origin) }
        val noQuality = data.map { it.copy(quality = NrQuality(-21, -9)) }
        for (bad in listOf(straight, fixed, noQuality, data.map { it.copy(dbm = -71) },
            data.map { it.copy(nrIndex = 1) }, data.map { it.copy(dbm = Int.MAX_VALUE) },
            data.map { it.copy(point = it.point.copy(accuracy = 36)) })) assertNull(learn(bad).candidate)
        val low = data[0].copy(dbm = -120, quality = NrQuality(-23, -12), wall = 80)
        val good = data[0].copy(quality = NrQuality(-11, 16))
        val kept = learn(data.drop(1) + low + good)
        assertEquals(1, kept.learning!!.qualityCount)
        assertEquals(12, kept.samples.size)
        assertTrue(good in kept.samples && low !in kept.samples)
        assertEquals(1, learn(fixed).samples.size)
    }

    @Test fun locationOnlyRowsAreDistinctContextAndCannotTrainTheirOwnPredictions() {
        val points = arc().map { it.point }
        val old = SurveyHistory(emptyList(), points + origin + origin + offset(9999.0, 0.0))
        val result = analyzeNrHistory(key, origin, old)
        assertNull(result.candidate)
        assertEquals(13, result.learning!!.locations.size)
        assertEquals(0, result.withPower)
        assertEquals(0, result.samples.size)
        val new = analyzeNrHistory(key, origin, old.copy(samples = arc().take(2)))
        assertEquals(11, new.learning!!.locations.size)
        assertNull(new.candidate)
        assertEquals(2, new.withPower)
    }
}
