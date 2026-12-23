package kr.sacheck.android

import java.util.Locale
import kotlin.math.roundToInt

internal const val PARK_FILE = "kca-20240801.tsv"
internal const val MAX_NEARBY = 12
internal const val NEARBY_METRES = 2000

internal enum class SiteSource(val title: String) {
    PARK("KCA 공원 자료 · 2024.08"), API("전파누리 API"), CSV("가져온 CSV"), PIN("직접 표시")
}

internal enum class Operator(val title: String) {
    SK("SKT"), KT("KT"), LG("LG U+"), ALL("통신사 미상");

    companion object {
        fun read(value: String) = when (value.uppercase(Locale.ROOT).replace(" ", "")) {
            "SK", "SKT", "SKTELECOM", "SK텔레콤" -> SK
            "KT", "케이티" -> KT
            "LG", "LGU+", "LGU플러스", "LGUPLUS" -> LG
            else -> ALL
        }
    }
}

internal data class Station(
    val latE6: Int, val lonE6: Int, val mask: Int, val name: String, val source: SiteSource,
    val operator: Operator = Operator.ALL, val frequencyHz: Long = 0, val cell: String = ""
) {
    init {
        require(latE6 in 32_000_000..39_000_000 && lonE6 in 124_000_000..132_000_000)
        require(mask in 1..3 && name.length <= 40 && frequencyHz in 0..100_000_000_000L)
        require(cell.isEmpty() || cell.length == 12 && cell.all { it in '0'..'9' || it in 'A'..'F' })
    }
    val point get() = Position(latE6 / 1e6, lonE6 / 1e6, 0, 0)
    val service get() = when (mask) { 1 -> "4G"; 2 -> "5G"; else -> "4G·5G" }
    val coordinate get() = String.format(Locale.ROOT, "%.6f, %.6f", latE6 / 1e6, lonE6 / 1e6)

    companion object {
        fun park(line: String): Station {
            val fields = line.split('\t')
            require(fields.size == 4)
            return Station(fields[0].toInt(), fields[1].toInt(), fields[2].toInt(), fields[3], SiteSource.PARK)
        }
    }
}

internal val Signal.siteMask get() = when (mode) {
    Mode.LTE, Mode.NSA -> 1
    Mode.SA -> 2
    else -> 0
}

internal data class Nearby(
    val station: Station, val distance: Int, val centerDistance: Int?, val inside: Boolean,
    val sameCode: Boolean, val sameOperator: Boolean, val sameFrequency: Boolean
) {
    val evidence get() = when {
        sameCode -> "파일의 셀 코드 일치"
        inside -> "추정 범위 안"
        centerDistance != null -> "추정 범위 밖"
        else -> "주변 위치 참고"
    }
}

internal data class StationLayer(val nearby: List<Nearby>, val total: Int, val custom: Int)

/** Use the primary RAT only. A licence number, park name, band or short label
 * is never a cell identifier. Restrict the search to a local neighbourhood. */
internal fun matchStations(
    visit: Observation, area: Candidate?, stations: Sequence<Station>, custom: Int = 0
): StationLayer {
    val phone = requireNotNull(visit.point)
    val mask = visit.signal.siteMask
    val center = area?.center?.coordinates()
    val carrier = Operator.read(visit.line.label.substringAfter('·', ""))
    val frequency = visit.signal.frequencyKHz()?.times(1000L)
    val matches = stations.mapNotNull { s ->
        if (s.mask and mask == 0 || s.cell.isNotEmpty() && s.cell != visit.signal.cell) return@mapNotNull null
        if (carrier != Operator.ALL && s.operator != Operator.ALL && carrier != s.operator) return@mapNotNull null
        val fromPhone = s.point.distanceFrom(phone)
        val fromCenter = center?.let { s.point.distanceFrom(it) }
        if (fromPhone > NEARBY_METRES && (fromCenter == null || fromCenter > NEARBY_METRES)) return@mapNotNull null
        Nearby(s, fromPhone.roundToInt(), fromCenter?.roundToInt(),
            fromCenter != null && fromCenter <= area.radius,
            s.cell.isNotEmpty(), carrier != Operator.ALL && carrier == s.operator,
            frequency != null && frequency == s.frequencyHz)
    }.sortedWith(compareByDescending<Nearby> { it.sameCode }
        .thenByDescending { it.inside }.thenByDescending { it.sameFrequency }.thenByDescending { it.sameOperator }
        .thenBy { it.centerDistance ?: it.distance }.thenBy { it.distance }
        .thenByDescending { it.station.source.ordinal }
        .thenBy { it.station.latE6 }.thenBy { it.station.lonE6 })
        .distinctBy { it.station.latE6 to it.station.lonE6 }.toList()
    return StationLayer(matches.take(MAX_NEARBY), matches.size, custom)
}
