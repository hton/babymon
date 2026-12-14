package app.babymon.tv.core

/**
 * Зона как набор клеток сетки поверх кадра (по умолчанию 64×36 — клетки квадратные для 16:9).
 * Так зоны удобно отмечать пультом ТВ: курсор по клеткам, OK — включить/выключить.
 */
class GridMask(val cols: Int = COLS, val rows: Int = ROWS, cells: BooleanArray? = null) {
    val cells: BooleanArray = cells?.copyOf() ?: BooleanArray(cols * rows)

    operator fun get(c: Int, r: Int) = cells[r * cols + c]
    operator fun set(c: Int, r: Int, v: Boolean) { cells[r * cols + c] = v }
    fun toggle(c: Int, r: Int) { cells[r * cols + c] = !cells[r * cols + c] }
    fun any() = cells.any { it }
    fun count() = cells.count { it }
    fun clear() = cells.fill(false)
    fun copy() = GridMask(cols, rows, cells)

    /** Маска 0/1 размера w×h. Пустая сетка: emptyIsFull → весь кадр. */
    fun toMask(w: Int, h: Int, emptyIsFull: Boolean): ByteArray {
        val m = ByteArray(w * h)
        if (!any()) { if (emptyIsFull) m.fill(1); return m }
        for (y in 0 until h) {
            val r = minOf(rows - 1, y * rows / h)
            for (x in 0 until w) {
                val c = minOf(cols - 1, x * cols / w)
                if (cells[r * cols + c]) m[y * w + x] = 1
            }
        }
        return m
    }

    /**
     * Закрасить всё, что обведено замкнутым контуром: пустые клетки, до которых нельзя дойти от края кадра
     * (ходом по 4 направлениям — поэтому диагональная линия контура тоже считается замкнутой).
     * Возвращает число закрашенных клеток.
     */
    fun fillEnclosed(): Int {
        val outside = BooleanArray(cols * rows)
        val stack = IntArray(cols * rows)
        var sp = 0
        fun push(c: Int, r: Int) {
            val i = r * cols + c
            if (!cells[i] && !outside[i]) { outside[i] = true; stack[sp++] = i }
        }
        for (c in 0 until cols) { push(c, 0); push(c, rows - 1) }
        for (r in 0 until rows) { push(0, r); push(cols - 1, r) }
        while (sp > 0) {
            val i = stack[--sp]; val c = i % cols; val r = i / cols
            if (c > 0) push(c - 1, r); if (c < cols - 1) push(c + 1, r)
            if (r > 0) push(c, r - 1); if (r < rows - 1) push(c, r + 1)
        }
        var n = 0
        for (i in cells.indices) if (!cells[i] && !outside[i]) { cells[i] = true; n++ }
        return n
    }

    /** Перенос на сетку другого размера: клетка включена, если включена клетка под её центром. */
    fun resample(c2: Int, r2: Int): GridMask {
        if (c2 == cols && r2 == rows) return copy()
        return GridMask(c2, r2, BooleanArray(c2 * r2) { i ->
            val c = minOf(cols - 1, ((i % c2) * 2 + 1) * cols / (2 * c2))
            val r = minOf(rows - 1, ((i / c2) * 2 + 1) * rows / (2 * r2))
            cells[r * cols + c]
        })
    }

    /** "64x36:" + строка из 0/1 — для хранения в настройках. */
    fun encode(): String = "${cols}x$rows:" + cells.joinToString("") { if (it) "1" else "0" }

    override fun equals(other: Any?) = other is GridMask && other.cols == cols && other.rows == rows && other.cells.contentEquals(cells)
    override fun hashCode() = cells.contentHashCode() * 31 + cols * 7 + rows

    companion object {
        const val COLS = 64
        const val ROWS = 36

        fun decode(s: String?): GridMask? = runCatching {
            val (dims, bits) = s!!.split(":", limit = 2)
            val (c, r) = dims.split("x").map { it.toInt() }
            require(bits.length == c * r)
            GridMask(c, r, BooleanArray(c * r) { bits[it] == '1' })
        }.getOrNull()

        /** Клетка включена, если её центр внутри одного из полигонов. */
        fun fromPolygons(polys: List<Polygon>, cols: Int = COLS, rows: Int = ROWS): GridMask {
            val m = Masks.fromPolygons(cols, rows, polys, emptyIsFull = false)
            return GridMask(cols, rows, BooleanArray(cols * rows) { m[it].toInt() != 0 })
        }
    }
}
