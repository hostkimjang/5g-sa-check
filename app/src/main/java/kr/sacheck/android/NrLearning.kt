package kr.sacheck.android

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sqrt

internal const val MIN_NR_EXPLORATORY = 4
internal const val NR_TREND_NOTE = "화살표는 측정점 사이에서 신호가 강해진 방향이에요. 안테나 방향은 알 수 없어요."

/** Only observations enter a fit. A previously calculated site is never a new measurement. */
internal data class SurveyHistory(
    val samples: List<SurveySample>, val locations: List<Position> = emptyList(),
    val neighbours: List<List<SurveySample>> = emptyList()
)

internal data class NrLearning(
    val locations: List<Position>, val qualityCount: Int, val trend: Pair<Position, Position>?,
    val supporting: List<Position> = emptyList()
) {
    val summary get() = listOfNotNull(
        if (qualityCount > 0) "품질 측정 ${qualityCount}곳" else null,
        if (locations.isNotEmpty()) "회색 · 위치만 ${locations.size}곳" else null,
        if (supporting.isNotEmpty()) "파랑 · 다른 셀 ${supporting.size}건" else null
    ).joinToString("   ")
}

private fun SurveySample.reliability(): Double {
    val q = quality
    // A missing quality field is common in older records. Keep the original power reading.
    val signal = when {
        (q?.sinr ?: 0) < -5 || (q?.rsrq ?: 0) < -20 -> .2
        (q?.sinr ?: 5) < 3 || (q?.rsrq ?: 0) < -15 -> .65
        else -> 1.0
    }
    return signal / (1.0 + point.accuracy * point.accuracy / 900.0)
}

private fun List<SurveySample>.powerTrend(): Pair<Position, Position>? {
    val good = filter { it.dbm != null && it.reliability() >= .3 }
    val strong = good.maxByOrNull { it.dbm!! } ?: return null
    val weak = good.minBy { it.dbm!! }
    return (weak.point to strong.point).takeIf {
        strong.dbm!! - weak.dbm!! >= 6 && strong.point.distanceFrom(weak.point) >= 60
    }
}

