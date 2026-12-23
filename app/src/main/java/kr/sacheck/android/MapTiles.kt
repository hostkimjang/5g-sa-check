package kr.sacheck.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.http.HttpResponseCache
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Only the currently visible XYZ tile indices leave this screen. No geocoding or background sync. */
class MapTiles(context: Context, private val refresh: () -> Unit) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val tasks = Executors.newFixedThreadPool(2)
    private val images = LruCache<Tile, Bitmap>(48)
    private val pending = mutableSetOf<Tile>()
    private val failed = mutableSetOf<Tile>()
    @Volatile private var area: Set<Tile> = emptySet()
    @Volatile private var closed = false
    @Volatile private var throttled = false

    operator fun get(tile: Tile): Bitmap? = images.get(tile)
    val unavailable get() = area.any { it in failed || throttled && this[it] == null }

    fun show(visible: Set<Tile>) {
        if (closed) return
        area = visible
        failed.retainAll(visible)
        for (tile in visible) {
            if (throttled || tile in failed || this[tile] != null || !pending.add(tile)) continue
            tasks.execute {
                if (closed) return@execute
                val wanted = tile in area && !throttled
                val image = if (wanted) runCatching { fetch(tile) }.getOrNull() else null
                main.post {
                    if (closed) return@post
                    pending.remove(tile)
                    if (image != null) images.put(tile, image)
                    else if (wanted && tile in area) failed.add(tile)
                    if (!wanted && tile in area && !throttled) show(area)
                    refresh()
                }
            }
        }
    }

    private fun fetch(tile: Tile): Bitmap? {
        install(directory(app))
        if (closed || tile !in area) return null
        val req = URL(tile.url).openConnection() as HttpsURLConnection
        try {
            req.connectTimeout = 7000
            req.readTimeout = 8000
            req.instanceFollowRedirects = false
            req.useCaches = true
            req.setRequestProperty("User-Agent", "5G-SA-Check/${BuildConfig.VERSION_NAME} (kr.sacheck.android; +https://github.com/hostkimjang/5g-sa-check)")
            when (req.responseCode) {
                403, 429 -> { throttled = true; return null }
                200 -> Unit
                else -> return null
            }
            if (req.contentLength > 1024 * 1024 || req.contentType?.startsWith("image/png") != true) return null
            val bytes = req.inputStream.use { it.readBytes() }
            if (bytes.size > 1024 * 1024) return null
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
            if (info.outWidth != 256 || info.outHeight != 256) return null
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } finally { req.disconnect() }
    }

    fun retry() {
        failed.clear()
        show(area)
        refresh()
    }

    fun close() {
        closed = true
        area = emptySet()
        tasks.shutdownNow()
        images.evictAll()
    }

    companion object {
        fun directory(ctx: Context) = File(ctx.cacheDir, "street-tiles")
        // Android's HTTP cache respects Cache-Control, Expires and validators on HTTPS responses.
        @Synchronized private fun install(directory: File): HttpResponseCache =
            HttpResponseCache.getInstalled() ?: HttpResponseCache.install(directory, 32L * 1024 * 1024)

        @Synchronized fun clearCache(directory: File): Boolean = try {
            if (directory.exists()) install(directory).delete()
            true
        } catch (_: IOException) { false }
    }
}
