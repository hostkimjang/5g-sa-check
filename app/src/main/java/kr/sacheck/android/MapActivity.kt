package kr.sacheck.android

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun MainActivity.mapForBand(record: Record) {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(record.at).atZone(zone).toLocalDate()
    openMap(day.atStartOfDay(zone).toInstant().toEpochMilli(),
        day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1, record.line.id, record.at)
}

fun MainActivity.openMap(trace: Timeline, at: Long = 0L) =
    openMap(trace.start, trace.end, filter, at)

private fun MainActivity.openMap(start: Long, end: Long, sim: Int?, focus: Long) {
    val launch = {
        startActivity(Intent(this, MapActivity::class.java)
            .putExtra("start", start).putExtra("end", end)
            .putExtra("filter", sim ?: -1).putExtra("focus", focus))
    }
    val settings = getSharedPreferences("street_map", android.content.Context.MODE_PRIVATE)
    if (settings.getBoolean("accepted", false)) launch() else dialog("도로 지도를 열까요?",
        "지도를 볼 때 OpenStreetMap에 IP 주소와 지도 영역이 전달됩니다. 확대할수록 더 좁은 영역을 요청해요. 셀 코드와 관측 좌표는 지도 위에 이 앱이 직접 표시합니다.\n\n표시는 휴대폰의 관측 위치입니다. 기지국 좌표나 통신사 서비스 구역은 알 수 없어요.",
        "지도 열기") { settings.edit().putBoolean("accepted", true).apply(); launch() }
}

