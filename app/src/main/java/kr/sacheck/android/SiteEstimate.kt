package kr.sacheck.android

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

// LTE TA × 16 × Ts × c / 2. This is a coarse range hint, not an exact distance.
internal const val LTE_TA_METRES = 16.0 / 30_720_000 * 299_792_458 / 2
internal const val MIN_RANGES = 4
internal const val MIN_NR_RANGES = 6
internal const val MIN_SEPARATION = 25.0
internal const val SURVEY_RADIUS = 8000.0

internal data class Candidate(
    val center: World, val radius: Int, val metresPerWorld: Double, val used: Int, val nr: Boolean = false,
    val powerOnly: Boolean = false, val provisional: Boolean = false, val sectors: Int = 1
) {
    val label get() = when {
        provisional -> "넓은 후보"
        sectors > 1 -> "다중 셀 후보"
        powerOnly -> "세기 추정"
        nr -> "5G 후보"
        else -> "LTE 후보"
    }
}
internal data class SurveyResult(
    val samples: List<SurveySample>,
    val candidate: Candidate?,
    val reason: String, val learning: NrLearning? = null
) {
    val strongest = samples.indices.filter { samples[it].dbm != null }
        .takeIf { indices -> indices.map { samples[it].dbm }.distinct().size > 1 }
        ?.maxByOrNull { samples[it].dbm!! }
    val withTa = samples.count { it.ta != null || it.nrIndex != null }
    val withPower = samples.count { it.dbm != null }
}

private data class Range(val x: Double, val y: Double, val metres: Double, val accuracy: Int)
private data class Fit(val x: Double, val y: Double, val loss: Double)

/** Reject near-collinear drives: the two sides of a road can give the same ranges. */
private fun List<Range>.spread(): Boolean {
    val cx = sumOf { it.x } / size
    val cy = sumOf { it.y } / size
    var xx = 0.0
    var yy = 0.0
    var xy = 0.0
    for (p in this) {
        val dx = p.x - cx
        val dy = p.y - cy
        xx += dx * dx
        yy += dy * dy
        xy += dx * dy
    }
    val major = (xx + yy + hypot(xx - yy, 2 * xy)) / 2
    val minor = xx + yy - major
    return major / size >= 60 * 60 && minor / size >= 30 * 30 && minor >= major * .015
}

private fun Range.error(xAt: Double, yAt: Double) = abs(hypot(xAt - x, yAt - y) - metres)

/** Search around the nearest range. The bounded loss limits the effect of isolated
 * multipath readings. Keep separated alternatives to reject ambiguous intersections.
 */
private fun solve(ranges: List<Range>, origin: Position, nr: Boolean = false): Candidate? {
    fun at(x: Double, y: Double): Fit {
        val loss = ranges.sumOf {
            val residual = it.error(x, y).coerceAtMost(180.0)
            residual * residual / (1.0 + it.accuracy * it.accuracy / 1600.0)
        }
        return Fit(x, y, sqrt(loss / ranges.size))
    }
    val near = ranges.minBy { it.metres }
    val extent = near.metres + 150.0
    val stride = (extent / 32).coerceAtLeast(15.0)
    val steps = ceil(extent / stride).toInt()
    val coarse = ArrayList<Fit>((steps * 2 + 1) * (steps * 2 + 1))
    for (i in -steps..steps) for (j in -steps..steps) {
        coarse.add(at(near.x + i * stride, near.y + j * stride))
    }
    var best = coarse.minBy { it.loss }
    var unit = stride / 3
    while (unit > 1.5) {
        val base = best
        for (i in -3..3) for (j in -3..3) {
            val pick = at(base.x + i * unit, base.y + j * unit)
            if (pick.loss < best.loss) best = pick
        }
        unit /= 3
    }
    val support = ranges.filter { it.error(best.x, best.y) <= (if (nr) 48 else 62) + it.accuracy }
    if (support.size < (if (nr) MIN_NR_RANGES else MIN_RANGES) || support.size * 5 < ranges.size * 4 ||
        support.distinctBy { it.metres }.size < (if (nr) 3 else 2) || !support.spread()) return null
    // A conservative display envelope for other plausible grid cells, not a confidence interval.
    val alternatives = coarse.filter { it.loss <= best.loss + maxOf(22.0, stride * .8) }
    val extentOfFit = alternatives.maxOfOrNull { hypot(it.x - best.x, it.y - best.y) } ?: return null
    val radius = (ceil((extentOfFit + stride + 40) / 25) * 25).toInt().coerceAtLeast(if (nr) 150 else 100)
    if (radius > 500 || hypot(best.x, best.y) > 10_000) return null
    val latitude = origin.lat + best.y / METRES_PER_DEGREE
    val longitude = origin.lon + best.x / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat)))
    val center = Position(latitude, (longitude + 540).mod(360.0) - 180, 0, 0).project()
    return Candidate(center, radius, 40_075_016.69 * cos(Math.toRadians(latitude)), support.size, nr)
}

/** Android 14+ exposes an NR TA index, despite the "Micros" method name. A serving
 * channel doesn't identify the active uplink numerology. Test the terrestrial
 * 15/30/60/120 kHz hypotheses from TS 38.213 $4.2 independently. Never average
 * competing solutions or infer a distance from signal power. */
