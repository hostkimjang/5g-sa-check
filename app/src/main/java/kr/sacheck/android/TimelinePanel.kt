package kr.sacheck.android

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private class TimePlot(context: Context) : View(context) {
    private val screen get() = context as Screen
    lateinit var trace: Timeline
    lateinit var select: (Long) -> Unit
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12 * d * resources.configuration.fontScale.coerceAtMost(1.25f)
    }
    private val lanes by lazy {
        ConnectionGroup.entries.filter { group ->
            group != ConnectionGroup.OTHER || trace.runs.any { it.mode.group == group }
        }
    }
    private val bottom get() = (5 + lanes.size * 30) * d
    val plotHeight get() = (bottom + 28 * d).toInt()
    private val first get() = trace.runs.last().start
    private val last get() = trace.runs.first().end
    private val ticks by lazy {
        val axis = SimpleDateFormat(if (last - first < 10*MINUTE) "HH:mm:ss" else "HH:mm", Locale.KOREA)
        (0..2).map { axis.format(Date(first + (last-first)*it/2)) }
    }
    private val begin by lazy {
        p.isFakeBoldText = true
        lanes.maxOf { p.measureText(it.title) } + 10*d
    }
    private val length get() = (width - begin - 7*d).coerceAtLeast(d)
    private fun x(t: Long) = begin + (t-first).toDouble().div((last-first).coerceAtLeast(1)).toFloat()*length
    var time = 0L
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        p.textAlign = Paint.Align.LEFT
        p.isFakeBoldText = true
        for ((lane, group) in lanes.withIndex()) {
            val y = (19 + lane*30)*d
            p.color = screen.muted
            canvas.drawText(group.title, 0f, y-(p.ascent()+p.descent())/2, p)
            p.color = screen.faint
            canvas.drawRoundRect(begin, y-9*d, begin+length, y+9*d, 4*d, 4*d, p)
        }
        p.strokeWidth = d
        p.isFakeBoldText = false
        val roomForMiddle = length >= 3 * p.measureText(ticks.first()) + 12*d
        ticks.forEachIndexed { i, stamp ->
            val a = begin + length*i/2
            p.color = screen.faint
            canvas.drawLine(a, 5*d, a, bottom, p)
            if (i == 1 && !roomForMiddle) return@forEachIndexed
            p.color = screen.muted
            p.textAlign = listOf(Paint.Align.LEFT, Paint.Align.CENTER, Paint.Align.RIGHT)[i]
            canvas.drawText(stamp, a, bottom + 17*d, p)
        }
        p.textAlign = Paint.Align.CENTER
        val pos = x(time).coerceIn(begin, begin+length)
        for (r in trace.runs.asReversed()) {
            val group = r.mode.group ?: continue
            val lane = lanes.indexOf(group)
            if (lane < 0) continue
            val a = x(r.start)
            val b = x(r.end)
            val y = (19 + lane*30)*d
            val span = (b-a).coerceAtLeast(1.3f*d)
            val radius = minOf(4*d, span/4)
            p.color = screen.markColor(group.colorMode)
            canvas.drawRoundRect(a, y-9*d, a+span-.5f*d, y+9*d, radius, radius, p)
            val label = r.band ?: continue
            val margin = p.measureText(label)/2 + 7*d
            val center = (a+b)/2
            if (span > 2*margin && abs(center-pos) > margin) {
                p.color = if (!screen.dark && group == ConnectionGroup.SA) android.graphics.Color.WHITE else screen.navy
                p.isFakeBoldText = true
                canvas.drawText(label, center, y-(p.ascent()+p.descent())/2, p)
                p.isFakeBoldText = false
            }
        }
        // Dots above a lane mark primary-cell/channel changes, including within one band.
        p.color = screen.accent
        for (mark in trace.marks) {
            if (!mark.transition || mark.at !in first until last) continue
            val lane = lanes.indexOf(mark.signal.mode.group ?: continue)
            if (lane >= 0) canvas.drawCircle(x(mark.at), (7 + lane*30)*d, 2.8f*d, p)
        }
        p.color = screen.ink
        p.strokeWidth = 1.6f*d
        canvas.drawLine(pos, 2*d, pos, bottom, p)
        canvas.drawCircle(pos, 3*d, 3*d, p)
        val lane = trace.runs.getOrNull(trace.at(time))?.mode?.group?.let(lanes::indexOf) ?: -1
        if (lane >= 0) {
            val y = (19 + lane*30)*d
            canvas.drawCircle(pos, y, 6*d, p)
            p.color = screen.surface
            canvas.drawCircle(pos, y, 3*d, p)
        }
    }

    private var downX = 0f
    private var downY = 0f
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y; return true }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.y-downY) > abs(event.x-downX)) return true
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP -> performClick()
            else -> return false
        }
        val fraction = ((event.x-begin)/length).coerceIn(0f, 1f)
        val nearest = trace.marks.asSequence().filter { it.transition && it.at in first until last }
            .minByOrNull { abs(x(it.at)-event.x) }
        select(if (nearest != null && abs(x(nearest.at)-event.x) < 6*d) nearest.at
            else (first + ((last-first)*fraction).toLong()).coerceAtMost(last-1))
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}

