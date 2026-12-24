package kr.sacheck.android

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class Recording { OFF, BANDS, CELLS, PLACES, SURVEY }

/** Local, install-specific labels. Never persist the underlying CI, NCI or operator number. */
class CellAliases(seed: ByteArray) {
    private val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(seed, "HmacSHA256")) }

    fun label(rat: Rat, mcc: String?, mnc: String?, id: Long): String? {
        if (mcc == null || mcc.length != 3 || mnc == null || mnc.length !in 2..3 ||
            !(mcc + mnc).all(Char::isDigit)) return null
        val range = when (rat) {
            Rat.NR -> 0L..68_719_476_735L
            Rat.LTE -> 0L..268_435_455L
            else -> return null
        }
        if (id !in range) return null
        return code("$rat/$mcc/$mnc/$id")
    }

    // Matching the shortest possible gNB prefix is only a prerequisite. Never
    // persist the actual prefix or treat a match as proof of a common antenna.
    internal fun family(cell: CellReference): String? {
        val area = cell.tac?.takeIf { it in 1..16_777_214 } ?: return null
        val prefix = cell.gnb(22)?.first?.takeIf { it > 0 } ?: return null
        return code("site22/${cell.mcc}/${cell.mnc}/$area/$prefix")
    }

    private fun code(input: String): String {
        val bytes = mac.doFinal(input.toByteArray())
        // The local tower index may compare many public entries with one historical code.
        val hex = "0123456789ABCDEF"
        return buildString(12) {
            for (i in 0 until 6) {
                val v = bytes[i].toInt() and 255
                append(hex[v ushr 4])
                append(hex[v and 15])
            }
        }
    }
}

data class Position(val lat: Double, val lon: Double, val accuracy: Int, val age: Int) {
    val valid get() = lat in -90.0..90.0 && lon in -180.0..180.0 && accuracy in 1..100 && age in 0..20
}

data class Signal(val mode: Mode, val band: String?, val cell: String?, val channel: Int?) {
    val channelLabel get() = channel?.let { (if (mode == Mode.SA) "NR-ARFCN" else "EARFCN") + " $it" }
    val cellLabel get() = cell?.take(8)
    val bands get() = band?.replace("+", " + ") ?: "밴드 미확인"
}

data class Observation(
    val line: Line, val at: Long, val signal: Signal, val before: Signal?, val point: Position?,
    val snapshot: TowerSnapshot? = null
) {
    val cellChanged get() = changed(before?.cell, signal.cell)
    val bandChanged get() = changed(before?.band, signal.band)
    val channelChanged get() = changed(before?.channel, signal.channel) ||
        (before != null && (before.mode == Mode.SA) != (signal.mode == Mode.SA) &&
            before.channel != null && signal.channel != null)
    val changes get() = buildList {
        if (cellChanged) add("셀")
        if (bandChanged) add("밴드")
        if (channelChanged) add("채널")
        if (before != null && before.mode != signal.mode) {
            add(if (before.mode.fallback && signal.mode.fallback) "5G 표시" else "모드")
        }
    }
    val title get() = when {
        before == null -> "첫 관측"
        changes.isNotEmpty() -> changes.joinToString("·") + " 변경"
        before != signal -> "신호 정보 확인"
        else -> "위치 확인"
    }
    val bandPath get() = if (bandChanged) "${before?.bands} → ${signal.bands}" else signal.bands
    val cellPath get() = when {
        cellChanged -> "셀 ${before?.cellLabel} → ${signal.cellLabel}"
        signal.cell != null -> "셀 ${signal.cellLabel}"
        else -> "셀 미확인"
    }
    val channelPath get() = if (channelChanged) "${before?.channelLabel} → ${signal.channelLabel}"
        else signal.channelLabel ?: "채널 미확인"

    private fun changed(a: Any?, b: Any?) = a != null && b != null && a != b
}

/** Keep a signal snapshot only on change. A later fix is never backdated to a handover. */
class ObservationTracker {
    private var last: Observation? = null
    private var gap: Long? = null
    private var recording = Recording.OFF

    fun clear() { last = null; gap = null }

    fun observe(r: Reading?, level: Recording, fix: Position?, wall: Long, mono: Long): Observation? {
        if (recording != level) { clear(); recording = level }
        if (level < Recording.CELLS || r == null || r.line.id < 0 || !r.band.active ||
            r.mode !in listOf(Mode.LTE, Mode.NSA, Mode.SA, Mode.UNKNOWN)) {
            clear()
            return null
        }
        if (last?.line?.id != r.line.id || gap?.let { mono - it > 12_000 } == true) clear()
        val b = r.band
        if (r.mode == Mode.UNKNOWN || (b.key == null && b.alias == null && b.channel == null)) {
            if (gap == null) gap = mono
            return null
        }
        gap = null
        val old = last
        val prior = old?.signal
        val signal = Signal(r.mode, b.key, b.alias, b.channel)
        val point = fix?.takeIf { level >= Recording.PLACES && it.valid }
        val view = Observation(r.line, wall, signal, prior, point)
        // An unavailable field is not a change. Never infer a cell from a known band alone.
        if (prior != null && view.changes.isEmpty()) {
            val gained = prior.band == null && signal.band != null ||
                prior.cell == null && signal.cell != null || prior.channel == null && signal.channel != null
            // Keep signal samples reachable after midnight or a large geographic jump,
            // without making ordinary movement look like a serving-cell transition.
            val newArea = level == Recording.SURVEY && point != null && old.point != null &&
                (old.at < dayStart(wall, 1) || point.distanceFrom(old.point) > SURVEY_RADIUS)
            if (!gained && !newArea && (old.point != null || point == null)) return null
        }
        last = view
        return view
    }
}
