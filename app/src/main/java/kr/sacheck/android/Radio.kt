package kr.sacheck.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager

fun Context.canReadPhone() = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
    PackageManager.PERMISSION_GRANTED

fun Context.airplane() =
    Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

fun Context.route(): Route {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return Route.NONE
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return Route.NONE
    return androidRoute(caps::hasTransport)
}

fun androidRoute(has: (Int) -> Boolean): Route =
    transport(
        vpn = has(NetworkCapabilities.TRANSPORT_VPN),
        mobile = has(NetworkCapabilities.TRANSPORT_CELLULAR),
        wifi = has(NetworkCapabilities.TRANSPORT_WIFI),
        wired = has(NetworkCapabilities.TRANSPORT_ETHERNET)
    )

fun Int.rat(): Rat = when (this) {
    TelephonyManager.NETWORK_TYPE_NR -> Rat.NR
    TelephonyManager.NETWORK_TYPE_LTE -> Rat.LTE
    TelephonyManager.NETWORK_TYPE_UNKNOWN, TelephonyManager.NETWORK_TYPE_IWLAN -> Rat.UNKNOWN
    else -> Rat.OTHER
}

private fun TelephonyDisplayInfo?.badge(): Badge {
    if (this == null) return Badge.MISSING
    return when (overrideNetworkType) {
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> Badge.FIVE_G
        else -> Badge.OTHER
    }
}

fun Context.managerFor(id: Int): TelephonyManager =
    requireNotNull(getSystemService(TelephonyManager::class.java)).createForSubscriptionId(id)

/** Read-only. A removed or remapped SIM is never reported as disconnected. */
internal fun Context.dataForSlot(sim: SimSlot): PeerData? = runCatching {
    if (!sim.valid || SubscriptionManager.getSlotIndex(sim.id) != sim.slot) return null
    val state = when (managerFor(sim.id).dataState) {
        TelephonyManager.DATA_CONNECTED -> PeerData.CONNECTED
        TelephonyManager.DATA_DISCONNECTED -> PeerData.DISCONNECTED
        TelephonyManager.DATA_CONNECTING, TelephonyManager.DATA_DISCONNECTING,
        TelephonyManager.DATA_HANDOVER_IN_PROGRESS, TelephonyManager.DATA_SUSPENDED -> PeerData.OTHER
        else -> return null
    }
    state.takeIf { SubscriptionManager.getSlotIndex(sim.id) == sim.slot }
}.getOrNull()

@SuppressLint("MissingPermission")
fun Context.simPlan(id: Int): SimPlan? = runCatching {
    val sims = requireNotNull(getSystemService(SubscriptionManager::class.java))
    SimPlan.create(id, sims.completeActiveSubscriptionInfoList.map {
        SimSlot(it.subscriptionId, it.simSlotIndex)
    })
}.getOrNull()

/** Run once during monitoring and again just before changing the user data setting. */
@SuppressLint("MissingPermission")
fun Context.guard(tm: TelephonyManager, route: Route): Guard {
    val telecom = requireNotNull(getSystemService(TelecomManager::class.java))
    val audio = requireNotNull(getSystemService(AudioManager::class.java))
    return Guard(
        active = SubscriptionManager.getActiveDataSubscriptionId(),
        default = SubscriptionManager.getDefaultDataSubscriptionId(),
        enabled = tm.isDataEnabled,
        airplane = airplane(),
        route = route,
        idle = !telecom.isInCall && audio.mode == AudioManager.MODE_NORMAL &&
            tm.callStateForSubscription == TelephonyManager.CALL_STATE_IDLE,
        roaming = tm.isNetworkRoaming,
        connected = tm.dataState == TelephonyManager.DATA_CONNECTED,
    )
}

