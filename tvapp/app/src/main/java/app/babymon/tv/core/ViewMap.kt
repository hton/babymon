package app.babymon.tv.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Карта места камеры: опорные кадры обхода и где камера стояла при каждом. Положения — в единицах поворота ONVIF,
 * но важны только ОТНОСИТЕЛЬНО друг друга (кадры сняты за один обход), поэтому сдвиг нуля координат камеры
 * (перезагрузка, перенос основания) карте не мешает.
 *
 * Где сейчас смотрит камера (или где в карте вид комнаты) — по картинке: кадр сравниваем с каждым опорным,
 * опорный плюс сдвиг картинки — оценка места. Засчитываем, только если лучшая оценка заметно лучше
 * несогласных с ней (иначе похожий участок другой стены дал бы ложное место).
 *
 * Масштаб «наклон → сдвиг картинки» нелинейный (у нижнего края меньше) — меряем по соседним рядам самой карты.
 */
class ViewMap(val keys: List<Key>) {
    class Key(val x: Float, val y: Float, val thumb: ByteArray) {
        val edges: ByteArray by lazy { ViewAlign.edges(thumb) }
    }

    /** Оценка по одному опорному кадру. */
    data class Est(val key: Int, val x: Float, val y: Float, val score: Float)

    /**
     * Место вида в карте. score — совпадение лучшего опорного кадра; margin — насколько он лучше лучшего
     * несогласного; agree — сколько опорных кадров (с хорошим совпадением) согласны.
     */
    data class Fix(val x: Float, val y: Float, val score: Float, val margin: Float, val agree: Int) {
        val sure get() = score >= ViewAlign.GOOD && margin >= MARGIN
    }

    /** Ряды наклона (камера отдаёт, например, −0,49998 вместо −0,5 — группируем с допуском). */
    private val rows: List<Float> = keys.map { it.y }.sorted().fold(ArrayList<Float>()) { acc, y ->
        if (acc.isEmpty() || y - acc.last() > ROW_TOL) acc.add(y); acc
    }
    private fun rowOf(y: Float): Int = rows.indices.minByOrNull { abs(rows[it] - y) } ?: -1
    val minY: Float get() = rows.firstOrNull() ?: -1f
    val maxY: Float get() = rows.lastOrNull() ?: 1f

    /** Высот кадра на единицу наклона между соседними рядами (rows[i] → rows[i+1]). */
    val tiltScale: List<Float> = rows.indices.toList().dropLast(1).map { i ->
        val r = keys.filter { rowOf(it.y) == i }.mapNotNull { k ->
            val up = keys.firstOrNull { rowOf(it.y) == i + 1 && abs(it.x - k.x) < 0.02f } ?: return@mapNotNull null
            val m = ViewAlign.matchEdges(k.edges, up.edges, 0.2f, 0.5f)
            if (m.score >= ViewAlign.GOOD && m.dy > 0) m.dy / (up.y - k.y) else null
        }.sorted()
        r.getOrElse(r.size / 2) { DEFAULT_HPT }
    }

    private fun hpt(y: Float, up: Boolean): Float {
        if (tiltScale.isEmpty()) return DEFAULT_HPT
        val i = rowOf(y)
        return if (up) tiltScale.getOrElse(i) { tiltScale.last() } else tiltScale.getOrElse(i - 1) { tiltScale.first() }
    }

    fun estimates(thumb: ByteArray): List<Est> {
        val cur = ViewAlign.edges(thumb)
        return keys.mapIndexed { i, k ->
            val m = ViewAlign.matchEdges(k.edges, cur, 0.5f, 0.4f)
            // картинка опорного кадра на нынешнем сдвинута на dx вправо — камера повёрнута дальше в «+» (у Tapo так);
            // dy вниз — камера смотрит выше
            Est(i, k.x + m.dx / WIDTHS_PER_PAN, k.y + m.dy / hpt(k.y, m.dy > 0), m.score)
        }
    }

    fun locate(thumb: ByteArray): Fix? = fix(estimates(thumb))

    /** Двоичная запись: «BMAP», число кадров, у каждого x, y и уменьшенный кадр W×H. */
    fun encode(): ByteArray {
        val b = ByteArrayOutputStream(8 + keys.size * (8 + ViewAlign.W * ViewAlign.H))
        DataOutputStream(b).use { o ->
            o.writeInt(MAGIC); o.writeInt(keys.size)
            for (k in keys) { o.writeFloat(k.x); o.writeFloat(k.y); o.write(k.thumb) }
        }
        return b.toByteArray()
    }

    /** Метка карты (для синхронизации): по содержимому. */
    val id: String by lazy { idOf(encode()) }

