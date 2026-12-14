package app.babymon.tv.core

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Плач по звуку с камеры (моно, PCM 16 бит; у Tapo — 8 кГц).
 *
 * Кусок 50 мс считается «плачем», если он:
 *  - громкий: на LOUD_DB выше привычного фона комнаты (фон подстраивается сам) и не тише MIN_DBFS;
 *  - голосовой с высоким тоном: основной тон 280–750 Гц (у младенца 300–600 Гц, у взрослых 85–250 Гц,
 *    поэтому разговор и телевизор в основном отсекаются).
 * Тревога — если «плача» набралось ≥ needSec за последние windowSec (плач идёт сериями с паузами на вдох),
 * дальше — пауза cooldownSec.
 */
class CryDetector(
    private val sampleRate: Int = 8000,
    private val needSec: Double = 3.0,
    private val windowSec: Double = 10.0,
    private val cooldownSec: Double = 120.0,
    private val onCry: (Double) -> Unit,
) {
    private val frameLen = sampleRate / 20                  // 50 мс
    private val buf = FloatArray(frameLen)
    private var fill = 0
    private var t = 0.0                                      // время от начала потока, с (по числу отсчётов)
    private val cryTimes = ArrayDeque<Double>()
    private var lastAlert = -1e9

    /** Привычный уровень шума комнаты, дБ от полной шкалы. */
    var floorDb = -60.0; private set
    /** Уровень последнего куска, дБ. */
    @Volatile var levelDb = -90.0; private set
    /** Основной тон последнего голосового куска, Гц (0 — не голос). */
    @Volatile var pitchHz = 0.0; private set
    /**
     * Сглаженная доля громких кусков за последние ~0,5 с (0…1). Треск — одиночные щелчки — её почти не поднимает,
     * тихий фон комнаты не громкий вовсе; «шум» на экране — только когда громко держится.
     */
    @Volatile var noise = 0.0; private set
    /** Для экрана: в комнате слышно что-то заметное (не треск и не тихий фон). */
    val noisy get() = noise >= 0.5
    /** Сколько секунд «плача» в текущем окне. */
    @Volatile var crySeconds = 0.0; private set
    /** Сколько секунд подряд звук «цифрово ровный» (точные нули). */
    @Volatile var flatSeconds = 0.0; private set
    /** С подключения был хоть один настоящий звук — микрофон точно работает. */
    @Volatile var heardSound = false; private set
    /**
     * Микрофон камеры, судя по звуку, выключен: с подключения не было ни одного звука MIC_OFF_SEC подряд.
     * Tapo в тихой комнате сама глушит шум и шлёт точные нули по 20 с и дольше (замерено), поэтому
     * короткая или даже долгая тишина после хоть одного звука — это шумоподавление, а не выключенный микрофон.
     */
    val micOff get() = !heardSound && flatSeconds >= MIC_OFF_SEC
    /** Секунд звука от начала (часы детектора). */
    val clock get() = t

    fun reset() { fill = 0; cryTimes.clear(); crySeconds = 0.0 }

    fun process(pcm: ShortArray, n: Int = pcm.size) {
        for (i in 0 until n) {
            buf[fill++] = pcm[i] / 32768f
            if (fill == frameLen) { frame(); fill = 0 }
        }
    }

    private fun frame() {
        t += frameLen.toDouble() / sampleRate
        var e = 0.0; var mean = 0.0
        for (v in buf) mean += v
        mean /= frameLen
        for (i in buf.indices) { buf[i] -= mean.toFloat(); e += buf[i] * buf[i] }
        val db = 10 * log10(e / frameLen + 1e-12)
        levelDb = db
        // настоящий микрофон всегда шумит хоть немного; одинаковые отсчёты — камера отдаёт «заглушку»
        flatSeconds = if (db < -100) flatSeconds + frameLen.toDouble() / sampleRate else 0.0
        if (db >= -100) heardSound = true
        // фон: быстро вниз, медленно вверх (≈ полминуты), чтобы долгий плач не стал «фоном» сразу
        floorDb = if (db < floorDb) floorDb + (db - floorDb) * 0.2 else floorDb + (db - floorDb) * 0.002
        val loud = db > floorDb + LOUD_DB && db > MIN_DBFS
        noise = noise * 0.9 + (if (loud) 0.1 else 0.0)
        pitchHz = if (loud) pitch() else 0.0
        val cry = loud && pitchHz in MIN_F0..MAX_F0
        if (cry) cryTimes.addLast(t)
        while (cryTimes.isNotEmpty() && cryTimes.first() < t - windowSec) cryTimes.removeFirst()
        crySeconds = cryTimes.size * frameLen.toDouble() / sampleRate
        if (crySeconds >= needSec && t - lastAlert >= cooldownSec) {
            lastAlert = t
            onCry(crySeconds)
        }
    }

    /** Основной тон автокорреляцией: наименьшая задержка с корреляцией ≥ 0.85 от лучшей (без ошибок октавы). */
    private fun pitch(): Double {
        val minLag = sampleRate / 1000                     // 1000 Гц
        val maxLag = sampleRate / 70                       // 70 Гц
        val r = DoubleArray(maxLag + 1)
        var best = 0.0
        for (lag in minLag..maxLag) {
            var s = 0.0; var a = 0.0; var b = 0.0
            for (i in 0 until frameLen - lag) { val x = buf[i]; val y = buf[i + lag]; s += x * y; a += x * x; b += y * y }
            r[lag] = if (a > 0 && b > 0) s / sqrt(a * b) else 0.0
            if (r[lag] > best) best = r[lag]
        }
        if (best < VOICED) return 0.0
        for (lag in minLag..maxLag) {
            val isPeak = r[lag] >= r[lag - 1] && (lag == maxLag || r[lag] >= r[lag + 1])
            if (isPeak && r[lag] >= 0.85 * best) return sampleRate.toDouble() / lag
        }
        return 0.0
    }

    companion object {
        /** Тишина с самого подключения дольше этого — микрофон выключен (5 мин). */
        const val MIC_OFF_SEC = 300.0
        const val LOUD_DB = 12.0
        const val MIN_DBFS = -45.0
        const val VOICED = 0.55
        const val MIN_F0 = 280.0
        const val MAX_F0 = 750.0

        /** G.711 A-law → PCM16 (если звук приходит не декодированным). */
        fun alawToPcm(a: Int): Short {
            var v = a xor 0x55
            val sign = v and 0x80
            val exp = (v shr 4) and 0x07
            val mant = v and 0x0F
            var s = (mant shl 4) + 8
            if (exp != 0) s = (s + 0x100) shl (exp - 1)
            v = if (sign != 0) s else -s
            return v.toShort()
        }
    }
}
