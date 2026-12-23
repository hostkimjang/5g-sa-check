package kr.sacheck.android

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import kotlin.math.ceil

/** Only active in the user-started location foreground service. Keep one fix in memory. */
class LocationSampler(private val context: Context, private val changed: () -> Unit) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private var latest: Location? = null
    private var listener: LocationListener? = null
    private var retryAt = 0L
    val active get() = listener != null
    val measuredAt get() = latest?.let { it.elapsedRealtimeNanos / 1_000_000L }

    @SuppressLint("MissingPermission")
    fun update(enabled: Boolean) {
        if (!enabled || !context.canReadBands()) { stop(); return }
        val api = manager ?: return
        val started = SystemClock.elapsedRealtimeNanos()
        if (active || started < retryAt) return
        val cb = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener !== this || !context.canReadBands()) return
                if (location.elapsedRealtimeNanos < started || !location.hasAccuracy() ||
                    !location.accuracy.isFinite() || location.accuracy !in 0f..100f ||
                    location.elapsedRealtimeNanos < (latest?.elapsedRealtimeNanos ?: 0L)) return
                latest = location
                changed()
            }
            override fun onProviderDisabled(provider: String) {
                if (listener === this) { stop(); changed() }
            }
        }
        // A balanced fused request can stay network-only even when GPS is available.
        val request = LocationRequest.Builder(15_000L)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(8_000L).build()
        for (provider in listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER)) {
            try {
                if (!api.isProviderEnabled(provider)) continue
                api.requestLocationUpdates(provider, request, context.mainExecutor, cb)
                listener = cb
                return
            } catch (_: RuntimeException) { /* Some devices lack a fused provider. */ }
        }
        retryAt = started + 30_000_000_000L
    }

    fun snapshot(): Position? {
        val fix = latest ?: return null
        val age = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (!active || age !in 0L..20_000_000_000L) return null
        return Position(fix.latitude, fix.longitude, ceil(fix.accuracy).toInt().coerceAtLeast(1),
            (age / 1_000_000_000L).toInt()).takeIf { it.valid }
    }

    fun stop() {
        val old = listener
        listener = null
        latest = null
        retryAt = 0L
        if (old != null) runCatching { manager?.removeUpdates(old) }
    }
}
