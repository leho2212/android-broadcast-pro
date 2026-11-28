package com.broadcastpro.app

import android.app.Application
import com.broadcastpro.app.util.AppLog

class BroadcastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        // Inicializa la biblioteca UVC (necesita el contexto de la aplicación).
        com.serenegiant.utils.UVCUtils.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            AppLog.e("Excepción no controlada en ${t.name}", e)
            previous?.uncaughtException(t, e)
        }
    }
}