private fun estimateNr(origin: Position, points: List<SurveySample>): SurveyResult {
    fun pending(message: String) = SurveyResult(points, null, message)
    val index = points.mapNotNull { p ->
        val value = p.nrIndex?.takeIf { it in 1..3846 } ?: return@mapNotNull null
        Range(p.point.eastFrom(origin), p.point.northFrom(origin), value.toDouble(), p.point.accuracy)
    }
    if (index.isEmpty()) return estimateFromPower(origin, points, nr = true)
    if (index.size < MIN_NR_RANGES) {
        // Some modems supply an occasional TA among many RSRP readings. That should
        // not disable the independent, conservative signal-only fit for this cell.
        if (points.count { it.dbm != null } >= MIN_POWER_POINTS) {
            val power = estimateFromPower(origin, points, nr = true)
            if (power.candidate != null) return power.copy(reason =
                "5G TA가 충분하지 않아 여러 방향에서 측정한 신호 세기만 사용했어요. 실제 위치가 원 밖에 있을 수 있어요.")
        }
        return pending("같은 5G 셀에서 TA가 있는 지점 ${MIN_NR_RANGES - index.size}곳이 더 필요해요. 다른 방향으로 이동해 보세요.")
    }
    if (!index.spread()) return pending("지점이 가깝거나 한 줄에 몰렸어요. 다른 방향에서 측정해 보세요.")
    if (index.map { it.metres }.distinct().size < 3) return pending("5G TA의 변화가 작아요. 거리가 다른 곳에서 측정해 보세요.")
    val fits = (0..3).mapNotNull { mu ->
        val step = 16.0 * 64 / (1 shl mu) / (480_000 * 4096.0) * 299_792_458 / 2
        val ranges = index.map { it.copy(metres = it.metres * step) }
        if (ranges.minOf { it.metres } > SURVEY_RADIUS) null else solve(ranges, origin, nr = true)
    }
    val candidate = fits.singleOrNull() ?: return pending(if (fits.isEmpty())
        "5G TA와 관측 위치가 충분히 일치하지 않아요. 신호 세기만 표시해요."
        else "5G TA를 거리로 해석하는 방법이 여러 개 맞아서 후보를 좁히기 어려워요.")
    return SurveyResult(points, candidate, "5G TA와 관측 위치가 한 가지 거리 가정에서 맞았어요. 점선은 실험적인 추정 범위이며 실제 안테나와 다를 수 있어요.")
}

internal fun surveyPoints(key: SurveyKey, origin: Position, data: List<SurveySample>): List<SurveySample> {
    val points = mutableListOf<SurveySample>()
    // Keep a single reading per area, preferring a timing measurement over power alone.
    for (raw in data) {
        val s = raw.copy(ta = raw.ta?.takeIf { key.rat == Rat.LTE && it in 0..1282 },
            nrIndex = raw.nrIndex?.takeIf { key.rat == Rat.NR && it in 1..3846 })
        if (!s.point.valid || s.point.accuracy > 35 || s.point.distanceFrom(origin) > SURVEY_RADIUS ||
            abs(s.point.lat) > 85) continue
        val i = points.indexOfFirst { it.point.distanceFrom(s.point) < MIN_SEPARATION }
        if (i < 0) points.add(s)
        else if ((s.ta != null || s.nrIndex != null) && points[i].ta == null && points[i].nrIndex == null) points[i] = s
        if (points.size == 160) break
    }
    points.sortByDescending { it.wall }
    return points
}

internal fun analyzeSurvey(key: SurveyKey, origin: Position, data: List<SurveySample>): SurveyResult {
    val points = surveyPoints(key, origin, data)
    fun unavailable(reason: String) = SurveyResult(points, null, reason)
    if (points.isEmpty()) return unavailable("이 셀에 저장된 측정값이 없어요. 설정에서 ‘이동 중 신호 측정’을 켜고 이동해 보세요.")
    if (key.rat == Rat.NR) return estimateNr(origin, points)
    val ranges = points.mapNotNull { s ->
        val ta = s.ta?.takeIf { it in 0..1282 } ?: return@mapNotNull null
        Range(s.point.eastFrom(origin), s.point.northFrom(origin), ta * LTE_TA_METRES, s.point.accuracy)
    }
    if (ranges.isEmpty()) return estimateFromPower(origin, points, nr = false)
    if (ranges.size < MIN_RANGES) return unavailable("서로 떨어진 곳에서 LTE TA가 ${MIN_RANGES - ranges.size}건 더 필요해요.")
    if (!ranges.spread()) return unavailable("측정 지점이 가깝거나 한 줄에 몰려 있어요. 다른 방향에서도 측정해 보세요.")
    if (ranges.distinctBy { it.metres }.size < 2) return unavailable("거리 단서가 모두 같아 후보를 좁히기 어려워요.")
    val candidate = solve(ranges, origin) ?: return unavailable("거리 단서가 서로 맞지 않거나 여러 위치가 가능해 후보를 표시하지 않아요.")
    return SurveyResult(points, candidate, "점선은 거리 단서가 겹치는 범위예요. 실제 안테나 위치와 다를 수 있어요.")
}
