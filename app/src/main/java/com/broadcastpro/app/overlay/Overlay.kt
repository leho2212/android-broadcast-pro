package com.broadcastpro.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Corner(val label: String) {
    TOP_LEFT("Arriba izquierda"), TOP_RIGHT("Arriba derecha"), BOTTOM_LEFT("Abajo izquierda"), BOTTOM_RIGHT("Abajo derecha")
}

/** Plantillas prediseñadas: cambian el diseño del rótulo, el marcador, el reloj y la etiqueta EN VIVO. */
enum class OverlayTheme(val label: String) {
    CLASICO("Clásico"), NOTICIAS("Noticias"), DEPORTES("Deportes"), CORPORATIVO("Corporativo"), MINIMAL("Minimalista")
}

/** Colores de acento disponibles (ARGB opaco). */
enum class AccentColor(val label: String, val argb: Int) {
    ROJO("Rojo", 0xFFC62828.toInt()), AZUL("Azul", 0xFF1565C0.toInt()), VERDE("Verde", 0xFF2E7D32.toInt()),
    NARANJA("Naranja", 0xFFEF6C00.toInt()), MORADO("Morado", 0xFF6A1B9A.toInt()), GRAFITO("Grafito", 0xFF37474F.toInt()),
}

/**
 * Gráficos sobre la imagen. Se componen dentro del vídeo antes del codificador, así que aparecen en todas las salidas
 * (vMix, NDI, plataformas). Cada elemento se activa y desactiva en directo.
 */
data class OverlayState(
    /** Interruptor general: activa el compositor OpenGL al iniciar la transmisión. */
    val enabled: Boolean = false,
    val theme: OverlayTheme = OverlayTheme.CLASICO,
    /** Color de acento de la plantilla (en Clásico es el fondo del rótulo). */
    val accent: AccentColor = AccentColor.ROJO,
    val liveOn: Boolean = false,
    val liveCorner: Corner = Corner.TOP_LEFT,
    val liveText: String = "EN VIVO",
    val logoOn: Boolean = false,
    val logoCorner: Corner = Corner.TOP_RIGHT,
    /** Ancho del logotipo en % del ancho del vídeo. */
    val logoSizePct: Int = 12,
    val logoOpacityPct: Int = 90,
    val lowerThirdOn: Boolean = false,
    val title: String = "Título",
    val subtitle: String = "Subtítulo",
    val clockOn: Boolean = false,
    val clockCorner: Corner = Corner.TOP_LEFT,
    val scoreOn: Boolean = false,
    val teamA: String = "LOCAL",
    val teamB: String = "VISITA",
    val scoreA: Int = 0,
    val scoreB: Int = 0,
) {
    val anyVisible get() = logoOn || lowerThirdOn || clockOn || scoreOn || liveOn
    /** El reloj y el punto parpadeante de EN VIVO obligan a redibujar cada segundo. */
    val animated get() = clockOn || liveOn

    companion object {
        private const val PREFS = "overlay"
        fun logoFile(ctx: Context) = File(ctx.filesDir, "overlay_logo.png")

        fun load(ctx: Context): OverlayState {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = OverlayState()
            fun corner(k: String, def: Corner) = p.getString(k, null)?.let { n -> Corner.values().firstOrNull { it.name == n } } ?: def
            return OverlayState(
                theme = p.getString("theme", null)?.let { n -> OverlayTheme.values().firstOrNull { it.name == n } } ?: d.theme,
                accent = p.getString("accent", null)?.let { n -> AccentColor.values().firstOrNull { it.name == n } } ?: d.accent,
                liveOn = p.getBoolean("liveOn", d.liveOn), liveCorner = corner("liveCorner", d.liveCorner),
                liveText = p.getString("liveText", d.liveText)!!,
                enabled = p.getBoolean("enabled", d.enabled), logoOn = p.getBoolean("logoOn", d.logoOn),
                logoCorner = corner("logoCorner", d.logoCorner), logoSizePct = p.getInt("logoSize", d.logoSizePct),
                logoOpacityPct = p.getInt("logoOpacity", d.logoOpacityPct), lowerThirdOn = p.getBoolean("ltOn", d.lowerThirdOn),
                title = p.getString("title", d.title)!!, subtitle = p.getString("subtitle", d.subtitle)!!,
                clockOn = p.getBoolean("clockOn", d.clockOn),
                clockCorner = corner("clockCorner", d.clockCorner), scoreOn = p.getBoolean("scoreOn", d.scoreOn),
                teamA = p.getString("teamA", d.teamA)!!, teamB = p.getString("teamB", d.teamB)!!,
                scoreA = p.getInt("scoreA", d.scoreA), scoreB = p.getInt("scoreB", d.scoreB),
            )
        }
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putBoolean("logoOn", logoOn).putString("logoCorner", logoCorner.name)
            .putInt("logoSize", logoSizePct).putInt("logoOpacity", logoOpacityPct).putBoolean("ltOn", lowerThirdOn)
            .putString("title", title).putString("subtitle", subtitle)
            .putBoolean("clockOn", clockOn).putString("clockCorner", clockCorner.name).putBoolean("scoreOn", scoreOn)
            .putString("theme", theme.name).putString("accent", accent.name).putBoolean("liveOn", liveOn)
            .putString("liveCorner", liveCorner.name).putString("liveText", liveText)
            .putString("teamA", teamA).putString("teamB", teamB).putInt("scoreA", scoreA).putInt("scoreB", scoreB)
            .apply()
    }
}

