package com.broadcastpro.core.output

import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.media.VideoConfig
import com.broadcastpro.core.stats.TransportStats
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Base de las salidas: cada salida tiene su propia cola y su hilo de envío para que
 * una red lenta no bloquee al codificador ni a otras salidas.
 * Si la cola se llena se descartan fotogramas de vídeo hasta el siguiente fotograma
 * clave (nunca se envía un fotograma P sin su referencia) y se cuentan como perdidos.
 */
abstract class BaseSink(override val name: String, private val maxQueuedFrames: Int = 90) : OutputSink {
    @Volatile final override var state: SinkState = SinkState.IDLE
        private set
    final override val stats = TransportStats()

    protected var listener: SinkListener? = null
    @Volatile protected var videoConfig: VideoConfig? = null
    @Volatile protected var audioConfig: AudioConfig? = null

    private val queue = LinkedBlockingDeque<EncodedFrame>()
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var waitKeyFrame = true

    final override fun start(listener: SinkListener) {
        this.listener = listener
        running = true
        waitKeyFrame = true
        onStart()
        worker = Thread({ loop() }, "sink-$name").apply { priority = Thread.MAX_PRIORITY - 1; start() }
    }

    final override fun stop() {
        running = false
        worker?.interrupt()
        try { worker?.join(2000) } catch (_: InterruptedException) {}
        worker = null
        queue.clear()
        try { onStop() } catch (_: Exception) {}
        setState(SinkState.STOPPED, null)
    }

    override fun onVideoConfig(config: VideoConfig) { videoConfig = config; onConfigChanged() }
    override fun onAudioConfig(config: AudioConfig) { audioConfig = config; onConfigChanged() }

    final override fun onFrame(frame: EncodedFrame) {
        if (!running) return
        if (queue.size >= maxQueuedFrames) {
            // Congestión: se vacía la cola y se espera al siguiente fotograma clave.
            stats.framesDropped.addAndGet(queue.size.toLong())
            queue.clear()
            waitKeyFrame = true
            listener?.requestKeyFrame()
        }
        if (frame.kind == MediaKind.VIDEO && waitKeyFrame) {
            if (!frame.isKeyFrame) { stats.framesDropped.incrementAndGet(); return }
            waitKeyFrame = false
        }
        if (frame.kind == MediaKind.VIDEO) latestVideoPtsUs = frame.ptsUs
        queue.offer(frame)
        if (frame.kind == MediaKind.VIDEO) updateBacklog()
    }

    /** Marca de tiempo del último vídeo recibido del codificador (para que una salida lenta sepa cuánto se retrasa). */
    @Volatile protected var latestVideoPtsUs: Long = Long.MIN_VALUE
        private set

    @Volatile private var lastSentVideoPtsUs: Long = Long.MIN_VALUE

    private fun updateBacklog() {
        val a = latestVideoPtsUs; val b = lastSentVideoPtsUs
        stats.backlogMs = if (a == Long.MIN_VALUE || b == Long.MIN_VALUE || queue.isEmpty()) 0 else ((a - b) / 1000).coerceAtLeast(0)
    }

    /** Fuerza que el siguiente vídeo enviado empiece en fotograma clave (p. ej. tras reconectar). */
    protected fun resyncOnKeyFrame() {
        waitKeyFrame = true
        queue.clear()
        listener?.requestKeyFrame()
    }

    private fun loop() {
        while (running) {
            val f = try { queue.poll(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
            try {
                if (f == null) { if (queue.isEmpty()) stats.backlogMs = 0; onIdle() } else {
                    send(f)
                    stats.framesSent.incrementAndGet()
                    if (f.kind == MediaKind.VIDEO) { lastSentVideoPtsUs = f.ptsUs; updateBacklog() }
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                stats.sendErrors.incrementAndGet()
                onSendError(e)
            }
        }
    }

    protected fun setState(s: SinkState, message: String?) {
        if (state == s && message == null) return
        state = s
        listener?.onStateChanged(this, s, message)
    }

    protected open fun onStart() {}
    protected open fun onStop() {}
    protected open fun onConfigChanged() {}
    protected open fun onIdle() {}
    protected open fun onSendError(e: Exception) { setState(SinkState.ERROR, e.message) }
    /** Se ejecuta en el hilo de envío de la salida. */
    protected abstract fun send(frame: EncodedFrame)
}
