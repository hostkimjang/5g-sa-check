package kr.sacheck.android

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

internal const val MEASURE_AGE = 12_000L

data class NrQuality(val rsrq: Int?, val sinr: Int?) {
    val text get() = listOfNotNull(rsrq?.let { "RSRQ $it dB" }, sinr?.let { "SINR $it dB" }).joinToString("  ·  ")
    companion object {
        fun from(rsrq: Int?, sinr: Int?): NrQuality? =
            NrQuality(rsrq?.takeIf { it in -43..20 }, sinr?.takeIf { it in -23..40 })
                .takeIf { it.rsrq != null || it.sinr != null }
    }
}

data class RadioMeasure(val at: Long, val dbm: Int?, val ta: Int?, val nrIndex: Int? = null,
                        val quality: NrQuality? = null) {
    companion object {
        fun from(rat: Rat, at: Long, power: Int, advance: Int?, quality: NrQuality? = null): RadioMeasure? {
            val dbm = when (rat) {
                Rat.LTE -> power.takeIf { it in -140..-43 }
                Rat.NR -> power.takeIf { it in -156..-31 }
                else -> return null
            }
            // Keep the two quantities distinct. An NR index alone is not a range.
            val ta = advance?.takeIf { rat == Rat.LTE && it in 0..1282 }
            val nr = advance?.takeIf { rat == Rat.NR && it in 1..3846 }
            if (at <= 0 || dbm == null && ta == null && nr == null) return null
            return RadioMeasure(at, dbm, ta, nr, quality.takeIf { rat == Rat.NR })
        }
    }
}

internal data class SurveyKey(val sub: Int, val cell: String, val channel: Int, val rat: Rat) {
    companion object {
        fun from(line: Line, signal: Signal): SurveyKey? {
            val cell = signal.cell ?: return null
            val channel = signal.channel ?: return null
            val rat = when (signal.mode) {
                Mode.LTE, Mode.NSA -> Rat.LTE
                Mode.SA -> Rat.NR
                else -> return null
            }
            if (line.id < 0 || cell.isBlank() || channel < 0) return null
            return SurveyKey(line.id, cell, channel, rat)
        }
    }
}

internal data class SurveySample(
    val point: Position, val wall: Long, val dbm: Int?, val ta: Int?, val nrIndex: Int? = null,
    val quality: NrQuality? = null, val snapshot: TowerSnapshot? = null
)

internal const val METRES_PER_DEGREE = 111195.0
internal fun Position.eastFrom(origin: Position) = ((lon - origin.lon + 540.0).mod(360.0) - 180.0) *
    METRES_PER_DEGREE * cos(Math.toRadians(origin.lat))
internal fun Position.northFrom(origin: Position) = (lat - origin.lat) * METRES_PER_DEGREE
internal fun Position.distanceFrom(origin: Position) = hypot(eastFrom(origin), northFrom(origin))

/** Use the same age, consent and accuracy limits for movement and transition measurements. */
internal fun RadioMeasure.matches(fix: Position, mono: Long, started: Long): Boolean {
    val age = mono - at
    val locationAge = fix.age * 1000L
    return fix.valid && fix.accuracy <= 35 && abs(fix.lat) <= 85.0 && locationAge <= MEASURE_AGE &&
        at >= started && mono - locationAge >= started && age in 0..MEASURE_AGE && abs(age - locationAge) <= 5_000
}

/** Extra samples never create transitions or contribute to dwell time. */
internal class SurveyRecorder {
    private var previous: Pair<SurveyKey, SurveySample>? = null
    private var lastReport = 0L
    var started = 0L
        private set

    fun clear() { previous = null; lastReport = 0; started = 0 }

    fun observe(reading: Reading?, level: Recording, fix: Position?, wall: Long, mono: Long):
        Pair<SurveyKey, SurveySample>? {
        if (level != Recording.SURVEY || reading == null) { clear(); return null }
        if (started == 0L) started = mono
        val band = reading.band
        if (!band.active || fix == null) return null
        val measure = band.measure?.takeIf { it.matches(fix, mono, started) } ?: return null
        val age = mono - measure.at
        val signal = Signal(reading.mode, band.key, band.alias, band.channel)
        val key = SurveyKey.from(reading.line, signal) ?: return null
        val prior = previous
        if (prior?.first == key) {
            if (measure.at - lastReport < 10_000L) return null
            val last = prior.second.point
            if (fix.distanceFrom(last) < maxOf(25, fix.accuracy + last.accuracy)) return null
        }
        val next = key to SurveySample(fix, wall - age, measure.dbm,
            measure.ta.takeIf { key.rat == Rat.LTE }, measure.nrIndex.takeIf { key.rat == Rat.NR },
            measure.quality.takeIf { key.rat == Rat.NR })
        lastReport = measure.at
        previous = next
        return next
    }
}
