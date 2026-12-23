package kr.sacheck.android

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ScrollView

fun MainActivity.editLimit(setting: AutoLimit) {
    val interval = setting == AutoLimit.INTERVAL
    val title = if (interval) "자동 재연결 간격" else "하루 최대 횟수"
    val unit = if (interval) "분" else "회"
    val presets = if (interval) listOf(1, 5, 15, 30) else listOf(1, 3, 5, 10)
    val current = prefs.autoLimit(setting)
    val panel = col().apply { pad(22, 12) }
    val help = if (interval) {
        "수동 포함 마지막 시도부터 다음 15초 예고까지의 최소 시간이에요. 1분으로 설정해도 진행 중인 90초 관측을 마쳐야 해요. 같은 시도의 2단계는 간격을 적용하지 않아요."
    } else {
        "모든 SIM의 자동 시도를 합산해 자정에 초기화해요. 단계별 재연결은 각 단계가 1회예요. 수동 시도는 제외해요."
    }
    panel.label(help, 14, muted)
    if (!interval) panel.label(prefs.limit().usage, 14, accent, 600, 8)
    val field = panel.put(row(), top = 12)
    val input = field.put(EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        imeOptions = EditorInfo.IME_ACTION_DONE
        setSingleLine()
        setSelectAllOnFocus(true)
        gravity = Gravity.CENTER
        textSize = 23f
        setTextColor(ink)
        setText(getString(R.string.limit_value, current))
        contentDescription = "$title ($unit)"
    }, weight = 1f)
    field.put(text(unit, 18, ink, 600), left = 10)
    val range = "${AutoLimit.range.first}~${AutoLimit.range.last}$unit"
    panel.label("$range 직접 입력 · 기본값 ${setting.defaultValue}$unit", 13, muted, top = 5)
    val choices = panel.put(row(), top = 12)
    presets.forEachIndexed { i, value ->
        val label = text("$value$unit", 14, accent, 650).apply {
            gravity = Gravity.CENTER
            minimumHeight = 48.dp
            tap(soft, 12) {
                input.setText(getString(R.string.limit_value, value))
                input.setSelection(input.length())
                input.error = null
            }
        }
        choices.put(label, left = if (i == 0) 0 else 6, weight = 1f)
    }
    panel.label(if (prefs.repeatEnabled(prefs.autoId)) "반복이 켜져 있어요. 간격이 짧거나 한도가 높으면 통신이 자주 끊길 수 있어요."
        else "같은 이탈에서 다시 시도하려면 자동 재연결을 켠 뒤 ‘SA 복귀까지 반복’을 허용하세요.",
        13, muted, top = 14)
    val dialog = AlertDialog.Builder(this).setTitle(title)
        .setView(ScrollView(this).apply { addView(panel) })
        .setNegativeButton("취소", null)
        .setPositiveButton("저장", null)
        .show()
    fun save() {
        val value = AutoLimit.parse(input.text.toString())
        if (value == null) {
            input.requestFocus()
            input.error = "$range 사이의 정수를 입력하세요."
            return
        }
        dialog.dismiss()
        if (value == prefs.autoLimit(setting)) return
        prefs.setAutoLimit(setting, value)
        changed()
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
    input.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) { save(); true } else false
    }
}
