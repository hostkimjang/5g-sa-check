package kr.sacheck.android

import android.widget.LinearLayout
import java.math.BigDecimal

internal fun MapActivity.stationPanel(
    details: LinearLayout, visit: Observation, area: Candidate?, layer: StationLayer, i: Int,
    choose: (Int) -> Unit, zoom: () -> Unit, menu: () -> Unit, openWeb: () -> Unit
): String {
    val sites = layer.nearby
    val selected = sites.getOrNull(i)
    val service = when (visit.signal.mode) {
        Mode.NSA -> "NSA의 LTE 주 셀"
        Mode.LTE -> "LTE 주 셀"
        Mode.SA -> "5G 주 셀"
        else -> "망 미확인"
    }
    val caption = listOfNotNull(visit.line.label, service, visit.signal.cellLabel?.let { "셀 $it" })
        .joinToString("  ·  ")
    details.label(caption, 13, muted, 550)
    val title = when {
        visit.signal.siteMask == 0 -> "이 기록은 망을 확인할 수 없어요"
        selected == null -> "주변에 비교할 자료가 없어요"
        else -> "${i+1}  ·  ${selected.evidence}"
    }
    val head = details.put(row(), top = 7)
    head.put(text(title, 18, ink, 720), weight = 1f)
    if (selected != null) {
        head.put(text("${i+1} / ${sites.size}", 13, accent, 650))
        val entry = selected.station
        val card = details.put(col(), top = 10).apply { pad(12, 10); background = shape(pageColor, 14) }
        card.label("${entry.name}  ·  ${entry.service}", 15, ink, 650)
        val range = listOfNotNull("관측점에서 ${selected.distance}m",
            selected.centerDistance?.let { "추정 중심에서 ${it}m" }).joinToString("  ·  ")
        card.label(range, 13, accent, 600, 4)
        val op = if (selected.sameOperator) "${entry.operator.title} 표기 일치" else entry.operator.title
        val hz = entry.frequencyHz.takeIf { it > 0L }?.let {
            "${BigDecimal.valueOf(it, 6).stripTrailingZeros().toPlainString()} MHz" +
                if (selected.sameFrequency) " 일치" else ""
        }
        card.label(listOfNotNull(entry.source.title, op, hz).joinToString("  ·  "), 13, muted, top = 4)
        card.label(entry.coordinate, 12, muted, top = 4)
        val controls = details.put(row(), top = 10)
        fun option(name: String, enabled: Boolean = true, run: () -> Unit) {
            controls.put(action(name, color = if (enabled) soft else faint, tint = if (enabled) accent else muted,
                onTap = run).apply { isEnabled = enabled }, left = if (controls.childCount == 0) 0 else 5, weight = 1f)
        }
        option("이전", i > 0) { choose(i - 1) }
        option("확대", run = zoom)
        option("다음", i + 1 < sites.size) { choose(i + 1) }
    }
    val anchor = if (area == null) "관측점" else "관측점 또는 추정 중심"
    val explanation = when {
        selected == null -> "$anchor 기준 2km 안에 조건이 맞는 좌표가 없어요. 자료가 없는 지역에도 기지국은 있을 수 있어요."
        selected.sameCode -> "파일의 통신망과 셀 ID가 기록과 맞아요. 파일의 위치 정확도와 기준일은 별도로 확인하세요."
        area == null -> "추정 범위가 없어 근처의 같은 망 좌표를 보여 줘요. 가까워도 접속 기지국과 다를 수 있어요."
        area.provisional -> "주황색 점선은 반경 약 ${area.radius}m의 넓은 신호 후보예요. 원 안에서도 접속한 무선국을 특정할 수 없어요."
        area.sectors > 1 -> "파란 점선은 셀 ${area.sectors}개의 신호로 추정한 반경 약 ${area.radius}m예요. 같은 기지국인지는 확인할 수 없어요."
        else -> "점선은 ${if (area.powerOnly) "신호 세기" else "TA"}로 추정한 반경 약 ${area.radius}m예요. 원 안의 무선국도 실제 연결과 다를 수 있어요."
    }
    details.label(explanation, 13, muted, top = 10)
    details.put(action("무선국 자료 관리", Glyph.PIN, onTap = menu), top = 11)
    details.label("지도에서 길게 눌러 직접 표시하거나, CSV와 전파누리 조회 결과를 추가할 수 있어요.", 13, muted, top = 7)
    if (selected != null) {
        details.label("$anchor 2km 안의 ${layer.total}곳 중 ${sites.size}곳을 표시해요. 셀 코드, 추정 범위, 주파수, 통신사 표기, 거리 순으로 비교해요.", 13, muted, top = 8)
    }
    details.divider()
    details.label("한국방송통신전파진흥원 · 2024년 8월", 13, ink, 600, 12)
    details.label("기본 자료는 국립·도립·군립공원의 4G·5G 좌표 4,797곳이에요. 통신사와 셀 ID가 없어 위치만 비교할 수 있어요.", 13, muted, top = 5)
    details.setting("전파누리 무선국 지도 열기 ↗", "외부 브라우저에서 직접 검색해요.", onTap = openWeb)
    return "$caption. $title. $explanation"
}
