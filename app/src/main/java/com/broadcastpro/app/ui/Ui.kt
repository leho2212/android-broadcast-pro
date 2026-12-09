package com.broadcastpro.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

/** Paleta inspirada en consolas de producción: fondo casi negro, acentos de tally. */
object Palette {
    val BG = Color.parseColor("#0B0D10")
    val PANEL = Color.parseColor("#151922")
    val PANEL_2 = Color.parseColor("#1C2230")
    val BORDER = Color.parseColor("#2A3242")
    val TEXT = Color.parseColor("#ECEFF1")
    val MUTED = Color.parseColor("#8A94A6")
    val LIVE = Color.parseColor("#E53935")
    val CONNECTED = Color.parseColor("#43A047")
    val WARN = Color.parseColor("#FFB300")
    val ERROR = Color.parseColor("#FF5252")
    val ACCENT = Color.parseColor("#29B6F6")
    val OFF = Color.parseColor("#2B313C")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = Palette.BORDER) = GradientDrawable().apply {
    setColor(color); cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

fun Context.label(text: String, size: Float = 13f, color: Int = Palette.TEXT, bold: Boolean = false) = TextView(this).apply {
    this.text = text; textSize = size; setTextColor(color)
    if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
}

fun Context.sectionTitle(text: String) = label(text.uppercase(), 11f, Palette.MUTED, true).apply {
    letterSpacing = 0.12f
    setPadding(0, dp(10), 0, dp(4))
}

fun Context.consoleButton(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
    this.text = text
    setTextColor(Color.WHITE)
    textSize = 13f
    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    isAllCaps = true
    background = rounded(color, dp(6).toFloat())
    setPadding(dp(10), dp(8), dp(10), dp(8))
    setOnClickListener { onClick() }
}

fun Context.panel(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Palette.PANEL, dp(8).toFloat(), 1)
    setPadding(dp(10), dp(6), dp(10), dp(10))
}

fun <T> Context.spinner(items: List<T>, selected: Int, labelOf: (T) -> String, onSelect: (Int) -> Unit): Spinner {
    val sp = Spinner(this, Spinner.MODE_DROPDOWN)
    val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items.map(labelOf)) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) =
            (super.getView(position, convertView, parent) as TextView).apply { setTextColor(Palette.TEXT); textSize = 13f }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup) =
            (super.getDropDownView(position, convertView, parent) as TextView).apply {
                setTextColor(Palette.TEXT); setBackgroundColor(Palette.PANEL_2); setPadding(dp(12), dp(10), dp(12), dp(10))
            }
    }
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    sp.adapter = adapter
    sp.background = rounded(Palette.PANEL_2, dp(6).toFloat(), 1)
    sp.setPopupBackgroundDrawable(rounded(Palette.PANEL_2, dp(6).toFloat()))
    if (selected in items.indices) sp.setSelection(selected, false)
    sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        var first = true
        override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { if (first) { first = false; if (pos == selected) return }; onSelect(pos) }
        override fun onNothingSelected(p: AdapterView<*>?) {}
    }
    return sp
}

fun Context.field(value: String, numeric: Boolean = false, password: Boolean = false) = EditText(this).apply {
    setText(value)
    setTextColor(Palette.TEXT); setHintTextColor(Palette.MUTED); textSize = 14f
    background = rounded(Palette.PANEL_2, dp(6).toFloat(), 1)
    setPadding(dp(10), dp(8), dp(10), dp(8))
    isSingleLine = true
    inputType = when {
        password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        numeric -> InputType.TYPE_CLASS_NUMBER
        else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
}

fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, top: Int = 0) =
    LinearLayout.LayoutParams(w, h, weight).apply { topMargin = top }

/** Indicador de tally (LIVE / CONNECTED / DISCONNECTED / ERROR). */
class TallyLamp(ctx: Context, caption: String, private val onColor: Int) : TextView(ctx) {
    init {
        text = caption; textSize = 11f; gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPadding(ctx.dp(6), ctx.dp(4), ctx.dp(6), ctx.dp(4))
        set(false)
    }
    fun set(on: Boolean) {
        background = rounded(if (on) onColor else Palette.OFF, context.dp(4).toFloat())
        setTextColor(if (on) Color.WHITE else Palette.MUTED)
    }
}

/** Vúmetro horizontal con pico y RMS en dBFS (-60 a 0). */
class AudioMeterView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var peak = -90f; private var rms = -90f; private var hold = -90f; private var holdAt = 0L
    var muted = false

    fun setLevels(peakDb: Float, rmsDb: Float) {
        peak = peakDb; rms = rmsDb
        val now = System.currentTimeMillis()
        if (peakDb > hold || now - holdAt > 1500) { hold = peakDb; holdAt = now }
        invalidate()
    }

    private fun x(db: Float) = ((db.coerceIn(-60f, 0f) + 60f) / 60f) * width

    override fun onDraw(c: Canvas) {
        p.color = Palette.OFF
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
        val segs = 40
        val segW = width / segs.toFloat()
        val rx = x(rms); val px = x(peak)
        for (i in 0 until segs) {
            val left = i * segW
            val db = -60f + 60f * i / segs
            val base = when { db > -6 -> Palette.LIVE; db > -18 -> Palette.WARN; else -> Palette.CONNECTED }
            p.color = when {
                muted -> Palette.OFF
                left < rx -> base
                left < px -> (base and 0x00FFFFFF) or 0x80000000.toInt()
                else -> Palette.PANEL_2
            }
            c.drawRect(left + 1, 2f, left + segW - 1, height - 2f, p)
        }
        if (!muted && hold > -60) { p.color = Color.WHITE; val hx = x(hold); c.drawRect(hx - 2, 0f, hx, height.toFloat(), p) }
    }
}

