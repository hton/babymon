package app.babymon.tv.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Особые точки кадра (XFeat): где (в кадре 320×180) и чем каждая выделяется (64 числа, длина 1).
 * Сравнение двух кадров — пары точек с похожими описаниями, затем общий для них сдвиг (гомография).
 * Устойчиво к свету (день / лампа), людям в кадре и повторяющемуся узору лучше уменьшенных картинок.
 */
class Feats(val n: Int, val xy: FloatArray, val desc: FloatArray)

/** Сравнение кадра с опорным: сколько точек сошлось и где центр кадра на опорном (в долях ширины/высоты от центра). */
class Hit(val n: Int, val ox: Float, val oy: Float)

/**
 * XFeat (Potje et al., CVPR 2024; Apache-2.0) через ONNX Runtime. Вход сети — серый кадр 320×176 (из 320×180 без
 * двух строк сверху и снизу), выход — карта точек 1/8 и описания 1/8. Отбор точек — как в оригинале
 * (softmax 65 каналов → карта, локальные максимумы 5×5, лучшие [TOP_K]).
 * Сравнение описаний — тоже в ONNX Runtime (одно умножение матриц на все опорные кадры): на Java медленнее в 15 раз.
 * Один поток: на Mi Box кадр ≈ 0,3 с, сравнение ≈ 15 мс на опорный кадр.
 */
