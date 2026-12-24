package kr.sacheck.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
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

internal fun signalColor(dbm: Int?) = when {
    dbm == null -> Color.rgb(90, 100, 117)
    dbm >= -90 -> Color.rgb(0, 121, 104)
    dbm >= -105 -> Color.rgb(212, 126, 16)
    else -> Color.rgb(187, 68, 78)
}

/** Native map with a local overlay. Observations are discrete points, not a reconstructed route. */
class BandMap(context: Context) : View(context) {
    private val screen get() = context as Screen
    var pick: (Int) -> Unit = {}
    var pickSample: (Int) -> Unit = {}
    var pickSite: (Int) -> Unit = {}
    var pinSite: (Position) -> Unit = {}
    var report: (Boolean) -> Unit = {}
    private val d = resources.displayMetrics.density
    private val tileSize = (256 * d).toDouble()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var visits = emptyList<Observation>()
    private var points = emptyList<World>()
    private var survey: SurveyResult? = null
    private var tower: TowerResult? = null
    private var tracking = false
    private var samples = emptyList<World>()
    private var sitePoints: List<World>? = null
    private var selectedSite = -1
    private var highlight = -1
    private val dash = DashPathEffect(floatArrayOf(7 * d, 5 * d), 0f)
    private var frame: MapFrame? = null
    private var focus = 0
    private var tiles: MapTiles? = null
    private val requests = linkedMapOf<RectF, Tile>()
    private val scale get() = (1 shl (frame?.zoom ?: 0)) * tileSize
    private val update = Runnable { tiles?.show(requests.values.toSet()); status() }
    private var failed = false
    private var pinching = false

    fun display(list: List<Observation>, index: Int, centerOnPoint: Boolean) {
        tower = null
        tracking = false
        sitePoints = null
        survey = null
        samples = emptyList()
        visits = list
        points = list.map { requireNotNull(it.point).project() }
        focus = index
        if (centerOnPoint) select(index, true) else fit()
    }

    internal fun displaySurvey(result: SurveyResult) {
        tracking = false
        tower = null
        sitePoints = null
        survey = result
        samples = result.samples.map { it.point.project() }
        highlight = result.strongest ?: if (samples.isNotEmpty()) 0 else -1
        fit()
    }

    internal fun displaySites(result: SurveyResult, layer: StationLayer, selection: Int) {
        tracking = false
        tower = null
        survey = result
        samples = result.samples.map { it.point.project() }
        sitePoints = layer.nearby.map { it.station.point.project() }
        selectedSite = selection
        fit()
    }

    internal fun displayTower(result: TowerResult?, standalone: Boolean, recenter: Boolean = true) {
        tracking = standalone
        tower = result
        sitePoints = null
        if (standalone) survey = null
        if (standalone && result?.pin == null && result?.query?.phone == null) {
            frame = null
            requests.clear()
            removeCallbacks(update)
            invalidate()
        } else if (recenter || frame == null) fit() else invalidate()
    }

    internal fun centerTower() {
        val p = tower?.pin?.point?.project() ?: return
        frame = MapFrame(p, 17)
        layoutTiles()
    }

    internal fun centerAlternative(i: Int) {
        val point = tower?.alternatives?.getOrNull(i)?.point ?: return
        frame = MapFrame(point.project(), 17)
        layoutTiles()
    }

    fun focusSite(i: Int, zoom: Boolean) {
        val p = sitePoints?.getOrNull(i) ?: return
        selectedSite = i
        if (frame != null && (zoom || px(p) !in 38*d..width-38*d || py(p) !in 67*d..height-34*d)) {
            frame = frame?.copy(center = p, zoom = if (zoom) 17 else requireNotNull(frame).zoom)
            layoutTiles()
        } else invalidate()
    }

