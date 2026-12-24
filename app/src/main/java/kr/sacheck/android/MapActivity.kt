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

fun MainActivity.openRecordedTower(trace: Timeline, visit: Observation) =
    openMap(trace.start, trace.end, visit.line.id, visit.at, tower = true)

fun MainActivity.openServingMap() {
    if (!live.running) { startMonitoring(); return }
    if (prefs.recording < Recording.CELLS) {
        dialog("접속 기지국을 확인할까요?",
            "셀과 채널 기록을 켜면 내장 자료와 실시간으로 대조해요. 내 위치와 거리도 보려면 지도용 위치 기록을, LTE 거리 띠도 보려면 이동 중 신호 측정을 켜세요. 설정을 마치고 ‘접속 기지국 보기’를 다시 누르세요.",
            "기록 설정") { go(2) }
        return
    }
    if (!live.bandSession || !canReadBands()) { resumeBands(); return }
    openMap(0L, 0L, null, 0L, true)
}

private fun MainActivity.openMap(start: Long, end: Long, sim: Int?, focus: Long,
                                 current: Boolean = false, tower: Boolean = false) {
    val launch = {
        startActivity(Intent(this, MapActivity::class.java)
            .putExtra("serving", current)
            .putExtra("tower", tower)
            .putExtra("start", start).putExtra("end", end)
            .putExtra("filter", sim ?: -1).putExtra("focus", focus))
    }
    val settings = getSharedPreferences("street_map", android.content.Context.MODE_PRIVATE)
    if (settings.getBoolean("accepted", false)) launch() else dialog("도로 지도를 열까요?",
        "지도를 볼 때 OpenStreetMap에 IP 주소와 지도 영역이 전달돼요. 셀 식별값과 관측 좌표는 지도 요청에 넣지 않아요.\n\n주 셀과 내장 자료를 기기에서 대조해요. 휴대폰 위치와 기지국 추정 좌표를 구분해 표시하며 실제 안테나와 다를 수 있어요.",
        "지도 열기") { settings.edit().putBoolean("accepted", true).apply(); launch() }
}

