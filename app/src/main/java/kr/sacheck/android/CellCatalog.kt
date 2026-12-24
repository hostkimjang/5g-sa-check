package kr.sacheck.android

import java.nio.ByteBuffer
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

internal const val CELL_FILE = "kr-cells.bin"
private const val ENTRY = 24

internal enum class PinSource(val label: String) {
    DATABASE("셀 ID 일치"), HISTORY("셀 코드 일치"), RELATED("같은 eNB 추정"),
    UPLOAD("파일 셀 코드 일치"), ESTIMATE("이동 측정 추정"), ONLINE("온라인 셀 ID 일치")
}

internal data class SitePin(
    val point: Position, val source: PinSource, val samples: Int = 0, val vintage: Int = 0,
    val areaMatched: Boolean = false, val radius: Int? = null, val powerOnly: Boolean = false,
    val provisional: Boolean = false, val sectors: Int = 1
) {
    val isMls get() = vintage < 0
    val isPublic get() = vintage != 0 || source == PinSource.ONLINE
    val database get() = when {
        source == PinSource.ONLINE -> "OpenCellID 온라인"
        !isPublic -> ""
        else -> (if (isMls) "Mozilla MLS" else "OpenCellID") + " " +
            (abs(vintage) / 100) + "." + (abs(vintage) % 100).toString().padStart(2, '0')
    }
}

internal data class Lookup(val pin: SitePin? = null, val reason: String = "", val alternatives: List<SitePin> = emptyList())

/**
 * Sorted by RAT + MNC + full cell ID, then TAC. All entries are public, never user records.
 * Headerless, big endian; tools/prepare_cells.py defines the matching wire layout.
 */
internal class CellCatalog(bytes: ByteBuffer) {
    private val data = bytes.asReadOnlyBuffer()
    val size = data.limit() / ENTRY
    init { require(size > 0 && data.limit() % ENTRY == 0) }

