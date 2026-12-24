package kr.sacheck.android

/** The packet radio, the carrier's icon and the Internet route answer different questions. */
enum class Rat { NR, LTE, OTHER, UNKNOWN }
enum class Badge { FIVE_G, OTHER, MISSING }

enum class Mode(val mark: String, val label: String, val counts: Boolean = false) {
    SA("SA", "5G 단독 모드", true),
    NSA("NSA", "5G 비단독 모드 · 추정", true),
    LTE("LTE", "LTE 기반 · 5G 표시 없음", true),
    OTHER("기타", "그 외 이동통신망", true),
    UNKNOWN("확인 중", "망 정보를 기다리고 있어요"),
    OFF("꺼짐", "모바일 데이터 꺼짐"),
    AIRPLANE("비행기", "비행기 모드"),
    NO_SIM("SIM 없음", "데이터 SIM을 확인해 주세요");

    val fallback get() = this == NSA || this == LTE
}

fun classify(
    hasLine: Boolean,
    airplane: Boolean,
    enabled: Boolean?,
    packet: Rat,
    displayBase: Rat,
    badge: Badge,
): Mode = when {
    airplane -> Mode.AIRPLANE
    !hasLine -> Mode.NO_SIM
    enabled == false -> Mode.OFF
    packet == Rat.NR -> Mode.SA
    packet == Rat.OTHER -> Mode.OTHER
    packet != Rat.LTE -> Mode.UNKNOWN
    // Wait for the display callback for *this* subscription. A delayed NR indicator from SA
    // mustn't be paired with a fresh LTE reading while a handover is in flight.
    badge == Badge.MISSING || displayBase != Rat.LTE -> Mode.UNKNOWN
    badge == Badge.FIVE_G -> Mode.NSA
    else -> Mode.LTE
}

data class Line(val id: Int, val label: String) {
    companion object { val NONE = Line(-1, "데이터 SIM 대기 중") }
}

enum class Route(val label: String, val vpn: Boolean = false) {
    MOBILE("모바일 데이터"), WIFI("Wi-Fi 사용 중"),
    VPN_MOBILE("VPN · 모바일 데이터", true), VPN_WIFI("VPN · Wi-Fi", true),
    VPN_UNKNOWN("VPN · 경로 미확인", true), VPN_MIXED("VPN · 복수 경로", true),
    OTHER("다른 연결 사용 중"), NONE("인터넷 경로 없음");

    val canOptIn get() = this == VPN_MOBILE || this == VPN_UNKNOWN
}

fun transport(vpn: Boolean, mobile: Boolean, wifi: Boolean, wired: Boolean): Route = when {
    !vpn && wifi -> Route.WIFI
    !vpn && mobile && !wired -> Route.MOBILE
    !vpn -> Route.OTHER
    wired || (wifi && mobile) -> Route.VPN_MIXED
    wifi -> Route.VPN_WIFI
    mobile -> Route.VPN_MOBILE
    else -> Route.VPN_UNKNOWN
}

data class Reading(
    val line: Line = Line.NONE,
    val mode: Mode = Mode.UNKNOWN,
    val route: Route = Route.NONE,
    val reason: String = "모바일 망 정보를 받는 중이에요.",
    val block: String? = "회선을 확인하고 있어요.",
    val manualBlock: String? = block,
    val band: BandReading = BandReading(),
    // An observation may wait for a transport. This never grants permission to switch it.
    val awaitingData: Boolean = false,
)

enum class EventType {
    MODE, LOSS, BACK, AUTO, MANUAL, TOGGLED, FAILED, RECOVERED, STILL_LOW, UNVERIFIED, SKIPPED, BAND_CHANGE,
    INTERRUPTED, AIRPLANE_SA, RADIO_TOGGLED, RADIO_SA, RADIO_STILL_LOW, RADIO_UNVERIFIED,
    RADIO_INTERRUPTED, RADIO_RESTORED, RADIO_PEER_LOSS, FOLLOW_UP_CANCELLED,
    FLIGHT_TOGGLED, FLIGHT_STILL_LOW, FLIGHT_UNVERIFIED
}

