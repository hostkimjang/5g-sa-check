package kr.sacheck.android

/** Downlink channel plans in 3GPP TS 36.101 §5.7.3 and TS 38.104 §5.4.2.
 * Match the reported primary band first. Never convert a secondary band using the anchor's channel.
 */
private data class LteBand(val first: Int, val last: Int, val lowMHz: Int)
private val lte = mapOf(
    "B1" to LteBand(0, 599, 2110), "B2" to LteBand(600, 1199, 1930),
    "B3" to LteBand(1200, 1949, 1805), "B4" to LteBand(1950, 2399, 2110),
    "B5" to LteBand(2400, 2649, 869), "B6" to LteBand(2650, 2749, 875),
    "B7" to LteBand(2750, 3449, 2620), "B8" to LteBand(3450, 3799, 925),
    "B28" to LteBand(9210, 9659, 758), "B38" to LteBand(37750, 38249, 2570),
    "B39" to LteBand(38250, 38649, 1880), "B40" to LteBand(38650, 39649, 2300),
    "B41" to LteBand(39650, 41589, 2496), "B42" to LteBand(41590, 43589, 3400),
    "B43" to LteBand(43590, 45589, 3600)
)
private val nr = mapOf(
    "n1" to (422000..434000 step 20), "n3" to (361000..376000 step 20),
    "n5" to (173800..178800 step 20), "n7" to (524000..538000 step 20),
    "n8" to (185000..192000 step 20), "n28" to (151600..160600 step 20),
    "n41" to (499200..537999 step 3), "n77" to (620000..680000),
    "n78" to (620000..653333), "n79" to (693334..733333)
)

fun Signal.frequencyKHz(): Int? {
    val n = channel ?: return null
    val bands = band?.substringBefore('+')?.split('/') ?: return null
    return when (mode) {
        Mode.SA -> {
            val supported = bands.mapNotNull(nr::get).any {
                n in it.first..it.last && (n-it.first) % it.step == 0
            }
            if (!supported) null else if (n < 600000) n * 5 else 3_000_000 + (n - 600000) * 15
        }
        Mode.NSA, Mode.LTE -> {
            val b = bands.mapNotNull(lte::get).singleOrNull { n in it.first..it.last } ?: return null
            b.lowMHz * 1000 + (n - b.first) * 100
        }
        else -> null
    }
}

val Signal.frequencyLabel: String? get() = frequencyKHz()?.let {
    val fraction = (it % 1000).toString().padStart(3, '0').trimEnd('0')
    val value = if (fraction.isEmpty()) "${it/1000}" else "${it/1000}.$fraction"
    "$value MHz"
}

val Observation.frequencyPath: String? get() {
    val current = signal.frequencyLabel ?: return null
    val previous = before?.frequencyLabel
    return if (channelChanged && previous != null && previous != current) "$previous → $current" else current
}