/** All telephony callbacks are serialized on the main looper. Never reuse a display hint across SIMs. */
@SuppressLint("MissingPermission")
class Radio(
    private val ctx: Context,
    private val flightChanged: () -> Unit,
    private val dataConnection: (Int, Boolean) -> Unit,
    private val changed: () -> Unit
) {
    private val prefs = Options(ctx)
    private val bandMonitor = BandMonitor(ctx, changed)
    var bandsEnabled = false
    private val base = requireNotNull(ctx.getSystemService(TelephonyManager::class.java))
    private val sims = requireNotNull(ctx.getSystemService(SubscriptionManager::class.java))
    private val connectivity = requireNotNull(ctx.getSystemService(ConnectivityManager::class.java))
    private var tm: TelephonyManager? = null
    private var watched = -1
    private var listener: LineEvents? = null
    private var display: TelephonyDisplayInfo? = null
    private val carrierNames = mutableMapOf<Int, String>()

    private val active = object : TelephonyCallback(), TelephonyCallback.ActiveDataSubscriptionIdListener {
        override fun onActiveDataSubscriptionIdChanged(subId: Int) = changed()
    }
    private val simChange = object : SubscriptionManager.OnSubscriptionsChangedListener() {
        override fun onSubscriptionsChanged() = changed()
    }
    private val net = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) flightChanged() else changed()
        }
    }

    private inner class LineEvents : TelephonyCallback(),
        TelephonyCallback.DisplayInfoListener, TelephonyCallback.DataConnectionStateListener,
        TelephonyCallback.ServiceStateListener, TelephonyCallback.UserMobileDataStateListener,
        TelephonyCallback.CallStateListener {
        override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
            if (this != listener) return
            display = info
            changed()
        }
        override fun onDataConnectionStateChanged(state: Int, networkType: Int) {
            if (this != listener) return
            when (state) {
                TelephonyManager.DATA_DISCONNECTED -> dataConnection(watched, false)
                TelephonyManager.DATA_CONNECTED -> dataConnection(watched, true)
                // A handover, suspension or pending connection does not establish an outage.
                TelephonyManager.DATA_CONNECTING, TelephonyManager.DATA_DISCONNECTING,
                TelephonyManager.DATA_HANDOVER_IN_PROGRESS, TelephonyManager.DATA_SUSPENDED,
                TelephonyManager.DATA_UNKNOWN -> Unit
            }
            changed()
        }
        override fun onServiceStateChanged(state: ServiceState) = changed()
        override fun onUserMobileDataStateChanged(enabled: Boolean) = changed()
        override fun onCallStateChanged(state: Int) = changed()
    }

    fun start() {
        val filter = IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED).apply {
            addAction(SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(receiver, filter)
        sims.addOnSubscriptionsChangedListener(ctx.mainExecutor, simChange)
        base.registerTelephonyCallback(ctx.mainExecutor, active)
        connectivity.registerDefaultNetworkCallback(net, android.os.Handler(ctx.mainLooper))
    }

    private fun watch(id: Int) {
        if (watched == id) return
        bandMonitor.stop()
        listener?.let { cb -> runCatching { tm?.unregisterTelephonyCallback(cb) } }
        watched = -1
        tm = null
        display = null
        listener = null
        if (!SubscriptionManager.isValidSubscriptionId(id)) return
        val next = base.createForSubscriptionId(id)
        val cb = LineEvents()
        next.registerTelephonyCallback(ctx.mainExecutor, cb)
        listener = cb
        tm = next
        watched = id
    }

    fun sample(previous: Line = Line.NONE): Reading {
        if (ctx.airplane()) {
            // Keep the last known line for the interruption even if the modem is already off.
            bandMonitor.stop()
            return Reading(previous, Mode.AIRPLANE, runCatching { ctx.route() }.getOrDefault(Route.NONE),
                Mode.AIRPLANE.label, Mode.AIRPLANE.label)
        }
        val actual = SubscriptionManager.getActiveDataSubscriptionId()
        val id = if (SubscriptionManager.isValidSubscriptionId(actual)) actual
            else SubscriptionManager.getDefaultDataSubscriptionId()
        val info = if (SubscriptionManager.isValidSubscriptionId(id)) sims.getActiveSubscriptionInfo(id) else null
        watch(if (info == null) -1 else id)
        val flight = ctx.airplane()
        val route = ctx.route()
        val phone = tm
        val recording = if (bandsEnabled) prefs.recording else Recording.OFF
        bandMonitor.watch(if (bandsEnabled && ctx.canReadBands() && !flight) phone else null,
            recording >= Recording.CELLS, recording == Recording.SURVEY)
        if (phone == null || info == null) {
            val mode = if (flight) Mode.AIRPLANE else Mode.NO_SIM
            return Reading(Line.NONE, mode, route, mode.label, mode.label)
        }
        val slot = if (info.simSlotIndex >= 0) "SIM ${info.simSlotIndex + 1}" else "SIM"
        // Use the carrier name only, never the user-editable SIM alias or a phone number.
        val carrier = phone.simOperatorName.orEmpty().ifBlank { info.carrierName?.toString().orEmpty() }
            .trim().take(24)
        if (!flight && carrier.isNotBlank() &&
            carrier.lowercase() !in setOf("no service", "emergency calls only", "서비스 없음", "긴급전화만 가능")) {
            carrierNames[id] = carrier
        }
        val name = carrierNames[id].orEmpty()
        val line = Line(id, if (name.isBlank()) slot else "$slot · $name")
        val packet = phone.dataNetworkType.rat()
        val raw = display?.networkType?.rat() ?: Rat.UNKNOWN
        val mode = classify(true, flight, phone.isDataEnabled, packet, raw, display.badge())
        val reason = when (mode) {
            Mode.SA -> "안드로이드가 데이터 망을 5G NR로 보고했어요."
            Mode.NSA -> "데이터 망은 LTE이고 통신사 표시는 5G예요. 실제 5G 보조 연결은 다를 수 있어요."
            Mode.LTE -> "데이터 망은 LTE이고 5G 표시가 없어요."
            Mode.UNKNOWN -> "데이터 망과 통신사 표시를 확인하고 있어요."
            else -> mode.label
        }
        val guard = if (mode.fallback || mode == Mode.UNKNOWN)
            runCatching { ctx.guard(phone, route) }.getOrNull() else null
        fun block(automatic: Boolean): String? = when {
            !mode.fallback && mode != Mode.UNKNOWN -> "NSA 또는 LTE일 때 사용할 수 있어요."
            guard == null -> "통화 또는 회선 상태를 확인할 수 없어요."
            else -> guard.blocked(id, prefs.allowVpn, automatic) ?: mode.label.takeIf { mode == Mode.UNKNOWN }
        }
        return Reading(line, mode, route, reason, block(true), block(false), bandMonitor.read(mode),
            awaitingData = guard != null && (guard.awaitingData(id, prefs.allowVpn) ||
                mode == Mode.UNKNOWN && guard.blocked(id, prefs.allowVpn) == null))
    }

    fun close() {
        bandMonitor.stop()
        watch(-1)
        runCatching { base.unregisterTelephonyCallback(active) }
        runCatching { sims.removeOnSubscriptionsChangedListener(simChange) }
        runCatching { connectivity.unregisterNetworkCallback(net) }
        runCatching { ctx.unregisterReceiver(receiver) }
    }
}
