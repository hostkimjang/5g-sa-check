package kr.sacheck.android

import kotlin.math.abs
import kotlin.math.roundToInt

/** A frozen, local observation. No modem identifiers, free text, online replies or keys. */
@ConsistentCopyVisibility
data class TowerSnapshot internal constructor(
    internal val pin: SitePin?, val dbm: Int?, val ta: Int?, val nrIndex: Int?,
    val quality: NrQuality?, val places: Int
) {
    internal val caption get() = when {
        pin == null && ta != null -> "LTE 거리 단서 · TA $ta"
        pin == null -> "기지국 위치 미확인"
        pin.provisional -> "넓은 후보 · ${pin.samples}곳"
        pin.sectors > 1 -> "다중 셀 후보 · 셀 ${pin.sectors}개"
        pin.powerOnly -> "세기로 추정 · ${pin.samples}곳"
        pin.source == PinSource.ESTIMATE -> "TA로 추정 · ${pin.samples}곳"
        else -> pin.source.label
    }

    /** Explicit wire format. Keep the source at the front for deleting imported positions. */
    internal fun encode(): String {
        require(pin?.source != PinSource.ONLINE && pin?.source != PinSource.HISTORY)
        val extended = pin != null && (pin.provisional || pin.sectors > 1)
        val base = listOf(pin?.source?.name ?: "NONE", if (extended) 2 else 1, pin?.point?.lat?.times(1e6)?.roundToInt(),
            pin?.point?.lon?.times(1e6)?.roundToInt(), pin?.samples, pin?.vintage,
            if (pin?.areaMatched == true) 1 else 0, pin?.radius, if (pin?.powerOnly == true) 1 else 0,
            dbm, ta, nrIndex, quality?.rsrq, quality?.sinr, places).joinToString("|") { it?.toString().orEmpty() }
        return if (extended) "$base|${if (pin!!.provisional) 1 else 0}|${pin.sectors}" else base
    }

    companion object {
        internal fun decode(value: String?): TowerSnapshot? {
            val f = value?.takeIf { it.length <= 160 }?.split('|') ?: return null
            val extended = f.size == 17 && f[1] == "2"
            if (!extended && (f.size != 15 || f[1] != "1")) return null
            if (extended && (f[0] != "ESTIMATE" || f[8] != "1" || f[15] !in listOf("0", "1"))) return null
            val sectors = if (extended) f[16].toIntOrNull()?.takeIf { it in 1..3 } ?: return null else 1
            val provisional = extended && f[15] == "1"
            if (extended && provisional != (sectors == 1)) return null
            val pin = if (f[0] == "NONE") null else {
                val source = PinSource.entries.firstOrNull { it.name == f[0] } ?: return null
                if (source == PinSource.HISTORY || source == PinSource.ONLINE) return null
                val lat = f[2].toIntOrNull()?.takeIf { abs(it.toLong()) <= 85_000_000 } ?: return null
                val lon = f[3].toIntOrNull()?.takeIf { abs(it.toLong()) <= 180_000_000 } ?: return null
                val count = f[4].toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
                val vintage = f[5].toIntOrNull()?.takeIf { it in -999912..999912 } ?: return null
                val radius = f[7].toIntOrNull()?.takeIf { it in 1..15000 }
                if (source == PinSource.ESTIMATE && radius == null) return null
                SitePin(Position(lat / 1e6, lon / 1e6, 0, 0), source, count, vintage,
                    f[6] == "1", radius, f[8] == "1", provisional, sectors)
            }
            return TowerSnapshot(pin, f[9].toIntOrNull()?.takeIf { it in -156..-31 },
                f[10].toIntOrNull()?.takeIf { it in 0..1282 }, f[11].toIntOrNull()?.takeIf { it in 1..3846 },
                NrQuality.from(f[12].toIntOrNull(), f[13].toIntOrNull()),
                f[14].toIntOrNull()?.takeIf { it in 0..160 } ?: return null)
        }
    }
}

/** Save only measurements that were available with a valid, consented fix at this event. */
internal fun snapshotQuery(visit: Observation, reading: Reading, level: Recording, mono: Long,
                           sample: SurveySample? = null, started: Long = 0): TowerQuery? {
    val phone = visit.point?.takeIf { it.valid && level >= Recording.PLACES } ?: return null
    val rat = when {
        visit.signal.mode == Mode.SA -> Rat.NR
        visit.signal.mode.fallback -> Rat.LTE
        else -> return null
    }
    val b = reading.band
    if (reading.line.id != visit.line.id || reading.mode != visit.signal.mode || !b.active ||
        b.alias == null || b.alias != visit.signal.cell || b.channel != visit.signal.channel) return null
    val report = b.measure?.takeIf { level == Recording.SURVEY && it.matches(phone, mono, started) }
    val pointSample = sample?.takeIf { level == Recording.SURVEY && it.point == phone && it.wall == visit.at }
    val timing = (pointSample?.ta ?: report?.ta)?.takeIf { rat == Rat.LTE }
    return TowerQuery(visit, true, b.reference?.takeIf { it.rat == rat }, pointSample?.dbm ?: report?.dbm,
        timing?.let { DistanceBand(phone, it) },
        (pointSample?.quality ?: report?.quality).takeIf { rat == Rat.NR },
        (pointSample?.nrIndex ?: report?.nrIndex).takeIf { rat == Rat.NR })
}