    fun highlightSample(i: Int) {
        if (i !in samples.indices) return
        highlight = i
        if (frame == null) return
        val p = samples[i]
        if (px(p) !in 40*d..width-40*d || py(p) !in 66*d..height-34*d) {
            frame = frame?.copy(center = p)
            layoutTiles()
        } else invalidate()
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
        if (width == 0 || height == 0 || (points.isEmpty() && !tracking)) return
        val shown = when {
            tracking -> emptyList()
            survey == null -> points
            else -> buildList {
                if (sitePoints == null) {
                    if (samples.isEmpty()) add(points[focus]) else addAll(samples)
                    survey?.learning?.locations?.forEach { add(it.project()) }
                    survey?.learning?.supporting?.forEach { add(it.project()) }
                } else {
                    add(points[focus])
                    addAll(sitePoints.orEmpty())
                }
                survey?.candidate?.let {
                    val delta = it.radius / it.metresPerWorld
                    add(it.center.move(-delta, -delta))
                    add(it.center.move(delta, delta))
                }
            }
        } + tower?.bounds().orEmpty()
        if (shown.isEmpty()) return
        val detail = (tracking || survey != null) && shown.size > 1
        frame = MapFrame.fit(shown, (width - 116 * d) / tileSize, (height - 140 * d) / tileSize,
            if (detail) MapFrame.MAX_ZOOM else 16)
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
        if ((points.isEmpty() && !tracking) || frame == null) {
            if (tracking) badge(canvas, width/2f, height/2f,
                if (tower == null) "현재 접속 셀 확인 중" else "표시할 좌표를 기다려요", screen.navy)
            return
        }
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
        if (tracking) { tower?.let { drawTower(canvas, it, true) }; return }
        sitePoints?.let { drawSites(canvas, it); return }
        survey?.let { drawSignal(canvas, it); return }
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

    private fun drawSites(canvas: Canvas, sites: List<World>) {
        drawZone(canvas, survey?.candidate, label = false)
        val anchor = points[focus]
        val x = px(anchor)
        val y = py(anchor)
        pen.color = screen.navy
        canvas.drawCircle(x, y, 10*d, pen)
        pen.color = Color.WHITE
        canvas.drawCircle(x, y, 8*d, pen)
        pen.color = screen.mint
        canvas.drawCircle(x, y, 6*d, pen)
        val color = Color.rgb(27, 82, 171)
        fun marker(i: Int) {
            val sx = px(sites[i])
            val sy = py(sites[i])
            val chosen = i == selectedSite
            val r = if (chosen) 15*d else 11*d
            pen.color = if (chosen) screen.navy else color
            pen.strokeWidth = 2*d
            canvas.drawLine(sx, sy - 3*d, sx, sy - 13*d, pen)
            val cy = sy - r - 7*d
            canvas.drawCircle(sx, cy, r + 2*d, pen)
            pen.color = if (chosen) color else Color.WHITE
            canvas.drawCircle(sx, cy, r, pen)
            pen.color = if (chosen) Color.WHITE else color
            pen.isFakeBoldText = true
            pen.textSize = if (chosen) 15*d else 12*d
            pen.textAlign = Paint.Align.CENTER
            canvas.drawText((i + 1).toString(), sx, cy - (pen.ascent() + pen.descent())/2, pen)
            pen.isFakeBoldText = false
        }
        for (i in sites.indices.reversed()) if (i != selectedSite) marker(i)
        if (selectedSite in sites.indices) marker(selectedSite)
        val above = sites.getOrNull(selectedSite)?.let { hypot(px(it) - x, py(it) - y - 52*d) < 42*d } == true
        badge(canvas, x, y + (if (above) -45 else 30)*d, "관측점", screen.navy)
    }

    private fun drawZone(canvas: Canvas, candidate: Candidate?, label: Boolean = true) {
        if (candidate != null) {
            val zoneColor = when {
                candidate.sectors > 1 -> Color.rgb(41, 87, 168)
                candidate.powerOnly -> Color.rgb(179, 84, 6)
                else -> Color.rgb(82, 64, 183)
            }
            val x = px(candidate.center)
            val y = py(candidate.center)
            val r = (scale * candidate.radius / candidate.metresPerWorld).toFloat()
            pen.color = zoneColor
            pen.alpha = if (candidate.provisional) 26 else 42
            canvas.drawCircle(x, y, r, pen)
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = 2.4f*d
            pen.alpha = 230
            pen.pathEffect = dash
            canvas.drawCircle(x, y, r, pen)
            pen.pathEffect = null
            pen.style = Paint.Style.FILL
            if (label) badge(canvas, x, y, candidate.label, zoneColor)
        }
    }

    private fun drawLearning(canvas: Canvas, info: NrLearning?, showTrend: Boolean) {
        if (info == null) return
        fun dot(p: Position, color: Int) {
            val pos = p.project()
            pen.color = Color.WHITE
            canvas.drawCircle(px(pos), py(pos), 5.5f*d, pen)
            pen.color = color
            canvas.drawCircle(px(pos), py(pos), 3.8f*d, pen)
        }
        info.locations.forEach { dot(it, Color.rgb(100, 111, 121)) }
        info.supporting.forEach { dot(it, Color.rgb(41, 87, 168)) }
        val (weak, strong) = info.trend?.takeIf { showTrend } ?: return
        val a = weak.project()
        val b = strong.project()
        val dx = px(b) - px(a)
        val dy = py(b) - py(a)
        val length = hypot(dx, dy)
        if (length < 40*d) return
        val ux = dx / length
        val uy = dy / length
        val tipX = px(b) - ux * 15*d
        val tipY = py(b) - uy * 15*d
        for (halo in listOf(true, false)) {
            pen.strokeWidth = (if (halo) 5f else 2.5f)*d
            pen.color = if (halo) Color.WHITE else Color.rgb(0, 111, 105)
            canvas.drawLine(px(a), py(a), tipX, tipY, pen)
            for (sign in listOf(-1, 1)) canvas.drawLine(tipX, tipY, tipX - (ux*10 + sign*uy*6)*d,
                tipY - (uy*10 - sign*ux*6)*d, pen)
        }
    }

    private fun drawSignal(canvas: Canvas, result: SurveyResult) {
        val candidate = result.candidate
        drawZone(canvas, candidate)
        drawLearning(canvas, result.learning, candidate == null)
        tower?.let { drawTower(canvas, it, false) }
        if (samples.isEmpty()) {
            val x = px(points[focus])
            val y = py(points[focus])
            pen.color = screen.navy
            canvas.drawCircle(x, y, 6*d, pen)
            badge(canvas, x, y + if (siteAbove(y)) 26*d else -26*d, "휴대폰 관측점", screen.navy)
            return
        }
        for (i in samples.indices) {
            if (i == highlight) continue
            val x = px(samples[i])
            val y = py(samples[i])
            pen.color = Color.WHITE
            canvas.drawCircle(x, y, 7.5f*d, pen)
            pen.color = signalColor(result.samples[i].dbm)
            canvas.drawCircle(x, y, 5.5f*d, pen)
        }
        val reading = result.samples[highlight]
        val x = px(samples[highlight])
        val y = py(samples[highlight])
        pen.color = screen.navy
        canvas.drawCircle(x, y, 12*d, pen)
        pen.color = Color.WHITE
        canvas.drawCircle(x, y, 9.5f*d, pen)
        pen.color = signalColor(reading.dbm)
        canvas.drawCircle(x, y, 7*d, pen)
        val below = siteAbove(y) || candidate != null && hypot(px(candidate.center)-x, py(candidate.center)-y+34*d) < 56*d
        badge(canvas, x, y + (if (below) 34 else -34)*d,
            reading.dbm?.let { "$it dBm" } ?: "TA ${reading.ta ?: reading.nrIndex}", screen.navy)
    }

    private fun badge(canvas: Canvas, x: Float, y: Float, label: String, color: Int) {
        pen.textSize = 13 * d * resources.configuration.fontScale.coerceAtMost(1.4f)
        pen.isFakeBoldText = true
        pen.textAlign = Paint.Align.CENTER
        val half = pen.measureText(label) / 2 + 10*d
        val h = pen.textSize * .65f + 6*d
        pen.color = color
        canvas.drawRoundRect(x-half, y-h, x+half, y+h, 10*d, 10*d, pen)
        pen.color = Color.WHITE
        canvas.drawText(label, x, y - (pen.ascent() + pen.descent()) / 2, pen)
        pen.isFakeBoldText = false
    }

    private fun siteAbove(y: Float) = tower?.pin?.point?.let { py(it.project()) <= y } == true

    private fun markerSide(phone: World?, siteY: Float) =
        if (phone != null && py(phone) < siteY) 1f else -1f

    private fun drawTower(canvas: Canvas, result: TowerResult, standalone: Boolean) {
        val phone = result.query.phone?.project()
        val pin = result.pin
        val mast = pin?.point?.project()
        val purple = Color.rgb(94, 68, 182)
        val teal = Color.rgb(0, 117, 106)
        val indigo = when {
            pin != null && pin.sectors > 1 -> Color.rgb(41, 87, 168)
            pin?.source == PinSource.RELATED || pin?.powerOnly == true -> Color.rgb(164, 91, 12)
            else -> purple
        }
        val ring = result.ring
        pen.style = Paint.Style.FILL
        if (standalone && mast != null && pin.radius != null) {
            val radius = pin.point.copy(accuracy = pin.radius).accuracyPixels(scale)
            pen.color = indigo
            pen.alpha = 35
            canvas.drawCircle(px(mast), py(mast), radius, pen)
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = 2*d
            pen.alpha = 230
            pen.pathEffect = dash
            canvas.drawCircle(px(mast), py(mast), radius, pen)
            pen.pathEffect = null
            pen.style = Paint.Style.FILL
        }
        if (standalone) drawLearning(canvas, result.survey?.learning, pin == null)
        if (standalone) for (observation in result.observations.asReversed()) {
            val at = observation.point.project()
            val x = px(at)
            val y = py(at)
            pen.color = Color.WHITE
            canvas.drawCircle(x, y, 7*d, pen)
            pen.color = signalColor(observation.dbm)
            canvas.drawCircle(x, y, 5*d, pen)
        }
        if (ring != null && phone != null) {
            val x = px(phone)
            val y = py(phone)
            val inner = ring.phone.copy(accuracy = ring.inner).accuracyPixels(scale)
            val outer = ring.phone.copy(accuracy = ring.outer).accuracyPixels(scale)
            pen.color = purple
            pen.alpha = 58
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = maxOf(3*d, outer-inner)
            canvas.drawCircle(x, y, (inner+outer)/2, pen)
            pen.pathEffect = dash
            pen.strokeWidth = 1.8f*d
            pen.alpha = 234
            canvas.drawCircle(x, y, (inner+outer)/2, pen)
            pen.pathEffect = null
            pen.style = Paint.Style.FILL
            if (standalone && pin == null && outer > 65*d && y-outer > 20*d)
                badge(canvas, x, y-outer, ring.label, purple)
        }
        if (standalone) result.alternatives.forEachIndexed { i, option ->
            val center = option.point.project()
            val x = px(center)
            val y = py(center)
            pen.color = Color.WHITE
            canvas.drawCircle(x, y, 13*d, pen)
            pen.color = Color.rgb(48, 80, 147)
            canvas.drawCircle(x, y, 11*d, pen)
            pen.color = Color.WHITE
            pen.textAlign = Paint.Align.CENTER
            pen.textSize = 13*d
            pen.isFakeBoldText = true
            canvas.drawText((i+1).toString(), x, y - (pen.ascent()+pen.descent()) / 2, pen)
            pen.isFakeBoldText = false
        }
        if (mast != null && (standalone || pin.source != PinSource.ESTIMATE)) {
            val x = px(mast)
            val y = py(mast)
            if (phone != null) {
                pen.color = Color.WHITE
                pen.strokeWidth = 5*d
                canvas.drawLine(px(phone), py(phone), x, y, pen)
                pen.color = indigo
                pen.strokeWidth = 2.7f*d
                pen.pathEffect = dash
                canvas.drawLine(px(phone), py(phone), x, y, pen)
                pen.pathEffect = null
            }
            // Put the two labels on opposite sides of the actual coordinates, clear of the line.
            val side = markerSide(phone, y)
            if (pin.provisional || pin.sectors > 1) {
                pen.color = Color.WHITE
                canvas.drawCircle(x, y, 8*d, pen)
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = 2.5f*d
                pen.color = indigo
                canvas.drawCircle(x, y, 5*d, pen)
                pen.style = Paint.Style.FILL
                badge(canvas, x, y + side * 33*d, if (pin.provisional) "넓은 후보" else "다중 셀 후보", indigo)
            } else {
                drawMast(canvas, result, pin, x, y, side, indigo)
            }
        }
        if (phone != null && standalone) {
            val x = px(phone)
            val y = py(phone)
            pen.color = teal
            pen.alpha = 42
            canvas.drawCircle(x, y, 18*d, pen)
            pen.color = Color.WHITE
            canvas.drawCircle(x, y, 11*d, pen)
            pen.color = teal
            canvas.drawCircle(x, y, 8*d, pen)
            val label = if (result.query.current) "내 위치" else "관측 위치"
            badge(canvas, x, y + if (mast != null && py(mast) > y) -32*d else 32*d, label, screen.navy)
        }
    }

    private fun drawMast(canvas: Canvas, result: TowerResult, pin: SitePin, x: Float, y: Float, side: Float, indigo: Int) {
        val cy = y + side * 20*d
        pen.color = Color.WHITE
        canvas.drawCircle(x, cy, 17*d, pen)
        canvas.drawCircle(x, y, 5*d, pen)
        pen.color = indigo
        canvas.drawCircle(x, cy, 14.5f*d, pen)
        pen.strokeWidth = 3*d
        canvas.drawLine(x, cy, x, y, pen)
        canvas.drawCircle(x, y, 3.3f*d, pen)
        pen.color = Color.WHITE
        pen.strokeWidth = 1.8f*d
        canvas.drawCircle(x, cy-5*d, 2.25f*d, pen)
        for (sign in listOf(-1, 1)) canvas.drawLine(x, cy-4*d, x+sign*5*d, cy+8*d, pen)
        canvas.drawLine(x-3*d, cy+4*d, x+3*d, cy+4*d, pen)
        pen.style = Paint.Style.STROKE
        for (a in listOf(143f, -37f))
            canvas.drawArc(x-7*d, cy-12*d, x+7*d, cy+2*d, a, 74f, false, pen)
        pen.style = Paint.Style.FILL
        val name = when {
            pin.source == PinSource.RELATED -> "같은 eNB 후보"
            pin.powerOnly -> if (result.saved) "당시 신호 추정" else "신호 추정"
            result.saved -> "당시 기지국 추정"
            else -> "기지국 추정"
        }
        badge(canvas, x, y + side * 54*d, name, indigo)
    }

    private val touch = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { zoom(1, e.x, e.y); return true }
        override fun onLongPress(e: MotionEvent) {
            val f = frame ?: return
            if (sitePoints != null && !pinching)
                pinSite(f.center.move((e.x - width/2.0)/scale, (e.y - height/2.0)/scale).coordinates())
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (frame == null) return false
            if (tracking) {
                tower?.alternatives?.takeIf { it.isNotEmpty() }?.let { options ->
                    fun distance(i: Int): Float {
                        val p = options[i].point.project()
                        return hypot(px(p) - e.x, py(p) - e.y)
                    }
                    val nearest = options.indices.minBy(::distance)
                    if (distance(nearest) <= 24*d) centerAlternative(nearest)
                }
                val site = tower?.pin?.point?.project()
                if (site != null) {
                    val side = markerSide(tower?.query?.phone?.project(), py(site))
                    if (hypot(px(site)-e.x, py(site)-e.y + side*20*d) <= 30*d) centerTower()
                }
                return true
            }
            sitePoints?.let { sites ->
                fun distance(i: Int) = hypot(px(sites[i]) - e.x, py(sites[i]) - e.y -
                    (if (i == selectedSite) 22 else 18)*d)
                val best = sites.indices.minByOrNull { distance(it) }
                if (best != null && distance(best) <= 25*d) pickSite(best)
                return true
            }
            val items = if (survey != null) samples else points
            val near = items.indices.minByOrNull { hypot(px(items[it])-e.x, py(items[it])-e.y) } ?: return false
            if (hypot(px(items[near])-e.x, py(items[near])-e.y) <= 24*d) {
                if (survey != null) pickSample(near) else pick(near)
            }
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
