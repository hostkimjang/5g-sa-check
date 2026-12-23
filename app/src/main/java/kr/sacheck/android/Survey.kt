package kr.sacheck.android

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

internal const val MEASURE_AGE = 12_000L

data class RadioMeasure(val at: Long, val dbm: Int?, val ta: Int?, val nrIndex: Int? = null) {
    companion object {
        fun from(rat: Rat, at: Long, power: Int, advance: Int?): RadioMeasure? {
            val dbm = when (rat) {
                Rat.LTE -> power.takeIf { it in -140..-43 }
                Rat.NR -> power.takeIf { it in -156..-31 }
                else -> return null
            }
            // Keep the two quantities distinct. An NR index alone is not a range.
            val ta = advance?.takeIf { rat == Rat.LTE && it in 0..1282 }
            val nr = advance?.takeIf { rat == Rat.NR && it in 1..3846 }
            if (at <= 0 || dbm == null && ta == null && nr == null) return null
            return RadioMeasure(at, dbm, ta, nr)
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
    val point: Position, val wall: Long, val dbm: Int?, val ta: Int?, val nrIndex: Int? = null
)

internal const val METRES_PER_DEGREE = 111195.0
internal fun Position.eastFrom(origin: Position) = ((lon - origin.lon + 540.0).mod(360.0) - 180.0) *
    METRES_PER_DEGREE * cos(Math.toRadians(origin.lat))
internal fun Position.northFrom(origin: Position) = (lat - origin.lat) * METRES_PER_DEGREE
internal fun Position.distanceFrom(origin: Position) = hypot(eastFrom(origin), northFrom(origin))

/** Extra samples never create transitions or contribute to dwell time. */
internal class SurveyRecorder {
    private var previous: Pair<SurveyKey, SurveySample>? = null
    private var lastReport = 0L
    private var started = 0L

    fun clear() { previous = null; lastReport = 0; started = 0 }

    fun observe(reading: Reading?, level: Recording, fix: Position?, wall: Long, mono: Long):
        Pair<SurveyKey, SurveySample>? {
        if (level != Recording.SURVEY || reading == null) { clear(); return null }
        if (started == 0L) started = mono
        val band = reading.band
        if (!band.active || fix == null || !fix.valid || fix.accuracy > 35 || fix.age > 12 ||
            abs(fix.lat) > 85.0) return null
        val measure = band.measure ?: return null
        val age = mono - measure.at
        if (measure.at < started || age !in 0..MEASURE_AGE || abs(age - fix.age * 1000L) > 5_000 ||
            mono - fix.age * 1000L < started) return null
        val signal = Signal(reading.mode, band.key, band.alias, band.channel)
        val key = SurveyKey.from(reading.line, signal) ?: return null
        val prior = previous
        if (prior?.first == key) {
            if (measure.at - lastReport < 10_000L) return null
            val last = prior.second.point
            if (fix.distanceFrom(last) < maxOf(25, fix.accuracy + last.accuracy)) return null
        }
        val next = key to SurveySample(fix, wall - age, measure.dbm,
            measure.ta.takeIf { key.rat == Rat.LTE }, measure.nrIndex.takeIf { key.rat == Rat.NR })
        lastReport = measure.at
        previous = next
        return next
    }
}