class MapActivity : Screen() {
    private lateinit var map: BandMap
    private lateinit var details: LinearLayout
    private lateinit var list: ScrollView
    private lateinit var error: TextView
    private lateinit var header: TextView
    private var offset = 0
    private var index = 0
    private var loading = false
    private var points = emptyList<Observation>()
    private var total = 0
    private val whenAt = SimpleDateFormat("M/d HH:mm:ss", Locale.KOREA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = col().apply { setBackgroundColor(pageColor) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val top = root.put(row()).apply { pad(10, 5) }
        top.put(text("닫기", 15, accent, 650).apply { pad(10, 14); tap { finish() } })
        header = top.put(text("밴드 지도", 18, ink, 700).apply { gravity = Gravity.CENTER }, weight = 1f)
        top.put(text("전체", 15, accent, 650).apply {
            pad(10, 14); contentDescription = "현재 묶음 전체 보기"; tap { map.fit() }
        })
        val side = wide || resources.configuration.screenHeightDp < 460 && widthDp >= 560
        val body = root.put(if (side) row() else col(), weight = 1f, w = -1, h = 0)
        val box = body.put(FrameLayout(this), weight = 1f, w = if (side) 0 else -1, h = if (side) -1 else 0)
        map = BandMap(this)
        map.pick = ::choose
        map.report = { missing ->
            error.visibility = if (missing) View.VISIBLE else View.GONE
        }
        map.contentDescription = "휴대폰에서 관측한 밴드 지도. 지점을 누르거나 이전과 다음으로 선택하세요."
        box.addView(map, FrameLayout.LayoutParams(-1, -1))
        val buttons = col()
        listOf("+" to 1, "−" to -1).forEach { (sign, delta) ->
            buttons.put(text(sign, 24, navy, 650).apply {
                contentDescription = if (delta > 0) "지도 확대" else "지도 축소"
                gravity = Gravity.CENTER
                tap(Color.WHITE, 15) { map.zoom(delta) }
            }, top = 5, w = 46.dp, h = 46.dp)
        }
        box.addView(buttons, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = 6.dp; marginEnd = 10.dp
        })
        error = text("지도 로드 실패 · 다시 시도", 13, navy, 650).apply {
            pad(10, 8)
            visibility = View.GONE
            tap(Color.WHITE, 14) { map.retry() }
        }
        box.addView(error, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = 12.dp; marginStart = 10.dp
        })
        val credit = text("© OpenStreetMap contributors", 12, navy, 600).apply {
            pad(6, 4)
            tap(Color.WHITE, 0) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))) }
                    .onFailure { AlertDialog.Builder(this@MapActivity).setTitle("© OpenStreetMap contributors")
                        .setMessage("ODbL · https://www.openstreetmap.org/copyright").setPositiveButton("닫기", null).show() }
            }
        }
        box.addView(credit, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
        list = body.put(ScrollView(this), w = if (side) (widthDp * .4f).toInt().coerceIn(250, 390).dp else -1,
            h = if (side) -1 else (resources.configuration.screenHeightDp * .42).toInt().coerceAtMost(330).dp)
        list.setBackgroundColor(surface)
        details = col().apply { pad(pad, 15) }
        list.addView(details)
        details.label("관측 지점을 불러오고 있어요.", 15, muted)
        setContentView(root)
        val focus = savedInstanceState?.getLong("time") ?: intent.getLongExtra("focus", 0L)
        load(savedInstanceState?.getInt("offset") ?: 0, focus)
    }

    private fun load(first: Int, focus: Long = 0L, olderEdge: Boolean = false) {
        if (loading || first < 0) return
        loading = true
        Journal.get(this).places(intent.getLongExtra("start", 0L), intent.getLongExtra("end", 0L),
            intent.getIntExtra("filter", -1).takeIf { it >= 0 }, first, focus) { result ->
            if (isDestroyed || isFinishing) return@places
            loading = false
            if (result == null || result.points.isEmpty() || focus > 0 && result.points.none { it.at == focus }) {
                details.removeAllViews()
                details.label("관측 기록을 읽지 못했어요. 통계에서 날짜와 회선을 다시 확인하세요.", 15, muted)
                return@places
            }
            offset = result.offset
            total = result.total
            points = result.points
            index = if (olderEdge) points.lastIndex else points.indexOfFirst { it.at == focus }.coerceAtLeast(0)
            map.display(points, index, focus > 0 || offset > 0 || olderEdge)
            describe()
        }
    }

    private fun choose(i: Int) {
        if (loading) return
        when {
            i in points.indices -> {
                index = i
                map.select(i)
                describe()
            }
            i >= points.size && offset + points.size < total -> load(offset + points.size)
            i < 0 && offset > 0 -> load((offset - ObservationStore.PAGE).coerceAtLeast(0), olderEdge = true)
        }
    }

    private fun describe() {
        val v = points[index]
        val p = requireNotNull(v.point)
        header.text = getString(R.string.map_position, total - offset - index, total)
        details.removeAllViews()
        val title = details.put(row())
        title.dot(markColor(v.signal.mode), 9)
        title.put(text("${v.signal.mode.mark}  ·  ${v.title}", 15, ink, 700), left = 7, weight = 1f)
        title.put(text(whenAt.format(Date(v.at)), 13, muted, 550))
        details.label(v.bandPath, 23, accent, 750, 7)
        details.label(v.cellPath, 14, ink, 600, 5)
        v.frequencyPath?.let { details.label("주 셀  $it", 14, ink, 600, 4) }
        details.label(v.channelPath, 14, muted, 500, 4)
        details.label("${v.line.label}  ·  ±${p.accuracy}m  ·  ${if (p.age == 0) "동시 측정" else "${p.age}초 전 위치"}",
            13, muted, top = 7)
        val controls = details.put(row(), top = 12)
        fun button(label: String, enabled: Boolean, run: () -> Unit) {
            val vButton = action(label, color = if (enabled) soft else faint, tint = if (enabled) accent else muted, onTap = run)
            vButton.isEnabled = enabled
            controls.put(vButton, left = if (controls.childCount == 0) 0 else 6, weight = 1f)
        }
        button("이전", offset + index < total - 1) { choose(index + 1) }
        button("확대", true) { map.select(index, true) }
        button("다음", offset + index > 0) { choose(index - 1) }
        details.label("점은 휴대폰의 관측 위치, 원은 위치 오차 범위예요. 같은 기지국에서도 접속 셀이 바뀔 수 있어요.", 13, muted, top = 10)
        if (total > points.size) {
            details.label("${total - offset - points.size + 1}~${total - offset}번째 지점을 표시해요. 이전·다음으로 묶음을 넘길 수 있어요.", 13, muted, top = 7)
        }
        if (wide && points.size > 1) {
            details.divider(15)
            details.label("주변 시각의 기록", 15, ink, 650, 12)
            val start = (index - 2).coerceAtLeast(0).coerceAtMost((points.size - 5).coerceAtLeast(0))
            for (i in start until minOf(start + 5, points.size)) {
                val point = points[i]
                val row = details.put(row(), top = 6)
                row.pad(9, 12)
                row.dot(markColor(point.signal.mode), 8)
                row.put(text(point.signal.bands, 14, ink, 600), left = 8, weight = 1f)
                row.put(text(whenAt.format(Date(point.at)).substringAfter(' '), 13, muted))
                row.tap(if (i == index) soft else Color.TRANSPARENT, 12) { choose(i) }
            }
        }
        list.scrollTo(0, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("offset", offset)
        outState.putLong("time", points.getOrNull(index)?.at ?: 0L)
        super.onSaveInstanceState(outState)
    }
    override fun onStart() { super.onStart(); map.resumeTiles() }
    override fun onStop() { map.pauseTiles(); super.onStop() }
}
