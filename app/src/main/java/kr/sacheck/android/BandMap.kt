package kr.sacheck.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/** Native map with a local overlay. Observations are discrete points, not a reconstructed route. */
class BandMap(context: Context) : View(context) {
    private val screen get() = context as Screen
    var pick: (Int) -> Unit = {}
    var report: (Boolean) -> Unit = {}
    private val d = resources.displayMetrics.density
    private val tileSize = (256 * d).toDouble()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var visits = emptyList<Observation>()
    private var points = emptyList<World>()
    private var frame: MapFrame? = null
    private var focus = 0
    private var tiles: MapTiles? = null
    private val requests = linkedMapOf<RectF, Tile>()
    private val scale get() = (1 shl (frame?.zoom ?: 0)) * tileSize
    private val update = Runnable { tiles?.show(requests.values.toSet()); status() }
    private var failed = false
    private var pinching = false

    fun display(list: List<Observation>, index: Int, centerOnPoint: Boolean) {
        visits = list
        points = list.map { requireNotNull(it.point).project() }
        focus = index
        if (centerOnPoint) select(index, true) else fit()
    }

    fun resumeTiles() {
        if (tiles != null) return
        tiles = MapTiles(context) { invalidate(); status() }
        layoutTiles()
    }

    fun pauseTiles() {
        removeCallbacks(update)
        tiles?.close()
        tiles = null
    }

    fun retry() { tiles?.retry() }

    private fun status() {
        val unavailable = tiles?.unavailable == true
        if (unavailable != failed) { failed = unavailable; report(unavailable) }
    }

    fun fit() {
        if (width == 0 || height == 0 || points.isEmpty()) return
        frame = MapFrame.fit(points, (width - 116 * d) / tileSize, (height - 110 * d) / tileSize)
        layoutTiles()
    }

    fun select(index: Int, zoomIn: Boolean = false) {
        if (index !in points.indices) return
        focus = index
        frame = MapFrame(points[index], (frame?.zoom ?: 16).coerceAtLeast(if (zoomIn) 16 else 2))
        layoutTiles()
    }

    fun zoom(delta: Int, x: Float = width/2f, y: Float = height/2f) {
        val current = frame ?: return
        frame = current.zoomAt(current.zoom + delta, (x - width/2f)/tileSize, (y - height/2f)/tileSize)
        layoutTiles()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (frame == null) fit() else layoutTiles()
    }

    private fun layoutTiles() {
        val f = frame ?: return
        if (width == 0 || height == 0) return
        val n = 1 shl f.zoom
        val left = f.center.x * n - width / (2 * tileSize)
        val top = f.center.y * n - height / (2 * tileSize)
        requests.clear()
        for (y in floor(top).toInt() until ceil(top + height / tileSize).toInt()) {
            if (y !in 0 until n) continue
            for (x in floor(left).toInt() until ceil(left + width / tileSize).toInt()) {
                val a = ((x - left) * tileSize).roundToInt().toFloat()
                val b = ((y - top) * tileSize).roundToInt().toFloat()
                requests[RectF(a, b, a + tileSize.toFloat() + 1, b + tileSize.toFloat() + 1)] =
                    Tile(f.zoom, x.mod(n), y)
            }
        }
        removeCallbacks(update)
        postDelayed(update, 160)
        invalidate()
    }

    private fun px(p: World) = width/2f + (frame!!.center.offset(p) * scale).toFloat()
    private fun py(p: World) = height/2f + ((p.y - frame!!.center.y) * scale).toFloat()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(230, 237, 236))
        if (points.isEmpty() || frame == null) return
        pen.color = Color.WHITE
        pen.style = Paint.Style.FILL
        for ((box, key) in requests) {
            val image = tiles?.get(key)
            if (image != null) canvas.drawBitmap(image, null, box, pen)
            else {
                pen.color = Color.rgb(215, 226, 226)
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = d
                canvas.drawRect(box, pen)
                pen.color = Color.WHITE
                pen.style = Paint.Style.FILL
            }
        }
        val selected = visits[focus]
        val x = px(points[focus])
        val y = py(points[focus])
        val radius = selected.point!!.accuracyPixels(scale)
        pen.color = screen.markColor(selected.signal.mode, false)
        pen.alpha = 35
        canvas.drawCircle(x, y, radius, pen)
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = d
        pen.alpha = 130
        canvas.drawCircle(x, y, radius, pen)
        pen.style = Paint.Style.FILL
        for (i in points.indices.reversed()) {
            if (i == focus) continue
            val a = px(points[i])
            val b = py(points[i])
            pen.color = Color.WHITE
            canvas.drawCircle(a, b, 7.5f * d, pen)
            pen.color = screen.markColor(visits[i].signal.mode, false)
            canvas.drawCircle(a, b, 5.5f * d, pen)
        }
        pen.color = screen.navy
        canvas.drawCircle(x, y, 13*d, pen)
        pen.color = Color.WHITE
        canvas.drawCircle(x, y, 10*d, pen)
        pen.color = screen.markColor(selected.signal.mode, false)
        canvas.drawCircle(x, y, 7*d, pen)
        val text = listOfNotNull(selected.signal.mode.mark, selected.signal.band).joinToString(" · ")
        pen.textSize = 13 * d * resources.configuration.fontScale.coerceAtMost(1.4f)
        pen.isFakeBoldText = true
        val half = (pen.measureText(text)/2 + 12*d).coerceAtMost(width*.45f)
        pen.color = screen.navy
        canvas.drawRoundRect(x-half, y-53*d, x+half, y-21*d, 11*d, 11*d, pen)
        pen.color = Color.WHITE
        pen.textAlign = Paint.Align.CENTER
        val oldScale = pen.textScaleX
        pen.textScaleX = minOf(1f, (2*half-10*d) / pen.measureText(text))
        canvas.drawText(text, x, y-37*d-(pen.ascent()+pen.descent())/2, pen)
        pen.textScaleX = oldScale
        pen.isFakeBoldText = false
    }

    private val touch = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { zoom(1, e.x, e.y); return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (frame == null) return false
            val near = points.indices.minByOrNull { hypot(px(points[it])-e.x, py(points[it])-e.y) } ?: return false
            if (hypot(px(points[near])-e.x, py(points[near])-e.y) <= 24*d) pick(near)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val f = frame ?: return false
            if (!pinching) {
                frame = f.copy(center = f.center.move(dx / scale, dy / scale))
                layoutTiles()
            }
            return true
        }
    })
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var factor = 1f
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            factor = 1f
            pinching = true
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            factor *= detector.scaleFactor
            if (factor > 1.45f || factor < .69f) {
                val step = if (factor > 1) 1 else -1
                zoom(step, detector.focusX, detector.focusY)
                factor /= 2f.pow(step)
            }
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) { pinching = false }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        touch.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && !pinching) performClick()
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
