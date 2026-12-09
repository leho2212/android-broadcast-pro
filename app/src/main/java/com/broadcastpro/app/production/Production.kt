package com.broadcastpro.app.production

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.video.PipLayout
import com.broadcastpro.core.video.PipPosition
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Preferencias de producción que se conservan entre sesiones: Fuente 2 (cámara del teléfono), PiP y STANDBY al iniciar.
 * El estado al aire en cada momento (STANDBY o EN VIVO, fuente principal) es [com.broadcastpro.core.video.SceneState].
 */
data class ProductionState(
    /** Fuente 2 (cámara integrada del teléfono) abierta a la vez que la Fuente 1. */
    val source2Enabled: Boolean = false,
    /** Fuente 2: cámara frontal (true) o trasera (false). */
    val source2Front: Boolean = false,
    /** Solo pruebas automáticas: la Fuente 2 es una segunda señal de prueba (barras en orden inverso). */
    val source2Test: Boolean = false,
    val pipPosition: PipPosition = PipPosition.TOP_RIGHT,
    val pipSize: Float = PipLayout.DEFAULT_SIZE,
    /** Toda transmisión empieza mostrando la imagen de espera. */
    val standbyOnStart: Boolean = false,
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("src2", source2Enabled).putBoolean("src2Front", source2Front).putBoolean("src2Test", source2Test)
            .putString("pipPos", pipPosition.name).putFloat("pipSize", pipSize).putBoolean("standbyOnStart", standbyOnStart)
            .apply()
    }

    companion object {
        private const val PREFS = "production"
        fun load(ctx: Context): ProductionState {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = ProductionState()
            return ProductionState(
                source2Enabled = p.getBoolean("src2", d.source2Enabled),
                source2Front = p.getBoolean("src2Front", d.source2Front),
                source2Test = p.getBoolean("src2Test", d.source2Test),
                pipPosition = p.getString("pipPos", null)?.let { n -> PipPosition.values().firstOrNull { it.name == n } } ?: d.pipPosition,
                pipSize = PipLayout.clampSize(p.getFloat("pipSize", d.pipSize)),
                standbyOnStart = p.getBoolean("standbyOnStart", d.standbyOnStart),
            )
        }
    }
}

/**
 * Imagen de espera (STANDBY) elegida por el usuario desde la galería. Se copia dentro de la app (archivos privados), así
 * queda guardada para las próximas sesiones aunque se borre o mueva el original. Sin imagen propia se usa un cartel
 * «EN ESPERA» generado.
 */
object StandbyImage {
    /** Lado mayor máximo guardado: suficiente para 1080p (y para 4K se escala sin coste apreciable). */
    private const val MAX_SIDE = 1920

    fun file(ctx: Context) = File(ctx.filesDir, "standby_image.png")
    fun hasCustom(ctx: Context) = file(ctx).exists()

    /** Copia la imagen de [uri] (galería / selector de documentos). Devuelve el tamaño guardado o lanza un error legible. */
    fun import(ctx: Context, uri: Uri): Pair<Int, Int> =
        importFrom({ ctx.contentResolver.openInputStream(uri) ?: error("no se pudo abrir la imagen") }, ctx)

    /** Igual que [import] desde un archivo (automatización de pruebas). */
    fun importFile(ctx: Context, f: File): Pair<Int, Int> = importFrom({ f.inputStream() }, ctx)

    private fun importFrom(open: () -> InputStream, ctx: Context): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "el archivo no es una imagen compatible (JPG, PNG, WebP…)" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        var bmp = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: error("no se pudo decodificar la imagen")
        // Fotos de la cámara: se respeta la orientación EXIF.
        val rotation = try {
            open().use { android.media.ExifInterface(it) }.let { e ->
                when (e.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        } catch (_: Exception) { 0f }
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(bmp.width, bmp.height))
        if (rotation != 0f || scale < 1f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r !== bmp) bmp.recycle()
            bmp = r
        }
        val tmp = File(ctx.filesDir, "standby_image.tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(tmp.renameTo(file(ctx))) { "no se pudo guardar la imagen" }
        val size = bmp.width to bmp.height
        bmp.recycle()
        AppLog.i("Imagen de STANDBY guardada: ${size.first}x${size.second}")
        return size
    }

    fun clear(ctx: Context) { file(ctx).delete() }

    /** Imagen propia o, si no hay, el cartel por defecto (para la salida [w]x[h]). */
    fun load(ctx: Context, w: Int = 1920, h: Int = 1080): Bitmap {
        val f = file(ctx)
        if (f.exists()) BitmapFactory.decodeFile(f.path)?.let { return it }
        return defaultCard(w, h)
    }

    /** Cartel por defecto: fondo degradado oscuro con «EN ESPERA». */
    fun defaultCard(w: Int, h: Int): Bitmap {
        val bw = 1280; val bh = (1280f * h / w).toInt().coerceIn(360, 2276)
        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val bg = Paint().apply { shader = LinearGradient(0f, 0f, 0f, bh.toFloat(), Color.rgb(16, 24, 40), Color.rgb(4, 6, 12), Shader.TileMode.CLAMP) }
        c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), bg)
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        t.textSize = bw * 0.075f
        c.drawText("EN ESPERA", bw / 2f, bh * 0.48f, t)
        t.textSize = bw * 0.03f; t.typeface = Typeface.DEFAULT; t.color = Color.rgb(190, 200, 215)
        c.drawText("La transmisión continúa en breve", bw / 2f, bh * 0.48f + bw * 0.06f, t)
        return b
    }
}

/**
 * Abre la galería del teléfono para elegir la imagen de espera: selector de fotos de Android 13+ o, en versiones
 * anteriores, la galería / gestor de archivos. No necesita permisos de almacenamiento (la imagen se copia al recibirla).
 */
fun pickStandbyImage(a: android.app.Activity, requestCode: Int) {
    val intent = if (android.os.Build.VERSION.SDK_INT >= 33) android.content.Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
                 else android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(android.content.Intent.CATEGORY_OPENABLE)
    try {
        a.startActivityForResult(intent, requestCode)
    } catch (_: android.content.ActivityNotFoundException) {
        a.startActivityForResult(android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("image/*"), requestCode)
    }
}

