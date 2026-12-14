package app.babymon.tv.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Мягкий тихий сигнал вместо системного звука уведомления: три низкие ноты «колокольчика»
 * с плавным нарастанием и долгим затуханием, без резкой атаки. volume 0..10 (0 — без звука).
 */
object SoftChime {
    private const val RATE = 22050

    fun play(volume: Int) {
        if (volume <= 0) return
        Thread {
            runCatching {
                val pcm = synth(volume)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / RATE + 200)
                track.release()
            }
        }.start()
    }

    /** Ноты ми-до-соль малой/первой октавы (659, 523, 392 Гц) — низко и спокойно. */
    fun synth(volume: Int): ShortArray {
        val notes = doubleArrayOf(659.25, 523.25, 392.0)
        val step = 0.55; val tail = 1.6
        val total = ((step * (notes.size - 1) + tail) * RATE).toInt()
        val out = DoubleArray(total)
        notes.forEachIndexed { k, f ->
            val start = (k * step * RATE).toInt()
            for (i in 0 until (tail * RATE).toInt()) {
                val t = i.toDouble() / RATE
                val attack = min(1.0, t / 0.06)                  // 60 мс плавного нарастания
                val env = attack * exp(-t / 0.45)
                val v = sin(2 * PI * f * t) + 0.15 * sin(4 * PI * f * t)
                if (start + i < total) out[start + i] += env * v
            }
        }
        val amp = 0.035 * volume.coerceIn(0, 10) * Short.MAX_VALUE   // 3 из 10 ≈ 10% полной громкости
        return ShortArray(total) { i ->
            val fade = min(1.0, (total - i).toDouble() / (0.05 * RATE))
            (out[i] / 1.3 * amp * fade).toInt().coerceIn(-32767, 32767).toShort()
        }
    }
}