class XFeat(model: ByteArray, matcher: ByteArray, threads: Int = 1) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment().also { runCatching { it.setTelemetry(false) } }
    private val opts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val net = env.createSession(model, opts)
    private val mm = env.createSession(matcher, opts)
    @Volatile var lastMs = 0L; private set

    /** Точки серого кадра 320×180 ([gray]). */
    @Synchronized
    fun extract(gray: ByteArray): Feats {
        val t0 = monoMs()
        val img = FloatArray(NW * NH)
        for (y in 0 until NH) { val s = (y + CROP) * GW; val d = y * NW; for (x in 0 until NW) img[d + x] = (gray[s + x].toInt() and 0xff).toFloat() }
        val f = OnnxTensor.createTensor(env, FloatBuffer.wrap(img), longArrayOf(1, 1, NH.toLong(), NW.toLong())).use { t ->
            net.run(mapOf("img" to t)).use { r ->
                post(floats(r.get(0) as OnnxTensor), floats(r.get(1) as OnnxTensor), floats(r.get(2) as OnnxTensor))
            }
        }
        lastMs = monoMs() - t0
        return f
    }

    /** Кадр [q] против каждого из [keys]: пары точек (взаимно лучшие, сходство ≥ [MIN_SIM]) и общий сдвиг. */
    @Synchronized
    fun match(q: Feats, keys: List<Feats>): List<Hit> {
        if (keys.isEmpty()) return emptyList()
        if (q.n < MIN_PAIRS) return keys.map { Hit(0, 0f, 0f) }
        val k = keys.maxOf { it.n }.coerceAtLeast(1)
        val m = FloatArray(keys.size * 64 * k)
        for ((fi, key) in keys.withIndex()) {
            val base = fi * 64 * k
            for (j in 0 until key.n) { val s = j * 64; for (c in 0 until 64) m[base + c * k + j] = key.desc[s + c] }
        }
        val qt = OnnxTensor.createTensor(env, FloatBuffer.wrap(q.desc, 0, q.n * 64), longArrayOf(q.n.toLong(), 64))
        val mt = OnnxTensor.createTensor(env, FloatBuffer.wrap(m), longArrayOf(keys.size.toLong(), 64, k.toLong()))
        try {
            mm.run(mapOf("q" to qt, "m" to mt)).use { r ->
                val rowMax = floats(r.get(0) as OnnxTensor)
                val rowIdx = longs(r.get(1) as OnnxTensor)
                val colIdx = longs(r.get(2) as OnnxTensor)
                return keys.mapIndexed { fi, key ->
                    val pa = ArrayList<Int>(); val pb = ArrayList<Int>()
                    for (i in 0 until q.n) {
                        val o = fi * q.n + i
                        val j = rowIdx[o].toInt()
                        if (j < key.n && rowMax[o] >= MIN_SIM && colIdx[fi * k + j].toInt() == i) { pa.add(i); pb.add(j) }
                    }
                    Geometry.hit(q, key, pa, pb)
                }
            }
        } finally { qt.close(); mt.close() }
    }

    private fun floats(t: OnnxTensor): FloatArray { val b = t.floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }
    private fun longs(t: OnnxTensor): LongArray { val b = t.longBuffer; return LongArray(b.remaining()).also { b.get(it) } }

    override fun close() { net.close(); mm.close() }

    companion object {
        /** Кадр для поиска точек (уменьшенный с камеры) и вход сети. */
        const val GW = 320
        const val GH = 180
        const val NW = 320
        const val NH = 176
        const val CROP = 2
        const val TOP_K = 500
        /** Верхняя полоса с датой и временем камеры (в кадре 320×180) — точки там не берём. */
        const val OSD = 16
        const val MIN_SIM = 0.82f
        const val MIN_PAIRS = 8
        private const val THRESH = 0.05f

        const val MODEL = "xfeat-320.onnx"
        const val MATCHER = "xfeat-match.onnx"

        /**
         * Отбор точек (как XFeat.detectAndCompute): feats [64,22,40], kpts [65,22,40], heat [1,22,40] — плоско.
         */
        fun post(feats: FloatArray, kpts: FloatArray, heat: FloatArray): Feats {
            val hw = NW / 8; val hh = NH / 8; val cells = hw * hh
            val hm = FloatArray(NW * NH)
            for (cy in 0 until hh) for (cx in 0 until hw) {
                val o = cy * hw + cx
                var mx = -1e30f
                for (c in 0 until 65) mx = maxOf(mx, kpts[c * cells + o])
                var sum = 0f
                for (c in 0 until 65) sum += exp(kpts[c * cells + o] - mx)
                for (c in 0 until 64) hm[(cy * 8 + c / 8) * NW + cx * 8 + c % 8] = exp(kpts[c * cells + o] - mx) / sum
            }
            // локальные максимумы 5×5 выше порога (как MaxPool с тем же значением)
            val cand = ArrayList<FloatArray>()
            for (y in 0 until NH) {
                if (y + CROP < OSD) continue
                for (x in 0 until NW) {
                    val v = hm[y * NW + x]
                    if (v <= THRESH) continue
                    var best = true
                    loop@ for (dy in -2..2) { val yy = y + dy; if (yy < 0 || yy >= NH) continue
                        for (dx in -2..2) { val xx = x + dx; if (xx < 0 || xx >= NW) continue
                            if (hm[yy * NW + xx] > v) { best = false; break@loop } } }
                    if (!best) continue
                    // надёжность — билинейно из карты 1/8 (как InterpolateSparse2d)
                    val r = bilinear(heat, 0, hw, hh, x.toFloat(), y.toFloat())
                    cand.add(floatArrayOf(x.toFloat(), y.toFloat(), v * r))
                }
            }
            cand.sortByDescending { it[2] }
            val n = minOf(TOP_K, cand.size)
            val xy = FloatArray(2 * n); val desc = FloatArray(64 * n)
            // описания нормируем в каждой клетке, затем билинейно в точке и снова нормируем
            val fn = feats.copyOf()
            for (o in 0 until cells) {
                var q = 0f; for (c in 0 until 64) { val v = fn[c * cells + o]; q += v * v }
                val k = 1f / sqrt(q + 1e-12f); for (c in 0 until 64) fn[c * cells + o] *= k
            }
            for (i in 0 until n) {
                val x = cand[i][0]; val y = cand[i][1]
                xy[2 * i] = x; xy[2 * i + 1] = y + CROP
                var q = 0f
                for (c in 0 until 64) { val v = bilinear(fn, c * cells, hw, hh, x, y); desc[i * 64 + c] = v; q += v * v }
                val k = 1f / sqrt(q + 1e-12f); for (c in 0 until 64) desc[i * 64 + c] *= k
            }
            return Feats(n, xy, desc)
        }

        /** Значение карты 1/8 в точке полного кадра (x, y): как grid_sample с align_corners=False. */
        private fun bilinear(a: FloatArray, off: Int, w: Int, h: Int, x: Float, y: Float): Float {
            val fx = (x / (NW - 1) * w - 0.5f).coerceIn(0f, w - 1.001f)
            val fy = (y / (NH - 1) * h - 0.5f).coerceIn(0f, h - 1.001f)
            val x0 = fx.toInt(); val y0 = fy.toInt(); val ax = fx - x0; val ay = fy - y0
            val i = off + y0 * w + x0
            return (1 - ay) * ((1 - ax) * a[i] + ax * a[i + 1]) + ay * ((1 - ax) * a[i + w] + ax * a[i + w + 1])
        }

        /** Серый кадр 320×180 из RGBA любого размера 16:9 (среднее по клетке). */
        fun gray(rgba: ByteArray, w: Int, h: Int): ByteArray {
            val out = ByteArray(GW * GH)
            for (gy in 0 until GH) {
                val y0 = gy * h / GH; val y1 = maxOf(y0 + 1, (gy + 1) * h / GH)
                for (gx in 0 until GW) {
                    val x0 = gx * w / GW; val x1 = maxOf(x0 + 1, (gx + 1) * w / GW)
                    var s = 0; var cnt = 0
                    // крупный кадр (2K) — не каждый пиксель клетки, хватит 4×4
                    val sy = maxOf(1, (y1 - y0) / 4); val sx = maxOf(1, (x1 - x0) / 4)
                    var y = y0
                    while (y < y1) {
                        var x = x0; var i = (y * w + x0) * 4
                        while (x < x1) {
                            s += ((rgba[i].toInt() and 0xff) * 77 + (rgba[i + 1].toInt() and 0xff) * 150 + (rgba[i + 2].toInt() and 0xff) * 29) shr 8
                            cnt++; x += sx; i += 4 * sx
                        }
                        y += sy
                    }
                    out[gy * GW + gx] = (s / cnt).toByte()
                }
            }
            return out
        }
    }
}

