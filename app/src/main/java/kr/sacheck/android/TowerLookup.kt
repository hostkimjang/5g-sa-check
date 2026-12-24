package kr.sacheck.android

import android.content.Context
import android.util.Base64
import android.os.ParcelFileDescriptor
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.cos

/** A live request uses a single modem snapshot, history uses an immutable visit and its own alias. */
internal data class TowerQuery(
    val visit: Observation, val current: Boolean = false, val reference: CellReference? = null,
    val dbm: Int? = null, val distance: DistanceBand? = null, val quality: NrQuality? = null,
    val nrIndex: Int? = null
) {
    val phone get() = visit.point
    val cell get() = visit.signal.cell
    val line get() = visit.line
    val signal get() = visit.signal

    fun sameRegistration(other: TowerQuery?) = other != null && line.id == other.line.id &&
        cell == other.cell && reference == other.reference && signal == other.signal && current == other.current

    companion object {
        fun live(state: Live, level: Recording, wall: Long, mono: Long): TowerQuery? {
            val r = state.reading
            val b = r.band
            val rat = when (r.mode) {
                Mode.SA -> Rat.NR
                Mode.NSA, Mode.LTE -> Rat.LTE
                else -> return null
            }
            if (!state.running || !state.bandSession || level < Recording.CELLS || !b.active ||
                state.cycling || r.line.id < 0 || b.alias == null) return null
            val ref = b.reference?.takeIf { it.rat == rat }
            // The visible map refreshes between service callbacks. Age the original fix on
            // the monotonic clock so loss of GPS cannot keep an old phone pin or TA ring.
            val age = state.fixAt?.let { mono - it }
            val position = state.fix?.takeIf { level >= Recording.PLACES && state.locationActive && it.valid &&
                age != null && age in 0L..20_000L }
            val measure = b.measure?.takeIf { level == Recording.SURVEY && mono - it.at in 0..MEASURE_AGE }
            val distance = if (rat == Rat.LTE && measure?.ta != null && position != null &&
                age != null && age <= MEASURE_AGE && abs(mono - measure.at - age) <= 5_000)
                DistanceBand(position, measure.ta) else null
            val visit = Observation(r.line, wall, Signal(r.mode, b.key, b.alias, b.channel), null, position)
            return TowerQuery(visit, true, ref, measure?.dbm, distance,
                measure?.quality.takeIf { rat == Rat.NR }, measure?.nrIndex.takeIf { rat == Rat.NR })
        }

        fun historical(visit: Observation, sample: SurveySample? = null): TowerQuery {
            val point = sample?.point ?: visit.point
            // A movement sample has its own timestamp. Never inherit a different visit's pin.
            val saved = if (sample == null) visit.snapshot else sample.snapshot
            val timing = sample?.ta ?: saved?.ta
            val pulse = if (timing != null && point != null && visit.signal.mode.fallback)
                DistanceBand(point, timing) else null
            return TowerQuery(visit.copy(point = point, at = sample?.wall ?: visit.at, snapshot = saved),
                dbm = sample?.dbm ?: saved?.dbm, distance = pulse,
                quality = sample?.quality ?: saved?.quality, nrIndex = sample?.nrIndex ?: saved?.nrIndex)
        }
    }
}

internal data class TowerResult(
    val query: TowerQuery, val pin: SitePin?, val note: String, val ring: DistanceBand?,
    val alternatives: List<SitePin> = emptyList(), val saved: Boolean = false,
    val observations: List<SurveySample> = emptyList(),
    val cumulative: Boolean = false, val survey: SurveyResult? = null
) {
    val coordinates get() = pin?.takeUnless { it.provisional || it.sectors > 1 }?.point?.let {
        java.lang.String.format(java.util.Locale.ROOT, "%.5f, %.5f", it.lat, it.lon)
    }
    val separation get() = if (query.phone != null && pin != null && !pin.provisional && pin.sectors == 1)
        directionTo(requireNotNull(query.phone), pin.point) else null
    val title get() = when {
        alternatives.isNotEmpty() -> "기지국 후보 ${alternatives.size}곳"
        pin?.provisional == true -> "5G 기지국 · 넓은 후보"
        pin != null && pin.sectors > 1 -> "5G 기지국 · 다중 셀 후보"
        pin?.powerOnly == true -> "신호 세기 기반 추정"
        pin != null -> pin.source.label
        ring != null -> "LTE 거리 단서"
        else -> "기지국 위치 미확인"
    }
    fun bounds(): List<World> = buildList {
        fun include(point: Position, radius: Int) {
            val center = point.project()
            val step = radius / (40_075_016.69 * cos(Math.toRadians(point.lat.coerceIn(-85.0, 85.0))))
            add(center)
            if (radius > 0) {
                add(center.move(-step, -step))
                add(center.move(step, step))
            }
        }
        query.phone?.let { include(it, ring?.outer ?: 0) }
        pin?.let { include(it.point, it.radius ?: 0) }
        alternatives.forEach { include(it.point, 0) }
        observations.forEach { include(it.point, 0) }
        survey?.learning?.locations?.forEach { include(it, 0) }
        survey?.learning?.supporting?.forEach { include(it, 0) }
    }
    fun withPin(remote: SitePin): TowerResult {
        val result = checkedPin(remote, query.phone, ring)
        return if (result.pin == null) copy(note = result.reason)
            else copy(pin = remote, note = "온라인 자료의 셀 위치예요. 실제 안테나와 다를 수 있어요.")
    }
}