data class Event(
    val type: EventType, val mode: Mode, val duration: Long = 0, val note: String = ""
)

const val MINUTE = 60_000L
const val COUNTDOWN = 15_000L
const val OBSERVE_AFTER = 90_000L

/** Automatic retries require a confirmed 90 s result. Old holds need explicit user consent. */
enum class AutoHold {
    NONE, LEGACY, RESUMED, UNVERIFIED, STILL_LOW, SKIPPED;

    fun permits(dismissed: Boolean, repeat: Boolean): Boolean = when (this) {
        NONE -> !dismissed
        STILL_LOW, RESUMED -> repeat
        else -> false
    }

    // Manual attempts after skipping must not re-enable automation for this episode.
    fun reserved() = if (this == SKIPPED) SKIPPED else UNVERIFIED

    fun observed(type: EventType): AutoHold = when {
        this != UNVERIFIED -> this
        type == EventType.STILL_LOW || type == EventType.RADIO_STILL_LOW ||
            type == EventType.FLIGHT_STILL_LOW -> STILL_LOW
        else -> this
    }
}

enum class AutoLimit(val key: String, val defaultValue: Int) {
    INTERVAL("auto_interval_minutes", 30),
    DAILY("auto_daily_cap", 3);

    fun valueOrDefault(value: Int) = value.takeIf { it in range } ?: defaultValue

    companion object {
        val range = 1..1440
        fun parse(text: String): Int? = text.trim().takeIf { it.all(Char::isDigit) }
            ?.toIntOrNull()?.takeIf { it in range }
    }
}

/** Pure, monotonic state machine, one active data subscription at a time. */
class FallbackTracker {
    var line = -1
        private set
    var mode = Mode.UNKNOWN
        private set
    var modeSince = 0L
        private set
    var lowSince: Long? = null
        private set
    var leftSa = false
        private set
    var dismissed = false
        private set
    var notified = false
        private set
    private var lastKnown: Mode? = null
    private var gap: Long? = null
    var safeSince: Long? = null
        private set
    private var safeRoute: Route? = null
    private var lostAt: Long? = null
    private var pendingAt: Long? = null
    private var pendingKind = ""
    private var pendingRadio = false
    private var assisted = false
    private var flightLine = -1
    private var flightEnded: Long? = null
    private var watchFlight = false
    var flightCount = 0
        private set
    var saCount = 0
        private set

