package kr.sacheck.android

import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.sinh
import kotlin.math.tan

/** Web Mercator coordinates are expressed as fractions of the world. */
data class World(val x: Double, val y: Double) {
    fun offset(other: World) = (other.x - x + 1.5).mod(1.0) - .5
    fun move(dx: Double, dy: Double) = World((x + dx).mod(1.0), (y + dy).coerceIn(0.0, 1.0))
    fun coordinates() = Position(Math.toDegrees(atan(sinh(PI * (1 - 2 * y)))), x * 360 - 180, 0, 0)
}

fun Position.project(): World {
    val radians = Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878))
    return World(((lon + 180) / 360).mod(1.0), ((1 - asinh(tan(radians)) / PI) / 2).coerceIn(0.0, 1.0))
}

fun Position.accuracyPixels(worldSize: Double) =
    (accuracy * worldSize / (40_075_016.69 * cos(Math.toRadians(lat.coerceIn(-85.0, 85.0))))).toFloat()

data class MapFrame(val center: World, val zoom: Int) {
    fun zoomAt(level: Int, dx: Double, dy: Double): MapFrame {
        val adjusted = level.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val scale = 1.0 / (1 shl zoom) - 1.0 / (1 shl adjusted)
        return MapFrame(center.move(dx * scale, dy * scale), adjusted)
    }

    companion object {
        const val MIN_ZOOM = 2
        const val MAX_ZOOM = 18
        fun fit(points: List<World>, widthTiles: Double, heightTiles: Double, maxZoom: Int = 16): MapFrame {
            val origin = points.first()
            val left = points.minOf(origin::offset)
            val right = points.maxOf(origin::offset)
            val top = points.minOf { it.y }
            val bottom = points.maxOf { it.y }
            val wx = widthTiles.coerceAtLeast(.2) / (right - left).coerceAtLeast(1e-8)
            val wy = heightTiles.coerceAtLeast(.2) / (bottom - top).coerceAtLeast(1e-8)
            val zoom = floor(log2(minOf(wx, wy))).toInt().coerceIn(MIN_ZOOM, maxZoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
            return MapFrame(origin.move((left + right) / 2, (top + bottom) / 2 - origin.y), zoom)
        }
    }
}

data class Tile(val z: Int, val x: Int, val y: Int) {
    init {
        require(z in MapFrame.MIN_ZOOM..MapFrame.MAX_ZOOM && x in 0 until (1 shl z) && y in 0 until (1 shl z))
    }
    val url get() = "https://tile.openstreetmap.org/$z/$x/$y.png"
}
