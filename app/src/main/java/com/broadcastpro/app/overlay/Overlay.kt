package com.broadcastpro.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Corner(val label: String) {
    TOP_LEFT("Arriba izquierda"), TOP_RIGHT("Arriba derecha"), BOTTOM_LEFT("Abajo izquierda"), BOTTOM_RIGHT("Abajo derecha")
}

/**
 * Gráficos sobre la imagen. Se componen dentro del vídeo antes del codificador, así que aparecen en todas las salidas
 * (vMix, NDI, plataformas). Cada elemento se activa y desactiva en directo.
 */
data class OverlayState(
    /** Interruptor general: activa el compositor OpenGL al iniciar la transmisión. */
    val enabled: Boolean = false,
    val logoOn: Boolean = false,
    val logoCorner: Corner = Corner.TOP_RIGHT,
    /** Ancho del logotipo en % del ancho del vídeo. */
    val logoSizePct: Int = 12,
    val logoOpacityPct: Int = 90,
    val lowerThirdOn: Boolean = false,
    val title: String = "Título",
    val subtitle: String = "Subtítulo",
    /** Color de fondo del rótulo (ARGB). */
    val lowerThirdColor: Int = 0xE6B71C1C.toInt(),
    val clockOn: Boolean = false,
    val clockCorner: Corner = Corner.TOP_LEFT,
    val scoreOn: Boolean = false,
    val teamA: String = "LOCAL",
    val teamB: String = "VISITA",
    val scoreA: Int = 0,
    val scoreB: Int = 0,
) {
    val anyVisible get() = logoOn || lowerThirdOn || clockOn || scoreOn
    /** El reloj obliga a redibujar cada segundo. */
    val animated get() = clockOn

    companion object {
        private const val PREFS = "overlay"
        fun logoFile(ctx: Context) = File(ctx.filesDir, "overlay_logo.png")

        fun load(ctx: Context): OverlayState {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = OverlayState()
            fun corner(k: String, def: Corner) = p.getString(k, null)?.let { n -> Corner.values().firstOrNull { it.name == n } } ?: def
            return OverlayState(
                enabled = p.getBoolean("enabled", d.enabled), logoOn = p.getBoolean("logoOn", d.logoOn),
                logoCorner = corner("logoCorner", d.logoCorner), logoSizePct = p.getInt("logoSize", d.logoSizePct),
                logoOpacityPct = p.getInt("logoOpacity", d.logoOpacityPct), lowerThirdOn = p.getBoolean("ltOn", d.lowerThirdOn),
                title = p.getString("title", d.title)!!, subtitle = p.getString("subtitle", d.subtitle)!!,
                lowerThirdColor = p.getInt("ltColor", d.lowerThirdColor), clockOn = p.getBoolean("clockOn", d.clockOn),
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
            .putString("title", title).putString("subtitle", subtitle).putInt("ltColor", lowerThirdColor)
            .putBoolean("clockOn", clockOn).putString("clockCorner", clockCorner.name).putBoolean("scoreOn", scoreOn)
            .putString("teamA", teamA).putString("teamB", teamB).putInt("scoreA", scoreA).putInt("scoreB", scoreB)
            .apply()
    }
}

/** Dibuja los gráficos en un mapa de bits transparente del tamaño del vídeo (escala relativa a la altura). */
class OverlayRenderer(private val ctx: Context) {
    private var logo: Bitmap? = null
    private var logoStamp = 0L
    private val clockFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun render(s: OverlayState, w: Int, h: Int, reuse: Bitmap? = null): Bitmap {
        val bmp = reuse?.takeIf { it.width == w && it.height == h && it.isMutable } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val u = h / 1080f // unidad: 1 px a 1080p
        val margin = 40 * u
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        if (s.logoOn) loadLogo()?.let { l ->
            val lw = w * s.logoSizePct / 100f
            val lh = lw * l.height / l.width
            val r = place(s.logoCorner, lw, lh, w, h, margin)
            p.alpha = (s.logoOpacityPct * 255 / 100).coerceIn(0, 255)
            c.drawBitmap(l, null, r, p)
            p.alpha = 255
        }

        if (s.lowerThirdOn) {
            val bh = 150 * u
            val top = h - bh - 70 * u
            val left = 80 * u
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 56 * u; typeface = Typeface.DEFAULT_BOLD }
            val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0E0E0.toInt(); textSize = 38 * u }
            val textW = maxOf(tp.measureText(s.title), sp.measureText(s.subtitle))
            val right = (left + textW + 80 * u).coerceAtMost(w - left)
            p.color = s.lowerThirdColor
            c.drawRoundRect(RectF(left, top, right, top + bh), 10 * u, 10 * u, p)
            c.drawText(s.title, left + 40 * u, top + 70 * u, tp)
            if (s.subtitle.isNotBlank()) c.drawText(s.subtitle, left + 40 * u, top + 122 * u, sp)
        }

        if (s.clockOn) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 48 * u; typeface = Typeface.MONOSPACE }
            val text = clockFmt.format(Date())
            val tw = tp.measureText(text) + 40 * u
            val r = place(s.clockCorner, tw, 76 * u, w, h, margin)
            p.color = 0xB0000000.toInt()
            c.drawRoundRect(r, 8 * u, 8 * u, p)
            c.drawText(text, r.left + 20 * u, r.bottom - 22 * u, tp)
        }

        if (s.scoreOn) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 46 * u; typeface = Typeface.DEFAULT_BOLD }
            val text = "${s.teamA}  ${s.scoreA} - ${s.scoreB}  ${s.teamB}"
            val tw = tp.measureText(text) + 60 * u
            val left = (w - tw) / 2
            val r = RectF(left, margin, left + tw, margin + 80 * u)
            p.color = 0xD0101418.toInt()
            c.drawRoundRect(r, 8 * u, 8 * u, p)
            c.drawText(text, r.left + 30 * u, r.bottom - 24 * u, tp)
        }
        return bmp
    }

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