fun MainActivity.timelinePanel(parent: LinearLayout, stats: Stats, trace: Timeline) {
    val card = parent.card(if (wide) 0 else 14)
    val date = SimpleDateFormat("M월 d일", Locale.KOREA)
    val clock = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    val heading = card.put(row())
    heading.put(text("연결 타임라인", 18, ink, 700), weight = 1f)
    val choose = heading.put(row()).apply { pad(3, 9) }
    choose.put(text(date.format(Date(trace.start)), 14, accent, 650))
    if (days > 1) {
        choose.icon(Glyph.DOWN, accent, 16, 3)
        choose.tap {
            val days = stats.daily.filterValues { it.isNotEmpty() }.keys.toList().asReversed()
            AlertDialog.Builder(this).setTitle("타임라인 날짜")
                .setItems(days.map { date.format(Date(it)) }.toTypedArray()) { _, i ->
                    traceDay = days[i]
                    selectedTime = null
                    loadStats()
                }.setNegativeButton("취소", null).show()
        }
    }
    val segments = trace.runs
    var focus = selectedTime?.takeIf { it in segments.lastOrNull()?.start.orZero() until (segments.firstOrNull()?.end ?: 0) }
        ?: ((segments.firstOrNull()?.end ?: trace.end) - 1)
    val point = text("", 13, accent, 600)
    if (segments.isNotEmpty()) {
        lateinit var plot: TimePlot
        val stripe = row().apply { pad(4, 6); background = shape(pageColor, 15) }
        val detail = col()
        fun arrow(older: Boolean): LinearLayout {
            val nav = row().apply { gravity = Gravity.CENTER }
            nav.icon(Glyph.NEXT, accent, 18).rotation = if (older) 180f else 0f
            nav.contentDescription = if (older) "이전 구간" else "다음 구간"
            return nav
        }
        val prev = stripe.put(arrow(true), w = 40.dp, h = 50.dp)
        stripe.put(detail, weight = 1f)
        val next = stripe.put(arrow(false), w = 40.dp, h = 50.dp)
        fun display(value: Long) {
            focus = value
            plot.time = value
            val index = trace.at(value)
            val item = segments.getOrNull(index)
            detail.removeAllViews()
            val row = detail.put(row()).apply { gravity = Gravity.CENTER }
            if (item != null) row.dot(markColor(item.mode.statsColorMode), 7)
            val name = if (item == null) "기록 없음" else listOfNotNull(item.mode.statsLabel,
                item.band?.replace("+"," + ")).joinToString("  ·  ")
            val duration = item?.let { formatDuration(it.end-it.start) }
            val signal = listOfNotNull(name, duration).joinToString("  ·  ")
            val stack = duration != null && (compact || resources.configuration.fontScale > 1.1f)
            row.put(text(if (stack) name else signal, 14, ink, 700).apply { gravity = Gravity.CENTER }, left = 6)
            if (stack) detail.label(requireNotNull(duration), 14, ink, 650, 3).gravity = Gravity.CENTER
            val range = if (item == null) clock.format(Date(value)) else
                "${clock.format(Date(item.start))} – ${clock.format(Date(item.end))}"
            detail.label(range, 12, muted, top = 4).gravity = Gravity.CENTER
            val mark = trace.markAt(value)
            val context = listOfNotNull(item?.line?.label, mark?.signal?.cellLabel?.let { "셀 $it" },
                mark?.signal?.let { it.frequencyLabel ?: it.channelLabel }).joinToString("  ·  ")
            if (context.isNotBlank()) detail.label(context, 12, muted, top = 4).apply {
                gravity = Gravity.CENTER
                maxLines = 2
            }
            val tag = if (mark?.placed == true) "선택 지점  ·  ${clock.format(Date(mark.at))} 관측" else
                "선택 구간의 위치 없음  ·  날짜 전체 보기"
            point.text = tag
            plot.contentDescription = "연결 타임라인, $range, $signal"
            val older = if (index >= 0) segments.getOrNull(index+1) else segments.firstOrNull { it.end <= value }
            val newer = if (index >= 0) segments.getOrNull(index-1) else segments.lastOrNull { it.start > value }
            fun link(button: LinearLayout, target: Segment?) {
                button.isEnabled = target != null
                button.alpha = if (target == null) .25f else 1f
                if (target != null) button.tap {
                    val midpoint = target.start + (target.end - target.start)/2
                    selectedTime = midpoint
                    display(midpoint)
                }
            }
            link(prev, older)
            link(next, newer)
        }
        plot = TimePlot(this).also { view ->
            view.trace = trace
            view.select = { selectedTime = it; display(it) }
        }
        card.put(plot, top = 7, h = plot.plotHeight)
        card.put(stripe, top = 6)
        display(focus)
        val label = when {
            trace.truncated -> "최근 ${segments.size}개 구간을 표시해요."
            trace.marks.any { it.transition } -> "막대나 점을 누르세요. 점은 접속 셀 또는 채널이 바뀐 시각이에요."
            else -> "막대를 누르거나 화살표로 구간을 선택하세요."
        }
        card.label(label, 13, muted, top = 10)
    }
    if (trace.observed > 0) {
        card.divider(12)
        card.label("셀 변경 ${trace.cellChanges}회  ·  채널 변경 ${trace.channelChanges}회  ·  위치 ${trace.placed}건",
            13, muted, 550, 12)
        val actions = card.put(row(), top = 11)
        actions.put(action("셀·채널 이력", Glyph.CLOCK) { showObservations(trace) }, weight = 1f)
        if (trace.placed > 0) {
            actions.put(action("밴드 지도", Glyph.PIN, navy, mint) {
                openMap(trace, trace.markAt(focus)?.takeIf { it.placed }?.at ?: 0L)
            }, left = 8, weight = 1f)
            if (segments.isNotEmpty()) card.put(point, top = 10)
        } else if (prefs.recording >= Recording.PLACES) {
            card.label("이날 정확한 위치가 확인된 지점이 없어요.", 13, muted, top = 9)
        } else actions.put(action("위치 기록", Glyph.PIN) { toggleRecording(Recording.PLACES) }, left = 8, weight = 1f)
    } else if (prefs.recording < Recording.PLACES) {
        card.put(action("밴드 지도 기록 설정", Glyph.PIN) { toggleRecording(Recording.PLACES) }, top = 12)
    }
}

