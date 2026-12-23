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
                        journal.towerAt(query, data?.candidate) { result ->
                            if (version != request || !running || !query.sameRegistration(current())) return@towerAt
                            val remote = fetched?.takeIf { query.sameRegistration(it.first) }?.second
                            present(if (remote != null) result.withPin(remote) else result, handover)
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

    fun history(query: TowerQuery, area: Candidate?, summary: TextView? = null) {
        reset()
        val version = request
        map.displayTower(null, summary == null, false)
        journal.towerAt(query, area) { result ->
            if (request != version || screen.isDestroyed || screen.isFinishing) return@towerAt
            if (summary == null) present(result, true) else {
                credit(result.pin)
                map.displayTower(result, false)
                val hint = when {
                    result.pin != null -> result.title + (result.separation?.let { "  ·  $it" } ?: "")
                    result.ring != null -> result.ring.label + "  ·  방향 미확인"
                    else -> "일치하는 좌표 없음  ·  기지국 보기"
                }
                summary.text = screen.getString(R.string.tower_link, hint)
                map.contentDescription = "${map.contentDescription} ${summary.text}."
            }
        }
    }

    private fun credit(pin: SitePin?) = with(screen) {
        sourceBar.removeAllViews()
        sourceBar.visibility = if (pin?.isPublic == true) View.VISIBLE else View.GONE
        if (pin?.isPublic != true) return@with
        val caption = SpannableStringBuilder()
        fun link(title: String, url: String) {
            caption.append(title, URLSpan(url), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (pin.isMls) {
            caption.append("국내 셀 추출  ·  ")
            link("Mozilla MLS", "https://archive.org/details/MLS_Full_Cell_Export_Final")
            caption.append("  ·  ")
            link("CC0", "https://creativecommons.org/publicdomain/zero/1.0/")
        } else {
            caption.append(if (pin.source == PinSource.ONLINE) "셀 좌표  ·  " else "국내 셀 자료 가공  ·  ")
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
        val cell = query.reference
        val pin = result.pin
        val old = lastResult
        lastResult = result
        val zoom = resetView || old == null || old.pin != pin || old.ring?.ta != result.ring?.ta ||
            (centerFix == null) != (query.phone == null) ||
            centerFix?.let { p -> query.phone?.distanceFrom(p)?.let { it > 120 } } == true
        if (zoom) centerFix = query.phone
        map.displayTower(result, true, zoom)
        credit(pin)
        details.removeAllViews()
        val meta = details.put(row())
        meta.dot(markColor(query.signal.mode))
        val summary = listOf(query.line.label, query.signal.mode.mark, query.signal.bands).joinToString("  ·  ")
        meta.put(text(summary, 14, ink, 650), left = 7, weight = 1f)
        meta.put(text(if (query.current) "실시간" else "기록", 13, accent, 680))
        val headline = details.put(row(), top = 9)
        headline.put(text(result.title, 18, ink, 730), weight = 1f)
        val hint = result.separation ?: result.ring?.label
        if (hint != null) headline.put(text(hint, 15, accent, 700))
        val info = details.put(col(), top = 9).apply {
            background = shape(if (pin == null) pageColor else soft, 14)
            pad(13, 11)
        }
        if (pin != null) {
            val source = listOfNotNull(pin.database.ifBlank { null },
                if (pin.areaMatched && pin.source != PinSource.RELATED) "TAC 일치" else null,
                if (pin.samples > 0 && pin.isPublic && pin.source != PinSource.RELATED)
                    "표본 ${pin.samples}건" else null).joinToString("  ·  ")
            if (source.isNotEmpty()) info.label(source, 13, accent, 680)
            info.label(result.coordinates.orEmpty(), 15, ink, 650, 3)
        }
        info.label(result.note, 14, if (pin == null) ink else muted, top = if (pin != null) 5 else 0)
        if (result.ring != null) {
            val line = if (result.ring.ta == 0) "TA 0은 근거리 단서예요. 방향은 알 수 없어요."
                else "보라색 띠는 휴대폰 기준 거리예요. 반사나 중계기로 오차가 생길 수 있어요."
            info.label(if (pin == null) line else "${result.ring.label}  ·  $line", 13, muted, top = 5)
        }
        if (pin != null) {
            val options = details.put(row(), top = 9)
            options.put(action("기지국 확대", Glyph.PIN) { map.centerTower() }, weight = 1f)
            options.put(action("전체 보기", color = faint, tint = ink) { map.fit() }, left = 7, weight = 1f)
        }
        val id = listOfNotNull(cell?.plmn, cell?.idLabel, cell?.tac?.let { "TAC $it" },
            cell?.pci?.let { "PCI $it" }).joinToString("  ·  ")
        if (id.isNotEmpty()) details.label(id, 14, ink, 640, 11)
        cell?.enb?.let { details.label("eNB $it  ·  셀 ${cell.sector}  ·  일반 LTE 20+8비트 가정", 13, muted, top = 4) }
        val radio = listOfNotNull(query.signal.cellLabel?.let { "셀 코드 $it" }, query.signal.channelLabel,
            query.dbm?.let { "$it dBm" }).joinToString("  ·  ")
        if (radio.isNotEmpty()) details.label(radio, 13, muted, top = 6)
        val at = clock.format(Date(query.visit.at))
        val location = query.phone?.let { "휴대폰 위치 ±${it.accuracy}m" }
            ?: "휴대폰 위치 없음 · 지도용 위치 기록과 위치 설정을 확인하세요."
        details.label("$at  ·  $location", 13, muted, top = 5)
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
