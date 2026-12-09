package com.broadcastpro.app.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.rtmp.RtmpTarget
import com.broadcastpro.core.video.VideoOrientation
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Plataformas con URL de ingesta RTMP/RTMPS conocida. La URL puede cambiar: la que muestre la plataforma al crear
 * la transmisión tiene prioridad. TikTok no publica una URL fija: se copia de TikTok LIVE Studio / LIVE Center.
 */
enum class PlatformPreset(val label: String, val defaultUrl: String, val orientation: VideoOrientation, val hint: String) {
    YOUTUBE("YouTube", "rtmps://a.rtmps.youtube.com/live2", VideoOrientation.LANDSCAPE,
        "YouTube Studio → Emitir en directo → Transmisión: copie la clave. Horizontal 16:9. Fotograma clave cada 2 s (la app lo ajusta)."),
    FACEBOOK("Facebook", "rtmps://live-api-s.facebook.com:443/rtmp/", VideoOrientation.LANDSCAPE,
        "Facebook Live Producer → Usar clave de transmisión. Horizontal 16:9. Facebook exige RTMPS. Máx. 1080p; recomendado ≤ 6 Mbps."),
    TIKTOK("TikTok", "", VideoOrientation.PORTRAIT,
        "Vertical 9:16. Solo cuentas con acceso a clave de transmisión de TikTok LIVE (TikTok fija los requisitos). Copie la URL del servidor y la clave que TikTok genera para cada directo."),
    INSTAGRAM("Instagram", "", VideoOrientation.PORTRAIT,
        "Vertical 9:16. instagram.com en el ordenador → Crear → Directo (Live Producer, cuentas profesionales). Copie la URL (rtmps://…) y la clave; cambian en cada directo."),
    CUSTOM("Personalizado", "", VideoOrientation.LANDSCAPE, "Cualquier servidor RTMP o RTMPS (Restream, Twitch, servidor propio…)."),
}

/** Destino de transmisión a una plataforma. La clave se guarda cifrada con el almacén de claves de Android. */
data class RtmpDestination(
    val preset: PlatformPreset,
    val name: String,
    val url: String,
    val streamKey: String,
    val enabled: Boolean,
    /** Orientación del vídeo que recibe este destino (por defecto, la de la plataforma). */
    val orientation: VideoOrientation = preset.orientation,
) {
    val vertical: Boolean get() = orientation == VideoOrientation.PORTRAIT
    fun target() = RtmpTarget(url, streamKey)
    fun validate(): String? = RtmpTarget.validate(url, streamKey)?.let { "$name: $it" }
}

/** Persistencia de destinos. La clave de transmisión se cifra con AES-GCM y una clave del AndroidKeyStore (no exportable). */
object PlatformStore {
    private const val PREFS = "rtmp_destinations"
    private const val KEY_ALIAS = "abp_stream_keys"
    const val MAX = 5

    fun load(ctx: Context): List<RtmpDestination> {
        val json = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("list", null) ?: return defaults()
        return try {
            val a = JSONArray(json)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                RtmpDestination(
                    preset = PlatformPreset.values().firstOrNull { it.name == o.optString("preset") } ?: PlatformPreset.CUSTOM,
                    name = o.optString("name"), url = o.optString("url"),
                    streamKey = decrypt(o.optString("key")), enabled = o.optBoolean("enabled"),
                ).let { d -> d.copy(orientation = VideoOrientation.values().firstOrNull { it.name == o.optString("orientation") } ?: d.preset.orientation) }
            }
        } catch (e: Exception) { AppLog.w("No se pudieron leer los destinos RTMP", e); defaults() }
    }

    fun save(ctx: Context, list: List<RtmpDestination>) {
        val a = JSONArray()
        list.forEach { d ->
            a.put(JSONObject().put("preset", d.preset.name).put("name", d.name).put("url", d.url)
                .put("key", encrypt(d.streamKey)).put("enabled", d.enabled).put("orientation", d.orientation.name))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("list", a.toString()).apply()
    }

    private fun defaults() = listOf(PlatformPreset.YOUTUBE, PlatformPreset.FACEBOOK, PlatformPreset.TIKTOK, PlatformPreset.INSTAGRAM).map {
        RtmpDestination(it, it.label, it.defaultUrl, "", false)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val enc = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + enc, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        return try {
            val b = Base64.decode(stored, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
            String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
        } catch (e: Exception) { AppLog.w("No se pudo descifrar una clave de transmisión; vuelva a introducirla", e); "" }
    }
}
