package app.babymon.tv.core

import java.util.Base64
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Положение поворотной камеры (ONVIF, −1…1) и как из него выглядит комната — эталоны для возврата:
 * thumb — днём (цветная картинка), night — ночью (ИК, чёрно-белая): они слишком разные, чтобы сравнивать друг с другом.
 */
data class CamView(val x: Float, val y: Float, val thumb: ByteArray?, val night: ByteArray? = null) {
    /**
     * Эталоны вида для света (день / ночь-ИК): несколько вариантов подряд по W×H байт. Первый — сохранённый
     * человеком (зоны, «Камера стоит правильно»), его автоматические варианты (солнце, лампа) не вытесняют.
     */
    fun refs(colorful: Boolean): List<ByteArray> = ViewAlign.split(if (colorful) thumb else night)
    fun ref(colorful: Boolean) = refs(colorful).firstOrNull()
    /** Заменить все эталоны этого света одним (зоны сохранили, «запомнить вид» по кнопке). */
    fun withRef(colorful: Boolean, t: ByteArray?) = if (colorful) copy(thumb = t) else copy(night = t)
    /**
     * Добавить автоматический вариант эталона (свет другой): первый (человека) остаётся, среди остальных
     * самый старый сверх [ViewAlign.MAX_REFS] уходит. Эталона ещё нет — новый становится первым.
     */
    fun addRef(colorful: Boolean, t: ByteArray): CamView {
        val r = refs(colorful)
        val list = if (r.isEmpty()) listOf(t) else listOf(r[0], t) + r.drop(1)
        return withRef(colorful, ViewAlign.join(list.take(ViewAlign.MAX_REFS)))
    }
    override fun equals(other: Any?) = other is CamView && x == other.x && y == other.y &&
        (thumb?.contentEquals(other.thumb) ?: (other.thumb == null)) && (night?.contentEquals(other.night) ?: (other.night == null))
    override fun hashCode() = x.hashCode() * 31 + y.hashCode()
}

/**
 * Сравнение вида с камеры с эталоном: уменьшенный серый кадр 128×72 и поиск сдвига (нормированная корреляция).
 * Нейросеть не нужна — несколько миллисекунд на кадр, поэтому при поиске положения кадры можно брать часто.
 */
object ViewAlign {
    const val W = 128
    const val H = 72
    private const val TOP = 6                 // строка с датой/временем камеры — не сравниваем

    /**
     * Поворот на 1 единицу ONVIF сдвигает картинку на столько ширин кадра. Замерено обходом Tapo C220 по сетке:
     * при наклоне от −1 до 0 поворот на 0,125 — 0,29…0,33 ширины (когда камера смотрит вверх — меньше).
     */
    const val WIDTHS_PER_PAN = 2.4f
    /** Наклон на 1 единицу — столько высот кадра (среднее; у нижнего края меньше — см. [heightsPerTilt]). */
    const val HEIGHTS_PER_TILT = 0.85f

    /** Высот кадра на единицу наклона около y: у нижнего края (−1…−0,75) ≈ 0,56, выше ≈ 0,83–0,94 (замерено обходом). */
    fun heightsPerTilt(y: Float) = if (y < -0.75f) 0.6f else 0.88f
    /**
     * Корреляция контуров, с которой считаем, что это тот же вид. На настоящем обзоре комнаты (ночь, ИК):
     * то же место 0,63, сдвиг на 22° — 0,45, чужие места — не выше 0,25.
     */
    const val GOOD = 0.38f

    /** Цветной кадр или ИК (ночью камера даёт серое изображение: R≈G≈B). */
    fun colorful(rgba: ByteArray): Boolean {
        var s = 0L; var n = 0
        var i = 0
        while (i + 2 < rgba.size) {
            val r = rgba[i].toInt() and 0xff; val g = rgba[i + 1].toInt() and 0xff; val b = rgba[i + 2].toInt() and 0xff
            s += kotlin.math.abs(r - g) + kotlin.math.abs(g - b); n++
            i += 4 * 37
        }
        return n > 0 && s / n >= 6
    }

