package kr.sacheck.android

import android.content.Intent
import android.graphics.Color
import android.provider.Settings
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout

fun MainActivity.home(left: LinearLayout, right: LinearLayout) {
    val state = live
    val r = state.reading
    val enabled = state.running
    val low = r.mode.fallback
    val tint = if (enabled && r.mode.counts) markColor(r.mode, true) else mint
    val panel = left.put(RadioArt(this, tint).apply {
        background = shape(navy, 26)
        clipToOutline = true
    })
    val hero = col().apply { pad(if (compact) 19 else 24, 23) }
    panel.addView(hero, FrameLayout.LayoutParams(-1, -2))
    if (enabled) {
        hero.label(r.line.label, 15, heroInk, 550).single()
        val mark = r.mode.mark
        val size = if (mark.length <= 3 && r.mode.counts) 63 else 35
        hero.label(mark, size, tint, 760, top = 16)
        hero.label(r.mode.label, 17, Color.WHITE, 600, top = 2).apply {
            setPadding(0,0,28.dp,0)
        }
        val time = hero.put(row(), top = 23)
        time.icon(Glyph.CLOCK, heroInk, 16)
        timer = time.put(text("", 14, heroInk, 500), left = 7)
        val row = left.put(row(), top = 12)
        row.put(action("데이터 설정", Glyph.SLIDERS, surface, ink) { open(internetSettings()) }, weight = 1f)
        if (state.countdownEnd != null) {
            row.put(action("건너뛰기", color = soft) { command(MonitorService.SKIP) }, left = 10, weight = 1f)
        } else if (low) {
            val label = when (prefs.method(r.line.id)) {
                ReconnectMode.RADIO -> "무선 재시작"
                ReconnectMode.FLIGHT -> "비행기 모드"
                else -> "재연결"
            }
            row.put(action(label, Glyph.REFRESH) { reconnect() }, left = 10, weight = 1f)
        } else {
            row.put(action("복귀 설정", Glyph.SETTINGS) { go(2) }, left = 10, weight = 1f)
        }
        if (state.countdownEnd != null || state.cycling || state.observing ||
            state.feedback.isNotBlank() || prefs.pendingRestore >= 0) {
            val card = left.card()
            when {
                state.cycling -> card.label("${state.step?.label} 중이에요.", 16, accent, 650)
                prefs.flightPending -> flightRepair(card)
                prefs.radioPending -> radioRepair(card)
                prefs.pendingRestore >= 0 -> {
                    card.label("모바일 데이터가 켜져 있는지 확인하세요.", 16, danger, 650)
                    card.put(action("다시 확인", Glyph.REFRESH) { verifyRestore() }, top = 12)
                }
                state.countdownEnd != null -> {
                    countdown = card.label("", 17, alertColor, 700)
                    card.label(when {
                        state.step == Step.FLIGHT -> "모든 SIM의 전화·문자·데이터가 끊겨요. 중단하려면 건너뛰세요."
                        state.step?.radio == true -> "전화·문자·데이터가 잠시 끊겨요. 보조 SIM도 영향받을 수 있어요."
                        else -> "연결이 잠시 끊깁니다. 원하지 않으면 건너뛰세요."
                    }, 14, muted, top = 5)
                }
                state.observing -> {
                    observingTimer = card.label("", 17, accent, 700)
                    card.label(state.feedback.ifBlank { "SA에 다시 연결되는지 확인하고 있어요." },
                        14, muted, top = 5)
                }
                else -> card.label(state.feedback, 15, ink, 550)
            }
            if (state.offerRadio && low && !state.cycling && prefs.pendingRestore < 0 && state.countdownEnd == null) {
                card.label("비행기 모드를 켜지 않고 데이터 SIM의 망 재등록을 시도할 수 있어요.", 14, muted, top = 8)
                card.put(action("무선 재시작", Glyph.REFRESH) { reconnect(Step.RADIO) }, top = 12)
            }
            if (state.offerFlightSettings && low && !state.cycling && prefs.pendingRestore < 0 && state.countdownEnd == null) {
                card.label("비행기 모드를 직접 켰다 끄면 다시 망을 찾습니다. 두 SIM의 통화와 데이터가 모두 끊길 수 있어요.", 14, muted, top = 8)
                card.put(action("비행기 모드 설정", Glyph.SETTINGS) {
                    open(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS))
                }, top = 12)
            }
        }
        val choice = prefs.method(r.line.id)
        val trial = choice.trial
        if (trial != null && prefs.autoId < 0 && !state.cycling && prefs.pendingRestore < 0 &&
            r.line.id >= 0 && prefs.tested(simPlan(r.line.id), choice == ReconnectMode.FLIGHT)) {
            val ready = left.card()
            ready.label("${trial.label} 시험 완료", 16, accent, 650)
            ready.label("각 SIM의 전화·문자 수신을 확인한 뒤 자동 재연결을 허용할 수 있어요.", 14, muted, top = 6)
            ready.put(action("자동 재연결 설정", Glyph.SETTINGS) { requestAuto(r.line.id) }, top = 10)
        }
        val detail = left.card()
        val title = detail.put(row())
        title.put(text("연결 정보", 17, ink, 700), weight = 1f)
        title.put(text(r.route.label, 13, accent, 600))
        val reason = if (low) "통계에는 LTE와 NSA 시간을 합쳐서 표시해요." else r.reason
        detail.label(reason, 14, muted, top = 9)
        if (prefs.bands) {
            val info = when {
                !preciseGranted() -> "정확한 위치 권한 필요"
                !locationEnabled() -> "위치 기능 꺼짐"
                !state.bandSession -> "밴드 기록 일시 중지"
                r.band.label == null -> "단말에서 밴드를 확인할 수 없어요."
                r.band.nrSecondary -> "${r.band.label}  ·  5G 보조 셀 보고됨"
                else -> r.band.label.orEmpty()
            }
            detail.label("밴드  $info", 14, accent, 600, 9)
            if (prefs.recording >= Recording.CELLS && r.band.active) {
                val signal = Signal(r.mode, r.band.key, r.band.alias, r.band.channel)
                val channels = listOfNotNull(signal.cellLabel?.let { "셀 $it" }, signal.channelLabel, signal.frequencyLabel)
                if (channels.isNotEmpty()) detail.label(channels.joinToString("  ·  "), 13, muted, top = 7)
                if (prefs.recording >= Recording.PLACES) detail.label(locationStatus(state), 13, muted, top = 7)
                if (prefs.recording == Recording.SURVEY) {
                    val measure = r.band.measure
                    val summary = listOfNotNull(measure?.dbm?.let { "RSRP $it dBm" }, measure?.ta?.let { "LTE TA $it" },
                        measure?.nrIndex?.let { "5G TA $it" })
                    detail.label(if (summary.isEmpty()) "현재 셀의 신호 측정값을 기다려요."
                        else summary.joinToString("  ·  "), 13, accent, 600, 7)
                }
            }
        }
        if (low) {
            detail.divider(15)
            val hint = when {
                state.cycling -> "해당 회선의 연결이 돌아오는지 확인하고 있어요."
                state.countdownEnd != null -> "알림 또는 건너뛰기 버튼으로 취소할 수 있어요."
                state.waitingSecond -> "90초 안에 SA가 보이지 않으면 무선 재시작을 15초 전에 알려 드려요."
                state.observing -> "결과를 확인하는 동안에는 재연결이 잠시 중지돼요."
                r.route.canOptIn && !prefs.allowVpn -> "VPN 사용 중 재연결이 꺼져 있어요. 복귀 설정에서 허용할 수 있어요."
                r.block != null && r.route.vpn -> r.block
                state.dismissed -> "SA로 복귀할 때까지 자동 시도는 쉬어요."
                prefs.autoId != r.line.id -> if (prefs.notices) "${prefs.waitMinutes}분 이상 이어지면 한 번 알려드려요."
                    else "SA 복귀 알림이 꺼져 있어요."
                !state.leftSa && !prefs.includeInitial -> "SA에서 이탈한 뒤에만 자동으로 시도해요."
                !alerts.canWarn() -> "재연결 안내 알림을 켜 주세요."
                trial != null && !prefs.approved(simPlan(r.line.id), choice) ->
                    "현재 SIM 구성에서 ${choice.label} 자동 사용을 다시 허용하세요."
                prefs.onHold(r.line.id) -> "SA 복귀 전에는 자동으로 반복하지 않아요."
                shizukuState() != LinkState.READY -> "Shizuku가 연결되면 자동으로 시도해요."
                r.block != null -> r.block
                else -> null
            }
            val blocked = if (hint == null) prefs.limit().blocked(System.currentTimeMillis(), true) else null
            val status = detail.label(hint ?: blocked
                ?: "안전 조건이 ${prefs.waitMinutes}분간 유지되면 재연결을 예고해요.", 14, muted, top = 13)
            if (blocked != null) cooldown = status
            if (r.route.canOptIn && !prefs.allowVpn) {
                detail.put(action("복귀 설정", Glyph.SETTINGS) { go(2) }, top = 12)
            }
        }
    } else {
        hero.label("5G 모드 확인", 15, mint, 650)
        hero.label("지금 쓰는 망을\n상단바에서", if (compact) 27 else 31, Color.WHITE, 750, top = 18)
        hero.label("SA  ·  NSA  ·  LTE", 16, heroInk, 550, top = 12)
        hero.put(action("실시간 감지 시작", Glyph.SIGNAL, mint, navy) { startMonitoring() }, top = 25)
        if (prefs.radioPending) radioRepair(left.card())
        if (prefs.flightPending) flightRepair(left.card())
        val card = left.card()
        card.label("감지에 필요한 권한", 17, ink, 700)
        card.label("전화 권한으로 데이터 회선을 확인하고, 알림 권한으로 상단바에 모드를 표시해요.", 15, muted, top = 9)
        card.label("기본 감지에는 위치 권한이 필요 없어요. 좌표는 지도용 위치 기록을 켠 경우에만 기기에 저장해요.", 14, muted, top = 8)
    }
    if (enabled || (stats?.measured ?: 0) > 0) {
        val card = right.card(if (wide) 0 else 14)
        val top = card.put(row())
        top.put(text("오늘의 연결", 18, ink, 700), weight = 1f)
        val link = top.put(row())
        link.pad(4, 6)
        link.put(text("통계 보기", 14, accent, 650))
        link.icon(Glyph.NEXT, accent, 16, 3)
        link.tap { go(1) }
        distribution(card, stats, true)
        val events = stats?.recent.orEmpty()
        if (events.isNotEmpty()) history(right, events.take(4), "최근 변화")
    } else {
        val guide = right.card(if (wide) 0 else 14)
        guide.label("표시 읽는 법", 17, ink, 700)
        listOf(Mode.SA to Mode.SA.label, Mode.NSA to "LTE 기반 5G 표시 · 추정", Mode.LTE to Mode.LTE.label).forEach { (mode, label) ->
            val row = guide.put(row(), top = 16)
            row.dot(markColor(mode))
            row.put(text(mode.mark, 15, ink, 700), left = 10, w = 48.dp)
            row.put(text(label, 14, muted), weight = 1f)
        }
        guide.divider(16)
        guide.label("감지만 사용할 때는 Shizuku가 필요 없어요.", 14, muted, top = 14)
    }
}

