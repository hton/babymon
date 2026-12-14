package app.babymon.tv.android

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource

/** Минимальная задержка буфера: для наблюдения важна «живость», а не плавность. */
@OptIn(UnstableApi::class)
fun lowLatencyLoadControl() = DefaultLoadControl.Builder()
    .setBufferDurationsMs(500, 2000, 250, 250)
    .build()

@OptIn(UnstableApi::class)
fun rtspMediaSource(url: String) = RtspMediaSource.Factory()
    .setForceUseRtpTcp(true)      // по Wi-Fi TCP надёжнее UDP
    .setTimeoutMs(8000)
    .createMediaSource(MediaItem.fromUri(url))

/**
 * Поток с камеры для анализа: ExoPlayer (аппаратный декодер) → Surface от GlFrameReader.
 * Свой поток (Looper), переподключение при ошибках и при «замёрзшем» видео.
 */
@OptIn(UnstableApi::class)
class RtspSource(
    private val ctx: Context,
    private val url: String,
    private val surface: Surface,
    private val lastFrameAt: () -> Long,
    /** Копия звука для распознавания плача (null — звук не нужен, не декодируем). */
    private val audioTap: androidx.media3.exoplayer.audio.TeeAudioProcessor.AudioBufferSink? = null,
    private val onState: (String) -> Unit,
) {
    /** Слушать комнату через динамики ТВ (звук этого же потока). */
    @Volatile var listen = false
        set(v) { field = v; handler.post { player?.volume = volumeNow() } }
    /** Телефон в фоне или с выключенным экраном: в динамик не выводим, но звук по-прежнему декодируется и анализируется (плач). */
    @Volatile var muted = false
        set(v) { field = v; handler.post { player?.volume = volumeNow() } }
    private fun volumeNow() = if (listen && !muted) 1f else 0f
    /** Автоусиление тихого микрофона камеры для прослушивания. */
    val gain = AutoGain()

    private val thread = HandlerThread("rtsp-analysis", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val handler = Handler(thread.looper)
    private var player: ExoPlayer? = null
    @Volatile private var stopped = false
    private var connectAt = 0L        // когда начали текущее подключение
    private var failures = 0          // неудачных попыток подряд — для паузы между ними

    fun start() = handler.post { connect(); handler.postDelayed(watchdog, WATCHDOG_MS) }

    fun stop() {
        stopped = true
        handler.post {
            handler.removeCallbacksAndMessages(null)
            player?.release(); player = null
            thread.quitSafely()
        }
    }

    private fun connect() {
        if (stopped) return
        handler.removeCallbacks(reconnect)
        onState(if (failures == 0) "подключение…" else "подключение… (попытка ${failures + 1})")
        player?.release()
        connectAt = android.os.SystemClock.elapsedRealtime()
        player = ExoPlayer.Builder(ctx, softwareDecoderFirst(ctx, audioTap, if (audioTap != null) gain else null))
            .setLooper(thread.looper)
            .setLoadControl(lowLatencyLoadControl())
            .build().apply {
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, audioTap == null)   // звук — только для плача/прослушивания
                    .build()
                volume = volumeNow()
                setVideoSurface(surface)
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        Log.w(TAG, "ошибка потока: ${error.errorCodeName}")
                        reconnectLater("нет связи с камерой")
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) onState("подключено")
                        if (state == Player.STATE_ENDED) reconnectLater("камера прервала поток")
                    }
                })
                setMediaSource(rtspMediaSource(url))
                playWhenReady = true
                prepare()
            }
    }

    /** Повтор с растущей паузой: 3, 6, 12, 20, 20… с — бесконечно, пока камера не появится. */
    private fun reconnectLater(why: String) {
        if (stopped) return
        val delay = minOf(3_000L shl minOf(failures, 3), 20_000L)
        failures++
        // сначала сообщаем «нет связи»: при закрытии плеер может выдать застрявший кадр — он не должен считаться живым
        onState("$why — повтор через ${delay / 1000} с")
        player?.release(); player = null
        handler.removeCallbacks(reconnect)
        handler.postDelayed(reconnect, delay)
    }

    private val reconnect = Runnable { connect() }

    /**
     * Сторож: если с начала подключения (или с последнего кадра) кадров нет дольше 8 с — в любом состоянии плеера
     * (камеру выключили, Wi-Fi «залип», подключение зависло без ошибки) — переподключаемся с паузой.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (stopped) return
            val now = android.os.SystemClock.elapsedRealtime()
            val last = maxOf(lastFrameAt(), connectAt)
            if (player != null && now - last > STALL_MS) {
                Log.w(TAG, "кадров нет ${(now - last) / 1000} с — переподключение")
                reconnectLater("камера не отвечает")
            } else if (player != null && lastFrameAt() > connectAt) failures = 0    // кадры идут — связь в порядке
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    companion object {
        private const val TAG = "RtspSource"
        private const val WATCHDOG_MS = 2000L
        private const val STALL_MS = 8000L
    }
}

/**
 * Для анализа — программный декодер Android (маленький поток 640×360 он тянет легко).
 * Аппаратный видеодекодер у ТВ-приставок один на всех: если его держит видеоняня, YouTube и фильмам его не хватает.
 * Если программного декодера нет — берём аппаратный.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun softwareDecoderFirst(
    ctx: android.content.Context,
    audioTap: androidx.media3.exoplayer.audio.TeeAudioProcessor.AudioBufferSink? = null,
    gain: AutoGain? = null,
): androidx.media3.exoplayer.DefaultRenderersFactory {
    val selector = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
        androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            // и на телефоне: аппаратный декодер при выключенном экране бывает притормаживают — поток 640×360 программно дешевле
            .sortedBy { if (it.softwareOnly) 0 else 1 }
    }
    // audioTap — копия звука (PCM) для распознавания плача; в динамики звук идёт, только если громкость плеера > 0
    val f = if (audioTap == null) androidx.media3.exoplayer.DefaultRenderersFactory(ctx)
    else object : androidx.media3.exoplayer.DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean) =
            androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                .setAudioProcessors(listOfNotNull(androidx.media3.exoplayer.audio.TeeAudioProcessor(audioTap), gain).toTypedArray())
                .build()
    }
    return f.setMediaCodecSelector(selector).setEnableDecoderFallback(true)
}
