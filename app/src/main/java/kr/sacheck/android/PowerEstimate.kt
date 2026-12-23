package kr.sacheck.android

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sqrt

internal const val MIN_POWER_POINTS = 8

private data class Level(val x: Double, val y: Double, val power: Double)
private data class PowerFit(val x: Double, val y: Double, val error: Double)

/**
 * Exploratory RSRP fit when the modem gives no timing observations. Fit both
 * intercept and slope at each trial point. Signal levels never directly become
 * ranges. Only accept solutions surrounded by samples, with a strong gradient,
 * small residuals and no widely separated alternatives. Thresholds here are
 * display heuristics, not a calibrated confidence interval.
 */
internal fun estimateFromPower(origin: Position, samples: List<SurveySample>, nr: Boolean): SurveyResult {
    val levels = samples.mapNotNull { s ->
        s.dbm?.let { Level(s.point.eastFrom(origin), s.point.northFrom(origin), it.toDouble()) }
    }
    fun pending(msg: String) = SurveyResult(samples, null, "${if (nr) "5G" else "LTE"} TA 기록이 없어요. $msg")
    if (levels.size < MIN_POWER_POINTS) return pending("세기로 추정하려면 같은 셀에서 서로 다른 방향으로 ${MIN_POWER_POINTS - levels.size}곳 더 측정하세요.")
    val mean = levels.map { it.power }.average()
    val variance = levels.sumOf { (it.power - mean) * (it.power - mean) }
    if (levels.maxOf { it.power } - levels.minOf { it.power } < 12 || variance / levels.size < 14)
        return pending("지점별 신호 세기 차이가 작아 후보를 좁힐 수 없어요.")
    val left = levels.minOf { it.x }
    val bottom = levels.minOf { it.y }
    val width = levels.maxOf { it.x } - left
    val height = levels.maxOf { it.y } - bottom
    if (minOf(width, height) < 120 || maxOf(width, height) < 200)
        return pending("측정 지점이 가까워요. 다른 방향에서도 측정해 보세요.")
    val step = (maxOf(width, height) / 40).coerceAtLeast(10.0)
    val fits = mutableListOf<PowerFit>()
    // The 25 m floor avoids treating receiver GPS noise as a sharp signal peak.
    val logs = DoubleArray(levels.size)
    for (i in 0..(width / step).toInt()) for (j in 0..(height / step).toInt()) {
        val x = left + i * step
        val y = bottom + j * step
        var sum = 0.0
        var square = 0.0
        var cross = 0.0
        for (k in levels.indices) {
            val s = levels[k]
            val log = log10(hypot(s.x - x, s.y - y).coerceAtLeast(25.0))
            logs[k] = log
            sum += log
            square += log * log
            cross += log * (s.power - mean)
        }
        val spread = square - sum * sum / levels.size
        if (spread < 1e-5) continue
        val slope = cross / spread
        if (slope !in -48.0..-16.0) continue
        val residual = (variance - slope * cross).coerceAtLeast(0.0)
        if (residual > .25 * variance || residual > 9 * levels.size) continue
        val intercept = mean - slope * sum / levels.size
        if (levels.indices.any { abs(levels[it].power - intercept - slope * logs[it]) > 6 }) continue
        fits.add(PowerFit(x, y, sqrt(residual / levels.size)))
    }
    val best = fits.minByOrNull { it.error }
        ?: return pending("신호가 거리와 함께 일정하게 변하지 않아 후보를 표시하지 않아요.")
    val angles = levels.map { atan2(it.y - best.y, it.x - best.x) }.sorted()
    val gap = (angles + (angles.first() + 2 * PI)).zipWithNext { a, b -> b - a }.max()
    if (gap > PI * .83) return pending("한쪽에서만 측정했어요. 같은 셀을 다른 방향에서도 측정해 보세요.")
    val alternatives = fits.filter { it.error <= best.error + 1.5 }
    val extent = alternatives.maxOf { hypot(it.x - best.x, it.y - best.y) }
    val radius = (ceil((extent + step + 125) / 50) * 50).toInt().coerceAtLeast(250)
    if (radius > 750) return pending("신호 세기가 비슷한 후보가 여러 곳에 있어요.")
    val lat = origin.lat + best.y / METRES_PER_DEGREE
    val lon = origin.lon + best.x / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat)))
    val center = Position(lat, (lon + 540).mod(360.0) - 180, 0, 0).project()
    val hint = Candidate(center, radius, 40_075_016.69 * cos(Math.toRadians(lat)), levels.size, nr, powerOnly = true)
    return SurveyResult(samples, hint, "TA가 없어 여러 방향의 신호 세기로만 추정했어요. 건물, 반사와 안테나 방향에 따라 실제 위치가 원 밖에 있을 수 있어요.")
}
