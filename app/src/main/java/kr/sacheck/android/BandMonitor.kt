package kr.sacheck.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.telephony.AccessNetworkConstants
import android.telephony.CellIdentity
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthNr
import android.telephony.NetworkRegistrationInfo
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Base64
import java.security.SecureRandom

fun Context.preciseGranted() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
    PackageManager.PERMISSION_GRANTED
fun Context.locationEnabled() = getSystemService(LocationManager::class.java)?.isLocationEnabled == true
fun Context.canReadBands() = canReadPhone() && preciseGranted() && locationEnabled()

@Suppress("DEPRECATION")
private fun NetworkRegistrationInfo.registered() =
    if (Build.VERSION.SDK_INT >= 34) isNetworkRegistered else isRegistered

private fun CellIdentity.bandCell(secondary: Boolean, at: Long, tags: CellAliases?): BandCell? = when (this) {
    is CellIdentityNr -> BandCell(Rat.NR, bands.toList(), secondary, at,
        tags?.label(Rat.NR, mccString, mncString, nci),
        if (tags == null) null else nrarfcn.takeIf { it in 0..3_279_165 },
        reference = if (tags == null) null else CellReference.from(Rat.NR, mccString, mncString, nci, tac, pci))
    is CellIdentityLte -> BandCell(Rat.LTE, bands.toList(), secondary, at,
        tags?.label(Rat.LTE, mccString, mncString, ci.toLong()),
        if (tags == null) null else earfcn.takeIf { it in 0..262_143 },
        reference = if (tags == null) null else CellReference.from(Rat.LTE, mccString, mncString, ci.toLong(), tac, pci))
    else -> null
}

/** Only listen on the current subscription. getAllCellInfo can combine both SIMs. */
@SuppressLint("MissingPermission")
class BandMonitor(private val ctx: Context, private val changed: () -> Unit) {
    private var phone: TelephonyManager? = null
    private var callback: Cells? = null
    private var reports: List<BandCell> = emptyList()
    private var nextRequest = 0L
    private var detailed = false
    private var survey = false
    private val aliases by lazy {
        val settings = ctx.getSharedPreferences("cell_aliases", Context.MODE_PRIVATE)
        val stored = settings.getString("seed", null)
        val bytes = if (stored == null) ByteArray(32).also {
            SecureRandom().nextBytes(it)
            settings.edit().putString("seed", Base64.encodeToString(it, Base64.NO_WRAP)).apply()
        } else Base64.decode(stored, Base64.NO_WRAP)
        CellAliases(bytes)
    }
    private fun tags(secondary: Boolean) = if (detailed && !secondary) aliases else null

    private inner class Cells : TelephonyCallback(), TelephonyCallback.CellInfoListener {
        override fun onCellInfoChanged(info: List<CellInfo>) {
            if (callback !== this || !ctx.canReadBands()) return
            val next = info.mapNotNull { cell ->
                val status = cell.cellConnectionStatus
                val secondary = status == CellInfo.CONNECTION_SECONDARY_SERVING
                if (!secondary && status != CellInfo.CONNECTION_PRIMARY_SERVING && !cell.isRegistered)
                    return@mapNotNull null
                val entry = runCatching {
                    cell.cellIdentity.bandCell(secondary, cell.timestampMillis, tags(secondary))
                }.getOrNull() ?: return@mapNotNull null
                if (!survey || secondary || !cell.isRegistered || entry.alias == null) return@mapNotNull entry
                val measure = runCatching {
                    when (cell) {
                        is CellInfoLte -> cell.cellSignalStrength.let {
                            RadioMeasure.from(Rat.LTE, entry.at, it.rsrp, it.timingAdvance)
                        }
                        is CellInfoNr -> (cell.cellSignalStrength as? CellSignalStrengthNr)?.let {
                            val raw = if (Build.VERSION.SDK_INT >= 34)
                                runCatching { it.timingAdvanceMicros }.getOrNull() else null
                            RadioMeasure.from(Rat.NR, entry.at, it.ssRsrp, raw,
                                NrQuality.from(it.ssRsrq, it.ssSinr))
                        }
                        else -> null
                    }
                }.getOrNull()
                entry.copy(measure = measure)
            }
            val latest = reports.maxOfOrNull { it.at } ?: 0L
            if (next.isNotEmpty() && next.maxOf { it.at } < latest) return
            if (next != reports) { reports = next; changed() }
        }
    }

    fun watch(target: TelephonyManager?, includeCells: Boolean = false, measure: Boolean = false) {
        if (phone === target && detailed == includeCells && survey == measure) return
        stop()
        detailed = includeCells
        survey = measure
        if (target == null || !ctx.canReadBands()) return
        phone = target
        val cb = Cells()
        callback = cb
        // Some devices only support service-state lookup or explicit update requests.
        runCatching { target.registerTelephonyCallback(ctx.mainExecutor, cb) }
    }

    fun read(mode: Mode): BandReading {
        val tm = phone ?: return BandReading()
        val cb = callback ?: return BandReading()
        if (!ctx.canReadBands()) { stop(); return BandReading() }
        val now = SystemClock.elapsedRealtime()
        if (!mode.counts || mode == Mode.OTHER) {
            reports = emptyList()
            return BandReading(active = true)
        }
        if (now >= nextRequest) {
            nextRequest = now + if (survey) 15_000L else MINUTE
            runCatching {
                tm.requestCellInfoUpdate(ctx.mainExecutor, object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(info: List<CellInfo>) { cb.onCellInfoChanged(info) }
                })
            }
        }
        val registration = runCatching {
            tm.serviceState?.networkRegistrationInfoList?.firstOrNull {
                it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN &&
                    (it.domain and NetworkRegistrationInfo.DOMAIN_PS) != 0 && it.registered()
            }?.cellIdentity?.bandCell(false, now, tags(false))
        }.getOrNull()
        return servingBands(mode, reports, registration, now)
    }

    fun stop() {
        val cb = callback
        callback = null
        if (cb != null) runCatching { phone?.unregisterTelephonyCallback(cb) }
        reports = emptyList()
        detailed = false
        survey = false
        nextRequest = 0L
        phone = null
    }
}