private fun Long?.orZero() = this ?: 0L

private fun MainActivity.showObservations(trace: Timeline) {
    val clock = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    showPages("접속 셀·채널 이력", trace.recent.historyPages()) { list, page ->
        list.label("최근 40건까지 표시해요. 위치가 있는 기록을 누르면 지도가 열려요.", 13, muted, top = 4)
        page.forEachIndexed { i, visit ->
            if (i > 0) list.divider(5)
            val r = list.put(row(), top = 4).apply { pad(2, 8) }
            r.dot(markColor(visit.signal.mode.statsColorMode), 8)
            val info = r.put(col(), left = 9, weight = 1f)
            val top = info.put(row())
            top.put(text("${visit.signal.mode.statsLabel} · ${visit.title}", 14, ink, 650), weight = 1f)
            top.put(text(clock.format(Date(visit.at)), 12, muted))
            info.label(visit.bandPath, 16, accent, 650, 4)
            info.label(visit.cellPath, 13, muted, top = 3)
            visit.frequencyPath?.let { info.label("주 셀  $it", 13, ink, 550, 3) }
            info.label(visit.channelPath, 13, muted, top = 3)
            val status = visit.point?.let { "지도 · ±${it.accuracy}m" } ?: "위치 없음"
            info.label("${visit.line.label}  ·  $status", 12, muted, top = 3)
            if (visit.point != null && visit.signal.cell != null) {
                val saved = visit.snapshot
                val direction = saved?.pin?.let { directionTo(visit.point, it.point) }
                val context = if (saved == null) "기지국 다시 계산" else
                    listOfNotNull("당시", saved.caption, direction).joinToString(" · ")
                info.put(text(getString(R.string.tower_link, context), 13, accent, 620).apply {
                    pad(10, 10)
                    minimumHeight = 42.dp
                    tap(soft, 12) { openRecordedTower(trace, visit) }
                }, top = 6)
            }
            if (visit.point != null) {
                r.icon(Glyph.PIN, accent, 19, 7)
                r.tap { openMap(trace, visit.at) }
            }
        }
    }
}