    companion object {
        /** Насколько лучшее совпадение должно быть лучше несогласного с ним. */
        const val MARGIN = 0.08f
        /** Оценки ближе этого — об одном и том же месте (поворот ≈ 7 % ширины кадра; наклон по карте грубый — до ≈ 30 % высоты, его уточняет сверка с эталоном). */
        const val TOL_X = 0.03f
        const val TOL_Y = 0.35f
        /** Tapo C220: поворот на 1 — сдвиг картинки на 2,4 ширины кадра (замерено обходом: 0,125 → 0,30). */
        const val WIDTHS_PER_PAN = 2.4f
        const val DEFAULT_HPT = 0.85f
        private const val ROW_TOL = 0.05f
        /** Полный круг в единицах поворота (края −1 и +1 видят одно и то же место). */
        const val TURN = 2.16f

        private const val MAGIC = 0x424d4150      // "BMAP"

        fun decode(b: ByteArray): ViewMap? = runCatching {
            DataInputStream(b.inputStream()).use { i ->
                if (i.readInt() != MAGIC) return null
                val n = i.readInt()
                if (n !in 1..200) return null
                ViewMap(List(n) { Key(i.readFloat(), i.readFloat(), ByteArray(ViewAlign.W * ViewAlign.H).also { t -> i.readFully(t) }) })
            }
        }.getOrNull()

        fun idOf(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).take(8).joinToString("") { "%02x".format(it) }

        /** Разница поворотов с учётом круга. */
        fun dPan(a: Float, b: Float): Float { val d = a - b; return d - TURN * (d / TURN).roundToInt() }

        fun fix(est: List<Est>): Fix? {
            // наклон за пределами хода камеры — сдвиг по вертикали найден неверно
            val ok = est.filter { abs(it.y) <= 1.08f }
            val best = ok.maxByOrNull { it.score } ?: return null
            fun near(e: Est) = abs(dPan(e.x, best.x)) <= TOL_X && abs(e.y - best.y) <= TOL_Y
            val rival = ok.filter { !near(it) }.maxOfOrNull { it.score } ?: -1f
            val agreeing = ok.filter { near(it) && it.score >= ViewAlign.GOOD }
            // точнее всего опорный кадр, ближе всего к виду (сдвиг картинки меньше); остальные — подтверждение
            return Fix(best.x, best.y, best.score, best.score - rival, agreeing.size)
        }
    }
}

/**
 * Карты на устройстве: для дня (цветная картинка) и для ночи (ИК) — разный свет не сравниваем.
 * Файлы в папке приложения; синхронизация передаёт только метку, саму карту устройство забирает у соседа один раз.
 */
class MapStore(private val dir: File) {
    private val cache = HashMap<Boolean, ViewMap?>()
    /** Карта поменялась на этом устройстве (сняли по кнопке): colorful, метка. */
    @Volatile var onLocalChange: ((Boolean, String) -> Unit)? = null

    private fun file(colorful: Boolean) = File(dir, if (colorful) "map-day.bin" else "map-night.bin")

    @Synchronized fun get(colorful: Boolean): ViewMap? = cache.getOrPut(colorful) {
        file(colorful).takeIf { it.isFile }?.let { runCatching { ViewMap.decode(it.readBytes()) }.getOrNull() }
    }

    fun id(colorful: Boolean): String? = get(colorful)?.id

    /** Сохранить карту, снятую здесь. */
    fun save(colorful: Boolean, map: ViewMap) {
        write(colorful, map.encode(), map)
        onLocalChange?.invoke(colorful, map.id)
    }

    /** Карта с другого устройства: метка должна совпасть с содержимым. */
    fun putSynced(colorful: Boolean, id: String, blob: ByteArray): Boolean {
        if (ViewMap.idOf(blob) != id) return false
        val m = ViewMap.decode(blob) ?: return false
        write(colorful, blob, m)
        return true
    }

    /** Содержимое карты по метке (для соседа). */
    fun blob(id: String): ByteArray? = listOf(true, false).firstOrNull { id(it) == id }?.let { file(it).readBytes() }

    @Synchronized private fun write(colorful: Boolean, blob: ByteArray, m: ViewMap) {
        dir.mkdirs()
        val tmp = File(dir, file(colorful).name + ".tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(file(colorful))) { file(colorful).delete(); tmp.renameTo(file(colorful)) }
        cache[colorful] = m
    }

    companion object {
        fun key(colorful: Boolean) = if (colorful) "map:day" else "map:night"
        val KEYS = listOf("map:day" to true, "map:night" to false)
    }
}

/**
 * Карты в синхронизации: в документе настроек — только метка ("map:day" / "map:night" → {"id": …}),
 * саму карту (≈ 250 КБ) устройство забирает у соседа запросом /map один раз, когда метка новая.
 * Иначе каждый ежеминутный обмен пересылал бы её целиком.
 */
object MapSync {
    fun data(id: String) = "{\"id\":\"$id\"}"
    fun idOf(data: String?): String? = data?.let { runCatching { (MiniJson.parse(it) as? Map<*, *>)?.get("id") as? String }.getOrNull() }

    /** Карты из документа, которых на этом устройстве нет: (colorful, метка). */
    fun missing(doc: SyncDoc, store: MapStore): List<Pair<Boolean, String>> = MapStore.KEYS.mapNotNull { (k, colorful) ->
        idOf(doc.sections[k]?.data)?.takeIf { it != store.id(colorful) }?.let { colorful to it }
    }

    /** Документ с меткой карты, снятой на этом устройстве. */
    fun stamp(doc: SyncDoc, colorful: Boolean, id: String, now: Long): SyncDoc {
        val k = MapStore.key(colorful)
        val v = maxOf(now, (doc.sections[k]?.v ?: 0L) + 1)
        return SyncDoc(doc.sections + (k to SyncDoc.Section(v, data(id))))
    }
}