internal fun analyzeNrHistory(key: SurveyKey, origin: Position, history: SurveyHistory): SurveyResult {
    require(key.rat == Rat.NR)
    fun distinct(data: List<SurveySample>): List<SurveySample> {
        val valid = data.mapNotNull { s ->
            val power = s.dbm?.takeIf { it in -156..-31 }
            val timing = s.nrIndex?.takeIf { it in 1..3846 }
            if (power == null && timing == null) null else s.copy(dbm = power, nrIndex = timing)
        }.sortedWith(compareByDescending<SurveySample> { it.nrIndex != null }
            .thenByDescending { it.reliability() }.thenByDescending { it.wall })
        return surveyPoints(key, origin, valid)
    }
    val points = distinct(history.samples)
    val locations = mutableListOf<Position>()
    for (p in history.locations) {
        if (p.valid && abs(p.lat) <= 85 && p.distanceFrom(origin) <= SURVEY_RADIUS &&
            points.none { it.point.distanceFrom(p) < MIN_SEPARATION } &&
            locations.none { it.distanceFrom(p) < MIN_SEPARATION }) locations.add(p)
        if (locations.size == 160) break
    }
    val info = NrLearning(locations, points.count { it.quality != null }, points.powerTrend())
    val basic = analyzeSurvey(key, origin, points.map {
        if (it.reliability() < .25) it.copy(dbm = null) else it
    }).copy(samples = points, learning = info)
    // Timing takes precedence. Do not use a power fit to overrule conflicting range evidence.
    if (basic.candidate != null || basic.withTa >= MIN_NR_RANGES) return basic
    val main = points.filter { it.dbm != null }
    val usable = main.count { it.reliability() >= .3 }
    if (usable < MIN_NR_EXPLORATORY) {
        val reason = when {
            points.isEmpty() && locations.isNotEmpty() -> "위치만 남아 있어요. 신호 세기가 있는 지점이 필요해요."
            points.isEmpty() -> basic.reason
            main.isEmpty() -> basic.reason
            main.size != usable -> "위치 정확도와 신호 품질을 고려하면 ${usable}곳을 쓸 수 있어요. 다른 위치에서 ${MIN_NR_EXPLORATORY - usable}곳 이상 더 측정하세요."
            else -> "넓은 후보를 보려면 같은 셀에서 신호를 ${MIN_NR_EXPLORATORY - main.size}곳 더 측정하세요."
        }
        return basic.copy(reason = reason)
    }
    val others = history.neighbours.take(2).map { distinct(it).filter { s -> s.dbm != null } }
        .filter { it.size >= MIN_NR_EXPLORATORY }
    val groups = buildList {
        if (others.size == 2) add(listOf(main) + others)
        for (other in others) add(listOf(main, other))
        add(listOf(main))
    }
    for (group in groups) {
        val candidate = exploreNr(origin, group) ?: continue
        val reason = if (group.size > 1)
            "식별자 앞부분과 지역이 같고 양방향으로 전환한 셀들의 세기 변화가 겹쳐요. 같은 기지국인지는 확인할 수 없어요."
        else "측정 경로 밖까지 비교했어요. 점선은 신호 변화와 맞는 넓은 후보로, 실제 안테나는 원 밖에 있을 수 있어요."
        return basic.copy(candidate = candidate, reason = reason, learning = info.copy(
            supporting = group.drop(1).flatten().map { it.point }))
    }
    return basic.copy(reason = if (main.size < MIN_POWER_POINTS || usable < MIN_POWER_POINTS)
        "한 줄에 몰리거나 신호 변화가 작으면 후보를 좁히기 어려워요. 다른 방향에서도 측정해 보세요."
        else basic.reason)
}

private data class LevelNr(val x: Double, val y: Double, val power: Double, val weight: Double)
private class Sector(val levels: List<LevelNr>) {
    val weight = levels.sumOf { it.weight }
    val mean = levels.sumOf { it.weight * it.power } / weight
    val variance = levels.sumOf { it.weight * (it.power - mean) * (it.power - mean) }
}

private data class NrFit(val x: Double, val y: Double, val error: Double)

/**
 * Compare log-distance gradients in a bounded area including positions outside the track.
 * Each possible sector has its own reference power. Require a declining fit in *every*
 * sector, a common plausible slope, spatial diversity and no distant equivalent solution.
 * All thresholds and display radii are heuristics, not a measured error or coverage radius.
 */
