package app.babymon.tv.core

/**
 * Бинарные маски — ByteArray (0/1) размера w*h, построчно.
 * Все операции написаны без OpenCV: для 320x180 это несколько миллисекунд даже на Cortex-A53.
 */
object Masks {

    /** Маска из полигонов (нормированных). Пустой список: full=true → вся маска 1, иначе 0. */
    fun fromPolygons(w: Int, h: Int, polys: List<Polygon>, emptyIsFull: Boolean): ByteArray {
        val m = ByteArray(w * h)
        if (polys.isEmpty()) {
            if (emptyIsFull) m.fill(1)
            return m
        }
        for (poly in polys) {
            if (poly.size < 3) continue
            val xs = FloatArray(poly.size) { poly[it].x * w }
            val ys = FloatArray(poly.size) { poly[it].y * h }
            val minY = maxOf(0, ys.minOrNull()!!.toInt())
            val maxY = minOf(h - 1, kotlin.math.ceil(ys.maxOrNull()!!).toInt())
            val nodes = FloatArray(poly.size)
            for (y in minY..maxY) {
                val py = y + 0.5f
                var n = 0
                var j = poly.size - 1
                for (i in poly.indices) {
                    if ((ys[i] < py && ys[j] >= py) || (ys[j] < py && ys[i] >= py)) {
                        nodes[n++] = xs[i] + (py - ys[i]) / (ys[j] - ys[i]) * (xs[j] - xs[i])
                    }
                    j = i
                }
                nodes.sort(0, n)
                var k = 0
                while (k + 1 < n) {
                    val x0 = maxOf(0, kotlin.math.ceil(nodes[k] - 0.5f).toInt())
                    val x1 = minOf(w - 1, kotlin.math.floor(nodes[k + 1] - 0.5f).toInt())
                    for (x in x0..x1) m[y * w + x] = 1
                    k += 2
                }
            }
        }
        return m
    }

    /** Морфологическое «открытие» 3x3 (эрозия, затем дилатация) — убирает одиночные шумовые пиксели. */
    fun open3(src: ByteArray, w: Int, h: Int): ByteArray = dilate(erode3(src, w, h), w, h, 1)

    private fun erode3(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h)
        for (y in 1 until h - 1) {
            val r = y * w
            for (x in 1 until w - 1) {
                val i = r + x
                if (src[i].toInt() == 0) continue
                if (src[i - 1].toInt() != 0 && src[i + 1].toInt() != 0 &&
                    src[i - w].toInt() != 0 && src[i + w].toInt() != 0 &&
                    src[i - w - 1].toInt() != 0 && src[i - w + 1].toInt() != 0 &&
                    src[i + w - 1].toInt() != 0 && src[i + w + 1].toInt() != 0
                ) out[i] = 1
            }
        }
        return out
    }

    /** Квадратная дилатация радиуса r (раздельно по строкам и столбцам). */
    fun dilate(src: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        if (r <= 0) return src.copyOf()
        val tmp = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var last = -1_000_000
            // проход слева направо и справа налево с «памятью» о ближайшей единице
            for (x in 0 until w) {
                if (src[row + x].toInt() != 0) last = x
                if (x - last <= r) tmp[row + x] = 1
            }
            last = 1_000_000
            for (x in w - 1 downTo 0) {
                if (src[row + x].toInt() != 0) last = x
                if (last - x <= r) tmp[row + x] = 1
            }
        }
        val out = ByteArray(w * h)
        for (x in 0 until w) {
            var last = -1_000_000
            for (y in 0 until h) {
                if (tmp[y * w + x].toInt() != 0) last = y
                if (y - last <= r) out[y * w + x] = 1
            }
            last = 1_000_000
            for (y in h - 1 downTo 0) {
                if (tmp[y * w + x].toInt() != 0) last = y
                if (last - y <= r) out[y * w + x] = 1
            }
        }
        return out
    }

    fun count(m: ByteArray): Int {
        var c = 0
        for (b in m) if (b.toInt() != 0) c++
        return c
    }
}

/** Связная компонента маски (8-связность). */
class Blob(
    val label: Int,
    val area: Int,
    val minX: Int, val minY: Int, val maxX: Int, val maxY: Int,
    val pixels: IntArray,     // индексы пикселей y*w+x
) {
    fun touchesEdge(w: Int, h: Int) = minX == 0 || minY == 0 || maxX == w - 1 || maxY == h - 1
}

object Components {
    fun find(mask: ByteArray, w: Int, h: Int, minArea: Int = 1): List<Blob> {
        val labels = IntArray(w * h)
        val out = ArrayList<Blob>()
        val stack = IntArray(w * h)
        val buf = IntArray(w * h)
        var next = 0
        for (start in 0 until w * h) {
            if (mask[start].toInt() == 0 || labels[start] != 0) continue
            next++
            var sp = 0
            var n = 0
            stack[sp++] = start
            labels[start] = next
            var minX = w; var minY = h; var maxX = -1; var maxY = -1
            while (sp > 0) {
                val p = stack[--sp]
                buf[n++] = p
                val x = p % w
                val y = p / w
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx < 0 || xx >= w || (dx == 0 && dy == 0)) continue
                        val q = yy * w + xx
                        if (mask[q].toInt() != 0 && labels[q] == 0) {
                            labels[q] = next
                            stack[sp++] = q
                        }
                    }
                }
            }
            if (n >= minArea) out.add(Blob(next, n, minX, minY, maxX, maxY, buf.copyOf(n)))
        }
        return out
    }
}