/** No nearest-site guessing. A labelled hint from a single TA has distance but no bearing. */
internal fun resolveTower(query: TowerQuery, local: Lookup, custom: SitePin?, area: Candidate?): TowerResult {
    val hint = query.distance
    val csv = custom?.let { checkedPin(it, query.phone, hint) }
    val measured = area?.let {
        SitePin(it.center.coordinates(), PinSource.ESTIMATE, it.used, radius = it.radius, powerOnly = it.powerOnly,
            provisional = it.provisional, sectors = it.sectors)
    }?.let { checkedPin(it, query.phone, hint) }
    val matched = local.pin?.takeIf { it.source == PinSource.DATABASE && it.areaMatched }
    val pin = csv?.pin ?: matched ?: measured?.pin ?: local.pin
    val note = when {
        pin?.source == PinSource.UPLOAD -> "가져온 파일에서 이 휴대폰의 셀 코드와 일치한 좌표예요."
        pin?.provisional == true -> "한 셀에서 ${pin.samples}곳을 측정했어요. 반경 약 ${pin.radius}m의 넓은 후보예요."
        pin != null && pin.sectors > 1 -> "셀 ${pin.sectors}개의 신호 ${pin.samples}건으로 추정했어요. 반경 약 ${pin.radius}m예요."
        pin?.source == PinSource.ESTIMATE -> {
            val method = if (pin.powerOnly) "신호 세기" else "TA"
            "같은 셀 ${pin.samples}곳의 $method 측정으로 추정했어요. 반경 약 ${pin.radius}m예요."
        }
        pin?.source == PinSource.RELATED -> "LTE 상위 20비트와 TAC가 같은 다른 셀 ${pin.samples}개의 평균이에요. 같은 기지국인지 확인되지 않았어요."
        pin?.source == PinSource.HISTORY -> "기기에 저장한 셀 코드와 일치해요. 과거 지역 코드(TAC)는 대조할 수 없어요."
        pin != null && !pin.areaMatched -> "셀 ID는 같지만 지역 코드(TAC)는 확인할 수 없어요."
        pin != null -> "망·통신사·TAC·셀 ID가 일치해요. 좌표는 관측 자료의 추정값이에요."
        local.reason.isNotEmpty() -> local.reason
        csv?.reason?.isNotEmpty() == true -> csv.reason
        measured?.reason?.isNotEmpty() == true -> measured.reason
        query.cell == null -> "관측한 주 셀 코드가 없어요."
        query.signal.mode == Mode.SA -> "일치하는 좌표가 없어요. 국내 5G 셀은 공개 자료에 드물게 수록돼요."
        else -> "셀 ID와 일치하는 좌표를 찾지 못했어요."
    }
    val alternatives = if (pin == null) local.alternatives.filter {
        checkedPin(it, query.phone, hint).pin != null
    } else emptyList()
    return TowerResult(query, pin, note, hint, alternatives)
}

internal fun TowerQuery.asRecorded(): TowerResult? {
    if (current || phone == null) return null
    val snapshot = visit.snapshot ?: return null
    val site = snapshot.pin
    val note = when {
        site == null && snapshot.places > 0 -> "당시 측정한 ${snapshot.places}곳만으로는 위치를 좁히지 못했어요."
        site == null -> "이 시점에 저장된 기지국 좌표가 없어요."
        site.source == PinSource.ESTIMATE ->
            "${snapshot.caption} · 반경 약 ${site.radius}m. 실제 안테나 위치는 다를 수 있어요."
        site.source == PinSource.RELATED -> "당시 같은 eNB로 추정한 셀 ${site.samples}개의 평균 위치예요."
        site.source == PinSource.UPLOAD -> "당시 가져온 파일에서 셀 코드가 일치했던 위치예요."
        else -> "당시 접속 셀과 일치한 자료의 추정 좌표예요. 실제 안테나와 다를 수 있어요."
    }
    return TowerResult(this, site, note, distance, saved = true)
}

/** Loaded lazily on the map's worker thread. The packaged data needs no Internet permission. */
internal class TowerDirectory(private val context: Context) {
    private var recent: NearbyCells? = null
    fun clear() { recent = null }

    private val catalog by lazy {
        context.assets.openFd(CELL_FILE).use { asset ->
            ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(asset.fileDescriptor)).use {
                CellCatalog(it.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length))
            }
        }
    }

    fun find(query: TowerQuery): Lookup {
        query.reference?.let { return catalog.current(it, query.phone, query.distance) }
        if (query.current) return Lookup(reason = "현재 주 셀의 식별 정보를 기다리고 있어요.")
        val phone = query.phone ?: return Lookup()
        if (query.cell == null) return Lookup()
        val seed = context.getSharedPreferences("cell_aliases", Context.MODE_PRIVATE)
            .getString("seed", null) ?: return Lookup()
        val area = recent?.takeIf { it.covers(query.signal, phone) } ?:
            catalog.nearby(query.signal, phone, CellAliases(Base64.decode(seed, Base64.NO_WRAP))).also { recent = it }
        val match = area.at(phone)
        return match.pin?.let { checkedPin(it, phone, query.distance) } ?: match
    }
}
