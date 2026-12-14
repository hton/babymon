package app.babymon.tv.core

/**
 * Где искать людей нейросетью. Весь кадр 640×360 сжимается в 416 точек — лежащего взрослого под одеялом
 * нейросеть на нём не видит (на снимке с камеры: уверенность 0,09). Область зон малыша с запасом крупнее
 * (там же: 0,41 при пороге 0,3). Движение и так учитывается только у зон (Monitor.motionNearZones).
 */
object DetectRegion {
    /** Прямоугольник [x, y, w, h] в точках кадра или null — искать по всему кадру (зон нет или область почти весь кадр). */
    fun of(zones: GridMask, w: Int, h: Int, marginFrac: Float = 0.1f): IntArray? {
        if (!zones.any()) return null
        var c0 = zones.cols; var c1 = -1; var r0 = zones.rows; var r1 = -1
        for (r in 0 until zones.rows) for (c in 0 until zones.cols) if (zones[c, r]) {
            if (c < c0) c0 = c; if (c > c1) c1 = c; if (r < r0) r0 = r; if (r > r1) r1 = r
        }
        val m = marginFrac * w
        val x1 = (c0.toFloat() / zones.cols * w - m).toInt().coerceAtLeast(0)
        val y1 = (r0.toFloat() / zones.rows * h - m).toInt().coerceAtLeast(0)
        val x2 = ((c1 + 1).toFloat() / zones.cols * w + m).toInt().coerceAtMost(w)
        val y2 = ((r1 + 1).toFloat() / zones.rows * h + m).toInt().coerceAtMost(h)
        val cw = x2 - x1; val ch = y2 - y1
        if (cw < 16 || ch < 16) return null
        return intArrayOf(x1, y1, cw, ch)
    }

    /** Вырезать прямоугольник из кадра RGBA. */
    fun crop(rgba: ByteArray, w: Int, r: IntArray): ByteArray {
        val (x, y, cw, ch) = r.toList()
        val out = ByteArray(cw * ch * 4)
        for (row in 0 until ch) System.arraycopy(rgba, ((y + row) * w + x) * 4, out, row * cw * 4, cw * 4)
        return out
    }

    /** Найденное в вырезке — в координаты всего кадра. */
    fun shift(dets: List<Detection>, r: IntArray) = dets.map {
        it.copy(x1 = it.x1 + r[0], y1 = it.y1 + r[1], x2 = it.x2 + r[0], y2 = it.y2 + r[1])
    }

    /**
     * Широкую область (кровать) — двумя половинами с перекрытием: каждая сжимается меньше, люди крупнее.
     * На снимке с лежащим взрослым: весь кадр 0,09, область зон 0,41, левая половина 0,45.
     */
    fun tiles(r: IntArray): List<IntArray> {
        val (x, y, cw, ch) = r.toList()
        if (cw < 1.6f * ch) return listOf(r)
        val ov = (ch * 0.15f).toInt()
        val half = cw / 2
        return listOf(intArrayOf(x, y, half + ov, ch), intArrayOf(x + half - ov, y, cw - half + ov, ch))
    }

    /** Найти людей и животных в области зон (вырезками), без зон — во всём кадре. */
    fun detect(rgba: ByteArray, w: Int, h: Int, zones: GridMask, run: (ByteArray, Int, Int) -> List<Detection>): List<Detection> {
        val r = of(zones, w, h) ?: return run(rgba, w, h)
        return tiles(r).flatMap { t -> shift(run(crop(rgba, w, t), t[2], t[3]), t) }
    }
}