private fun exploreNr(origin: Position, groups: List<List<SurveySample>>): Candidate? {
    val sectors = groups.map { group ->
        Sector(group.map { LevelNr(it.point.eastFrom(origin), it.point.northFrom(origin),
            requireNotNull(it.dbm).toDouble(), it.reliability()) })
    }
    for (s in sectors) {
        val good = s.levels.filter { it.weight >= .3 }
        if (good.size < MIN_NR_EXPLORATORY || good.maxOf { it.power } - good.minOf { it.power } < 10 ||
            s.variance < 12 * s.weight) return null
    }
    val all = sectors.flatMap { it.levels }
    val reliable = all.filter { it.weight >= .3 }
    val mx = reliable.map { it.x }.average()
    val my = reliable.map { it.y }.average()
    val xx = reliable.sumOf { (it.x - mx) * (it.x - mx) } / reliable.size
    val yy = reliable.sumOf { (it.y - my) * (it.y - my) } / reliable.size
    val xy = reliable.sumOf { (it.x - mx) * (it.y - my) } / reliable.size
    val major = (xx + yy + hypot(xx - yy, 2 * xy)) / 2
    val minor = xx + yy - major
    if (major < 75 * 75 || minor < 28 * 28 || minor < .02 * major) return null

    val minX = reliable.minOf { it.x } - 500
    val maxX = reliable.maxOf { it.x } + 500
    val minY = reliable.minOf { it.y } - 500
    val maxY = reliable.maxOf { it.y } + 500
    val step = maxOf(maxX - minX, maxY - minY) / 48
    if (step > 140) return null
    val sums = DoubleArray(sectors.size)
    val crosses = DoubleArray(sectors.size)
    val weight = sectors.sumOf { it.weight }
    fun test(x: Double, y: Double): NrFit? {
        var spread = 0.0
        var total = 0.0
        for (i in sectors.indices) {
            val s = sectors[i]
            var sum = 0.0
            var square = 0.0
            var cross = 0.0
            for (v in s.levels) {
                val dx = v.x - x
                val dy = v.y - y
                val log = .5 * log10(maxOf(625.0, dx * dx + dy * dy))
                sum += v.weight * log
                square += v.weight * log * log
                cross += v.weight * log * (v.power - s.mean)
            }
            val norm = square - sum * sum / s.weight
            if (norm < 1e-5 || cross >= 0) return null
            sums[i] = norm
            crosses[i] = cross
            spread += norm
            total += cross
        }
        val slope = total / spread
        if (slope !in -48.0..-16.0) return null
        var residual = 0.0
        for (i in sectors.indices) {
            val s = sectors[i]
            val err = (s.variance + slope * (slope * sums[i] - 2 * crosses[i])).coerceAtLeast(0.0)
            if (err > .32 * s.variance || err > 12.25 * s.weight) return null
            residual += err
        }
        return NrFit(x, y, sqrt(residual / weight))
    }
    val fits = ArrayList<NrFit>()
    for (i in 0..ceil((maxX - minX) / step).toInt()) for (j in 0..ceil((maxY - minY) / step).toInt())
        test(minX + i * step, minY + j * step)?.let(fits::add)
    var best = fits.minByOrNull { it.error } ?: return null
    val base = best
    for (i in -5..5) for (j in -5..5) {
        val fit = test(base.x + i * step / 5, base.y + j * step / 5) ?: continue
        if (fit.error < best.error) best = fit
    }
    if (best.error > (if (reliable.size < 8) 1.8 else 2.8) ||
        best.x !in minX + step..maxX - step || best.y !in minY + step..maxY - step) return null
    if (sectors.size > 1) {
        // Require compatible signals from different directions. Repeated samples from
        // the same street or a second cell with an unrelated trend are not corroboration.
        val angles = reliable.map { atan2(it.y - best.y, it.x - best.x) }.sorted()
        if ((angles + (angles.first() + 2 * PI)).zipWithNext { a, b -> b - a }.max() > PI) return null
        val bearings = sectors.map { sector ->
            atan2(sector.levels.sumOf { it.y - best.y }, sector.levels.sumOf { it.x - best.x })
        }
        if (bearings.drop(1).none { cos(it - bearings.first()) < .5 }) return null
    }
    val extent = fits.filter { it.error <= best.error + 1.8 }
        .maxOfOrNull { hypot(it.x - best.x, it.y - best.y) } ?: return null
    if (extent > 600) return null
    val minimum = when {
        sectors.size > 1 -> 350
        reliable.size < 8 -> 650
        else -> 450
    }
    val radius = (ceil((extent + step + 225) / 50) * 50).toInt().coerceAtLeast(minimum)
    val lat = origin.lat + best.y / METRES_PER_DEGREE
    val lon = origin.lon + best.x / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat)))
    if (abs(lat) > 85 || hypot(best.x, best.y) > SURVEY_RADIUS) return null
    val center = Position(lat, (lon + 540).mod(360.0) - 180, 0, 0).project()
    return Candidate(center, radius, 40_075_016.69 * cos(Math.toRadians(lat)), all.size, nr = true,
        powerOnly = true, provisional = sectors.size == 1, sectors = sectors.size)
}
