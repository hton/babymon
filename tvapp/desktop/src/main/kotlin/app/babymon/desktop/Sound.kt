package app.babymon.desktop

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Мягкий сигнал уведомления — те же три ноты, что на ТВ. volume 0..10. */
object Chime {
    private const val RATE = 22050f

    fun play(volume: Int) {
        if (volume <= 0) return
        Thread({
            runCatching {
                val pcm = synth(volume)
                val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { pcm.forEach { putShort(it) } }.array()
                val fmt = AudioFormat(RATE, 16, 1, true, false)
                val line = AudioSystem.getSourceDataLine(fmt)
                line.open(fmt); line.start()
                line.write(bytes, 0, bytes.size)
                line.drain(); line.close()
            }
        }, "chime").apply { isDaemon = true }.start()
    }

    private fun synth(volume: Int): ShortArray {
        val rate = RATE.toInt()
        val notes = doubleArrayOf(659.25, 523.25, 392.0)
        val step = 0.55; val tail = 1.6
        val total = ((step * (notes.size - 1) + tail) * rate).toInt()
        val out = DoubleArray(total)
        notes.forEachIndexed { k, f ->
            val start = (k * step * rate).toInt()
            for (i in 0 until (tail * rate).toInt()) {
                val t = i.toDouble() / rate
                val env = min(1.0, t / 0.06) * exp(-t / 0.45)
                val v = sin(2 * PI * f * t) + 0.15 * sin(4 * PI * f * t)
                if (start + i < total) out[start + i] += env * v
            }
        }
        val amp = 0.035 * volume.coerceIn(0, 10) * Short.MAX_VALUE
        return ShortArray(total) { i ->
            val fade = min(1.0, (total - i).toDouble() / (0.05 * rate))
            (out[i] / 1.3 * amp * fade).toInt().coerceIn(-32767, 32767).toShort()
        }
    }
}

/**
 * «Слушать» комнату через динамики Mac. Микрофон камеры тихий — автоусиление до ~−6 дБ (не больше ×16),
 * плавно, с мягким ограничением громких звуков (как AutoGain на ТВ). Распознавание плача получает звук без усиления.
 */
class Listener {
    @Volatile var enabled = false
        set(v) { field = v; if (!v) close() }
    @Volatile var gain = 1f; private set
    private var line: SourceDataLine? = null
    private var rate = 0; private var channels = 0
    private var bytes = ByteArray(0)

    @Synchronized
    fun feed(pcm: ShortArray, n: Int, sampleRate: Int, ch: Int) {
        if (!enabled || n == 0) return
        if (line == null || rate != sampleRate || channels != ch) {
            close()
            val fmt = AudioFormat(sampleRate.toFloat(), 16, ch, true, false)
            line = runCatching { AudioSystem.getSourceDataLine(fmt).apply { open(fmt, sampleRate * ch * 2 / 2); start() } }.getOrNull() ?: return
            rate = sampleRate; channels = ch
        }
        var peak = 1
        for (i in 0 until n) peak = maxOf(peak, abs(pcm[i].toInt()))
        val target = (TARGET / peak).coerceIn(1f, MAX_GAIN)
        gain += (target - gain) * (if (target < gain) 0.5f else 0.05f)
        if (bytes.size < n * 2) bytes = ByteArray(n * 2)
        for (i in 0 until n) {
            var v = pcm[i] * gain
            if (v > LIMIT) v = LIMIT + (v - LIMIT) * 0.2f else if (v < -LIMIT) v = -LIMIT + (v + LIMIT) * 0.2f
            val s = v.coerceIn(-32768f, 32767f).toInt()
            bytes[2 * i] = s.toByte(); bytes[2 * i + 1] = (s shr 8).toByte()
        }
        val l = line ?: return
        // отстаём (буфер полон) — лучше пропустить кусок, чем копить задержку
        if (l.available() >= n * 2) l.write(bytes, 0, n * 2)
    }

    @Synchronized
    private fun close() { line?.let { runCatching { it.stop(); it.close() } }; line = null }

    companion object {
        const val MAX_GAIN = 16f
        const val TARGET = 16000f
        const val LIMIT = 24000f
    }
}
