package kr.sacheck.android

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun groups(times: Map<Mode, Long>) = ConnectionGroup.entries.filter {
    it != ConnectionGroup.OTHER || it.duration(times) > 0L
}
private fun percent(ms: Long, total: Long): String {
    if (total == 0L) return "—"
    val share = 100.0 * ms / total
    return when {
        ms == 0L -> "0%"
        share < .1 -> "<0.1%"
        ms != total && share > 99.9 -> ">99.9%"
        else -> String.format(Locale.KOREA, "%.1f%%", share)
    }
}

fun MainActivity.distribution(card: LinearLayout, s: Stats?, brief: Boolean) {
    if (s == null) {
        card.label(if (loading) "기록을 불러오고 있어요." else "기록을 읽지 못했어요.", 14, muted, top = 15)
        return
    }
    if (s.measured == 0L) {
        card.label("아직 측정한 연결 시간이 없어요.", 15, muted, top = 15)
        if (s.excluded > 0) card.label("집계 제외  ${formatDuration(s.excluded)}", 13, muted, top = 9)
        return
    }
    val summary = card.put(row(), top = 9)
    summary.put(text("SA 비율", 14, muted, 550))
    summary.put(text(percent(s.times[Mode.SA] ?: 0, s.measured), 28, accent, 750), left = 8, weight = 1f)
    summary.put(text(formatDuration(s.measured), 13, muted))
    val bar = card.put(row(), top = 13, h = 13.dp)
    bar.background = shape(faint, 8)
    bar.clipToOutline = true
    for (group in groups(s.times)) {
        val amount = group.duration(s.times)
        val color = markColor(group.colorMode)
        if (amount > 0) {
            bar.put(View(this).apply { setBackgroundColor(color) },
                weight = amount.toFloat() / s.measured, h = -1)
        }
        val r = card.put(row(), top = 14)
        r.dot(color)
        r.put(text(group.title, 15, ink, 650), left = 9, weight = 1f)
        r.put(text(formatDuration(amount), 14, muted, 500))
        r.put(text(percent(amount, s.measured), 14, ink, 650).apply { gravity = Gravity.END },
            w = (if (compact) 68 else 78).dp)
    }
    if (!brief) {
        card.divider(16)
        card.label("집계 제외  ${formatDuration(s.excluded)}", 14, muted, 550, 14)
        card.label("LTE·NSA는 5G 표시와 관계없이 LTE에 등록된 시간을 합산해요. Wi-Fi를 써도 등록된 모바일 망은 포함하고, 데이터 꺼짐·비행기 모드·확인 불가 시간은 제외해요.", 13, muted, top = 7)
    }
}