    fun observe(r: Reading, now: Long): List<Event> {
        val events = mutableListOf<Event>()
        // Flight mode can temporarily hide the subscription. End the data-only observation
        // before processing that change. A fresh radio registration is a separate observation.
        if (r.mode == Mode.AIRPLANE && mode != Mode.AIRPLANE) {
            flightCount++
            watchFlight = false
            flightLine = if (line >= 0) line else r.line.id
            flightEnded = null
            pendingAt?.let {
                events.add(Event(if (pendingRadio) EventType.RADIO_INTERRUPTED else EventType.INTERRUPTED,
                    r.mode, now - it, pendingKind))
            }
            pendingAt = null
        }
        if (r.mode != Mode.AIRPLANE && mode == Mode.AIRPLANE && flightLine >= 0) {
            flightEnded = now
        }
        if ((r.line.id >= 0 && r.line.id != flightLine) || r.mode == Mode.OFF) {
            flightLine = -1
            flightEnded = null
            watchFlight = false
        }
        val changeLine = line != r.line.id
        if (changeLine) {
            line = r.line.id
            lastKnown = null
            pendingAt = null
            gap = null
            resetEpisode()
        }
        if (changeLine || mode != r.mode) {
            mode = r.mode
            modeSince = now
            if (mode == Mode.SA) saCount++
            if (line >= 0) events.add(Event(EventType.MODE, mode))
        }
        if (!mode.counts) {
            if (gap == null) gap = now
            safeSince = null
            if (mode == Mode.OFF || mode == Mode.AIRPLANE) assisted = true
        }
        // Bridge brief radio resets, including our own data cycle. Never continue a timer
        // across a long period without a reading, a SIM change or a monitoring stop.
        if (gap?.let { now - it > 45_000L } == true) {
            lastKnown = null
            resetEpisode()
        }
        if (mode.counts) {
            gap = null
            if (mode.fallback) {
                if (lowSince == null) {
                    lowSince = now
                    leftSa = lastKnown == Mode.SA
                    if (leftSa) {
                        lostAt = now
                        events.add(Event(EventType.LOSS, mode))
                    }
                }
                if (r.block != null) safeSince = null
                else if (safeSince == null || safeRoute != r.route) safeSince = now
                safeRoute = r.route
            } else {
                if (mode == Mode.SA) {
                    lostAt?.let {
                        events.add(Event(EventType.BACK, mode, now - it,
                            if (!assisted && pendingAt == null && flightEnded == null) UNASSISTED else ""))
                    }
                }
                resetEpisode()
            }
            lastKnown = mode
        }
        pendingAt?.let { start ->
            val age = now - start
            val type = when {
                age > OBSERVE_AFTER + 10_000L -> EventType.UNVERIFIED
                mode == Mode.SA && age <= OBSERVE_AFTER -> EventType.RECOVERED
                age >= OBSERVE_AFTER -> if (mode.fallback) EventType.STILL_LOW else EventType.UNVERIFIED
                else -> null
            }
            if (type != null) {
                val outcome = if (!pendingRadio) type else when (type) {
                    EventType.RECOVERED -> EventType.RADIO_SA
                    EventType.STILL_LOW -> EventType.RADIO_STILL_LOW
                    else -> EventType.RADIO_UNVERIFIED
                }
                events.add(Event(outcome, mode, age, pendingKind))
                pendingAt = null
            }
        }
        flightEnded?.let { end ->
            val elapsed = now - end
            if (mode == Mode.SA && line == flightLine && elapsed <= OBSERVE_AFTER) {
                events.add(Event(EventType.AIRPLANE_SA, mode, elapsed))
                flightEnded = null
                watchFlight = false
            } else if (elapsed >= OBSERVE_AFTER) {
                if (watchFlight && line == flightLine) {
                    val low = elapsed <= OBSERVE_AFTER + 10_000 && mode.fallback
                    events.add(Event(if (low) EventType.FLIGHT_STILL_LOW else EventType.FLIGHT_UNVERIFIED, mode, elapsed))
                }
                flightEnded = null
                watchFlight = false
            }
        }
        return events
    }

    private fun resetEpisode() {
        lowSince = null
        safeSince = null
        lostAt = null
        leftSa = false
        assisted = false
        dismissed = false
        notified = false
    }

    fun needsNotice(now: Long, wait: Long): Boolean =
        mode.fallback && !dismissed && !notified && lowSince?.let { now - it >= wait } == true

    fun markNotified() { notified = true }
    fun remainingSafeWait(now: Long, wait: Long) = safeSince?.let { it + wait - now }

    fun canSchedule(now: Long, wait: Long, includeInitial: Boolean,
                    hold: AutoHold = AutoHold.NONE, repeat: Boolean = false): Boolean =
        mode.fallback && hold.permits(dismissed, repeat) && (leftSa || includeInitial) &&
            pendingAt == null && !watchFlight && safeSince?.let { now - it >= wait } == true