    private fun key(i: Int) = data.getLong(i * ENTRY)
    private fun area(i: Int) = data.getInt(i * ENTRY + 8)
    private fun point(i: Int) = Position(data.getInt(i * ENTRY + 12) / 1e6,
        data.getInt(i * ENTRY + 16) / 1e6, 0, 0)
    private fun pin(i: Int, source: PinSource, areaMatched: Boolean = false): SitePin {
        val stamp = data.getShort(i * ENTRY + 22).toInt()
        val date = LocalDate.ofEpochDay(abs(stamp).toLong())
        val vintage = (date.year * 100 + date.monthValue) * if (stamp < 0) -1 else 1
        return SitePin(point(i), source, data.getShort(i * ENTRY + 20).toInt() and 65535,
            vintage, areaMatched)
    }
    private fun lower(target: Long): Int {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (key(mid) < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun current(cell: CellReference, phone: Position?, ring: DistanceBand?): Lookup {
        val wanted = cell.domesticKey ?: return Lookup(reason = "국내 수록망 밖의 회선이에요.")
        val start = lower(wanted)
        val end = lower(wanted + 1)
        if (end > start) {
            val i = (start until end).singleOrNull { cell.tac == null || area(it) == cell.tac }
                ?: return Lookup(reason = if (cell.tac == null) "같은 셀 ID의 지역이 여러 곳이에요."
                    else "같은 셀 ID의 등록 지역(TAC)이 달라요.")
            return checkedPin(pin(i, PinSource.DATABASE, cell.tac != null), phone, ring)
        }

        // Only for the common 20+8 LTE macro eNB layout. Never split 36-bit NCI heuristically.
        if (cell.rat == Rat.LTE && cell.tac != null && phone != null) {
            val base = wanted and 255L.inv()
            val indices = (lower(base) until lower(base + 256)).filter { area(it) == cell.tac }
            if (indices.size >= 2) {
                val pts = indices.map(::point)
                val center = Position(pts.map { it.lat }.average(), pts.map { it.lon }.average(), 0, 0)
                if (pts.all { it.distanceFrom(center) <= 300 } && phone.distanceFrom(center) <= 5_000) {
                    val recent = indices.map { pin(it, PinSource.RELATED) }
                    val stamp = recent.minBy { abs(it.vintage) }.vintage
                    // Keep attributions unambiguous when an older source and a newer one disagree.
                    if (recent.all { it.isMls == (stamp < 0) }) {
                        return checkedPin(SitePin(center, PinSource.RELATED, indices.size, stamp, true), phone, ring)
                    }
                }
            }
        }
        return Lookup()
    }

    /** Historical records only contain an installation-specific alias. Hash public candidates locally.
     * No operator, full cell ID or TAC is inferred for display from a historical record. */
    fun historical(signal: Signal, phone: Position, aliases: CellAliases): Lookup =
        nearby(signal, phone, aliases).at(phone)

    fun nearby(signal: Signal, phone: Position, aliases: CellAliases): NearbyCells {
        val hits = mutableListOf<SitePin>()
        val result = NearbyCells(signal, phone, hits)
        val tag = signal.cell?.takeIf { it.length == 12 } ?: return result
        if (phone.lat !in 31.8..39.2 || phone.lon !in 123.8..132.2) return result
        val rat = when (signal.mode) {
            Mode.SA -> Rat.NR
            Mode.LTE, Mode.NSA -> Rat.LTE
            else -> return result
        }
        val cut = lower(1000L shl 36)
        val rows = if (rat == Rat.NR) cut until size else 0 until cut
        val lat = (phone.lat * 1e6).roundToInt()
        val lon = (phone.lon * 1e6).roundToInt()
        val codes = mapOf(5L to "05", 6L to "06", 8L to "08", 10L to "10")
        var previous = -1L
        for (i in rows) {
            // Pad the bounds so moving between nearby samples can reuse this comparison.
            if (abs(data.getInt(i * ENTRY + 12) - lat) > 150000 ||
                abs(data.getInt(i * ENTRY + 16) - lon) > 195000) continue
            val k = key(i)
            if (k == previous || point(i).distanceFrom(phone) > MAX_DISTANCE + REUSE_RADIUS + 10) continue
            previous = k
            val mnc = codes[(k shr 36) % 1000] ?: continue
            if (aliases.label(rat, "450", mnc, k and ((1L shl 36) - 1)) == tag) {
                for (j in lower(k) until lower(k + 1)) hits.add(pin(j, PinSource.HISTORY))
            }
        }
        return result
    }
}

private const val MAX_DISTANCE = 15_000
private const val REUSE_RADIUS = 1000

/** Keep a single in-memory comparison for switching between the two map tabs or nearby samples.
 * Always recheck the actual distance and ambiguity at the selected point. */
internal class NearbyCells(private val signal: Signal, private val center: Position, private val hits: List<SitePin>) {
    fun covers(next: Signal, phone: Position) = next.cell == signal.cell && next.mode == signal.mode &&
        center.distanceFrom(phone) <= REUSE_RADIUS

    fun at(phone: Position): Lookup {
        val valid = hits.filter { it.point.distanceFrom(phone) <= MAX_DISTANCE }
        return if (valid.size > 1) Lookup(reason = "셀 코드가 여러 지역과 일치해요.",
            alternatives = valid.distinctBy { it.point }.sortedBy { it.point.distanceFrom(phone) }.take(8))
            else Lookup(valid.singleOrNull())
    }
}

internal data class DistanceBand(val phone: Position, val ta: Int) {
    init { require(ta in 0..1282) }
    val metres = (ta * LTE_TA_METRES).roundToInt()
    // One bin of quantization plus the reported horizontal accuracy. No multipath correction.
    private val tolerance = (LTE_TA_METRES / 2).roundToInt() + phone.accuracy
    val inner = (metres - tolerance).coerceAtLeast(0)
    val outer = metres + tolerance
    val label get() = if (ta == 0) "TA 0 · 근거리" else "TA $ta · 약 " + distanceText(metres)
}

internal fun distanceText(metres: Int): String = if (metres < 1000) "${metres}m"
    else java.lang.String.format(java.util.Locale.KOREA, "%.2fkm", metres / 1000.0)

internal fun directionTo(from: Position, to: Position): String {
    val metres = to.distanceFrom(from).roundToInt()
    if (metres <= from.accuracy) return "관측 위치와 겹침"
    val angle = Math.toDegrees(atan2(to.eastFrom(from), to.northFrom(from))).mod(360.0)
    val direction = listOf("북", "북동", "동", "남동", "남", "남서", "서", "북서")[
        (angle / 45).roundToInt() % 8]
    return "${direction}쪽  ·  " + distanceText(metres)
}

internal fun checkedPin(pin: SitePin, phone: Position?, ring: DistanceBand?): Lookup {
    if (phone != null && pin.point.distanceFrom(phone) > MAX_DISTANCE)
        return Lookup(reason = "자료의 좌표가 15km보다 멀어 표시하지 않았어요.")
    if (ring != null && abs(pin.point.distanceFrom(ring.phone) - ring.metres) >
        maxOf(800.0, ring.metres * .75 + ring.phone.accuracy)) {
        return Lookup(reason = "자료의 좌표가 TA 거리와 크게 달라 표시하지 않았어요.")
    }
    return Lookup(pin)
}