    /**
     * Контуры (модуль градиента): сравниваем их, а не яркость — так меньше путаются одинаковые обои
     * и перепады света, а совпадение с чужим местом заметно ниже.
     */
    fun edges(a: ByteArray): ByteArray {
        val g = IntArray(W * H)
        for (y in 1 until H - 1) for (x in 1 until W - 1) {
            val i = y * W + x
            fun p(d: Int) = a[i + d].toInt() and 255
            val gx = p(-W + 1) + 2 * p(1) + p(W + 1) - p(-W - 1) - 2 * p(-1) - p(W - 1)
            val gy = p(W - 1) + 2 * p(W) + p(W + 1) - p(-W - 1) - 2 * p(-W) - p(-W + 1)
            g[i] = sqrt((gx * gx + gy * gy).toDouble()).toInt()
        }
        val mx = maxOf(1, g.copyOf().also { it.sort() }[g.size * 98 / 100])
        return ByteArray(W * H) { (g[it] * 255 / mx).coerceAtMost(255).toByte() }
    }

    fun thumb(rgba: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(W * H)
        for (ty in 0 until H) {
            val y0 = ty * h / H; val y1 = maxOf(y0 + 1, (ty + 1) * h / H)
            for (tx in 0 until W) {
                val x0 = tx * w / W; val x1 = maxOf(x0 + 1, (tx + 1) * w / W)
                var sum = 0; var n = 0
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val i = (y * w + x) * 4
                        sum += ((rgba[i].toInt() and 255) * 77 + (rgba[i + 1].toInt() and 255) * 150 + (rgba[i + 2].toInt() and 255) * 29) shr 8
                        n++; x += 2
                    }
                    y += 2
                }
                out[ty * W + tx] = (sum / maxOf(1, n)).toByte()
            }
        }
        return out
    }

    /** dx, dy — где на текущем кадре оказалась картинка эталона (доли ширины/высоты, + вправо/вниз); score — корреляция. */
    /** upper — совпала только верхняя половина кадра (стены, мебель), низ (постель, пол, люди) другой. */
    data class Match(val dx: Float, val dy: Float, val score: Float, val upper: Boolean = false) {
        val good get() = score >= GOOD
        /** Насколько повернуть камеру, чтобы вид совпал с эталоном. */
        val panFix get() = -dx / WIDTHS_PER_PAN
        val tiltFix get() = -dy / HEIGHTS_PER_TILT
        /** Поправка наклона с учётом того, где камера сейчас (масштаб у нижнего края другой). */
        fun tiltFixAt(y: Float) = -dy / heightsPerTilt(y)
    }

    /**
     * Ищем сдвиг в пределах ±maxDx ширины и ±maxDy высоты (перекрытие не меньше половины кадра):
     * сначала грубо на половинном разрешении, потом точнее вокруг лучшего.
     */
    fun match(refGray: ByteArray, curGray: ByteArray, maxDx: Float = 0.5f, maxDy: Float = 0.3f, upper: Boolean = false): Match {
        val full = match(edges(refGray), edges(curGray), maxDx, maxDy, H)
        if (!upper || full.good) return full
        // постель перестелили, на полу вещи, внизу люди — сверяем только верх (стены, шторы, мебель)
        val up = match(edges(refGray), edges(curGray), maxDx, maxDy, H / 2)
        return if (up.score > full.score) up.copy(upper = true) else full
    }

    /** Сравнение по готовым контурам ([edges]) — когда эталон сравнивается много раз (карта), контуры считаем один раз. */
    fun matchEdges(refEdges: ByteArray, curEdges: ByteArray, maxDx: Float = 0.5f, maxDy: Float = 0.3f): Match =
        match(refEdges, curEdges, maxDx, maxDy, H)

    private fun match(ref: ByteArray, cur: ByteArray, maxDx: Float, maxDy: Float, bottom: Int): Match {
        val r2 = half(ref); val c2 = half(cur)
        val w2 = W / 2; val h2 = H / 2
        val mx = (maxDx * w2).toInt(); val my = (maxDy * h2).toInt()
        var best = Triple(0, 0, -2f)
        for (dy in -my..my) for (dx in -mx..mx) {
            val s = ncc(r2, c2, w2, h2, TOP / 2, dx, dy, bottom / 2)
            if (s > best.third) best = Triple(dx, dy, s)
        }
        var fine = Triple(0, 0, -2f)
        for (dy in best.second * 2 - 2..best.second * 2 + 2) for (dx in best.first * 2 - 2..best.first * 2 + 2) {
            val s = ncc(ref, cur, W, H, TOP, dx, dy, bottom)
            if (s > fine.third) fine = Triple(dx, dy, s)
        }
        return Match(fine.first.toFloat() / W, fine.second.toFloat() / H, fine.third)
    }

    /** Похожесть двух кадров без сдвига (1 — одинаковые): видно ли, что камера повернулась / картинка устоялась. */
    fun same(a: ByteArray, b: ByteArray): Float = ncc(a, b, W, H, TOP, 0, 0)

    private fun half(a: ByteArray): ByteArray {
        val w2 = W / 2; val h2 = H / 2
        return ByteArray(w2 * h2) { i ->
            val x = (i % w2) * 2; val y = (i / w2) * 2
            (((a[y * W + x].toInt() and 255) + (a[y * W + x + 1].toInt() and 255) +
                (a[(y + 1) * W + x].toInt() and 255) + (a[(y + 1) * W + x + 1].toInt() and 255)) / 4).toByte()
        }
    }

    /** Корреляция ref[x,y] с cur[x+dx, y+dy] по перекрытию; мало перекрытия — −1. */
    private fun ncc(ref: ByteArray, cur: ByteArray, w: Int, h: Int, top: Int, dx: Int, dy: Int, bottom: Int = h): Float {
        val x0 = maxOf(0, -dx); val x1 = minOf(w, w - dx)
        val y0 = maxOf(top, top - dy); val y1 = minOf(bottom, h - dy)
        if ((x1 - x0) * 2 < w || (y1 - y0) * 2 < (bottom - top)) return -1f
        var sa = 0L; var sb = 0L; var saa = 0L; var sbb = 0L; var sab = 0L; var n = 0
        for (y in y0 until y1) {
            val ra = y * w; val rb = (y + dy) * w + dx
            for (x in x0 until x1) {
                val a = ref[ra + x].toInt() and 255; val b = cur[rb + x].toInt() and 255
                sa += a; sb += b; saa += a * a; sbb += b * b; sab += a * b; n++
            }
        }
        val va = saa - sa * sa / n.toDouble(); val vb = sbb - sb * sb / n.toDouble()
        if (va < n * 4.0 || vb < n * 4.0) return -1f          // однотонный кадр (закрыто, темно) — сравнивать нечего
        return ((sab - sa * sb / n.toDouble()) / sqrt(va * vb)).toFloat()
    }

    fun encode(t: ByteArray): String = Base64.getEncoder().encodeToString(t)
    fun decode(s: String?): ByteArray? = s?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        ?.takeIf { it.isNotEmpty() && it.size % (W * H) == 0 && it.size <= MAX_REFS * W * H }

    /**
     * Хранение: в "t"/"n" — один (свежий) эталон, как в прежних версиях (Мак 0.9.9 читает только W×H байт
     * и при синхронизации стёр бы весь список); остальные варианты — в "t2"/"n2".
     */
    fun encodeMain(b: ByteArray?): String = split(b).firstOrNull()?.let { encode(it) } ?: ""
    fun encodeExtra(b: ByteArray?): String = join(split(b).drop(1))?.let { encode(it) } ?: ""
    fun decodeRefs(main: String?, extra: String?): ByteArray? =
        join((split(decode(main)).take(1) + split(decode(extra))).take(MAX_REFS))

    /** Вариантов эталона на один свет одного положения. */
    const val MAX_REFS = 3
    fun split(b: ByteArray?): List<ByteArray> =
        if (b == null || b.isEmpty() || b.size % (W * H) != 0) emptyList()
        else (0 until b.size / (W * H)).map { b.copyOfRange(it * W * H, (it + 1) * W * H) }
    fun join(l: List<ByteArray>): ByteArray? = if (l.isEmpty()) null else ByteArray(l.size * W * H).also { out ->
        l.forEachIndexed { i, r -> r.copyInto(out, i * W * H) }
    }

    fun near(a: Float, b: Float, tol: Float = 0.01f) = abs(a - b) <= tol
}