class MapActivity : Screen() {
    private lateinit var map: BandMap
    private lateinit var details: LinearLayout
    private lateinit var list: ScrollView
    private lateinit var error: TextView
    private lateinit var header: TextView
    private lateinit var tabs: LinearLayout
    private lateinit var tower: TowerPanel
    private var restoredView: HistoryView? = null
    private val serving by lazy { intent.getBooleanExtra("serving", false) }
    private var offset = 0
    private var index = 0
    private var loading = false
    private var points = emptyList<Observation>()
    private var total = 0
    private var page = 0
    private var layer: StationLayer? = null
    private val picker = SurveyPicker(this)
    private var siteIndex = 0
    private val stationActions = StationActions(this) { if (page == 2 && !loading) loadSites(0) }
    private var survey: SurveyResult? = null
    private var sampleIndex = -1
    private var sampleTime = 0L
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
        val tabRow = root.put(row()).apply { pad(pad, 5) }
        tabs = tabRow.put(row(), weight = 1f).apply {
            background = shape(faint, 15)
            pad(4, 4)
        }
        if (serving) tabRow.visibility = View.GONE else bindTabs()
        val body = root.put(if (side) row() else col(), weight = 1f, w = -1, h = 0)
        val box = body.put(FrameLayout(this), weight = 1f, w = if (side) 0 else -1, h = if (side) -1 else 0)
        map = BandMap(this)
        map.pick = ::choose
        map.pickSample = ::highlight
        map.pickSite = ::chooseSite
        map.pinSite = { location ->
            if (!loading && page == 2) stationActions.pin(location, points[index], survey?.candidate)
        }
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
        val sourceBar = root.put(row()).apply { visibility = View.GONE }
        list = body.put(ScrollView(this), w = if (side) (widthDp * .4f).toInt().coerceIn(if (wide) 316 else 250, 390).dp else -1,
            h = if (side) -1 else (resources.configuration.screenHeightDp * .44).toInt().coerceAtMost(360).dp)
        list.setBackgroundColor(surface)
        details = col().apply { pad(pad, 15) }
        list.addView(details)
        details.label("관측 지점을 불러오고 있어요.", 15, muted)
        setContentView(root)
        tower = TowerPanel(this, map, details, list, sourceBar)
        if (serving) {
            header.text = "접속 기지국"
            details.removeAllViews()
            details.label("현재 데이터 회선을 확인하고 있어요.", 14, muted)
            return
        }
        val focus = savedInstanceState?.getLong("time") ?: intent.getLongExtra("focus", 0L)
        page = savedInstanceState?.getInt("page") ?: if (intent.getBooleanExtra("tower", false)) 3 else 0
        siteIndex = savedInstanceState?.getInt("site") ?: 0
        sampleIndex = savedInstanceState?.getInt("sample") ?: -1
        sampleTime = savedInstanceState?.getLong("sampleTime") ?: 0L
        if (page == 3) restoredView = HistoryView.entries.firstOrNull { it.name == savedInstanceState?.getString("towerView") }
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
            if (page != 0) showSignal(page) else describe()
        }
    }

    private fun choose(i: Int) {
        if (loading || page != 0) return
        when {
            i in points.indices -> {
                index = i
                sampleIndex = -1
                siteIndex = 0
                map.select(i)
                describe()
            }
            i >= points.size && offset + points.size < total -> load(offset + points.size)
            i < 0 && offset > 0 -> load((offset - ObservationStore.PAGE).coerceAtLeast(0), olderEdge = true)
        }
    }

    private fun bindTabs() {
        tabs.removeAllViews()
        listOf("전환 기록", "셀 신호", "무선국", "기지국").forEachIndexed { i, name ->
            val selected = page == i
            val tab = text(name, if (compact) 13 else 15, if (selected) accent else muted, if (selected) 700 else 550)
            tab.gravity = Gravity.CENTER
            tab.isSelected = selected
            tab.minimumHeight = 42.dp
            tab.tap(if (selected) surface else Color.TRANSPARENT, 12) {
                if (!selected && !loading && points.isNotEmpty()) {
                    tower.reset()
                    if (i != 0) showSignal(i) else {
                        page = 0
                        layer = null
                        survey = null
                        sampleIndex = -1
                        map.display(points, index, true)
                        map.contentDescription = "휴대폰에서 관측한 밴드 지도. 지점을 누르거나 이전과 다음으로 선택하세요."
                        bindTabs()
                        describe()
                    }
                }
            }
            tabs.put(tab, weight = 1f)
        }
    }

    private fun showSignal(tab: Int = 1) {
        if (loading) return
        val visit = points[index]
        page = tab
        loading = true
        bindTabs()
        header.text = when (page) { 2 -> "무선국 비교"; 3 -> "기지국 추적"; else -> "셀 신호 지도" }
        details.removeAllViews()
        val historyView = restoredView ?: HistoryView.RECORDED
        restoredView = null
        if (page == 3 && sampleIndex < 0) {
            // A transition is its own observation, even if the strongest measurement was hours later.
            loading = false
            tower.history(TowerQuery.historical(visit), view = historyView)
            return
        }
        details.label("이 셀의 측정 지점을 모으고 있어요.", 14, muted)
        Journal.get(this).surveyAt(visit, surveyEnd(visit)) { result ->
            if (isFinishing || isDestroyed) return@surveyAt
            loading = false
            val data = result ?: SurveyResult(emptyList(), null,
                if (SurveyKey.from(visit.line, visit.signal) == null) "이 기록에는 주 셀 코드나 채널이 없어 비교할 수 없어요."
                else "측정 기록을 읽지 못했어요. 잠시 뒤 다시 열어 주세요.")
            survey = data
            // New measurements are prepended. An index alone can open the wrong timestamp
            // when switching tabs, folding the screen or returning after a handover.
            val selection = if (sampleIndex < 0) -1 else data.samples.indexOfFirst { it.wall == sampleTime }
            if (page == 3) {
                val selected = data.samples.getOrNull(selection)
                if (selected == null) {
                    map.displayTower(null, true)
                    details.removeAllViews()
                    details.label("선택한 측정 시각을 찾지 못했어요. 셀 신호에서 지점을 다시 선택해 주세요.", 14, muted)
                    return@surveyAt
                }
                tower.history(TowerQuery.historical(visit, selected), view = historyView)
                return@surveyAt
            }
            if (page == 2) {
                loadSites(siteIndex)
                return@surveyAt
            }
            map.displaySurvey(data)
            val selected = selection.takeIf { it in data.samples.indices }
                ?: data.strongest ?: if (data.samples.isEmpty()) -1 else 0
            highlight(selected)
        }
    }

    private fun surveyEnd(visit: Observation): Long {
        val zone = ZoneId.systemDefault()
        val end = Instant.ofEpochMilli(visit.at).atZone(zone).toLocalDate()
            .plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        return minOf(System.currentTimeMillis(), end)
    }

    private fun pickCell() {
        if (loading || points.isEmpty()) return
        picker.show(points, surveyEnd(points[index])) { selected ->
            index = selected
            sampleIndex = -1
            siteIndex = 0
            map.select(selected)
            showSignal()
        }
    }

    private fun loadSites(first: Int) {
        val selected = points.getOrNull(index) ?: return
        val result = survey ?: return
        loading = true
        Journal.get(this).stations(selected, result.candidate) { data ->
            if (isDestroyed || isFinishing) return@stations
            loading = false
            layer = data
            details.removeAllViews()
            if (data == null) {
                map.displaySites(result, StationLayer(emptyList(), 0, 0), -1)
                details.label("무선국 자료를 읽지 못했어요.", 15, muted)
                details.put(action("다시 시도") { loadSites(0) }, top = 10)
                return@stations
            }
            val i = first.takeIf { it in data.nearby.indices } ?: 0
            map.displaySites(result, data, i)
            chooseSite(i)
        }
    }

    private fun chooseSite(i: Int) {
        val result = layer ?: return
        if (loading || page != 2) return
        siteIndex = i
        val selected = points[index]
        map.focusSite(i, false)
        details.removeAllViews()
        map.contentDescription = stationPanel(details, selected, survey?.candidate, result, i,
            ::chooseSite, { map.focusSite(i, true) }, { stationActions.menu(result.custom) }, ::openSpectrum)
        list.scrollTo(0, 0)
    }

    private fun openSpectrum() {
        val site = Uri.parse("https://spectrummap.kr/gis/mobile_service.do?menuNo=300480")
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, site)) }
            .onFailure { AlertDialog.Builder(this).setTitle("브라우저에서 열어 주세요")
                .setMessage(site.toString()).setPositiveButton("닫기", null).show() }
    }

    private fun highlight(i: Int) {
        if (page != 1 || loading) return
        val result = survey ?: return
        val v = points[index]
        sampleIndex = i
        if (i >= 0) map.highlightSample(i)
        val reading = result.samples.getOrNull(i)
        sampleTime = reading?.wall ?: 0L
        val zone = result.candidate
        details.removeAllViews()
        val caption = listOfNotNull(v.line.label, v.signal.band?.let { v.signal.bands }, v.signal.cellLabel?.let { "셀 $it" },
            v.signal.channelLabel).joinToString("  ·  ")
        details.label(caption, 13, muted, 550)
        val title = when {
            zone?.provisional == true -> "5G · 넓은 후보"
            zone != null && zone.sectors > 1 -> "5G · 다중 셀 후보"
            zone?.powerOnly == true -> "세기 기반 추정"
            zone != null -> "${if (zone.nr) "5G" else "LTE"} 기지국 후보"
            result.samples.isEmpty() -> "측정 지점 없음"
            else -> "${if (v.signal.mode == Mode.SA) "5G" else "LTE"} 신호 측정"
        }
        val heading = details.put(row(), top = 3)
        heading.put(text(title, 18, ink, 720), weight = 1f)
        heading.put(text("셀 목록", 14, accent, 680).apply {
            pad(10, 9)
            minimumHeight = 42.dp
            gravity = Gravity.CENTER
            tap(soft, 14) { pickCell() }
        }, left = 6)
        val summary = details.put(text("기지국 좌표 확인 중", 14, accent, 650), top = 4)
        summary.pad(12, 11)
        summary.tap(soft, 12) { if (!loading) showSignal(3) }
        tower.history(TowerQuery.historical(v, reading), summary)
        val need = if (v.signal.mode == Mode.SA) MIN_NR_RANGES else MIN_RANGES
        val counts = "같은 셀 ${result.samples.size}곳  ·  TA ${result.withTa}곳  ·  세기 ${result.withPower}곳"
        if (reading != null) details.label(counts, 13, muted, 500, 5)
        val guide = details.put(col(), top = 10).apply {
            pad(12, 10)
            background = shape(if (zone == null) pageColor else soft, 14)
        }
        val nr = result.learning
        val byPower = result.withTa == 0 || zone?.powerOnly == true ||
            nr != null && result.withTa < need && result.withPower > 0
        val needed = when {
            !byPower -> need
            nr != null && result.withPower < MIN_NR_EXPLORATORY -> MIN_NR_EXPLORATORY
            else -> MIN_POWER_POINTS
        }
        val collected = if (byPower) result.withPower else result.withTa
        if (reading != null) {
            val name = if (byPower) "신호 세기로 위치 추정" else "TA로 위치 추정"
            val status = when {
                zone != null && zone.sectors > 1 -> "파란 점선  ·  반경 약 ${zone.radius}m  ·  셀 ${zone.sectors}개"
                zone != null -> "${if (zone.powerOnly) "주황색" else "보라색"} 점선  ·  반경 약 ${zone.radius}m  ·  ${zone.used}곳 사용"
                nr != null && byPower && collected < MIN_NR_EXPLORATORY -> "넓은 후보  ·  ${collected}곳 측정, 최소 ${needed}곳 필요"
                nr != null && byPower -> "여러 방향의 신호 비교  ·  ${collected}곳 측정"
                else -> "$name  ·  ${collected}곳 측정, 최소 ${needed}곳 필요"
            }
            guide.label(status, 13, if (zone?.powerOnly == true) alertColor else accent, 680)
            if (zone == null) {
                val progress = guide.put(row(), top = 7)
                repeat(needed) { n ->
                    progress.put(View(this).apply { background = shape(if (n < collected) accent else faint, 6) },
                        left = if (n == 0) 0 else 4, weight = 1f, h = 5.dp)
                }
            }
        }
        guide.label(result.reason, 13, muted, top = if (reading == null) 0 else 7)
        if (nr != null && nr.summary.isNotEmpty()) guide.label(nr.summary, 13, muted, top = 5)
        if (zone == null && nr?.trend != null) guide.label(NR_TREND_NOTE, 13, muted, top = 5)
        if (reading != null) {
            val panel = details.put(col(), top = 11)
            val head = panel.put(row())
            head.dot(signalColor(reading.dbm), 10)
            val name = if (i == result.strongest) "가장 강한 신호" else "선택한 지점"
            val power = reading.dbm?.let { "$it dBm" } ?: "세기 미확인"
            head.put(text(name, 14, ink, 600), left = 7, weight = 1f)
            head.put(text(power, 18, accent, 720))
            val info = listOfNotNull(whenAt.format(Date(reading.wall)), "±${reading.point.accuracy}m",
                reading.ta?.let { "LTE TA $it" }, reading.nrIndex?.let { "5G TA $it" },
                reading.quality?.text).joinToString("  ·  ")
            panel.label(info, 13, muted, top = 3)
            val legend = details.put(row(), top = 10)
            listOf(-80 to "강함", -95 to "보통", -115 to "약함").forEach { (dbm, label) ->
                legend.dot(signalColor(dbm), 8)
                legend.put(text(label, 13, muted), left = 5, weight = 1f)
            }
            legend.put(text("${i+1} / ${result.samples.size}", 13, muted, 550))
            val controls = details.put(row(), top = 9)
            fun option(text: String, target: Int?) {
                val enabled = target != null && target != i && target in result.samples.indices
                controls.put(action(text, color = if (enabled) soft else faint, tint = if (enabled) accent else muted) {
                    if (target != null) highlight(target)
                }.apply { isEnabled = enabled }, left = if (controls.childCount == 0) 0 else 5, weight = 1f)
            }
            option("이전", i + 1)
            option("최강 신호", result.strongest)
            option("다음", i - 1)
        }
        if (result.samples.isNotEmpty()) {
            val condition = if (nr != null) "5G TA가 부족하면 신호 ${MIN_NR_EXPLORATORY}곳부터 넓은 후보를, ${MIN_POWER_POINTS}곳부터 여러 방향의 후보를 살펴봐요."
                else "LTE TA가 없으면 신호 세기 ${MIN_POWER_POINTS}곳부터 비교해요."
            details.label("거리로 추정하려면 TA가 최소 ${need}곳 필요해요. $condition 셀 자료와 일치한 좌표는 한 곳에서도 볼 수 있어요.", 13, muted, top = 10)
        }
        details.label("${whenAt.format(Date(v.at))} 관측과 같은 회선·주 셀·채널에서 그날까지 모은 측정값이에요. 점은 휴대폰 위치예요. 신호가 가장 강한 곳과 기지국 위치는 다를 수 있어요.", 13, muted, top = 8)
        if (v.signal.mode == Mode.NSA)
            details.label("NSA에서는 LTE 주 셀을 비교해요. 5G 보조 셀의 위치는 추정하지 않아요.", 13, muted, top = 6)
        details.put(action("주변 무선국과 비교", Glyph.PIN) { showSignal(2) }, top = 12)
        if (v.at >= dayStart(System.currentTimeMillis(), 1)) {
            details.put(action("이 셀 측정값 새로고침", color = faint, tint = ink) {
                sampleIndex = -1
                showSignal()
            }, top = 7)
        }
        val range = zone?.let { "반경 약 ${it.radius}m. " }.orEmpty()
        map.contentDescription = "$title. $range$counts. ${result.reason}"
        list.scrollTo(0, 0)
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
        if (v.signal.cell != null) {
            val label = v.snapshot?.let { "관측 당시  ·  ${it.caption}" } ?: "이 시각의 기지국 다시 계산"
            details.put(action(label, Glyph.PIN) { sampleIndex = -1; showSignal(3) }, top = 9)
        }
        details.label("점은 휴대폰의 관측 위치, 원은 위치 오차 범위예요. 같은 기지국에서도 접속 셀이 바뀔 수 있어요.", 13, muted, top = 10)
        details.put(action("셀별 추정 결과 보기", Glyph.SIGNAL) { pickCell() }, top = 10)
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
        outState.putInt("page", page)
        outState.putInt("site", siteIndex)
        outState.putInt("sample", sampleIndex)
        outState.putLong("sampleTime", sampleTime)
        if (page == 3) outState.putString("towerView", (restoredView ?: tower.historyView).name)
        super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart()
        map.resumeTiles()
        if (serving) tower.start()
    }
    override fun onStop() {
        if (serving) tower.stop()
        map.pauseTiles()
        super.onStop()
    }

    @Deprecated("Activity result API for platform Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == StationActions.CSV && resultCode == RESULT_OK) data?.data?.let(stationActions::importCsv)
    }

    override fun onDestroy() {
        tower.close()
        picker.close()
        stationActions.close()
        super.onDestroy()
    }
}