/** Contenedor que mantiene la relación de aspecto del vídeo. */
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    var ratio = 16f / 9f
        set(v) { field = v; requestLayout() }
    override fun onMeasure(w: Int, h: Int) {
        val mw = MeasureSpec.getSize(w); val mh = MeasureSpec.getSize(h)
        var tw = mw; var th = (mw / ratio).toInt()
        if (th > mh && mh > 0) { th = mh; tw = (mh * ratio).toInt() }
        super.onMeasure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY))
    }
}

/**
 * Líneas guía de la orientación vertical sobre la vista previa (monitor de vídeo):
 * - oscurece lo que queda fuera del recorte central 9:16 que sale en TikTok/Instagram, con un marco amarillo;
 * - dentro del marco: tercios (composición), cruz central y la **zona segura** (rectángulo discontinuo) que no tapan
 *   los textos, comentarios y botones de las apps verticales (márgenes aproximados: 14 % arriba, 22 % abajo, 6 % a la
 *   izquierda y 14 % a la derecha).
 * [widthFraction] = fracción del ancho de la imagen que sale en vertical (0 = sin guía).
 */
class CropGuideView(ctx: Context) : android.view.View(ctx) {
    var widthFraction = 0f
        set(v) { if (field != v) { field = v; invalidate() } }
    var caption = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    private val dp = ctx.resources.displayMetrics.density
    private val shade = android.graphics.Paint().apply { color = 0x88000000.toInt() }
    private val frame = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt(); style = android.graphics.Paint.Style.STROKE; strokeWidth = 2f * dp
    }
    private val thirds = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF; style = android.graphics.Paint.Style.STROKE; strokeWidth = 1f * dp
    }
    private val safe = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC80DEEA.toInt(); style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.5f * dp
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f * dp, 4f * dp), 0f)
    }
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt(); textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 11f, ctx.resources.displayMetrics)
        textAlign = android.graphics.Paint.Align.CENTER
        setShadowLayer(3f, 0f, 0f, 0xFF000000.toInt())
    }
    private val small = android.graphics.Paint(text).apply {
        color = 0xFF80DEEA.toInt(); textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 9f, ctx.resources.displayMetrics)
    }

    override fun onDraw(c: android.graphics.Canvas) {
        if (widthFraction <= 0f || widthFraction > 1f) return
        val w = width.toFloat(); val h = height.toFloat()
        val cw = w * widthFraction; val l = (w - cw) / 2; val r = l + cw
        if (widthFraction < 0.999f) { c.drawRect(0f, 0f, l, h, shade); c.drawRect(r, 0f, w, h, shade) }
        // Tercios y cruz central dentro del encuadre vertical.
        for (i in 1..2) {
            c.drawLine(l + cw * i / 3, 0f, l + cw * i / 3, h, thirds)
            c.drawLine(l, h * i / 3, r, h * i / 3, thirds)
        }
        val cx = (l + r) / 2; val cy = h / 2; val k = 8f * dp
        c.drawLine(cx - k, cy, cx + k, cy, frame); c.drawLine(cx, cy - k, cx, cy + k, frame)
        // Zona segura de las apps verticales.
        val sr = android.graphics.RectF(l + cw * 0.06f, h * 0.14f, r - cw * 0.14f, h * 0.78f)
        c.drawRect(sr, safe)
        c.drawText("zona segura", sr.centerX(), sr.top + small.textSize + 2f * dp, small)
        c.drawRect(l, 1f, r, h - 1f, frame)
        if (caption.isNotEmpty()) c.drawText(caption, cx, h - text.textSize * 0.6f, text)
    }
}

/**
 * Android 15 dibuja las apps de borde a borde: sin esto la barra de estado (hora, batería) tapaba la fila superior
 * de la consola. Añade al relleno de la vista el espacio de las barras del sistema y del recorte de la cámara.
 */
fun android.view.View.padForSystemBars() {
    val l = paddingLeft; val t = paddingTop; val r = paddingRight; val b = paddingBottom
    setOnApplyWindowInsetsListener { v, insets ->
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(l + i.left, t + i.top, r + i.right, b + i.bottom)
        } else {
            @Suppress("DEPRECATION")
            v.setPadding(l + insets.systemWindowInsetLeft, t + insets.systemWindowInsetTop, r + insets.systemWindowInsetRight, b + insets.systemWindowInsetBottom)
        }
        insets
    }
    requestApplyInsets()
}