    fun skip() { dismissed = true }
    fun startingAttempt() {
        skip()
        assisted = true
        flightEnded = null
        watchFlight = false
    }
    fun awaitResult(now: Long, automatic: Boolean = false, radio: Boolean = false) {
        flightEnded = null
        pendingAt = now
        assisted = true
        pendingRadio = radio
        pendingKind = if (automatic) "자동" else "수동"
    }
    // A fast SA recovery can already have been recorded before the helper returns.
    // Reuse the observed OFF edge. Never start another 90-second window on callback.
    fun watchFlightResult() {
        watchFlight = flightEnded != null && line >= 0 && line == flightLine
    }
    fun remainingObservation(now: Long): Long? =
        (if (watchFlight) flightEnded else pendingAt)?.let { it + OBSERVE_AFTER - now }
}

const val UNASSISTED = "no_action"

/** Wall times survive process restarts. A backward clock change mustn't create extra attempts. */
data class Limit(
    val lastTry: Long,
    val attemptsToday: Int,
    val intervalMinutes: Int = AutoLimit.INTERVAL.defaultValue,
    val dailyCap: Int = AutoLimit.DAILY.defaultValue
) {
    val remainingToday get() = (dailyCap - attemptsToday).coerceAtLeast(0)
    val usage get() = "오늘 ${attemptsToday}회 사용 · ${remainingToday}회 남음"

    fun remaining(nowWall: Long, automatic: Boolean): Long {
        if (lastTry <= 0) return 0
        val delay = if (automatic) intervalMinutes * MINUTE else MINUTE
        return (delay - (nowWall - lastTry)).coerceAtLeast(0)
    }

    fun untilWarning(nowWall: Long, safeSince: Long, now: Long, wait: Long): Long =
        maxOf(remaining(nowWall, true), safeSince + wait - now)

    fun blocked(nowWall: Long, automatic: Boolean): String? {
        val left = remaining(nowWall, automatic)
        return when {
            automatic && remainingToday == 0 ->
                "오늘 자동 재연결 ${attemptsToday}회 사용 · 하루 한도 ${dailyCap}회에 도달했어요."
            left > 0 -> {
                val wait = formatDuration(left + 999)
                if (automatic) "자동 재연결 대기 · $wait 남음" else "$wait 뒤 다시 시도해 주세요."
            }
            else -> null
        }
    }
}

/** All checks must be positive. No fall-through to another SIM or to a global data command. */
data class Guard(
    val active: Int, val default: Int, val enabled: Boolean, val airplane: Boolean,
    val route: Route, val idle: Boolean, val roaming: Boolean, val connected: Boolean,
) {
    fun awaitingData(target: Int, allowVpn: Boolean): Boolean =
        target >= 0 && active == target && default == target && enabled && !airplane && idle && !roaming &&
            when (route) {
                Route.NONE -> true
                Route.VPN_UNKNOWN -> allowVpn
                Route.VPN_MOBILE -> allowVpn && !connected
                Route.MOBILE -> !connected
                else -> false
            }

    fun blocked(target: Int, allowVpn: Boolean = false, automatic: Boolean = true): String? = when {
        target < 0 || active != target || default != target -> "기본 SIM과 실제 데이터 SIM이 같아야 해요."
        airplane || !enabled -> "비행기 모드와 모바일 데이터 설정을 확인하세요."
        !idle -> "통화 중에는 재연결하지 않아요."
        roaming -> "로밍 중에는 재연결하지 않아요."
        route == Route.WIFI || route == Route.VPN_WIFI -> "Wi-Fi를 사용하는 동안은 재연결을 보류해요."
        route == Route.VPN_MIXED -> "VPN의 연결 경로가 여러 개이거나 유선 연결이 있어 재연결을 보류해요."
        route.vpn && !allowVpn -> "설정에서 ‘VPN 사용 중 재연결 허용’을 켜 주세요."
        route == Route.VPN_UNKNOWN && automatic -> "VPN의 연결 경로가 보이지 않아 수동 재연결만 가능해요."
        !route.vpn && route != Route.MOBILE -> "모바일 데이터를 주 연결로 쓸 때만 시도해요."
        !connected -> "데이터 연결이 안정된 뒤 다시 시도하세요."
        else -> null
    }
}
