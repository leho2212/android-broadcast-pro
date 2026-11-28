package com.broadcastpro.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Registro de eventos y errores: Logcat + archivo rotativo en
 * Android/data/com.broadcastpro.app/files/logs/ (accesible por USB) y un búfer
 * en memoria que la interfaz muestra en la pantalla de configuración.
 */
object AppLog {
    private const val TAG = "BroadcastPro"
    private const val MAX_FILE = 2L * 1024 * 1024
    private val io = Executors.newSingleThreadExecutor { Thread(it, "applog").apply { isDaemon = true } }
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private val recent = ArrayDeque<String>()

    fun init(ctx: Context) {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs").apply { mkdirs() }
        file = File(dir, "broadcastpro.log")
        i("==== Inicio de la aplicación ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) ====")
    }

    val logFile: File? get() = file

    fun i(msg: String) { Log.i(TAG, msg); write("I", msg, null) }
    fun w(msg: String, t: Throwable? = null) { Log.w(TAG, msg, t); write("W", msg, t) }
    fun e(msg: String, t: Throwable? = null) { Log.e(TAG, msg, t); write("E", msg, t) }

    @Synchronized
    fun recentLines(): List<String> = recent.toList()

    private fun write(level: String, msg: String, t: Throwable?) {
        val line = "${fmt.format(Date())} $level $msg" + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: "")
        synchronized(this) {
            recent.addLast(line)
            while (recent.size > 200) recent.removeFirst()
        }
        val f = file ?: return
        io.execute {
            try {
                if (f.length() > MAX_FILE) f.renameTo(File(f.parentFile, "broadcastpro.1.log"))
                FileWriter(f, true).use { w ->
                    w.write(line); w.write("\n")
                    if (t != null) w.write(Log.getStackTraceString(t))
                }
            } catch (_: Exception) {}
        }
    }
}