fun MainActivity.statistics(left: LinearLayout, right: LinearLayout) {
    val s = stats
    val range = left.put(row())
    range.background = shape(faint, 16)
    range.pad(4, 4)
    listOf(1 to "오늘", 7 to "7일", 30 to "30일").forEach { (value, title) ->
        val selected = days == value
        range.put(text(title, 15, if (selected) accent else muted, 650).apply {
            gravity = Gravity.CENTER
            minimumHeight = 44.dp
            isSelected = selected
            tap(if (selected) surface else Color.TRANSPARENT, 13) {
                if (!selected) { days = value; traceDay = null; selectedTime = null; go(1) }
            }
        }, weight = 1f)
    }
    val lines = s?.lines?.values.orEmpty().toMutableList()
    val active = live.reading.line
    if (active.id >= 0 && lines.none { it.id == active.id }) lines.add(active)
    val filterLabel = if (filter == null) "전체 SIM" else lines.find { it.id == filter }?.label ?: "기록 없는 SIM"
    val choose = left.put(row(), top = 10)
    choose.pad(17, 13)
    choose.put(text(filterLabel, 15, ink, 600).single(), weight = 1f)
    choose.icon(Glyph.DOWN, muted, 20, 6)
    choose.tap(surface, 16) {
        val labels = listOf("전체 SIM") + lines.mapIndexed { i, line ->
            if (lines.count { it.label == line.label } < 2) line.label else "${line.label} · 회선 ${i + 1}"
        }
        AlertDialog.Builder(this).setTitle("데이터 회선")
            .setSingleChoiceItems(labels.toTypedArray(), lines.indexOfFirst { it.id == filter } + 1) { d, index ->
                filter = lines.getOrNull(index - 1)?.id
                traceDay = null
                selectedTime = null
                d.dismiss()
                go(1)
            }.show()
    }
    if (s?.timeline != null && (s.timeline.runs.isNotEmpty() || s.timeline.observed > 0)) {
        timelinePanel(if (wide) right else left, s, s.timeline)
    }
    val usage = left.card()
    usage.label("모드별 체류 시간", 18, ink, 700)
    distribution(usage, s, false)
    if (s != null && s.measured > 0 && days > 1) dailyChart(left, s)
    if (s != null) {
        bandStats(left, s)
        val recovery = right.card(if (wide && right.childCount == 0) 0 else 14)
        recovery.label("SA 이탈과 복귀", 18, ink, 700)
        fun pair(title: String, value: String) {
            val r = recovery.put(row(), top = 14)
            r.put(text(title, 14, muted), weight = 1f)
            r.put(text(value, 15, ink, 650))
        }
        pair("SA에서 LTE·NSA로 이탈", "${s.losses}회")
        pair("SA로 복귀", "${s.returns}회")
        pair("평균 복귀 시간", s.average?.let(::formatDuration) ?: "—")
        pair("최장 LTE·NSA 지속 시간", if (s.longestLow > 0) formatDuration(s.longestLow) else "—")
        recovery.divider(16)
        pair("앱 재연결 시도", "자동 ${s.auto}회  ·  수동 ${s.manual}회")
        pair("데이터 재연결 / 무선 재시작", "${s.auto + s.manual - s.radioAttempts - s.flightAttempts}회 / ${s.radioAttempts}회")
        if (s.flightAttempts > 0) pair("앱 비행기 모드 시도", "${s.flightAttempts}회")
        recovery.divider(16)
        pair("자연 복귀 추정", "${s.unassisted}회")
        pair("데이터 재연결 후 90초 내 SA", "${s.recovered}회")
        pair("무선 재시작 후 90초 내 SA", "${s.afterRadio}회")
        if (s.interrupted > 0) pair("비행기 모드로 확인 중단", "${s.interrupted}회")
        pair("비행기 모드 해제 후 90초 내 SA", "${s.afterAirplane}회")
        if (s.peerAlerts > 0) pair("보조 SIM·회선 구성 확인 필요", "${s.peerAlerts}회")
        if (s.failed + s.stayed + s.unverified > 0) {
            recovery.label("실행 실패 ${s.failed}회  ·  미복귀 ${s.stayed}회  ·  확인 불가 ${s.unverified}회", 13, muted, top = 10)
        }
        recovery.label("자연 복귀는 SA 이탈 후 앱 재연결이나 데이터 꺼짐, 비행기 모드가 기록되지 않은 경우예요. 1.2.0부터 집계해요. 조작 뒤 SA가 보여도 이동이나 자연 복귀의 영향일 수 있어요.", 13, muted, top = 14)
        radioTimingCard(right, s)
        if (s.recent.isNotEmpty()) history(right, s.recent, "최근 기록", HISTORY_PREVIEW)
    }
}

internal fun MainActivity.radioTimingCard(parent: LinearLayout, stats: Stats) {
    val record = stats.latestRadio ?: return
    val timing = record.event.radioTiming ?: return
    val card = parent.card()
    val stamp = SimpleDateFormat("M/d HH:mm:ss", Locale.KOREA).format(Date(record.at))
    card.label("무선 재시작 시간", 18, ink, 700)
    card.label("최근 측정  ·  ${record.line.label}  ·  $stamp", 13, muted, top = 5)
    val summary = card.put(row(), top = 14)
    summary.put(text("연결 복구까지", 14, muted, 600), weight = 1f)
    summary.put(text(radioSeconds(timing.totalMs), 23, accent, 750))
    val bar = card.put(row(), top = 8, h = 11.dp)
    bar.background = shape(faint, 7)
    bar.clipToOutline = true
    fun part(color: Int, title: String, ms: Long) {
        if (ms > 0) bar.put(View(this).apply { setBackgroundColor(color) }, weight = ms.toFloat(), h = -1)
        val line = card.put(row(), top = 10)
        line.dot(color)
        line.put(text(title, 14, ink), left = 8, weight = 1f)
        line.put(text(radioSeconds(ms), 14, ink, 650))
    }
    part(markColor(Mode.LTE), "요청 → 무선 전원 꺼짐", timing.offMs)
    part(markColor(Mode.SA), "꺼짐 → 데이터 연결", timing.reconnectMs)
    val gap = card.put(col(), top = 14).apply {
        background = shape(soft, 14)
        pad(13, 10)
    }
    gap.label(timing.gapLabel, 15, accent, 700)
    stats.meanRadioGap?.let { mean ->
        gap.label("선택 기간 평균 ${radioSeconds(mean)}  ·  ${stats.gapCount}회 측정", 13, muted, top = 3)
    }
    card.label("지연 진단", 16, ink, 700, top = 16)
    card.label(timing.diagnosis, 14, accent, 650, top = 5)
    timing.breakdown.forEach { (phase, ms) ->
        val row = card.put(row(), top = 8)
        row.put(text(phase, 13, muted), weight = 1f)
        row.put(text(radioSeconds(ms), 14, ink, 650), left = 5)
    }
    timing.peers.forEach { card.label(it.label, 13, ink, 620, top = 8) }
    if (stats.timedRestarts > 1) {
        val tally = card.put(row(), top = 11)
        tally.put(text("선택 기간  ·  꺼짐까지 9~11초", 13, muted, 550), weight = 1f)
        tally.put(text("${stats.timedRestarts}회 중 ${stats.tenSecondRestarts}회", 14, accent, 680), left = 5)
    }
    card.label(timing.explanation, 13, muted, top = 8)
    card.label("연결 공백은 끊김과 복구 알림을 모두 받았을 때만 계산해요. VPN과 앱의 인터넷은 더 늦게 돌아올 수 있어요.", 13, muted, top = 9)
}

