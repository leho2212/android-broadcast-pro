package com.broadcastpro.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.broadcastpro.app.settings.Protocol
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.broadcastpro.app.engine.BroadcastEngine
import com.broadcastpro.app.settings.AudioInput
import com.broadcastpro.app.settings.SourceRef
import com.broadcastpro.app.ui.MainActivity
import com.broadcastpro.app.util.AppLog

/**
 * Servicio en primer plano del modo broadcast:
 * - Mantiene la transmisión con la app en segundo plano o la pantalla apagada.
 * - Notificación permanente con estado y botón DETENER.
 * - WakeLock parcial + WifiLock de baja latencia para evitar suspensiones.
 * - Control térmico (Android 10+): reduce el bitrate y, en emergencia, detiene.
 * - Vigilancia de batería y temperatura de batería.
 */
class BroadcastService : Service() {
    companion object {
        const val ACTION_START = "com.broadcastpro.START"
        const val ACTION_STOP = "com.broadcastpro.STOP"
        private const val CHANNEL = "broadcast"
        private const val NOTIF_ID = 1
    }

    inner class LocalBinder : Binder() { val service get() = this@BroadcastService }

    lateinit var engine: BroadcastEngine; private set
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var thermalListener: Any? = null
    private var inForeground = false
    @Volatile var batteryPct = -1; private set
    @Volatile var batteryTempC = -1f; private set
    @Volatile var charging = false; private set
    @Volatile var thermalStatus = 0; private set
    var statusListener: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        engine = BroadcastEngine(this)
        engine.onStatusChanged = { main.post { statusListener?.invoke(); if (inForeground) updateNotification() } }
        createChannel()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerThermal()
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopBroadcast()
            ACTION_START -> goForeground()
        }
        return START_NOT_STICKY
    }

    /** Inicia la transmisión. Debe llamarse con la actividad en primer plano. */
    fun startBroadcast(): String? {
        val err = engine.startBroadcast()
        if (err != null) return err
        enterLive()
        return null
    }

    /**
     * Botón individual de una salida (RTP, SRT, RTSP, NDI, OMT o un destino de plataforma): la inicia sola o la añade a
     * la transmisión en curso sin cortar las demás. Con la actividad en primer plano.
     */
    fun startOutput(key: String, force: Boolean = false): String? {
        val wasLive = engine.isBroadcasting
        val err = engine.startOutput(key, force)
        if (err != null) {
            // Si al rehacer la cadena no quedó nada en marcha, se sale del modo en directo.
            if (wasLive && !engine.isBroadcasting) stopBroadcast()
            return err
        }
        if (!wasLive) enterLive()
        statusListener?.invoke()
        return null
    }

    /** Detiene una salida; si era la única, detiene la transmisión. */
    fun stopOutput(key: String) {
        if (engine.stopOutput(key)) stopBroadcast() else statusListener?.invoke()
    }

    fun startExtra(p: Protocol, force: Boolean = false): String? = startOutput(p.name, force)
    fun stopExtra(p: Protocol) = stopOutput(p.name)

    fun startNdi(force: Boolean = false): String? = startExtra(Protocol.NDI, force)
    fun stopNdi() = stopExtra(Protocol.NDI)

    private fun enterLive() {
        val i = Intent(this, BroadcastService::class.java).setAction(ACTION_START)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        goForeground()
        acquireLocks()
        main.post(ticker)
    }

    fun stopBroadcast() {
        engine.stopBroadcast()
        releaseLocks()
        main.removeCallbacks(ticker)
        if (inForeground) {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            inForeground = false
        }
        stopSelf()
        statusListener?.invoke()
    }

    private fun goForeground() {
        if (inForeground) return
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            // Fuente 1 por USB y/o una cámara del teléfono (Fuente 2 o Fuente 1): se declaran los tipos que se usan.
            var type = if (engine.settings.source?.type == SourceRef.Type.UVC) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                       else ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (engine.usesPhoneCamera) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (Build.VERSION.SDK_INT >= 30 && engine.settings.audioInput != AudioInput.NONE) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT < 30) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            try {
                startForeground(NOTIF_ID, n, type)
            } catch (e: Exception) {
                AppLog.e("startForeground con tipo $type falló", e)
                startForeground(NOTIF_ID, n)
            }
        } else startForeground(NOTIF_ID, n)
        inForeground = true
    }

    private var ticks = 0
    private val ticker = object : Runnable {
        override fun run() {
            if (!engine.isBroadcasting) return
            updateNotification()
            statusListener?.invoke()
            if (++ticks % 10 == 0) {
                val st = engine.status()
                AppLog.i("Estado: ${st.tally}, tramas de vídeo=${st.videoFramesEncoded}, " +
                    st.outputs.joinToString { "${it.name}=${it.state} ${it.stats.bitrateBps / 1000} kbps, enviadas=${it.stats.framesSent}, descartadas=${it.stats.framesDropped}" } +
                    ", térmico=${thermalLabel()}, batería=$batteryPct%")
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BroadcastPro:stream").apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "BroadcastPro:wifi").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null; wifiLock = null
    }

    private fun registerThermal() {
        if (Build.VERSION.SDK_INT < 29) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val l = PowerManager.OnThermalStatusChangedListener { status -> onThermal(status) }
        pm.addThermalStatusListener(l)
        thermalListener = l
        thermalStatus = pm.currentThermalStatus
    }

    private fun onThermal(status: Int) {
        thermalStatus = status
        if (!engine.settings.thermalProtection || !engine.isBroadcasting) return
        when {
            status >= PowerManager.THERMAL_STATUS_EMERGENCY -> {
                AppLog.e("Temperatura en nivel de emergencia ($status): se detiene la transmisión para proteger el equipo")
                stopBroadcast()
            }
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> { AppLog.w("Temperatura crítica: bitrate al 50 %"); engine.setBitrateFactor(0.5) }
            status >= PowerManager.THERMAL_STATUS_SEVERE -> { AppLog.w("Temperatura severa: bitrate al 70 %"); engine.setBitrateFactor(0.7) }
            else -> engine.setBitrateFactor(1.0)
        }
        statusListener?.invoke()
    }

    fun thermalLabel(): String = when (thermalStatus) {
        0 -> "Normal"; 1 -> "Leve"; 2 -> "Moderada"; 3 -> "Severa"; 4 -> "Crítica"; 5 -> "Emergencia"; 6 -> "Apagado"
        else -> "—"
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        private var warned = false
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            batteryPct = if (level >= 0) level * 100 / scale else -1
            batteryTempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -10) / 10f
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            if (engine.isBroadcasting && !charging && batteryPct in 0..10 && !warned) {
                warned = true
                AppLog.w("Batería baja ($batteryPct %) durante la transmisión")
            }
            if (batteryPct > 15) warned = false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transmisión en curso", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(): Notification {
        val st = engine.status()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BroadcastService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val text = st.outputs.joinToString(" · ") { "${it.name}: ${it.state.name} ${it.stats.bitrateBps / 1000} kbps" }.ifEmpty { st.sourceDescription }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("● ${st.tally.name} · Android Broadcast Pro")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "DETENER", stop).build())
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(NOTIF_ID, buildNotification()) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        releaseLocks()
        main.removeCallbacks(ticker)
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 29) (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).removeThermalStatusListener(it)
        }
        engine.release()
        super.onDestroy()
    }
}
