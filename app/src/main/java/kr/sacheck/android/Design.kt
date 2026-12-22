package kr.sacheck.android

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

private fun rgb(hex: String) = Color.parseColor("#$hex")

enum class Glyph { SIGNAL, BARS, SETTINGS, ARROW, NEXT, DOWN, REFRESH, SLIDERS, CLOCK, CHECK, PIN }

class Icon @JvmOverloads constructor(context: Context, private val kind: Glyph = Glyph.SIGNAL, tint: Int = Color.BLACK) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        strokeWidth = 1.9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }
    override fun onDraw(c: Canvas) {
        c.scale(width / 24f, height / 24f)
        fun line(x: Int, y: Int, a: Int, b: Int) = c.drawLine(x.toFloat(), y.toFloat(), a.toFloat(), b.toFloat(), p)
        when (kind) {
            Glyph.SIGNAL -> {
                p.strokeWidth = 2.5f
                c.drawCircle(4.5f, 12f, 1f, p)
                for (d in listOf(6f, 11f, 16f)) {
                    c.drawArc(4.5f-d, 12f-d, 4.5f+d, 12f+d, -39f, 78f, false, p)
                }
            }
            Glyph.BARS -> {
                p.strokeWidth = 3.5f
                line(5, 20, 5, 12); line(12, 20, 12, 4); line(19, 20, 19, 9)
            }
            Glyph.SETTINGS -> {
                c.drawCircle(12f,12f,3.4f,p)
                c.drawCircle(12f,12f,8f,p)
                p.strokeWidth = 3f
                repeat(8) { c.rotate(45f,12f,12f); line(12, 2, 12, 4) }
            }
            Glyph.ARROW -> { line(3,12,20,12); line(14,6,20,12); line(14,18,20,12) }
            Glyph.NEXT -> { line(9,6,15,12); line(9,18,15,12) }
            Glyph.DOWN -> { line(6,9,12,15); line(18,9,12,15) }
            Glyph.REFRESH -> {
                c.drawArc(3f,3f,21f,21f,35f,276f,false,p)
                line(19,2,19,7); line(14,7,19,7)
            }
            Glyph.SLIDERS -> {
                line(3,7,6,7); line(12,7,21,7); c.drawCircle(9f,7f,2.5f,p)
                line(3,17,12,17); line(18,17,21,17); c.drawCircle(15f,17f,2.5f,p)
            }
            Glyph.CLOCK -> {
                c.drawCircle(12f,12f,9f,p)
                line(12,7,12,12); line(12,12,15,14)
            }
            Glyph.CHECK -> { line(4,12,10,18); line(10,18,21,6) }
            Glyph.PIN -> {
                c.drawArc(4f, 2f, 20f, 18f, 143f, 254f, false, p)
                line(6, 15, 12, 22); line(18, 15, 12, 22)
                c.drawCircle(12f, 10f, 3f, p)
            }
        }
    }
}

/** A quiet radio-wave graphic behind the mode. No polling or continuous animation. */
class RadioArt @JvmOverloads constructor(context: Context, tint: Int = Color.CYAN) : FrameLayout(context) {
    // Let the labels define the height, even in a short column on an unfolded device.
    init { setWillNotDraw(false) }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint }
    private val d = resources.displayMetrics.density
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), rgb("10242F"), rgb("153E43"), Shader.TileMode.CLAMP)
    }
    override fun onDraw(c: Canvas) {
        c.drawRect(0f,0f,width.toFloat(),height.toFloat(),p)
        val x = width - 54 * d
        val y = height * .46f
        wave.style = Paint.Style.STROKE
        repeat(9) { i ->
            wave.alpha = (96 - 10*i).coerceAtLeast(10)
            wave.strokeWidth = if (i == 0) 1.7f * d else d
            val radius = (16 + i*16) * d
            c.drawCircle(x, y, radius, wave)
        }
        wave.style = Paint.Style.FILL
        wave.alpha = 36
        c.drawCircle(x, y, 16*d, wave)
        wave.alpha = 255
        c.drawCircle(x, y, 6*d, wave)
        c.drawCircle(x - 38.4f*d, y - 28.8f*d, 2.4f*d, wave)
        c.drawCircle(x + 22.4f*d, y + 76.8f*d, 2.4f*d, wave)
    }
}

