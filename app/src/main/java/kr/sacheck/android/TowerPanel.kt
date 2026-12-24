package kr.sacheck.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class HistoryView { RECORDED, AT_TIME, RECENT }

/** Only tracks while the activity is visible; it never starts its own phone or location listeners. */
internal class TowerPanel(
    private val screen: MapActivity, private val map: BandMap, private val details: LinearLayout,
    private val list: ScrollView, private val sourceBar: LinearLayout
) {
    private val journal = Journal.get(screen)
    private val prefs = Options(screen)
    private val main = Handler(Looper.getMainLooper())
    private var request = 0
    private var running = false
    private var previous: TowerQuery? = null
    private var waiting: String? = null
    private var lastRefresh = 0L
    private var lastResult: TowerResult? = null
    var historyView = HistoryView.RECORDED
        private set
    private var centerFix: Position? = null
    private val clock = SimpleDateFormat("MM/dd HH:mm:ss", Locale.KOREA)
    private val online = TowerOnline(screen)
    private var fetched: Pair<TowerQuery, SitePin>? = null

    private fun current(): TowerQuery? {
        if (!screen.canReadBands()) return null
        return TowerQuery.live(MonitorService.live, prefs.recording, System.currentTimeMillis(),
            SystemClock.elapsedRealtime())
    }

    private val follow = object : Runnable {
        override fun run() {
            if (!running) return
            val query = current()
            val now = SystemClock.elapsedRealtime()
            if (query == null) {
                val state = MonitorService.live
                val status = when {
                    !state.running -> "실시간 감지가 꺼졌어요. 앱에서 감지를 시작하세요."
                    !state.bandSession || prefs.recording < Recording.CELLS || !screen.canReadBands() ->
                        "접속 셀 기록과 정확한 위치 권한을 확인해 주세요."
                    state.cycling -> "재연결이 끝나면 새 접속 셀을 표시해요."
                    else -> "주 셀 정보가 확인될 때까지 이전 기지국을 숨겼어요."
                }
                if (waiting != status) {
                    online.cancel()
                    reset()
                    waiting = status
                    previous = null
                    fetched = null
                    map.displayTower(null, true)
                    map.contentDescription = status
                    details.removeAllViews()
                    with(screen) { details.label(status, 15, muted) }
                }
            } else {
                waiting = null
                val before = previous
                val handover = !query.sameRegistration(before)
                val moved = before?.phone?.let { p -> query.phone?.distanceFrom(p)?.let { it >= 5 } } ?: false
                val interval = now - lastRefresh
                if (handover || moved || (before?.phone == null) != (query.phone == null) ||
                    query.distance?.ta != before?.distance?.ta || interval >= 15_000 ||
                    (before?.dbm != query.dbm && interval >= 4_000)) {
                    if (handover) {
                        online.cancel()
                        fetched = null
                        reset()
                        details.removeAllViews()
                        with(screen) { details.label("새 접속 셀을 대조하고 있어요.", 14, muted) }
                        map.displayTower(null, true)
                    }
                    previous = query
                    lastRefresh = now
                    val version = ++request
                    journal.surveyAt(query.visit, query.visit.at) { data ->
                        if (version != request || !running) return@surveyAt
                        val allowed = prefs.recording == Recording.SURVEY
                        journal.towerAt(query, data?.candidate?.takeIf { allowed }) { result ->
                            if (version != request || !running || !query.sameRegistration(current())) return@towerAt
                            val remote = fetched?.takeIf { query.sameRegistration(it.first) }?.second
                            val current = if (remote != null) result.withPin(remote) else result
                            val visible = if (prefs.recording == Recording.SURVEY) data else null
                            present(current.copy(observations = visible?.samples.orEmpty(), survey = visible), handover)
                        }
                    }
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    fun start() {
        if (running) return
        running = true
        previous = null
        waiting = null
        main.post(follow)
    }

    fun stop() {
        running = false
        main.removeCallbacks(follow)
        online.cancel()
        reset()
        previous = null
        fetched = null
        details.removeAllViews()
        map.displayTower(null, true)
    }

    fun reset() {
        request++
        lastResult = null
        centerFix = null
        sourceBar.visibility = View.GONE
    }

    fun close() {
        running = false
        main.removeCallbacksAndMessages(null)
        online.close()
        reset()
    }

    fun history(query: TowerQuery, summary: TextView? = null, view: HistoryView = HistoryView.RECORDED) {
        reset()
        val version = request
        map.displayTower(null, summary == null, false)
        if (summary == null) {
            historyView = view
            details.removeAllViews()
            with(screen) { details.label("기지국 기록을 비교하고 있어요.", 14, muted) }
        }
        fun show(result: TowerResult) {
            if (request != version || screen.isDestroyed || screen.isFinishing) return
            if (summary == null) present(result, true) else {
                credit(result)
                // This tab already draws all samples for the selected day.
                map.displayTower(result.copy(observations = emptyList(), survey = null), false)
                val hint = when {
                    result.pin != null -> result.title + (result.separation?.let { "  ·  $it" } ?: "")
                    result.alternatives.isNotEmpty() -> result.title
                    result.ring != null -> result.ring.label + "  ·  방향 미확인"
                    else -> "일치하는 좌표 없음  ·  기지국 보기"
                }
                val source = if (result.saved) "당시" else "재계산"
                summary.text = screen.getString(R.string.tower_link, "$source  ·  $hint")
                map.contentDescription = "${map.contentDescription} ${summary.text}."
            }
        }
        val saved = if (view == HistoryView.RECORDED) query.asRecorded() else null
        if (saved != null) show(saved) else journal.towerAt(query, null, view == HistoryView.RECENT, ::show)
    }

    private fun credit(result: TowerResult) = with(screen) {
        val pins = (result.alternatives + listOfNotNull(result.pin)).filter { it.isPublic }
        sourceBar.removeAllViews()
        sourceBar.visibility = if (pins.isNotEmpty()) View.VISIBLE else View.GONE
        if (pins.isEmpty()) return@with
        val caption = SpannableStringBuilder()
        fun link(title: String, url: String) {
            caption.append(title, URLSpan(url), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (pins.any { it.isMls }) {
            if (pins.all { it.isMls }) caption.append("국내 셀 추출  ·  ")
            link("Mozilla MLS", "https://archive.org/details/MLS_Full_Cell_Export_Final")
            caption.append("  ·  ")
            link("CC0", "https://creativecommons.org/publicdomain/zero/1.0/")
        }
        if (pins.any { !it.isMls }) {
            caption.append(when {
                caption.isNotEmpty() -> "   /   "
                result.pin?.source == PinSource.ONLINE -> "셀 좌표  ·  "
                else -> "국내 셀 자료 가공  ·  "
            })
            link("OpenCellID", "https://opencellid.org")
            caption.append("  ·  ")
            link("CC BY-SA 4.0", "https://creativecommons.org/licenses/by-sa/4.0/")
        }
        val notice = text("", 12, muted, 500)
        notice.text = caption
        notice.setLinkTextColor(accent)
        notice.gravity = Gravity.CENTER
        notice.movementMethod = LinkMovementMethod.getInstance()
        notice.pad(6, 7)
        sourceBar.put(notice, weight = 1f)
    }

    private fun present(result: TowerResult, resetView: Boolean): Unit = with(screen) {
        val query = result.query
        val survey = result.survey
        val cell = query.reference
        val pin = result.pin
        val old = lastResult
        lastResult = result
        val zoom = resetView || old == null || old.pin != pin || old.ring?.ta != result.ring?.ta ||
            old.observations.size != result.observations.size ||
            (centerFix == null) != (query.phone == null) ||
            centerFix?.let { p -> query.phone?.distanceFrom(p)?.let { it > 120 } } == true
        if (zoom) centerFix = query.phone
        map.displayTower(result, true, zoom)
        credit(result)
        details.removeAllViews()
        val meta = details.put(row())
        meta.dot(markColor(query.signal.mode))
        val summary = listOf(query.line.label, query.signal.mode.mark, query.signal.bands).joinToString("  ·  ")
        meta.put(text(summary, 14, ink, 650), left = 7, weight = 1f)
        meta.put(text(when {
            query.current -> "실시간"
            result.saved -> "관측 당시 저장"
            result.cumulative -> "최근 30일 추정"
            else -> "다시 계산"
        }, 13, accent, 680))
        if (!query.current) {
            val stamp = clock.format(Date(query.visit.at))
            val scope = when {
                result.saved -> "당시 자료와 측정값"
                result.cumulative -> "이후 측정 포함 · 원래 기록 유지"
                else -> "현재 자료와 이 시각까지의 측정값"
            }
            details.label("$stamp  ·  $scope", 13, muted, top = 5)
        }
        val title = text(result.title, 18, ink, 730)
        val hint = result.separation ?: result.ring?.label
        val distance = hint?.let { text(it, 15, accent, 700) }
        val panel = details.width.takeIf { it > 0 } ?: list.layoutParams.width.takeIf { it > 0 } ?: widthDp.dp
        val available = panel - details.paddingLeft - details.paddingRight
        if (distance != null && title.paint.measureText(result.title) +
                distance.paint.measureText(distance.text.toString()) + 12.dp > available) {
            details.put(title, top = 9)
            details.put(distance, top = 3)
        } else {
            val headline = details.put(row(), top = 9)
            headline.put(title, weight = 1f)
            if (distance != null) headline.put(distance)
        }
        val info = details.put(col(), top = 9).apply {
            background = shape(if (pin == null) pageColor else soft, 14)
            pad(13, 11)
        }
        if (pin != null) {
            val source = listOfNotNull(pin.database.ifBlank { null },
                if (pin.areaMatched && pin.source != PinSource.RELATED) "TAC 일치" else null,
                if (pin.samples > 0 && pin.isPublic && pin.source != PinSource.RELATED)
                    "표본 ${pin.samples}건" else null).joinToString(" · ")
            if (source.isNotEmpty()) info.label(source, 13, accent, 680)
            result.coordinates?.let { info.label(it, 15, ink, 650, 3) }
        }
        info.label(result.note, 14, if (pin == null) ink else muted, top = if (pin != null) 5 else 0)
        if (result.alternatives.isNotEmpty()) {
            info.label("지역 코드(TAC)를 저장하지 않아 한 곳을 정할 수 없어요. 번호는 가까운 순서예요.", 13, muted, top = 5)
            result.alternatives.forEachIndexed { index, option ->
                val distance = query.phone?.let { directionTo(it, option.point) }.orEmpty()
                val label = "${index + 1}   ${option.database}  ·  $distance"
                details.put(action(label, color = soft, tint = accent) { map.centerAlternative(index) }, top = 5)
            }
        }
        if (survey != null && (!query.current || prefs.recording == Recording.SURVEY)) {
            val points = survey.samples.size
            val nr = survey.learning
            if (pin == null || points > 0) {
                val period = if (nr != null && (query.current || result.cumulative)) "30일  ·  " else ""
                info.label("${period}같은 셀 ${points}곳  ·  TA ${survey.withTa}곳  ·  세기 ${survey.withPower}곳", 13, accent, 650, 7)
            }
            if (nr != null && nr.summary.isNotEmpty()) info.label(nr.summary, 13, muted, top = 4)
            if (pin == null || pin.provisional || pin.sectors > 1) info.label(survey.reason, 13, muted, top = 4)
            if (nr?.trend != null && pin == null) info.label(NR_TREND_NOTE, 13, muted, top = 4)
            if (points > 0) info.label("휴대폰 측정점  ·  강함은 초록, 보통은 주황, 약함은 빨강", 13, muted, top = 4)
        }
        if (result.ring != null) {
            val line = if (result.ring.ta == 0) "TA 0은 근거리 단서예요. 방향은 알 수 없어요."
                else "보라색 띠는 휴대폰 기준 거리예요. 반사나 중계기로 오차가 생길 수 있어요."
            info.label(if (pin == null) line else "${result.ring.label}  ·  $line", 13, muted, top = 5)
        }
        if (!query.current && SurveyKey.from(query.line, query.signal)?.rat == Rat.NR) {
            if (!result.cumulative) details.put(action("최근 30일로 추정", Glyph.PIN) {
                history(query, view = HistoryView.RECENT)
            }, top = 7)
            if (!result.saved && query.visit.snapshot != null)
                details.put(action("관측 당시 결과 보기", color = faint, tint = ink) { history(query) }, top = 7)
            if (result.cumulative || result.saved) details.put(action("관측 시각까지 다시 계산", Glyph.CLOCK,
                color = faint, tint = ink) { history(query, view = HistoryView.AT_TIME) }, top = 7)
        }
        if (pin != null) {
            val options = details.put(row(), top = 9)
            val zoomLabel = if (pin.provisional || pin.sectors > 1) "후보 중심 보기" else "기지국 확대"
            options.put(action(zoomLabel, Glyph.PIN) { map.centerTower() }, weight = 1f)
            options.put(action("전체 보기", color = faint, tint = ink) { map.fit() }, left = 7, weight = 1f)
        }
        if (!query.current && query.visit.snapshot != null && SurveyKey.from(query.line, query.signal)?.rat != Rat.NR) {
            val label = if (result.saved) "현재 자료로 다시 계산" else "관측 당시 결과 보기"
            details.put(action(label, Glyph.CLOCK, color = faint, tint = ink) {
                history(query, view = if (result.saved) HistoryView.AT_TIME else HistoryView.RECORDED)
            }, top = 7)
        }
        val channel = listOfNotNull(query.signal.cellLabel?.let { "셀 코드 $it" }, query.signal.channelLabel)
            .joinToString("  ·  ")
        val strength = listOfNotNull(query.dbm?.let { "RSRP $it dBm" }, query.nrIndex?.let { "5G TA $it" },
            query.quality?.text).joinToString("  ·  ")
        val id = listOfNotNull(cell?.plmn, cell?.idLabel, cell?.tac?.let { "TAC $it" },
            cell?.pci?.let { "PCI $it" }).joinToString("  ·  ")
        if (id.isNotEmpty()) details.label(id, 14, ink, 640, 11)
        if (channel.isNotEmpty()) details.label(channel, 13, muted, top = 6)
        if (strength.isNotEmpty()) details.label(strength, 13, accent, 650, 4)
        cell?.enb?.let { details.label("eNB $it  ·  셀 ${cell.sector}  ·  일반 LTE 20+8비트 가정", 13, muted, top = 4) }
        if (cell?.rat == Rat.NR) {
            details.label("gNB ID는 사업자의 비트 길이에 따라 달라요. 셀 대조에는 NCI 전체를 써요.", 13, muted, top = 5)
            details.put(action("gNB ID 길이별 계산", color = faint, tint = ink) {
                if (!query.sameRegistration(current())) return@action
                val values = (22..32).joinToString("\n") { bits ->
                    val split = requireNotNull(cell.gnb(bits))
                    "${bits}비트   gNB ${split.first}  ·  셀 ${split.second}"
                }
                android.app.AlertDialog.Builder(screen).setTitle("NCI ${cell.id} 계산 예시")
                    .setMessage("아래는 누른 시점의 NCI를 길이별로 나눈 값이에요. 실제 사용 길이는 통신사 설정을 확인해야 해요.\n\n$values")
                    .setPositiveButton("닫기", null).show()
            }, top = 6)
        }
        val at = clock.format(Date(query.visit.at))
        val location = query.phone?.let { "휴대폰 위치 ±${it.accuracy}m" }
            ?: "휴대폰 위치 없음 · 지도용 위치 기록과 위치 설정을 확인하세요."
        details.label(if (query.current) "$at  ·  $location" else location, 13, muted, top = 5)
        if (query.current && prefs.recording < Recording.SURVEY) {
            details.label("설정에서 이동 중 신호 측정을 켜면 LTE TA를 받을 때 거리 띠가 표시돼요.", 13, muted, top = 6)
        }
        if (query.signal.mode.fallback) details.label("LTE 주 셀을 추적해요. NSA의 5G 보조 셀과 위치가 다를 수 있어요.", 13, muted, top = 6)
        if (pin != null) details.label("선은 두 좌표를 연결해요. 실제 안테나 위치와 전파 경로는 다를 수 있어요.", 13, muted, top = 6)
        if (query.current && cell?.tac != null) {
            details.put(action("OpenCellID 직접 조회", color = faint, tint = ink) {
                online.ask(cell, { running && query.sameRegistration(current()) }) { value ->
                    if (running && query.sameRegistration(current())) {
                        fetched = query to value
                        lastResult?.takeIf { query.sameRegistration(it.query) }?.let { present(it.withPin(value), true) }
                    }
                }
            }, top = 10)
        }
        map.contentDescription = listOfNotNull(summary, result.title, hint, result.note, id).joinToString(". ")
        if (resetView) list.scrollTo(0, 0)
    }
}