private fun MainActivity.dailyChart(left: LinearLayout, s: Stats) {
    val card = left.card()
    val fmt = SimpleDateFormat("M/d", Locale.KOREA)
    val full = SimpleDateFormat("M월 d일 (E)", Locale.KOREA)
    fun showDay(start: Long) {
        val amounts = s.daily.getValue(start)
        val total = amounts.values.sum()
        val summary = if (total == 0L) "이날 측정한 연결 시간이 없어요." else
            buildString {
                append("측정 시간  ${formatDuration(total)}\n")
                groups(amounts).forEach { group ->
                    val duration = group.duration(amounts)
                    append("\n${group.title}    ${formatDuration(duration)}  ·  ${percent(duration, total)}")
                }
                s.dailyBands[start]?.let { bands ->
                    append("\n\n밴드별 관측 시간")
                    bands.entries.sortedByDescending { it.value }.forEach { (key, duration) ->
                        append("\n$key    ${formatDuration(duration)}")
                    }
                }
            }
        AlertDialog.Builder(this).setTitle(full.format(Date(start)))
            .setMessage(summary).setPositiveButton("닫기", null).show()
    }
    val header = card.put(row())
    header.put(text("날짜별 연결 비율", 17, ink, 700), weight = 1f)
    val pick = header.put(row())
    pick.pad(4, 8)
    pick.put(text("날짜 선택", 14, accent, 650))
    pick.icon(Glyph.DOWN, accent, 16, 3)
    pick.tap {
        val recorded = s.daily.filterValues { it.isNotEmpty() }.keys.toList().asReversed()
        AlertDialog.Builder(this).setTitle("기록이 있는 날짜")
            .setItems(recorded.map { full.format(Date(it)) }.toTypedArray()) { _, i -> showDay(recorded[i]) }
            .setNegativeButton("취소", null).show()
    }
    val chart = card.put(row(), top = 12, h = 98.dp)
    s.daily.entries.forEachIndexed { index, (start, amounts) ->
        val total = amounts.values.sum()
        val column = chart.put(col(), left = if (index == 0) 0 else if (days == 7) 7 else 2,
            weight = 1f, h = -1)
        column.tap(faint, 6) { showDay(start) }
        column.clipToOutline = true
        val shown = groups(amounts)
        column.contentDescription = fmt.format(Date(start)) + if (total == 0L) " 기록 없음" else
            shown.joinToString(prefix = " ") { "${it.title} ${percent(it.duration(amounts), total)}" }
        for (group in shown.asReversed()) {
            val amount = group.duration(amounts)
            if (amount == 0L) continue
            column.put(View(this).apply { setBackgroundColor(markColor(group.colorMode)) },
                weight = amount.toFloat() / total, w = -1, h = 0)
        }
    }
    val dates = card.put(row(), top = 8)
    dates.put(text(fmt.format(Date(s.daily.keys.first())), 12, muted), weight = 1f)
    dates.put(text("오늘", 12, muted))
    card.label("회색 막대는 측정 기록이 없는 날입니다.", 13, muted, top = 10)
}