private fun MainActivity.flightRepair(card: LinearLayout) {
    card.label("비행기 모드 해제·수신 확인 필요", 16, danger, 650)
    card.label("빠른 설정에서 비행기 모드를 끄고 모든 SIM을 확인하세요. 자동 재연결은 중지했어요.", 14, muted, top = 6)
    card.put(action("모든 회선 확인", Glyph.SETTINGS) { verifyRestore() }, top = 12)
}

private fun MainActivity.radioRepair(card: LinearLayout) {
    card.label("회선 복구 확인 필요", 16, danger, 650)
    card.label("원래 SIM의 무선 전원과 망 등록이 확인되지 않았어요. 자동 재연결은 보류합니다.", 14, muted, top = 6)
    card.put(action(if (repairing) "복구 확인 중" else "회선 복구", Glyph.REFRESH) { verifyRestore() }, top = 12)
}

fun MainActivity.verifyRestore() {
    if (live.cycling || repairing) { toast("복구가 끝날 때까지 기다려 주세요."); return }
    if (prefs.flightPending) { checkFlightRestore(); return }
    if (prefs.radioPending) { repairRadio(); return }
    val id = prefs.pendingRestore
    val ok = try {
        id >= 0 && canReadPhone() && managerFor(id).isDataEnabled
    } catch (_: SecurityException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
    if (ok) {
        prefs.confirmed()
        changed()
        toast("모바일 데이터가 켜져 있어요.")
    } else {
        dialog("데이터 설정 확인", "이전 회선에서 데이터가 켜졌는지 확인하지 못했어요. 직접 확인한 뒤 경고를 닫을 수 있습니다. 자동으로 데이터를 켜지 않습니다.", "확인 완료") {
            prefs.confirmed()
            prefs.setAuto(Line.NONE)
            changed()
        }
    }
}
