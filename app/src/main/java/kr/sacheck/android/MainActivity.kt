package kr.sacheck.android

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Screen() {
    val prefs by lazy { Options(this) }
    val alerts by lazy { Alerts(this) }
    val journal by lazy { Journal.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var nav: LinearLayout
    private var showing = false
    var diagnosing = false
    var repairing = false
    private var requested = 0
    private var lastQuery = 0L
    private var previousLink: LinkState? = null
    private var lastLive: Live? = null
    private var lastLimit: Limit? = null
    private var tab = 0
    var days = 1
    var filter: Int? = null
    var traceDay: Long? = null
    var selectedTime: Long? = null
    var stats: Stats? = null
    var loading = true
    var timer: TextView? = null
    var countdown: TextView? = null
    var observingTimer: TextView? = null
    var cooldown: TextView? = null
    val live get() = MonitorService.live

    private val listener = Shizuku.OnRequestPermissionResultListener { code, answer ->
        if (code == SHIZUKU_CODE) {
            toast(if (answer == PackageManager.PERMISSION_GRANTED) "Shizuku를 연결했어요." else "재연결 권한이 없어요.")
            render()
        }
    }
    private val update = object : Runnable {
        override fun run() {
            if (!showing) return
            val state = live
            val link = shizukuState()
            val now = SystemClock.elapsedRealtime()
            // The daily counter can roll over at midnight without a radio event.
            val changed = state != lastLive || link != previousLink || (tab == 2 && prefs.limit() != lastLimit)
            if (changed) render()
            val refresh = if (state.running && (stats?.measured ?: 0) < MINUTE) 5_000L else 30_000L
            if (tab != 2 && (changed || now - lastQuery > refresh)) loadStats()
            refreshTimers()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!live.cycling) prefs.suspendInterruptedTrial()
        tab = savedInstanceState?.getInt("tab") ?: 0
        days = savedInstanceState?.getInt("days", 1) ?: 1
        filter = savedInstanceState?.getInt("filter", -1)?.takeIf { it >= 0 }
        traceDay = savedInstanceState?.getLong("traceDay")?.takeIf { it > 0 }
        selectedTime = savedInstanceState?.getLong("selectedTime")?.takeIf { it > 0 }
        // Target 35+ already uses edge-to-edge windows on Android 15 and up.
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
        val root = col().apply { setBackgroundColor(pageColor) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        scroll = root.put(ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
        }, weight = 1f, w = -1, h = 0)
        body = col()
        scroll.addView(body, FrameLayout.LayoutParams(-1, -2))
        scroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val measured = ((right - left) / resources.displayMetrics.density).toInt()
            if (measured > 0 && measured != contentWidthDp) {
                val resize = measured != widthDp
                contentWidthDp = measured
                if (resize) scroll.post { render() }
            }
        }
        nav = root.put(row())
        nav.setBackgroundColor(surface)
        nav.elevation = 5.dp.toFloat()
        setContentView(root)
        Shizuku.addRequestPermissionResultListener(listener)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", tab)
        outState.putInt("days", days)
        outState.putInt("filter", filter ?: -1)
        outState.putLong("traceDay", traceDay ?: 0)
        outState.putLong("selectedTime", selectedTime ?: 0)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        showing = true
        if (live.running && prefs.bands && canReadBands() && !live.bandSession) updateBandSession()
        render()
        if (tab != 2) loadStats()
        main.post(update)
    }

    override fun onPause() {
        showing = false
        main.removeCallbacks(update)
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(listener)
        super.onDestroy()
    }

    fun go(to: Int) {
        tab = to
        requested++
        stats = null
        loading = true
        scroll.scrollTo(0, 0)
        render()
        if (tab != 2) loadStats()
    }

    fun loadStats() {
        val request = ++requested
        lastQuery = SystemClock.elapsedRealtime()
        journal.query(if (tab == 0) 1 else days, if (tab == 0) null else filter, tab == 1, traceDay) {
            if (request == requested && showing && !isDestroyed) {
                stats = it
                loading = false
                render()
            }
        }
    }

    fun render() {
        if (!showing || isFinishing) return
        val oldScroll = scroll.scrollY
        lastLive = live
        lastLimit = if (tab == 2) prefs.limit() else null
        previousLink = shizukuState()
        timer = null
        countdown = null
        observingTimer = null
        cooldown = null
        body.removeAllViews()
        val side = maxOf(pad, (widthDp - 980) / 2)
        body.setPadding(side.dp, 12.dp, side.dp, 24.dp)
        val header = body.put(row())
        header.minimumHeight = 50.dp
        header.icon(Glyph.SIGNAL, accent, 28)
        if (tab == 2) {
            settingsTitle(header)
        } else header.put(text(if (tab == 0) "SA 체크" else "통계", 25, ink, 750), left = 9, weight = 1f)
        if (live.running || tab != 0) {
            val badge = header.put(row())
            badge.minimumHeight = 48.dp
            badge.pad(9, 4)
            badge.dot(if (live.running) accent else muted, 7)
            badge.put(text(if (live.running) "실시간 감지 중" else "감지 꺼짐", 13,
                if (live.running) accent else muted, 650), left = 7)
            badge.tap { if (live.running) askStop() else startMonitoring() }
        }
        val layout = body.put(if (wide) row() else col(), top = 12)
        layout.gravity = Gravity.TOP
        val first = if (wide) layout.put(col(), weight = 1f) else layout
        val second = if (wide) layout.put(col(), left = 18, weight = 1f) else layout
        when (tab) {
            0 -> home(first, second)
            1 -> statistics(first, second)
            else -> settings(first, second)
        }
        if (journal.unavailable) body.label("저장 공간 문제로 일부 기록을 남기지 못했어요.", 14, danger, top = 14)
        refreshTimers()
        nav.removeAllViews()
        nav.pad(maxOf(6, (widthDp - 620) / 2), 5)
        listOf(Glyph.SIGNAL to "현재 상태", Glyph.BARS to "통계", Glyph.SETTINGS to "설정")
            .forEachIndexed { index, (glyph, title) ->
                val active = index == tab
                val item = nav.put(col().apply { gravity = Gravity.CENTER; pad(0, 5) }, weight = 1f)
                val tint = if (active) accent else muted
                val mark = item.put(row().apply { gravity = Gravity.CENTER }, w = 60.dp, h = 31.dp)
                if (active) mark.background = shape(soft, 18)
                mark.icon(glyph, tint, 21)
                item.label(title, 12, tint, if (active) 700 else 500, top = 3).gravity = Gravity.CENTER
                item.isSelected = active
                item.tap { if (tab == index) scroll.smoothScrollTo(0,0) else go(index) }
            }
        scroll.post { if (showing) scroll.scrollTo(0, oldScroll) }
    }

    private fun refreshTimers() {
        val s = live
        val now = SystemClock.elapsedRealtime()
        timer?.text = when {
            s.lowSince != null && s.reading.mode.fallback -> {
                val name = if (s.leftSa) "SA 이탈" else "NSA·LTE 지속"
                "$name  ${formatDuration(now - s.lowSince)}"
            }
            s.modeSince > 0 -> "현재 상태  ${formatDuration(now - s.modeSince)}"
            else -> "상태 확인 중"
        }
        s.countdownEnd?.let {
            val seconds = ((it - now + 999) / 1000).coerceAtLeast(0)
            countdown?.text = getString(R.string.countdown, seconds, s.step?.label.orEmpty())
        }
        s.observationEnd?.let {
            val seconds = ((it - now + 999) / 1000).coerceAtLeast(0)
            val label = if (s.waitingSecond) "2단계 판단까지" else "SA 확인 종료까지"
            observingTimer?.text = getString(R.string.observation_remaining, label, seconds)
        }
        cooldown?.text = reconnectHint()
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    fun dialog(title: String, message: String, yes: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton("취소", null).setPositiveButton(yes) { _, _ -> action() }.show()
    }

    fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("이 기기에서는 해당 설정을 열 수 없어요.") }
    }

    fun command(action: String, target: Int = -1, route: Route? = null, step: Step? = null,
                sims: String? = null) {
        if (!live.running) return
        runCatching {
            startService(Intent(this, MonitorService::class.java).setAction(action)
                .putExtra(MonitorService.TARGET, target)
                .putExtra(MonitorService.STEP, step?.name)
                .putExtra(MonitorService.SIMS, sims)
                .putExtra(MonitorService.ROUTE, route?.name))
        }.onFailure { toast("감지 서비스를 확인하세요.") }
        main.postDelayed({ render() }, 250)
    }

    fun changed() {
        command(MonitorService.REFRESH)
        render()
    }

    fun startMonitoring() {
        val permissions = mutableListOf(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val need = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), PHONE_CODE)
        } else launch()
    }

    private fun launch() {
        if (!canReadPhone() || !alerts.visible()) {
            dialog("전화 및 알림 권한이 필요해요",
                "망 상태를 읽으려면 전화 권한이, 상단바에 표시하려면 알림 권한이 필요합니다. 상단바 알림 채널도 켜 주세요.",
                "앱 설정") {
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            return
        }
        runCatching { startForegroundService(Intent(this, MonitorService::class.java)
            .putExtra(MonitorService.VISIBLE_START, true)) }
            .onFailure { toast("감지를 시작할 수 없어요. 앱 권한을 확인하세요.") }
        main.postDelayed({ render(); loadStats() }, 650)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == PHONE_CODE) launch()
        if (code in BAND_CODE..(BAND_CODE + Recording.SURVEY.ordinal)) {
            if (preciseGranted()) enableRecording(Recording.entries[code - BAND_CODE])
            else {
                dialog("정확한 위치 권한이 필요해요",
                    "권한 없이도 SA·NSA·LTE 감지와 통계를 쓸 수 있어요. 밴드와 셀 기록을 원하면 앱 설정에서 ‘정확한 위치’를 허용하고 다시 켜 주세요.",
                    "앱 설정") {
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }
    }

    private fun updateBandSession() {
        if (live.running) {
            runCatching { startForegroundService(Intent(this, MonitorService::class.java)
                .putExtra(MonitorService.VISIBLE_START, true)) }
                .onFailure { toast("앱을 연 상태에서 감지를 다시 시작해 주세요.") }
        }
        render()
    }

    private fun openLocationSettings() = dialog("위치 설정이 꺼져 있어요",
        "휴대폰의 위치 기능을 켠 뒤 앱으로 돌아오면 선택한 기록을 재개해요.",
        "위치 설정") { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }

    private fun enableRecording(level: Recording) {
        if (!preciseGranted()) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION), BAND_CODE + level.ordinal)
            return
        }
        prefs.recording = level
        updateBandSession()
        if (!locationEnabled()) openLocationSettings()
    }

    fun toggleRecording(level: Recording) {
        if (prefs.recording >= level) {
            prefs.recording = Recording.entries[level.ordinal - 1]
            updateBandSession()
            return
        }
        val (title, detail) = when (level) {
            Recording.OFF -> return
            Recording.BANDS -> "밴드 변화를 기록할까요?" to
                "접속한 LTE·5G 밴드와 변경 시각을 기록해요. 밴드 기록만 켜면 좌표와 셀 ID를 저장하지 않아요."
            Recording.CELLS -> "접속 셀과 채널을 기록할까요?" to
                "밴드 기록도 함께 켜요. 주 접속 셀을 이 앱에서만 비교할 수 있는 코드로 바꾸고 채널 번호를 기록해요. 원래 셀 ID와 좌표는 저장하지 않아요."
            Recording.PLACES -> "변경 지점의 위치를 기록할까요?" to
                "밴드와 셀·채널 기록도 켜요. 위치를 주기적으로 확인하고 첫 관측과 신호 변화 때 휴대폰 좌표·정확도와 당시 기지국 추정 결과를 저장해요. 배터리 사용량이 늘 수 있어요.\n\n도로 지도를 열 때만 OpenStreetMap에 IP 주소와 조회 영역이 전달돼요. 관측 좌표와 셀 코드를 직접 보내지 않아요."
            Recording.SURVEY -> "이동 중 신호를 기록할까요?" to
                "지도용 위치 기록도 켜요. 이동할 때 시각·위치·셀 코드와 신호 세기, 5G 품질과 LTE·5G 시간 조정값(TA)을 기록해요. 5G 셀끼리 비교하는 코드와 기지국 추정 결과도 기기에 30일 보관해요.\n\n이동 경로가 드러날 수 있고 배터리 사용량이 늘 수 있어요. 끄면 지도용 위치 기록은 유지돼요. 지도는 OpenStreetMap에 IP와 조회 영역을 보내요. OpenCellID에 현재 셀 ID를 보내는 기능은 별도 동의가 필요해요."
        }
        dialog(title, "$detail\n\n‘앱 사용 중에만 허용’과 ‘정확한 위치’가 필요해요. 실시간 감지 중에는 화면을 닫아도 기록합니다. 최근 30일을 기기에 보관하고 설정에서 끄거나 삭제할 수 있어요.",
            "기록 켜기") { enableRecording(level) }
    }

    fun resumeBands() {
        when {
            !preciseGranted() -> enableRecording(prefs.recording)
            !locationEnabled() -> openLocationSettings()
            !live.running -> startMonitoring()
            else -> updateBandSession()
        }
    }

    fun eraseRecords(onlyCells: Boolean) {
        val title = if (onlyCells) "셀·위치 기록을 삭제할까요?" else "모든 회선 기록을 삭제할까요?"
        val message = if (onlyCells) "셀 코드, 채널, 좌표, 이동 중 신호, 5G 셀 묶음, 기지국 추정 결과, 추가한 무선국과 지도 캐시를 삭제해요. 모드와 밴드별 시간, 재연결 통계는 유지해요."
            else "통계와 최근 기록, 셀·위치 기록, 추가한 무선국과 지도 캐시를 지웁니다. 재연결 한도와 설정은 유지해요."
        dialog(title, "$message\n\n삭제한 이력은 복구할 수 없어요. 기록이 켜져 있으면 새 관측부터 다시 저장합니다.", "삭제") {
            journal.clear(onlyCells) { ok ->
                if (!isDestroyed) {
                    toast(if (ok) "기록을 삭제했어요." else "기록 또는 지도 캐시를 지우지 못했어요.")
                    if (ok) { selectedTime = null; traceDay = null; stats = null }
                }
            }
        }
    }

    fun askStop() = dialog("실시간 감지를 중지할까요?", "상단바 표시와 통계 기록, 자동 재연결을 함께 멈춥니다. 기존 기록은 남아요.", "중지") {
        command(MonitorService.STOP)
    }

    fun reconnect(step: Step = prefs.method(live.reading.line.id).first) {
        val reading = live.reading
        if (!live.running || reading.line.id < 0) { toast("먼저 실시간 감지를 시작하고 데이터 SIM을 확인하세요."); return }
        if (shizukuState() != LinkState.READY) {
            dialog("선택 기능 · Shizuku", "데이터 재연결과 무선 재시작에는 Shizuku 권한이 필요해요. 데이터 설정 바로가기는 권한 없이 쓸 수 있어요.", "연결 설정") { go(2) }
            return
        }
        if (live.cycling || repairing || diagnosing) { toast("이전 작업이 끝난 뒤 다시 시도하세요."); return }
        if (live.countdownEnd != null) { toast("재연결 예고 중이에요. 먼저 건너뛰기를 눌러 주세요."); return }
        if (prefs.pendingRestore >= 0) { verifyRestore(); return }
        if (live.observing) { toast("이전 재연결 결과를 확인하고 있어요."); return }
        if (!reading.mode.fallback) { toast("LTE 또는 NSA일 때만 재연결할 수 있어요."); return }
        if (reading.route.canOptIn && !prefs.allowVpn) {
            dialog("VPN 사용 중 재연결이 꺼져 있어요",
                "설정에서 ‘VPN 사용 중 재연결 허용’을 켜고 다시 시도하세요. VPN을 끌 필요는 없어요.",
                "재연결 설정") { go(2) }
            return
        }
        reading.manualBlock?.let { toast(it); return }
        prefs.limit().blocked(System.currentTimeMillis(), false)?.let { toast(it); return }
        val vpn = when (reading.route) {
            Route.VPN_UNKNOWN -> "VPN의 실제 연결 경로를 확인하지 못했어요. 모바일 데이터를 사용 중인지 먼저 확인하세요. VPN도 잠시 끊길 수 있어요.\n\n"
            Route.VPN_MOBILE -> "VPN 연결도 잠시 끊길 수 있어요. VPN 설정은 변경하지 않습니다.\n\n"
            else -> ""
        }
        if (step == Step.FLIGHT) {
            confirmFlight(reading, vpn)
            return
        }
        if (step.radio) {
            confirmRadio(reading, vpn)
            return
        }
        val next = when {
            prefs.repeatEnabled(reading.line.id) ->
                "\n\n90초 뒤에도 LTE·NSA면 설정한 조건에 따라 새 자동 재연결을 예고할 수 있어요."
            prefs.method(reading.line.id) == ReconnectMode.STAGED ->
                "\n\n수동 시도에서는 90초 뒤에도 NSA·LTE일 때 2단계 버튼을 보여 드려요."
            else -> ""
        }
        dialog("데이터를 다시 연결할까요?",
            "$vpn${reading.line.label}의 모바일 데이터를 잠시 껐다 켭니다. 다운로드, 게임, 핫스팟 연결이 끊길 수 있어요. SA 복귀는 기기와 통신망에 따라 달라집니다.$next", "재연결") {
            command(MonitorService.MANUAL, reading.line.id, reading.route, Step.DATA)
        }
    }

    fun linkShizuku() {
        when (shizukuState()) {
            LinkState.DENIED -> runCatching {
                if (Shizuku.shouldShowRequestPermissionRationale()) openShizukuManager()
                else Shizuku.requestPermission(SHIZUKU_CODE)
            }
                .onFailure { toast("Shizuku 앱에서 권한을 확인하세요.") }
            else -> openShizukuManager()
        }
    }

    fun openShizukuManager() {
        val intent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) open(intent)
        else open(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/guide/setup/")))
    }

    companion object {
        const val BAND_CODE = 103
        const val PHONE_CODE = 101
        const val SHIZUKU_CODE = 102
    }
}