/** Общий сдвиг пар точек: гомография по 4 точкам, RANSAC (камера только поворачивается — сдвиг именно такой). */
object Geometry {
    private const val TOL2 = 4f              // 2 пикселя кадра 320×180
    private const val MAX_ITER = 400

    fun hit(a: Feats, b: Feats, pa: List<Int>, pb: List<Int>): Hit {
        val n = pa.size
        if (n < XFeat.MIN_PAIRS) return Hit(0, 0f, 0f)
        val ax = FloatArray(n) { a.xy[2 * pa[it]] }; val ay = FloatArray(n) { a.xy[2 * pa[it] + 1] }
        val bx = FloatArray(n) { b.xy[2 * pb[it]] }; val by = FloatArray(n) { b.xy[2 * pb[it] + 1] }
        val r = java.util.Random(n.toLong() * 7919 + (ax[0] * 31).toLong())
        var best = 0; var bestH: DoubleArray? = null
        var iters = MAX_ITER; var iter = 0
        val idx = IntArray(4)
        while (iter < iters) {
            iter++
            for (k in 0 until 4) { var v: Int; do { v = r.nextInt(n) } while ((0 until k).any { idx[it] == v }); idx[k] = v }
            val h = homography(ax, ay, bx, by, idx) ?: continue
            if (!sane(h)) continue
            val c = inliers(h, ax, ay, bx, by)
            if (c > best) {
                best = c; bestH = h
                val w = c.toDouble() / n
                val p = 1 - w.pow(4)
                if (p <= 1e-9) break
                iters = minOf(MAX_ITER, maxOf(20, (ln(0.01) / ln(p)).toInt() + 1))
            }
        }
        val h = bestH ?: return Hit(0, 0f, 0f)
        val cx = XFeat.GW / 2f; val cy = XFeat.GH / 2f
        val w = h[6] * cx + h[7] * cy + 1
        val ux = ((h[0] * cx + h[1] * cy + h[2]) / w).toFloat(); val uy = ((h[3] * cx + h[4] * cy + h[5]) / w).toFloat()
        return Hit(best, (ux - cx) / XFeat.GW, (uy - cy) / XFeat.GH)
    }

    private fun inliers(h: DoubleArray, ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray): Int {
        var c = 0
        for (i in ax.indices) {
            val x = ax[i].toDouble(); val y = ay[i].toDouble()
            val w = h[6] * x + h[7] * y + 1
            if (abs(w) < 1e-9) continue
            val u = (h[0] * x + h[1] * y + h[2]) / w - bx[i]; val v = (h[3] * x + h[4] * y + h[5]) / w - by[i]
            if (u * u + v * v < TOL2) c++
        }
        return c
    }

    /** Поворот камеры: кадр почти не тянется и не переворачивается. */
    private fun sane(h: DoubleArray): Boolean {
        val det = h[0] * h[4] - h[1] * h[3]
        return det in 0.4..2.5 && abs(h[6]) < 0.015 && abs(h[7]) < 0.015
    }

    private fun homography(ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, idx: IntArray): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (k in 0 until 4) {
            val i = idx[k]
            val x = ax[i].toDouble(); val y = ay[i].toDouble(); val u = bx[i].toDouble(); val v = by[i].toDouble()
            a[2 * k] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[2 * k + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }
        for (c in 0 until 8) {
            var piv = c
            for (i in c + 1 until 8) if (abs(a[i][c]) > abs(a[piv][c])) piv = i
            val t = a[c]; a[c] = a[piv]; a[piv] = t
            if (abs(a[c][c]) < 1e-9) return null
            for (i in 0 until 8) if (i != c) {
                val f = a[i][c] / a[c][c]
                if (f != 0.0) for (j in c until 9) a[i][j] -= f * a[c][j]
            }
        }
        return DoubleArray(8) { a[it][8] / a[it][it] }
    }
}
