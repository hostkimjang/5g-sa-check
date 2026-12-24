package kr.sacheck.android

import android.app.AlertDialog
import android.text.format.DateFormat
import android.widget.ScrollView

/** Each line links to the newest visible observation for its full serving cell key. */
internal fun surveyTargets(visits: List<Observation>): List<Int> {
    val seen = hashSetOf<SurveyKey>()
    return visits.indices.filter { i ->
        val v = visits[i]
        val key = SurveyKey.from(v.line, v.signal)
        key != null && v.point != null && seen.add(key)
    }
}

private data class Preview(val index: Int, val candidate: Candidate?, val points: Int, val timing: Int)

/** Issue one journal read at a time so monitoring writes can interleave.
 * Keep just the counts and result, never a whole day's raw measurements. */
internal class SurveyPicker(private val screen: MapActivity) {
    private var current: AlertDialog? = null
    fun close() {
        current?.dismiss()
        current = null
    }

    fun show(visits: List<Observation>, end: Long, select: (Int) -> Unit) {
        close()
        val targets = surveyTargets(visits)
        val rows = mutableListOf<Preview>()
        val pending = AlertDialog.Builder(screen).setTitle("셀별 측정 결과").setMessage("측정값을 비교하고 있어요.")
            .setNegativeButton("취소", null).show()
        current = pending
        fun next(n: Int) {
            if (screen.isFinishing || screen.isDestroyed || !pending.isShowing) return
            if (n == targets.size) {
                pending.dismiss()
                render(rows, visits, select)
                return
            }
            pending.setMessage("주 셀과 채널 ${n + 1} / ${targets.size}개 확인 중")
            val i = targets[n]
            Journal.get(screen).surveyAt(visits[i], end) { result ->
                if (result != null) rows.add(Preview(i, result.candidate, result.samples.size, result.withTa))
                next(n + 1)
            }
        }
        next(0)
    }

    private fun render(rows: List<Preview>, visits: List<Observation>, select: (Int) -> Unit) = with(screen) {
        val sorted = rows.sortedWith(compareBy<Preview> {
            when (it.candidate?.powerOnly) { false -> 0; true -> 1; null -> 2 }
        }.thenByDescending { it.points })
        val count = rows.count { it.candidate != null }
        val body = col().apply { pad(22, 8) }
        body.label("현재 지도 기록 ${visits.size}건  ·  주 셀·채널 ${rows.size}개", 13, muted, 600)
        body.label(if (count == 0) "아직 원을 그릴 수 있는 셀이 없어요. 측정 지점이 많은 순서로 확인해 보세요."
            else "TA로 추정한 셀, 신호 세기로 추정한 셀, 측정 중인 셀 순서예요.", 13, muted, top = 5)
        if (sorted.isEmpty()) body.label("셀 코드와 채널을 확인할 수 있는 위치 기록이 필요해요.", 14, ink, top = 12)
        val dialog = AlertDialog.Builder(screen).setTitle("기지국 후보 범위 ${count}개")
            .setView(ScrollView(screen).apply { addView(body) }).setNegativeButton("닫기", null).create()
        for (entry in sorted) {
            val v = visits[entry.index]
            val label = entry.candidate?.let { "${it.label} · 약 ${it.radius}m" } ?: "추정 대기"
            val time = DateFormat.format("HH:mm", v.at)
            val detail = "$time  ·  ${v.line.label}  ·  ${v.signal.channelLabel}\n셀 ${v.signal.cellLabel}  ·  측정 ${entry.points}곳  ·  TA ${entry.timing}곳"
            body.divider(4)
            body.setting("${v.signal.bands}  ·  $label", detail, tint = when {
                entry.candidate == null -> ink
                entry.candidate.sectors > 1 -> if (dark) android.graphics.Color.rgb(137, 185, 255) else android.graphics.Color.rgb(41, 87, 168)
                entry.candidate.powerOnly -> alertColor
                else -> if (dark) markColor(Mode.NSA) else android.graphics.Color.rgb(82, 64, 183)
            }) {
                dialog.dismiss()
                select(entry.index)
            }
        }
        current = dialog
        dialog.show()
    }
}