private fun MainActivity.bandStats(left: LinearLayout, s: Stats) {
    val card = left.card()
    val head = card.put(row())
    head.put(text("주파수 밴드", 18, ink, 700), weight = 1f)
    head.put(text("변경 ${s.bandChanges}회", 14, accent, 650))
    if (s.bandCovered > 0) {
        card.label("확인 ${formatDuration(s.bandCovered)}  ·  미확인 ${formatDuration(s.bandEligible - s.bandCovered)}",
            13, muted, top = 9)
        s.bandTimes.entries.sortedByDescending { it.value }.forEach { (band, time) ->
            val bandRow = card.put(row(), top = 14)
            val color = markColor(if (band.startsWith("n")) Mode.SA else Mode.LTE)
            bandRow.dot(color)
            bandRow.put(text(band, 15, ink, 650), left = 8, weight = 1f)
            bandRow.put(text(formatDuration(time), 14, muted))
            val bar = card.put(row(), top = 6, h = 6.dp)
            bar.background = shape(faint, 6)
            bar.clipToOutline = true
            bar.weightSum = 1f
            bar.put(View(this).apply { setBackgroundColor(color) }, weight = time.toFloat() / s.bandCovered, h = -1)
        }
        card.label("B는 LTE, n은 5G예요. 동시에 보고된 밴드는 각각 집계해요. /는 한 셀에서 보고한 여러 밴드 번호입니다.", 13, muted, top = 13)
    } else {
        card.label(if (!prefs.bands) "밴드 변화를 기록하려면 설정에서 켜 주세요."
            else "선택한 기간에 확인된 밴드가 없어요. 기기나 통신망이 번호를 제공하지 않을 수 있어요.", 14, muted, top = 12)
    }
    if (!prefs.bands || !live.bandSession) card.put(action("밴드 기록 설정", Glyph.SETTINGS) { go(2) }, top = 13)
    if (s.bandHistory.isNotEmpty()) card.put(action("밴드 변경 이력", Glyph.CLOCK) {
        showHistory("최근 밴드 변경", s.bandHistory)
    }, top = 14)
}

fun MainActivity.history(parent: LinearLayout, records: List<Record>, title: String, preview: Int = records.size) {
    val card = parent.card()
    val heading = card.put(row())
    heading.put(text(title, 17, ink, 700), weight = 1f)
    if (records.size > preview) {
        val more = heading.put(row())
        more.pad(4, 8)
        more.put(text("더 보기", 14, accent, 650))
        more.icon(Glyph.NEXT, accent, 16, 3)
        more.tap { showHistory(title, records) }
    }
    historyRows(card, records.take(preview), days > 1 && title != "최근 변화")
}

private fun MainActivity.historyRows(card: LinearLayout, records: List<Record>, withDate: Boolean) {
    val fmt = SimpleDateFormat(if (withDate) "M/d HH:mm:ss" else "HH:mm:ss", Locale.KOREA)
    records.forEachIndexed { i, item ->
        if (i > 0) card.divider(13)
        val r = card.put(row(), top = 14)
        r.dot(markColor(item.event.mode.statsColorMode), 8)
        val block = r.put(col(), left = 10, weight = 1f)
        block.label(item.event.description(), 14, ink, 600)
        val sim = if (item.event.type == EventType.BAND_CHANGE)
            "${item.event.mode.statsLabel} · ${item.line.label}" else item.line.label
        block.label(sim, 12, muted, top = 3).single()
        item.event.radioTiming?.let {
            block.label(it.gapLabel, 13, accent, 650, top = 6)
            block.label(it.summary, 12, muted, top = 2)
            block.label("지연 진단 보기  ›", 13, accent, 650, top = 6)
            r.tap {
                val message = listOf(item.line.label + "  ·  " + fmt.format(Date(item.at)), it.summary,
                    it.gapLabel, "", it.diagnosis) + it.breakdown.map { (label, ms) -> "$label  ${radioSeconds(ms)}" } +
                    it.peers.map { peer -> peer.label } + listOf("", it.explanation)
                AlertDialog.Builder(this).setTitle("무선 재시작 지연 진단").setMessage(message.joinToString("\n"))
                    .setPositiveButton("닫기", null).show()
            }
        }
        r.put(text(fmt.format(Date(item.at)), 12, muted), left = 5)
        if (item.located) {
            r.icon(Glyph.PIN, accent, 17, 5).contentDescription = "밴드 변경 위치"
            r.tap { mapForBand(item) }
        }
    }
}

private fun MainActivity.showHistory(title: String, records: List<Record>) {
    showPages(title, records.historyPages()) { list, page -> historyRows(list, page, withDate = true) }
}

fun <T> MainActivity.showPages(title: String, pages: List<List<T>>,
                               fill: (LinearLayout, List<T>) -> Unit) {
    if (pages.isEmpty()) return
    val list = col().apply { pad(22, 10) }
    val scroll = ScrollView(this).apply { addView(list) }
    val builder = AlertDialog.Builder(this)
        .setTitle(title)
        .setView(scroll)
        .setPositiveButton("닫기", null)
    if (pages.size > 1) builder.setNeutralButton("이전", null).setNegativeButton("다음", null)
    val dialog = builder.show()
    var page = 0
    fun display(index: Int) {
        if (index !in pages.indices) return
        page = index
        list.removeAllViews()
        fill(list, pages[index])
        scroll.scrollTo(0, 0)
        if (pages.size > 1) {
            dialog.setTitle("$title  ·  ${page + 1} / ${pages.size}")
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = page > 0
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = page < pages.lastIndex
        }
    }
    if (pages.size > 1) {
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { display(page - 1) }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { display(page + 1) }
    }
    display(0)
}
