package app.babymon.desktop

import app.babymon.tv.core.Logger
import app.babymon.tv.core.monoMs
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegLogCallback
import org.bytedeco.javacv.Frame
import org.bytedeco.javacv.FrameGrabber
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * Одно подключение к камере (RTSP через FFmpeg) — и для просмотра, и для анализа, и для звука.
 * У Tapo мало одновременных трансляций: Mac занимает одну, а не две, как ТВ и телефон.
 *
 * - Кадр для экрана — в полном размере потока (latest).
 * - Кадр для анализа — уменьшенный до 640×360 RGBA, не чаще analysisIntervalMs.
 * - Звук — PCM 16 бит (камера шлёт G.711, FFmpeg раскодирует).
 * Обрыв — переподключение с растущей паузой (3, 6, 12, 20 с…). Повис (кадров нет 8 с) — тоже.
 */
class CameraSource(
    private val url: String,
    private val host: String,
    private val port: Int,
    private val onAnalysisFrame: (rgba: ByteArray, w: Int, h: Int) -> Unit,
    private val onAudio: (pcm: ShortArray, n: Int, rate: Int, channels: Int) -> Unit,
    private val onState: (state: String, connected: Boolean) -> Unit,
) {
    /** Последний кадр для экрана (меняется на новый объект каждый кадр — рисовать можно без блокировок). */
    val latest = AtomicReference<BufferedImage?>(null)
    @Volatile var analysisIntervalMs = 500L
    @Volatile var lastFrameAt = 0L; private set
    @Volatile var framesIn = 0; private set
    /** Причина, почему видео нет (для экрана); null — видео идёт или ещё подключаемся. */
    @Volatile var problem: String? = null; private set

    @Volatile private var stopped = false
    @Volatile private var grabber: FFmpegFrameGrabber? = null
    private var thread: Thread? = null
    private var failures = 0
    private var lastAnalysisAt = 0L
    // буферы кадров по кругу: пока экран рисует один, пишем в другой
    private val pool = arrayOfNulls<BufferedImage>(3)
    private var poolIdx = 0

    fun start() {
        thread = Thread({ loop() }, "camera").apply { isDaemon = true; start() }
        Thread({ watchdog() }, "camera-watch").apply { isDaemon = true; start() }
    }

    fun stop() {
        stopped = true
        thread?.interrupt()
        runCatching { grabber?.close() }
    }

    private fun loop() {
        avutil.av_log_set_level(avutil.AV_LOG_ERROR)
        while (!stopped) {
            onState("подключение…", false)
            val ok = runCatching { session() }.onFailure { if (!stopped) Logger.w(TAG, "камера: ${it.message}") }.isSuccess
            if (stopped) break
            if (ok) failures = 0
            val delay = minOf(3_000L shl minOf(failures, 3), 20_000L)
            failures++
            problem = diagnose()
            onState("нет связи — повтор через ${delay / 1000} с", false)
            try { Thread.sleep(delay) } catch (_: InterruptedException) { if (stopped) break }
        }
        onState("остановлено", false)
    }

    /** Почему нет видео: камера в сети, но не отдаёт поток — чаще всего занято слишком много трансляций. */
    private fun diagnose(): String {
        val reachable = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 3000) }; true }.getOrDefault(false)
        return if (reachable) "Нет видео: камера показывает видео ограниченному числу устройств одновременно.\n" +
            "Закройте приложение или Tapo на другом устройстве — видео появится само."
        else "Камера не отвечает ($host). Проверьте питание и Wi-Fi камеры."
    }

    private fun session() {
        val g = FFmpegFrameGrabber(url).apply {
            format = "rtsp"
            setOption("rtsp_transport", "tcp")
            setOption("timeout", "6000000")          // мкс: нет данных 6 с — ошибка (иначе зависнет навсегда)
            setOption("fflags", "nobuffer")
            setOption("flags", "low_delay")
            setOption("analyzeduration", "2000000")
            pixelFormat = avutil.AV_PIX_FMT_BGR24
            sampleMode = FrameGrabber.SampleMode.SHORT
        }
        grabber = g
        try {
            g.start()
            Logger.i(TAG, "камера: видео ${g.imageWidth}×${g.imageHeight}, звук ${g.sampleRate} Гц × ${g.audioChannels}")
            var first = true
            while (!stopped) {
                val f = g.grab() ?: break
                if (f.image != null) {
                    if (first) { first = false; problem = null; failures = 0; onState("подключено", true) }
                    onVideo(f)
                } else if (f.samples != null) onAudioFrame(f, g)
            }
        } finally {
            grabber = null
            runCatching { g.close() }
        }
    }

    private fun onVideo(f: Frame) {
        val w = f.imageWidth; val h = f.imageHeight
        val src = f.image[0] as ByteBuffer
        val stride = f.imageStride
        var img = pool[poolIdx]
        if (img == null || img.width != w || img.height != h) { img = BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR); pool[poolIdx] = img }
        poolIdx = (poolIdx + 1) % pool.size
        val dst = (img.raster.dataBuffer as DataBufferByte).data
        val row = w * 3
        val s = src.duplicate()
        if (stride == row) { s.position(0); s.get(dst, 0, row * h) }
        else for (y in 0 until h) { s.position(y * stride); s.get(dst, y * row, row) }
        latest.set(img)
        lastFrameAt = monoMs(); framesIn++
        val now = lastFrameAt
        if (now - lastAnalysisAt >= analysisIntervalMs) {
            lastAnalysisAt = now
            onAnalysisFrame(downscale(dst, w, h, AW, AH), AW, AH)
        }
    }

    private var audioBuf = ShortArray(0)
    private fun onAudioFrame(f: Frame, g: FFmpegFrameGrabber) {
        val sb = (f.samples[0] as? ShortBuffer)?.duplicate() ?: return
        val n = sb.remaining()
        if (audioBuf.size < n) audioBuf = ShortArray(n)
        sb.get(audioBuf, 0, n)
        onAudio(audioBuf, n, f.sampleRate.takeIf { it > 0 } ?: g.sampleRate, maxOf(1, f.audioChannels))
    }

    /** Кадры перестали приходить при «живом» соединении — закрываем, цикл подключится заново. */
    private fun watchdog() {
        while (!stopped) {
            try { Thread.sleep(2000) } catch (_: InterruptedException) { return }
            val g = grabber ?: continue
            if (lastFrameAt > 0 && monoMs() - lastFrameAt > 8000 && framesIn > 0) {
                Logger.w(TAG, "камера: кадров нет 8 с — переподключаюсь")
                lastFrameAt = 0
                runCatching { g.close() }
            }
        }
    }

    companion object {
        private const val TAG = "Babymon"
        const val AW = 640
        const val AH = 360

        init { runCatching { FFmpegLogCallback.setLevel(avutil.AV_LOG_ERROR) } }

        /** BGR w×h → RGBA ow×oh (среднее по блоку). Для анализа: размер как у потока 640×360 на ТВ. */
        fun downscale(bgr: ByteArray, w: Int, h: Int, ow: Int, oh: Int): ByteArray {
            val out = ByteArray(ow * oh * 4)
            for (oy in 0 until oh) {
                val y0 = oy * h / oh; val y1 = maxOf(y0 + 1, (oy + 1) * h / oh)
                for (ox in 0 until ow) {
                    val x0 = ox * w / ow; val x1 = maxOf(x0 + 1, (ox + 1) * w / ow)
                    var r = 0; var g = 0; var b = 0; var n = 0
                    // не больше 4×4 отсчётов на блок — достаточно для анализа и быстро
                    val sy = maxOf(1, (y1 - y0) / 4); val sx = maxOf(1, (x1 - x0) / 4)
                    var y = y0
                    while (y < y1) {
                        var i = (y * w + x0) * 3
                        var x = x0
                        while (x < x1) {
                            b += bgr[i].toInt() and 0xff; g += bgr[i + 1].toInt() and 0xff; r += bgr[i + 2].toInt() and 0xff
                            n++; x += sx; i += 3 * sx
                        }
                        y += sy
                    }
                    val o = (oy * ow + ox) * 4
                    out[o] = (r / n).toByte(); out[o + 1] = (g / n).toByte(); out[o + 2] = (b / n).toByte(); out[o + 3] = -1
                }
            }
            return out
        }
    }
}