abstract class Screen : Activity() {
    val Int.dp get() = (this * resources.displayMetrics.density).roundToInt()
    val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    protected var contentWidthDp = 0
    val widthDp get() = contentWidthDp.takeIf { it > 0 } ?: resources.configuration.screenWidthDp
    val wide get() = widthDp >= 680
    val compact get() = widthDp < 365
    val pad get() = if (compact) 16 else 20
    val pageColor get() = rgb(if (dark) "10191D" else "F3F6F7")
    val surface get() = rgb(if (dark) "1C292F" else "FFFFFF")
    val ink get() = rgb(if (dark) "F3F7FA" else "12242E")
    val muted get() = rgb(if (dark) "B5C5CA" else "576C76")
    val faint get() = rgb(if (dark) "304047" else "E5ECEF")
    val accent get() = rgb(if (dark) "64E0C1" else "007568")
    val soft get() = rgb(if (dark) "163D39" else "DFF6F0")
    val alertColor get() = rgb(if (dark) "FFD184" else "975411")
    val danger get() = rgb(if (dark) "FFA59C" else "B83737")
    val mint = rgb("70F2CC")
    val heroInk = rgb("BFD3D8")
    val navy = rgb("0D3136")
    fun markColor(mode: Mode, bright: Boolean = dark): Int = when (mode) {
        Mode.SA -> if (bright) mint else rgb("0A9A82")
        Mode.NSA -> rgb(if (bright) "B3B9FF" else "7474E4")
        Mode.LTE -> rgb(if (bright) "FFD293" else "EEA53A")
        else -> rgb(if (bright) "B7C9D0" else "92A5B0")
    }
    fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius.dp.toFloat()
    }
    fun View.tap(color: Int = Color.TRANSPARENT, radius: Int = 14, onTap: () -> Unit) {
        background = RippleDrawable(ColorStateList.valueOf(0x22449290), shape(color, radius), shape(Color.WHITE, radius))
        isFocusable = true
        setOnClickListener { onTap() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }
    fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun View.pad(x: Int, y: Int = x) = setPadding(x.dp, y.dp, x.dp, y.dp)
    fun <T : View> LinearLayout.put(view: T, top: Int = 0, left: Int = 0, weight: Float = 0f,
                                    w: Int = if (weight > 0f) 0 else if (orientation == LinearLayout.VERTICAL) MATCH_PARENT else WRAP_CONTENT,
                                    h: Int = WRAP_CONTENT): T {
        addView(view, LinearLayout.LayoutParams(w,h,weight).apply {
            topMargin = top.dp
            marginStart = left.dp
        })
        return view
    }
    fun text(s: String, size: Int = 15, tint: Int = ink, weight: Int = 400) = TextView(this).apply {
        text = s
        textSize = size.toFloat()
        setTextColor(tint)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        includeFontPadding = false
        setLineSpacing(1.5f.dpFloat(), 1.04f)
        if (size > 18) letterSpacing = -.03f
    }
    private fun Float.dpFloat() = this * resources.displayMetrics.density
    fun TextView.single(): TextView = apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
    fun LinearLayout.label(s: String, size: Int = 15, tint: Int = ink, weight: Int = 400, top: Int = 0) =
        put(text(s, size, tint, weight), top = top)
    fun LinearLayout.icon(kind: Glyph, color: Int, size: Int = 20, left: Int = 0) =
        put(Icon(this@Screen, kind, color), left = left, w = size.dp, h = size.dp)
    fun LinearLayout.dot(color: Int, size: Int = 9, left: Int = 0) =
        put(View(this@Screen).apply { background = shape(color, 30) }, left = left, w = size.dp, h = size.dp)
    fun LinearLayout.card(top: Int = 14, padding: Int = pad) = put(col().apply {
        background = shape(surface, 23)
        pad(padding)
    }, top)
    fun LinearLayout.divider(margin: Int = 12) {
        put(View(this@Screen).apply { setBackgroundColor(faint) }, top = margin, h = 1.dp)
    }

    fun action(label: String, glyph: Glyph? = null, color: Int = soft, tint: Int = accent,
               onTap: () -> Unit): LinearLayout = row().apply {
        gravity = Gravity.CENTER
        minimumHeight = 50.dp
        pad(8, 10)
        if (glyph != null) icon(glyph, tint, 18)
        put(text(label, 15, tint, 650).apply { gravity = Gravity.CENTER }, left = if (glyph == null) 0 else 7)
        tap(color, 16, onTap)
    }
    fun LinearLayout.setting(title: String, detail: String = "", flag: Boolean? = null,
                             value: String? = null, tint: Int = ink, onTap: () -> Unit) {
        val r = put(row())
        r.minimumHeight = 58.dp
        r.pad(0, 13)
        val labels = r.put(col(), weight = 1f)
        labels.label(title, 16, tint, 600)
        if (detail.isNotBlank()) labels.label(detail, 13, muted, top = 5)
        if (flag != null) {
            val toggle = Switch(this@Screen).apply {
                isChecked = flag
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            r.put(toggle, left = 12)
            r.stateDescription = if (flag) "켜짐" else "꺼짐"
        } else {
            if (value != null) r.put(text(value, 14, accent, 650), left = 10)
            r.icon(Glyph.NEXT, muted, 17, 6)
        }
        r.tap(onTap = onTap)
    }
}
