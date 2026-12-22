package kr.sacheck.android

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

// LTE TA × 16 × Ts × c / 2. This is a coarse range hint, not an exact distance.
internal const val LTE_TA_METRES = 16.0 / 30_720_000 * 299_792_458 / 2
private const val MIN_RANGES = 4
private const val MIN_SEPARATION = 25.0
internal const val SURVEY_RADIUS = 8000.0

internal data class Candidate(val center: World, val radius: Int, val metresPerWorld: Double, val used: Int)
internal data class SurveyResult(
    val samples: List<SurveySample>,
    val candidate: Candidate?,
    val reason: String
) {
    val strongest = samples.indices.filter { samples[it].dbm != null }
        .takeIf { indices -> indices.map { samples[it].dbm }.distinct().size > 1 }
        ?.maxByOrNull { samples[it].dbm!! }
    val withTa = samples.count { it.ta != null }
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
private fun solve(ranges: List<Range>, origin: Position): Candidate? {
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
    val support = ranges.filter { it.error(best.x, best.y) <= 62 + it.accuracy }
    if (support.size < MIN_RANGES || support.size * 5 < ranges.size * 4 ||
        support.distinctBy { it.metres }.size < 2 || !support.spread()) return null
    // A conservative display envelope for other plausible grid cells, not a confidence interval.
    val alternatives = coarse.filter { it.loss <= best.loss + maxOf(22.0, stride * .8) }
    val extentOfFit = alternatives.maxOfOrNull { hypot(it.x - best.x, it.y - best.y) } ?: return null
    val radius = (ceil((extentOfFit + stride + 40) / 25) * 25).toInt().coerceAtLeast(100)
    if (radius > 500 || hypot(best.x, best.y) > 10_000) return null
    val latitude = origin.lat + best.y / METRES_PER_DEGREE
    val longitude = origin.lon + best.x / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat)))
    val center = Position(latitude, (longitude + 540).mod(360.0) - 180, 0, 0).project()
    return Candidate(center, radius, 40_075_016.69 * cos(Math.toRadians(latitude)), support.size)
}

internal fun analyzeSurvey(key: SurveyKey, origin: Position, data: List<SurveySample>): SurveyResult {
    val points = mutableListOf<SurveySample>()
    // Keep a single reading per area, preferring a timing measurement over power alone.
    for (s in data) {
        if (!s.point.valid || s.point.accuracy > 35 || s.point.distanceFrom(origin) > SURVEY_RADIUS ||
            abs(s.point.lat) > 85) continue
        val i = points.indexOfFirst { it.point.distanceFrom(s.point) < MIN_SEPARATION }
        if (i < 0) points.add(s)
        else if (s.ta != null && points[i].ta == null) points[i] = s
        if (points.size == 160) break
    }
    points.sortByDescending { it.wall }
    fun unavailable(reason: String) = SurveyResult(points, null, reason)
    if (points.isEmpty()) return unavailable("이 셀에 저장된 측정값이 없어요. 설정에서 ‘이동 중 신호 측정’을 켜고 이동해 보세요.")
    if (key.rat != Rat.LTE) return unavailable("5G 주 셀은 신호 세기만 표시해요. 거리로 환산할 수 있는 LTE TA가 없어요.")
    val ranges = points.mapNotNull { s ->
        val ta = s.ta?.takeIf { it in 0..1282 } ?: return@mapNotNull null
        Range(s.point.eastFrom(origin), s.point.northFrom(origin), ta * LTE_TA_METRES, s.point.accuracy)
    }
    if (ranges.isEmpty()) return unavailable("단말이 이 셀의 거리 단서(LTE TA)를 제공하지 않았어요. 신호 세기만 표시해요.")
    if (ranges.size < MIN_RANGES) return unavailable("서로 떨어진 곳에서 LTE TA가 ${MIN_RANGES - ranges.size}건 더 필요해요.")
    if (!ranges.spread()) return unavailable("측정 지점이 가깝거나 한 줄에 몰려 있어요. 다른 방향에서도 측정해 보세요.")
    if (ranges.distinctBy { it.metres }.size < 2) return unavailable("거리 단서가 모두 같아 후보를 좁히기 어려워요.")
    val candidate = solve(ranges, origin) ?: return unavailable("거리 단서가 서로 맞지 않거나 여러 위치가 가능해 후보를 표시하지 않아요.")
    return SurveyResult(points, candidate, "점선은 거리 단서가 겹치는 범위예요. 실제 안테나 위치와 다를 수 있어요.")
}
