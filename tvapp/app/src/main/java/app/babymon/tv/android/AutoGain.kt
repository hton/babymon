package app.babymon.tv.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Автоусиление звука комнаты для прослушивания: микрофон камеры пишет тихо (пики около −33 дБ),
 * поэтому поднимаем громкость до ~−6 дБ, но не больше чем в MAX_GAIN раз (иначе тишина превратится в шипение).
 * Усиление меняется плавно; громкие звуки не перегружаются — мягкое ограничение.
 * Распознаватель плача получает звук ДО усиления (TeeAudioProcessor стоит раньше).
 */
@OptIn(UnstableApi::class)
class AutoGain : BaseAudioProcessor() {
    @Volatile var enabled = true
    /** Текущее усиление (раз). */
    @Volatile var gain = 1f; private set

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining()
        if (n == 0) return
        val out = replaceOutputBuffer(n)
        val src = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.LITTLE_ENDIAN)
        // пик куска → целевое усиление
        var peak = 1
        val start = src.position()
        for (i in start until start + n step 2) peak = maxOf(peak, abs(src.getShort(i).toInt()))
        val target = if (enabled) (TARGET / peak).coerceIn(1f, MAX_GAIN) else 1f
        // вниз — быстро (не оглушить), вверх — медленно (не «накачивать» тишину)
        gain += (target - gain) * (if (target < gain) 0.5f else 0.05f)
        val g = gain
        while (src.hasRemaining()) {
            var v = src.short * g
            if (v > LIMIT) v = LIMIT + (v - LIMIT) * 0.2f else if (v < -LIMIT) v = -LIMIT + (v + LIMIT) * 0.2f
            out.putShort(v.coerceIn(-32768f, 32767f).toInt().toShort())
        }
        out.flip()
    }

    companion object {
        const val MAX_GAIN = 16f          // +24 дБ
        const val TARGET = 16000f         // ≈ −6 дБ
        const val LIMIT = 24000f
    }
}
