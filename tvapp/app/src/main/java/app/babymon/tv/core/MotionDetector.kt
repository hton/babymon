package app.babymon.tv.core

/**
 * Детектор движения: попиксельная модель фона (среднее + дисперсия), как упрощённый MOG2.
 *  - шум ИК-матрицы гасится размытием 5x5 и порогом в «сигмах»;
 *  - если пиксель «движется» дольше absorbSec — это переставленный предмет, он вливается в фон
 *    (MOG2 делает это добавлением новой гауссианы);
 *  - если изменилась большая часть кадра (свет, ИК, кто-то у объектива) — фон переобучается.
 * Скорость обучения фона задана во времени (historySec), а не в кадрах — одинаково при 2 и при 15 к/с.
 */
class MotionDetector(
    private val historySec: Double = 35.0,
    private val varThreshold: Float = 25f,
    private val globalResetRatio: Float = 0.5f,
    private val warmupSec: Double = 3.0,
    private val absorbSec: Double = 4.0,
) {
    class Result(val fg: ByteArray, val w: Int, val h: Int, val globalRatio: Float,
                 val reset: Boolean, val warmingUp: Boolean)

    private var w = 0
    private var h = 0
    private var mean = FloatArray(0)
    private var variance = FloatArray(0)
    private var fgSince = DoubleArray(0)   // с какого времени пиксель непрерывно «движется» (NaN — не движется)
    private var frames = 0
    private var lastTs = 0.0
    private var warmUntil = 0.0
    var resets = 0
        private set

    private fun init(g: FloatArray, ts: Double) {
        mean = g.copyOf()
        variance = FloatArray(g.size) { VAR_INIT }
        fgSince = DoubleArray(g.size) { Double.NaN }
        frames = 1
        lastTs = ts
        warmUntil = ts + warmupSec
    }

    /** Забыть фон: следующий кадр начнёт обучение заново (после перерыва в кадрах картинка может быть другой). */
    fun restart() { mean = FloatArray(0) }

    /** gray — яркость 0..255 размера w*h (ByteArray, беззнаковые значения). */
    fun process(ts: Double, gray: ByteArray, width: Int, height: Int): Result {
        val g = blur5(gray, width, height)
        if (width != w || height != h || mean.size != g.size) {
            w = width; h = height
            init(g, ts)
            return Result(ByteArray(w * h), w, h, 0f, false, true)
        }
        frames++
        val dt = (ts - lastTs).coerceIn(0.0, 2.0); lastTs = ts
        // сначала учимся быстро (1/2, 1/4, …), затем — со скоростью «забываем фон за historySec»
        val alpha = maxOf(1f / (2 * frames), (dt / historySec).toFloat()).coerceAtMost(0.5f)
        val n = w * h
        val raw = ByteArray(n)
        var cnt = 0
        for (i in 0 until n) {
            val d = g[i] - mean[i]
            val d2 = d * d
            if (d2 > varThreshold * variance[i]) {
                raw[i] = 1
                cnt++
                if (fgSince[i].isNaN()) fgSince[i] = ts
                else if (ts - fgSince[i] > absorbSec) {   // стоит на месте слишком долго — это уже фон
                    mean[i] = g[i]; variance[i] = VAR_INIT; fgSince[i] = Double.NaN
                }
            } else {
                fgSince[i] = Double.NaN
                mean[i] += alpha * d
                variance[i] = (variance[i] + alpha * (d2 - variance[i])).coerceIn(VAR_MIN, VAR_MAX)
            }
        }
        val globalRatio = cnt.toFloat() / n
        val warming = ts < warmUntil
        if (!warming && globalRatio > globalResetRatio) {
            init(g, ts)
            resets++
            return Result(ByteArray(n), w, h, globalRatio, true, true)
        }
        if (warming) return Result(ByteArray(n), w, h, globalRatio, false, true)
        return Result(Masks.open3(raw, w, h), w, h, globalRatio, false, false)
    }

    companion object {
        // как в MOG2: fVarInit=15, fVarMin=4, fVarMax=5*fVarInit
        const val VAR_INIT = 15f
        const val VAR_MIN = 4f
        const val VAR_MAX = 75f

        /** Размытие 5x5 (box, раздельное). */
        fun blur5(src: ByteArray, w: Int, h: Int): FloatArray {
            val tmp = FloatArray(w * h)
            val out = FloatArray(w * h)
            for (y in 0 until h) {
                val r = y * w
                var s = 0
                for (x in -2..2) s += src[r + x.coerceIn(0, w - 1)].toInt() and 0xff
                for (x in 0 until w) {
                    tmp[r + x] = s / 5f
                    val add = (x + 3).coerceAtMost(w - 1)
                    val sub = (x - 2).coerceAtLeast(0)
                    s += (src[r + add].toInt() and 0xff) - (src[r + sub].toInt() and 0xff)
                }
            }
            for (x in 0 until w) {
                var s = 0f
                for (y in -2..2) s += tmp[y.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    out[y * w + x] = s / 5f
                    val add = (y + 3).coerceAtMost(h - 1)
                    val sub = (y - 2).coerceAtLeast(0)
                    s += tmp[add * w + x] - tmp[sub * w + x]
                }
            }
            return out
        }
    }
}
