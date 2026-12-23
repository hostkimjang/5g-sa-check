package kr.sacheck.android

import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.roundToInt

internal class StationInputError(val detail: String) : Exception()

internal fun InputStream.stationText(limit: Int): String {
    val output = java.io.ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val read = read(chunk)
        if (read < 0) break
        if (Thread.interrupted()) throw InterruptedException()
        if (output.size() + read > limit) throw StationInputError("자료가 너무 커요. 범위를 줄여 주세요.")
        output.write(chunk, 0, read)
    }
    return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString().removePrefix("\uFEFF")
}

internal fun stationE6(value: String, latitude: Boolean): Int {
    val coordinate = value.toDouble()
    require(if (latitude) coordinate in 32.0..39.0 else coordinate in 124.0..132.0)
    return (coordinate * 1e6).roundToInt()
}

/** Deliberately narrow numeric CSV format. No addresses, free text or raw identifiers are retained. */
internal fun readStations(text: String, aliases: CellAliases?): List<Station> {
    val rows = text.lineSequence().iterator()
    if (!rows.hasNext()) throw StationInputError("비어 있는 파일이에요.")
    val columns = rows.next().removePrefix("\uFEFF").lowercase(Locale.ROOT).split(',').map { it.trim() }
    val allowed = setOf("lat", "lon", "service", "operator", "frequency_hz", "mcc", "mnc", "cell_id")
    if (!columns.containsAll(listOf("lat", "lon", "service")) || !allowed.containsAll(columns) ||
        columns.size != columns.distinct().size)
        throw StationInputError("첫 줄의 열 이름을 확인해 주세요. lat,lon,service 세 열이 필요해요.")
    val result = mutableListOf<Station>()
    var line = 1
    while (rows.hasNext()) {
        line++
        val row = rows.next()
        if (row.isBlank()) continue
        if (result.size >= MAX_STATIONS) throw StationInputError("한 번에 최대 20,000행까지 읽을 수 있어요.")
        try {
            require(row.length <= 200)
            val fields = row.split(',').map { it.trim() }
            require(fields.size == columns.size)
            fun field(key: String) = fields.getOrNull(columns.indexOf(key)).orEmpty()
            val mask = when (field("service").uppercase(Locale.ROOT)) {
                "4G", "LTE" -> 1
                "5G", "NR" -> 2
                else -> throw IllegalArgumentException()
            }
            val operator = Operator.read(field("operator"))
            require(operator != Operator.ALL || field("operator").isEmpty())
            val hz = field("frequency_hz").ifEmpty { "0" }.toLong()
            val hasId = listOf("mcc", "mnc", "cell_id").any { field(it).isNotEmpty() }
            val cell = if (!hasId) "" else {
                val tags = aliases ?: throw StationInputError("셀 ID가 있는 파일은 접속 셀 기록을 시작한 뒤 불러오세요.")
                requireNotNull(tags.label(if (mask == 1) Rat.LTE else Rat.NR,
                    field("mcc"), field("mnc"), field("cell_id").toLong()))
            }
            result.add(Station(stationE6(field("lat"), true), stationE6(field("lon"), false), mask,
                "가져온 무선국", SiteSource.CSV, operator, hz, cell))
        } catch (_: IllegalArgumentException) {
            throw StationInputError("${line}행의 위도·경도, 망 종류와 선택 열을 확인해 주세요. 저장한 행은 없어요.")
        }
    }
    if (result.isEmpty()) throw StationInputError("가져올 좌표가 없어요.")
    return result.distinct()
}
