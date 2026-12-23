package kr.sacheck.android

/** A current registration can be shown on screen. Only the installation-specific alias is journalled. */
data class BandCell(
    val rat: Rat, val numbers: List<Int>, val secondary: Boolean, val at: Long,
    val alias: String? = null, val channel: Int? = null, val measure: RadioMeasure? = null,
    val reference: CellReference? = null
) {
    val label: String? get() {
        val prefix = when (rat) { Rat.LTE -> "B"; Rat.NR -> "n"; else -> return null }
        return numbers.filter { it in 1..1024 }.distinct().sorted()
            .joinToString("/") { "$prefix$it" }.ifEmpty { null }
    }
}

data class BandReading(
    val active: Boolean = false, val key: String? = null,
    val alias: String? = null, val channel: Int? = null, val measure: RadioMeasure? = null,
    val reference: CellReference? = null
) {
    val label get() = key?.replace("+", " + ")
    val nrSecondary get() = key?.startsWith("B") == true && key.contains("+n")
}

const val MAX_CELL_AGE = 90_000L

/** The data RAT determines the primary cell. Never infer a 5G band from branding. */
fun servingBands(mode: Mode, cells: List<BandCell>, registration: BandCell?, now: Long): BandReading {
    val empty = BandReading(active = true)
    val rat = when (mode) {
        Mode.SA -> Rat.NR
        Mode.NSA, Mode.LTE -> Rat.LTE
        else -> return empty
    }
    val fresh = cells.filter { now - it.at in 0..MAX_CELL_AGE }
    val candidates = fresh.filter { !it.secondary && it.rat == rat }
    val primary = registration?.takeIf { it.rat == rat && !it.secondary }
    val reports = candidates.filter {
        primary == null || (primary.alias == null || it.alias == primary.alias) &&
            (primary.channel == null || it.channel == primary.channel) &&
            (primary.label == null || it.label == primary.label)
    }
    val anchor = primary ?: candidates.singleOrNull()
    val label = primary?.label ?: reports.mapNotNull { it.label }.distinct().singleOrNull()
    // Avoid joining a new registration to stale CA/NR data from another serving cell.
    val secondary = if (label != null && candidates.size == 1 && reports.singleOrNull()?.label == label) {
        fresh.filter { it.secondary && (it.rat == rat || it.rat == Rat.NR) }
            .mapNotNull { it.label }.filter { it != label }.distinct().sorted()
    } else emptyList()
    val key = label?.let { (listOf(it) + secondary).joinToString("+") }
    val fallback = reports.singleOrNull()?.takeIf { candidates.size == 1 }
    val alias = anchor?.alias ?: fallback?.alias
    val channel = anchor?.channel ?: fallback?.channel
    val measure = fallback?.measure?.takeIf {
        alias != null && fallback.alias == alias && channel != null && fallback.channel == channel &&
            now - it.at in 0..MEASURE_AGE && it.at == fallback.at
    }
    // A separately reported neighbour or a stale callback cannot supply an ID for a new registration.
    val identity = anchor?.reference?.takeIf { alias != null && anchor.alias == alias && it.rat == rat }
    return BandReading(true, key, alias, channel, measure, identity)
}

/** A missing callback during a brief handover does not add fictitious time to either band. */
class BandTransitions {
    private var line = -1
    private var last: String? = null
    private var gap: Long? = null

    fun observe(r: Reading?, now: Long): Event? {
        if (r == null || !r.band.active || r.line.id < 0 || r.mode !in tracked) {
            clear()
            return null
        }
        if (r.line.id != line || gap?.let { now - it > 12_000 } == true) clear()
        line = r.line.id
        val key = r.band.key
        if (key == null) {
            if (gap == null) gap = now
            return null
        }
        gap = null
        val old = last
        last = key
        if (old == null || old == key) return null
        return Event(EventType.BAND_CHANGE, r.mode, note = "$old → $key")
    }

    fun clear() { line = -1; last = null; gap = null }

    companion object {
        private val tracked = setOf(Mode.UNKNOWN, Mode.SA, Mode.NSA, Mode.LTE)
    }
}