/**
 * Dibuja los gráficos en un mapa de bits transparente del tamaño del vídeo. Las medidas están pensadas para 1080p
 * y se escalan con el lado corto (u = 1 px a 1080p), así que la composición es igual en 720p, 1080p y 4K, y en vertical
 * (720x1280, 1080x1920) los rótulos mantienen el tamaño relativo al ancho.
 */
class OverlayRenderer(private val ctx: Context) {
    private var logo: Bitmap? = null
    private var logoStamp = 0L
    private val clockFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun render(s: OverlayState, w: Int, h: Int, reuse: Bitmap? = null): Bitmap {
        val bmp = reuse?.takeIf { it.width == w && it.height == h && it.isMutable } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val g = G(c, w, h, minOf(w, h) / 1080f, s.accent.argb)

        if (s.logoOn) loadLogo()?.let { l ->
            val lw = w * s.logoSizePct / 100f
            val lh = lw * l.height / l.width
            val r = place(s.logoCorner, lw, lh, w, h, g.margin)
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = (s.logoOpacityPct * 255 / 100).coerceIn(0, 255) }
            c.drawBitmap(l, null, r, p)
        }
        if (s.lowerThirdOn) when (s.theme) {
            OverlayTheme.CLASICO -> ltClassic(g, s)
            OverlayTheme.NOTICIAS -> ltNews(g, s)
            OverlayTheme.DEPORTES -> ltSports(g, s)
            OverlayTheme.CORPORATIVO -> ltCorporate(g, s)
            OverlayTheme.MINIMAL -> ltMinimal(g, s)
        }
        if (s.scoreOn) score(g, s)
        if (s.clockOn) clock(g, s)
        if (s.liveOn) live(g, s)
        return bmp
    }

    /** Contexto de dibujo: lienzo, tamaño, unidad y acento. */
    private class G(val c: Canvas, val w: Int, val h: Int, val u: Float, val accent: Int) {
        val margin = 40 * u
        fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        fun text(color: Int, size: Float, tf: Typeface = Typeface.DEFAULT_BOLD) =
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { this.color = color; textSize = size * u; typeface = tf }
        fun shadow(p: Paint) = p.apply { setShadowLayer(6 * u, 0f, 2 * u, 0xA0000000.toInt()) }
    }

    // ----------------------------------------------------------------- rótulos inferiores

    /** Banda redondeada del color de acento (diseño original). */
    private fun ltClassic(g: G, s: OverlayState) {
        val u = g.u
        val bh = 150 * u; val top = g.h - bh - 70 * u; val left = 80 * u
        val tp = g.text(Color.WHITE, 56f); val sp = g.text(0xFFE0E0E0.toInt(), 38f, Typeface.DEFAULT)
        val maxText = g.w - 2 * left - 80 * u
        val title = fit(s.title, tp, maxText); val sub = fit(s.subtitle, sp, maxText)
        val right = left + maxOf(tp.measureText(title), sp.measureText(sub)) + 80 * u
        g.c.drawRoundRect(RectF(left, top, right, top + bh), 10 * u, 10 * u, g.paint(withAlpha(g.accent, 0xE6)))
        g.c.drawText(title, left + 40 * u, top + 70 * u, tp)
        if (sub.isNotBlank()) g.c.drawText(sub, left + 40 * u, top + 122 * u, sp)
    }

    /** Informativo: barra de acento, título oscuro sobre blanco y franja de subtítulo del color de acento. */
    private fun ltNews(g: G, s: OverlayState) {
        val u = g.u
        val left = 100 * u; val top = g.h - 230 * u
        val tp = g.text(0xFF111111.toInt(), 58f); val sp = g.text(Color.WHITE, 36f, Typeface.DEFAULT)
        val maxText = g.w - 2 * left - 120 * u
        val title = fit(s.title.uppercase(Locale.getDefault()), tp, maxText); val sub = fit(s.subtitle, sp, maxText)
        val titleW = tp.measureText(title) + 90 * u
        val subW = if (sub.isBlank()) 0f else sp.measureText(sub) + 90 * u
        val bandW = maxOf(titleW, subW, 420 * u)
        // sombra general
        g.c.drawRect(RectF(left, top, left + bandW, top + 96 * u), g.shadow(g.paint(Color.WHITE)))
        g.c.drawRect(RectF(left, top, left + 18 * u, top + 96 * u), g.paint(g.accent))
        g.c.drawText(title, left + 50 * u, top + 70 * u, tp)
        if (sub.isNotBlank()) {
            val st = top + 96 * u
            g.c.drawRect(RectF(left, st, left + subW.coerceAtLeast(300 * u), st + 62 * u), g.paint(darken(g.accent, 0.85f)))
            g.c.drawText(sub, left + 50 * u, st + 44 * u, sp)
        }
    }

    /** Deportivo: bloques inclinados con degradado y texto en mayúsculas. */
    private fun ltSports(g: G, s: OverlayState) {
        val u = g.u
        val left = 90 * u; val top = g.h - 220 * u; val slant = 34 * u
        val tp = g.text(Color.WHITE, 60f, Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC))
        val sp = g.text(0xFF111111.toInt(), 34f)
        val maxText = g.w - 2 * left - 140 * u
        val title = fit(s.title.uppercase(Locale.getDefault()), tp, maxText); val sub = fit(s.subtitle.uppercase(Locale.getDefault()), sp, maxText)
        val tw = tp.measureText(title) + 110 * u
        val tPaint = g.paint(g.accent).apply {
            shader = LinearGradient(left, top, left + tw, top, darken(g.accent, 0.7f), g.accent, Shader.TileMode.CLAMP)
        }
        g.c.drawPath(parallelogram(left, top, tw, 100 * u, slant), g.shadow(tPaint))
        g.c.drawPath(parallelogram(left - 26 * u, top, 16 * u, 100 * u, slant), g.paint(Color.WHITE))
        g.c.drawText(title, left + 50 * u, top + 72 * u, tp)
        if (sub.isNotBlank()) {
            val sw = sp.measureText(sub) + 90 * u
            g.c.drawPath(parallelogram(left + 30 * u, top + 104 * u, sw, 56 * u, slant * 0.56f), g.paint(0xF2FFFFFF.toInt()))
            g.c.drawText(sub, left + 70 * u, top + 144 * u, sp)
        }
    }

    /** Corporativo: panel oscuro translúcido con degradado, línea fina de acento y subtítulo en el color de acento. */
    private fun ltCorporate(g: G, s: OverlayState) {
        val u = g.u
        val left = 80 * u; val bh = 150 * u; val top = g.h - bh - 70 * u
        val tp = g.text(Color.WHITE, 54f, Typeface.create("sans-serif-medium", Typeface.NORMAL))
        val sp = g.text(lighten(g.accent, 0.45f), 36f, Typeface.create("sans-serif-light", Typeface.NORMAL))
        val maxText = g.w - 2 * left - 100 * u
        val title = fit(s.title, tp, maxText); val sub = fit(s.subtitle, sp, maxText)
        val bw = maxOf(tp.measureText(title), sp.measureText(sub)) + 100 * u
        val r = RectF(left, top, left + bw, top + bh)
        val panel = g.paint(Color.BLACK).apply {
            shader = LinearGradient(r.left, 0f, r.right, 0f, 0xE0101820.toInt(), 0x80101820.toInt(), Shader.TileMode.CLAMP)
        }
        g.c.drawRoundRect(r, 4 * u, 4 * u, panel)
        g.c.drawRect(RectF(r.left, r.top, r.right, r.top + 5 * u), g.paint(g.accent))
        g.c.drawText(title, left + 44 * u, top + 74 * u, tp)
        if (sub.isNotBlank()) g.c.drawText(sub, left + 44 * u, top + 124 * u, sp)
    }

    /** Minimalista: sin caja, texto con sombra suave y subrayado corto del color de acento. */
    private fun ltMinimal(g: G, s: OverlayState) {
        val u = g.u
        val left = 90 * u; val base = g.h - 140 * u
        val tp = g.shadow(g.text(Color.WHITE, 60f, Typeface.create("sans-serif-medium", Typeface.NORMAL)))
        val sp = g.shadow(g.text(0xFFEEEEEE.toInt(), 36f, Typeface.create("sans-serif-light", Typeface.NORMAL)))
        val maxText = g.w - 2 * left
        g.c.drawText(fit(s.title, tp, maxText), left, base, tp)
        g.c.drawRect(RectF(left, base + 18 * u, left + 120 * u, base + 26 * u), g.paint(g.accent))
        if (s.subtitle.isNotBlank()) g.c.drawText(fit(s.subtitle, sp, maxText), left, base + 76 * u, sp)
    }

    // ----------------------------------------------------------------- marcador, reloj, EN VIVO

    private fun score(g: G, s: OverlayState) {
        val u = g.u
        if (s.theme == OverlayTheme.CLASICO || s.theme == OverlayTheme.MINIMAL) {
            val tp = g.text(Color.WHITE, 46f)
            val text = fit("${s.teamA}  ${s.scoreA} - ${s.scoreB}  ${s.teamB}", tp, g.w * 0.7f)
            val tw = tp.measureText(text) + 60 * u
            val l = (g.w - tw) / 2
            val r = RectF(l, g.margin, l + tw, g.margin + 80 * u)
            g.c.drawRoundRect(r, 8 * u, 8 * u, g.paint(if (s.theme == OverlayTheme.MINIMAL) 0x99000000.toInt() else 0xD0101418.toInt()))
            g.c.drawText(text, r.left + 30 * u, r.bottom - 24 * u, tp)
            return
        }
        // Marcador de televisión: [EQUIPO A][ 2 | 1 ][EQUIPO B]
        val tp = g.text(Color.WHITE, 40f)
        val np = g.text(Color.WHITE, 50f, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
        val teamA = fit(s.teamA.uppercase(Locale.getDefault()), tp, 360 * u)
        val teamB = fit(s.teamB.uppercase(Locale.getDefault()), tp, 360 * u)
        val teamW = maxOf(tp.measureText(teamA), tp.measureText(teamB), 140 * u) + 56 * u
        val numW = maxOf(np.measureText("${s.scoreA}"), np.measureText("${s.scoreB}")) + 44 * u
        val bh = 76 * u; val top = g.margin
        val total = teamW * 2 + numW * 2 + 6 * u
        var x = (g.w - total) / 2
        val dark = 0xF0141A22.toInt()
        val outer = RectF(x - 4 * u, top - 4 * u, x + total + 4 * u, top + bh + 4 * u)
        g.c.drawRoundRect(outer, 8 * u, 8 * u, g.shadow(g.paint(dark)))
        fun box(wid: Float, color: Int, txt: String, p: Paint) {
            val r = RectF(x, top, x + wid, top + bh)
            g.c.drawRect(r, g.paint(color))
            val fm = p.fontMetrics
            g.c.drawText(txt, r.centerX() - p.measureText(txt) / 2, r.centerY() - (fm.ascent + fm.descent) / 2, p)
            x += wid
        }
        val teamColor = if (s.theme == OverlayTheme.DEPORTES) g.accent else 0xFF263240.toInt()
        box(teamW, teamColor, teamA, tp)
        box(numW, 0xFFFFFFFF.toInt(), "${s.scoreA}", np.apply { color = 0xFF111111.toInt() })
        x += 6 * u
        box(numW, 0xFFFFFFFF.toInt(), "${s.scoreB}", np)
        box(teamW, teamColor, teamB, tp)
        if (s.theme != OverlayTheme.DEPORTES) g.c.drawRect(RectF(outer.left + 4 * u, top + bh - 5 * u, outer.right - 4 * u, top + bh), g.paint(g.accent))
    }

    private fun clock(g: G, s: OverlayState) {
        val u = g.u
        val tp = g.text(Color.WHITE, 46f, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
        val text = clockFmt.format(Date())
        val tw = tp.measureText(text) + 44 * u
        val r = place(s.clockCorner, tw, 74 * u, g.w, g.h, g.margin)
        when (s.theme) {
            OverlayTheme.MINIMAL -> { g.shadow(tp); g.c.drawText(text, r.left + 22 * u, r.bottom - 22 * u, tp); return }
            OverlayTheme.CLASICO -> g.c.drawRoundRect(r, 8 * u, 8 * u, g.paint(0xB0000000.toInt()))
            else -> {
                g.c.drawRoundRect(r, 6 * u, 6 * u, g.shadow(g.paint(0xE6141A22.toInt())))
                g.c.drawRect(RectF(r.left, r.top, r.left + 8 * u, r.bottom), g.paint(g.accent))
            }
        }
        g.c.drawText(text, r.left + 24 * u, r.bottom - 22 * u, tp)
    }

    /** Etiqueta EN VIVO con punto que parpadea cada segundo. */
    private fun live(g: G, s: OverlayState) {
        val u = g.u
        val tp = g.text(Color.WHITE, 38f)
        val text = fit(s.liveText.uppercase(Locale.getDefault()), tp, 400 * u)
        val dot = 12 * u
        val bw = tp.measureText(text) + 3 * dot + 56 * u
        val r = place(s.liveCorner, bw, 64 * u, g.w, g.h, g.margin)
        // Si el reloj está en la misma esquina, la etiqueta se coloca debajo (o encima, en las esquinas de abajo).
        if (s.clockOn && s.clockCorner == s.liveCorner) {
            val dy = 86 * u * if (s.liveCorner == Corner.TOP_LEFT || s.liveCorner == Corner.TOP_RIGHT) 1 else -1
            r.offset(0f, dy)
        }
        val bg = if (s.theme == OverlayTheme.MINIMAL) 0x99000000.toInt() else 0xFFD32F2F.toInt()
        g.c.drawRoundRect(r, if (s.theme == OverlayTheme.DEPORTES) 2 * u else 32 * u, 32 * u, g.shadow(g.paint(bg)))
        val on = (System.currentTimeMillis() / 1000) % 2 == 0L
        g.c.drawCircle(r.left + 24 * u + dot, r.centerY(), dot, g.paint(if (on) Color.WHITE else 0x66FFFFFF))
        val fm = tp.fontMetrics
        g.c.drawText(text, r.left + 30 * u + 2 * dot + 12 * u, r.centerY() - (fm.ascent + fm.descent) / 2, tp)
    }

    // ----------------------------------------------------------------- utilidades

    /** Recorta con «…» un texto que no cabe en el ancho indicado. */
    private fun fit(text: String, p: Paint, maxW: Float): String {
        if (p.measureText(text) <= maxW) return text
        var t = text
        while (t.isNotEmpty() && p.measureText("$t…") > maxW) t = t.dropLast(1)
        return "$t…"
    }

    private fun parallelogram(x: Float, y: Float, w: Float, h: Float, slant: Float) = Path().apply {
        moveTo(x + slant, y); lineTo(x + w + slant, y); lineTo(x + w, y + h); lineTo(x, y + h); close()
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)
    private fun darken(c: Int, f: Float) = Color.argb(Color.alpha(c), (Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())
    private fun lighten(c: Int, f: Float) = Color.argb(Color.alpha(c),
        (Color.red(c) + (255 - Color.red(c)) * f).toInt(), (Color.green(c) + (255 - Color.green(c)) * f).toInt(), (Color.blue(c) + (255 - Color.blue(c)) * f).toInt())

    private fun place(corner: Corner, bw: Float, bh: Float, w: Int, h: Int, m: Float): RectF = when (corner) {
        Corner.TOP_LEFT -> RectF(m, m, m + bw, m + bh)
        Corner.TOP_RIGHT -> RectF(w - m - bw, m, w - m, m + bh)
        Corner.BOTTOM_LEFT -> RectF(m, h - m - bh, m + bw, h - m)
        Corner.BOTTOM_RIGHT -> RectF(w - m - bw, h - m - bh, w - m, h - m)
    }

    private fun loadLogo(): Bitmap? {
        val f = OverlayState.logoFile(ctx)
        if (!f.exists()) return null
        if (logo == null || f.lastModified() != logoStamp) {
            logo = BitmapFactory.decodeFile(f.path)
            logoStamp = f.lastModified()
        }
        return logo
    }
}
