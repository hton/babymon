package app.babymon.tv.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Карта места камеры в комнате: опорные кадры обхода (особые точки XFeat) и где камера стояла при каждом.
 * Положения — в единицах поворота ONVIF на момент обхода, важны только относительно друг друга: сдвиг нуля
 * координат камеры (перезагрузка, перенос основания) карте не мешает — где камера, решает картинка.
 *
 * Свет: кадры обхода сняты при одном свете; пока камера стоит на месте и включено наблюдение, карта сама
 * добавляет вид при новом свете (ночью ИК не похож на день) — [learned].
 *
 * Где сейчас камера: кадр сравниваем с опорными; каждый совпавший даёт оценку места (его положение плюс сдвиг
 * картинки). Засчитываем место, на которое указывают хотя бы два кадра карты: одиночное совпадение бывает
 * ложным (повторяющийся узор обоев совпадает со сдвинутой копией).
 *
 * Наклон неравномерный (у нижнего края шаг сдвигает картинку меньше) — масштаб меряется по соседним рядам
 * при обходе ([Calib]).
 */
class PlaceMap(val room: String, val keys: List<Key>, val calib: Calib, val targets: Map<String, Target> = emptyMap()) {
    class Key(val x: Float, val y: Float, val colorful: Boolean, val learned: Boolean, val feats: Feats)

    /**
     * Цель режима на карте: (x, y) — по карте; (sx, sy) — сохранённое положение режима (координаты камеры),
     * для которого цель считали: положение сохранили заново — цель пересчитать.
     */
    data class Target(val x: Float, val y: Float, val sx: Float, val sy: Float)

    /**
     * Масштаб: [panPerWidth] — поворот на ширину кадра (у Tapo отрицательный: при росте поворота вид уходит влево);
     * наклон — положение центра кадра в высотах кадра для рядов [rowY] (по убыванию) — [rowF].
     */
    class Calib(val panPerWidth: Float, val rowY: FloatArray, val rowF: FloatArray) {
        private fun slope(i: Int) = if (rowY.size < 2) 1f else ((rowF[i] - rowF[i + 1]) / (rowY[i] - rowY[i + 1])).takeIf { it > 0.2f } ?: 1f
        /** Где центр кадра (в высотах) при наклоне y. */
        fun f(y: Float): Float {
            if (rowY.isEmpty()) return y
            if (y >= rowY[0]) return rowF[0] + (y - rowY[0]) * slope(0)
            for (i in 0 until rowY.size - 1) if (y >= rowY[i + 1]) {
                val t = (y - rowY[i + 1]) / (rowY[i] - rowY[i + 1]); return rowF[i + 1] + t * (rowF[i] - rowF[i + 1])
            }
            val l = rowY.size - 1
            return rowF[l] + (y - rowY[l]) * slope(maxOf(0, l - 1))
        }
        fun inv(v: Float): Float {
            if (rowY.isEmpty()) return v
            if (v >= rowF[0]) return rowY[0] + (v - rowF[0]) / slope(0)
            for (i in 0 until rowY.size - 1) if (v >= rowF[i + 1]) {
                val t = (v - rowF[i + 1]) / (rowF[i] - rowF[i + 1]); return rowY[i + 1] + t * (rowY[i] - rowY[i + 1])
            }
            val l = rowY.size - 1
            return rowY[l] + (v - rowF[l]) / slope(maxOf(0, l - 1))
        }
        companion object { val DEFAULT = Calib(-0.43f, floatArrayOf(), floatArrayOf()) }
    }

    /** Место по карте: score — сумма совпавших точек согласных кадров, votes — сколько их. */
    data class Fix(val x: Float, val y: Float, val score: Int, val votes: Int, val rival: Int, val sure: Boolean)

    private class Est(val x: Float, val y: Float, val n: Int, val d: Float, val key: Key)

    /**
     * Где вид [q] на карте. [near] — искать только около этого места (сверка «на месте ли камера»: несколько кадров
     * карты вместо всех). [colorful] — свет кадра: виды, добавленные для другого света, не берём (их место — своё).
     */
    fun locate(xf: XFeat, q: Feats, near: Pair<Float, Float>? = null): Fix? {
        val cand = if (near == null) keys else keys.filter { abs(dPan(it.x, near.first)) <= NEAR_X && abs(it.y - near.second) <= NEAR_Y }
        if (cand.isEmpty()) return null
        val hits = xf.match(q, cand.map { it.feats })
        val est = ArrayList<Est>()
        for ((k, h) in cand.zip(hits)) {
            if (h.n < XFeat.MIN_PAIRS || abs(h.ox) > 1.2f || abs(h.oy) > 1.2f) continue
            est += Est(k.x + h.ox * calib.panPerWidth, calib.inv(calib.f(k.y) - h.oy), h.n, h.ox * h.ox + h.oy * h.oy, k)
        }
        if (est.isEmpty()) return null
        fun support(e: Est) = est.filter { abs(dPan(it.x, e.x)) < VOTE_X && abs(it.y - e.y) < VOTE_Y }
        val best = est.maxBy { e -> support(e).sumOf { it.n } }
        val sup = support(best)
        val score = sup.sumOf { it.n }
        val rival = est.filter { it !in sup }.maxOfOrNull { e -> support(e).filter { it !in sup }.sumOf { it.n } } ?: 0
        // точнее всего кадр карты, ближе всех к виду (меньше пересчёта через край кадра)
        val c = sup.minBy { it.d }
        val sure = score >= MIN_SCORE && rival * 2 < score &&
            (sup.size >= 2 || (near != null && c.key.learned && score >= SINGLE_SCORE))
        return Fix(c.x, c.y, score, sup.size, rival, sure)
    }

    /** Добавить вид при новом свете (камера на месте); добавленных больше [MAX_LEARNED] — самый старый уходит. */
    fun withLearned(k: Key): PlaceMap {
        val learned = keys.filter { it.learned } + k
        val drop = (learned.size - MAX_LEARNED).coerceAtLeast(0)
        return PlaceMap(room, keys.filter { !it.learned } + learned.drop(drop), calib, targets)
    }

    fun withTarget(mode: String, t: Target) = PlaceMap(room, keys, calib, targets + (mode to t))

    /** Есть ли на карте вид этого света около места (для пополнения). */
    fun hasLight(colorful: Boolean, x: Float, y: Float) =
        keys.any { it.colorful == colorful && abs(dPan(it.x, x)) <= 0.15f && abs(it.y - y) <= 0.3f }

    fun encode(): ByteArray {
        val b = ByteArrayOutputStream(64 + keys.sumOf { 12 + it.feats.n * 68 })
        DataOutputStream(b).use { o ->
            o.writeInt(MAGIC); o.writeInt(VERSION); o.writeUTF(room)
            o.writeFloat(calib.panPerWidth); o.writeInt(calib.rowY.size)
            for (i in calib.rowY.indices) { o.writeFloat(calib.rowY[i]); o.writeFloat(calib.rowF[i]) }
            o.writeInt(keys.size)
            for (k in keys) {
                o.writeFloat(k.x); o.writeFloat(k.y)
                o.writeByte((if (k.colorful) 1 else 0) or (if (k.learned) 2 else 0))
                val f = k.feats
                o.writeShort(f.n)
                for (i in 0 until 2 * f.n) o.writeShort((f.xy[i] * 16).roundToInt())
                val d = ByteArray(64 * f.n) { (f.desc[it] * 127f).roundToInt().coerceIn(-127, 127).toByte() }
                o.write(d)
            }
            o.writeInt(targets.size)
            for ((m, t) in targets) { o.writeUTF(m); o.writeFloat(t.x); o.writeFloat(t.y); o.writeFloat(t.sx); o.writeFloat(t.sy) }
        }
        return b.toByteArray()
    }

    /** Метка карты (для синхронизации): по содержимому. */
    val id: String by lazy { idOf(encode()) }

    companion object {
        /** Сверка около места: кадры карты в пределах (поворот на ≈ 0,8 кадра, наклон на 0,6). */
        const val NEAR_X = 0.35f
        const val NEAR_Y = 0.6f
        /** Оценки ближе этого — об одном месте. */
        const val VOTE_X = 0.06f
        const val VOTE_Y = 0.12f
        const val MIN_SCORE = 25
        /** Единственный кадр (вид, добавленный при новом свете) — только около цели и с запасом. */
        const val SINGLE_SCORE = 40
        const val MAX_LEARNED = 16
        /** Полный круг в единицах поворота (края −1 и +1 видят одно и то же место). */
        const val TURN = 2.16f
        private const val MAGIC = 0x424d5032      // "BMP2"
        private const val VERSION = 1

        fun dPan(a: Float, b: Float): Float { val d = a - b; return d - TURN * (d / TURN).roundToInt() }

        fun idOf(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).take(8).joinToString("") { "%02x".format(it) }

        fun decode(b: ByteArray): PlaceMap? = runCatching {
            DataInputStream(b.inputStream()).use { i ->
                if (i.readInt() != MAGIC || i.readInt() != VERSION) return null
                val room = i.readUTF()
                val ppw = i.readFloat(); val nr = i.readInt()
                require(nr in 0..20)
                val ry = FloatArray(nr); val rf = FloatArray(nr)
                for (r in 0 until nr) { ry[r] = i.readFloat(); rf[r] = i.readFloat() }
                val nk = i.readInt()
                require(nk in 1..400)
                val keys = List(nk) {
                    val x = i.readFloat(); val y = i.readFloat(); val fl = i.readByte().toInt()
                    val n = i.readShort().toInt()
                    require(n in 0..XFeat.TOP_K)
                    val xy = FloatArray(2 * n) { i.readShort() / 16f }
                    val raw = ByteArray(64 * n).also { i.readFully(it) }
                    val desc = FloatArray(64 * n) { raw[it] / 127f }
                    for (p in 0 until n) {
                        var q = 0f; for (c in 0 until 64) q += desc[p * 64 + c] * desc[p * 64 + c]
                        val k = 1f / sqrt(q + 1e-12f); for (c in 0 until 64) desc[p * 64 + c] *= k
                    }
                    Key(x, y, fl and 1 != 0, fl and 2 != 0, Feats(n, xy, desc))
                }
                val nt = i.readInt()
                require(nt in 0..50)
                val targets = (0 until nt).associate { i.readUTF() to Target(i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat()) }
                PlaceMap(room, keys, Calib(ppw, ry, rf), targets)
            }
        }.getOrNull()

        /**
         * Масштаб по кадрам обхода: соседние в ряду — поворот на ширину кадра; соседние по наклону — сдвиг рядов.
         * [step] — шаг поворота обхода.
         */
        fun calibrate(xf: XFeat, keys: List<Key>, step: Float): Calib {
            val rows = keys.map { it.y }.sortedDescending().fold(ArrayList<Float>()) { acc, y -> if (acc.isEmpty() || acc.last() - y > 0.05f) acc.add(y); acc }
            fun rowOf(y: Float) = rows.indices.minBy { abs(rows[it] - y) }
            val ppw = ArrayList<Float>()
            for (k in keys) {
                val nb = keys.firstOrNull { rowOf(it.y) == rowOf(k.y) && abs(it.x - k.x - step) < 0.02f } ?: continue
                val h = xf.match(k.feats, listOf(nb.feats))[0]
                if (h.n >= 30 && abs(h.ox) > 0.1f) ppw += (k.x - nb.x) / h.ox
            }
            val seg = FloatArray(maxOf(0, rows.size - 1))
            for (r in 0 until rows.size - 1) {
                val s = ArrayList<Float>()
                for (k in keys.filter { rowOf(it.y) == r }) {
                    val lo = keys.firstOrNull { rowOf(it.y) == r + 1 && abs(dPan(it.x, k.x)) < 0.02f } ?: continue
                    val h = xf.match(k.feats, listOf(lo.feats))[0]
                    if (h.n >= 30 && h.oy < -0.05f) s += -h.oy
                }
                seg[r] = s.sorted().getOrNull(s.size / 2) ?: (rows[r] - rows[r + 1])
            }
            val f = FloatArray(rows.size)
            for (r in 1 until rows.size) f[r] = f[r - 1] - seg[r - 1]
            val p = ppw.sorted().getOrNull(ppw.size / 2)?.takeIf { it in -0.8f..-0.2f || it in 0.2f..0.8f } ?: Calib.DEFAULT.panPerWidth
            return Calib(p, rows.toFloatArray(), f)
        }
    }
}

/**
 * Карты комнат на устройстве (файл на комнату). Синхронизация передаёт только метку, саму карту устройство
 * забирает у соседа один раз.
 */
class MapStore(private val dir: File) {
    private val cache = HashMap<String, PlaceMap?>()
    /** Карта поменялась на этом устройстве (обход по кнопке, вид при новом свете): комната, метка. */
    @Volatile var onLocalChange: ((String, String) -> Unit)? = null

    private fun file(room: String) = File(dir, "place-" + PlaceMap.idOf(room.toByteArray()) + ".bin")

    @Synchronized fun get(room: String): PlaceMap? = cache.getOrPut(room) {
        file(room).takeIf { it.isFile }?.let { runCatching { PlaceMap.decode(it.readBytes()) }.getOrNull() }
    }

    /** Все карты на устройстве: комната → карта. */
    @Synchronized fun all(): Map<String, PlaceMap> {
        val out = HashMap<String, PlaceMap>()
        dir.listFiles { f -> f.name.startsWith("place-") && f.name.endsWith(".bin") }?.forEach { f ->
            val m = cache.values.firstOrNull { it != null && file(it.room) == f } ?: runCatching { PlaceMap.decode(f.readBytes()) }.getOrNull()
            if (m != null) { out[m.room] = m; cache[m.room] = m }
        }
        return out
    }

    fun id(room: String): String? = get(room)?.id

    fun save(room: String, map: PlaceMap) {
        write(room, map.encode(), map)
        onLocalChange?.invoke(room, map.id)
    }

    fun putSynced(room: String, id: String, blob: ByteArray): Boolean {
        if (PlaceMap.idOf(blob) != id) return false
        val m = PlaceMap.decode(blob)?.takeIf { it.room == room } ?: return false
        write(room, blob, m)
        return true
    }

    fun blob(id: String): ByteArray? = all().values.firstOrNull { it.id == id }?.let { file(it.room).readBytes() }

    @Synchronized private fun write(room: String, blob: ByteArray, m: PlaceMap) {
        dir.mkdirs()
        val f = file(room)
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        cache[room] = m
    }
}

/**
 * Карты в синхронизации: в документе настроек — только метка ("map:r:<комната>" → {"id": …}),
 * саму карту (≈ 1 МБ) устройство забирает у соседа запросом /map один раз, когда метка новая.
 */
object MapSync {
    const val PREFIX = "map:r:"
    fun data(id: String) = "{\"id\":\"$id\"}"
    fun idOf(data: String?): String? = data?.let { runCatching { (MiniJson.parse(it) as? Map<*, *>)?.get("id") as? String }.getOrNull() }

    /** Карты из документа, которых на этом устройстве нет: (комната, метка). */
    fun missing(doc: SyncDoc, store: MapStore): List<Pair<String, String>> = doc.sections.mapNotNull { (k, s) ->
        if (!k.startsWith(PREFIX)) return@mapNotNull null
        val room = k.removePrefix(PREFIX)
        idOf(s.data)?.takeIf { it != store.id(room) }?.let { room to it }
    }

    /** Документ с меткой карты, снятой (пополненной) на этом устройстве. */
    fun stamp(doc: SyncDoc, room: String, id: String, now: Long): SyncDoc {
        val k = PREFIX + room
        val v = maxOf(now, (doc.sections[k]?.v ?: 0L) + 1)
        return SyncDoc(doc.sections + (k to SyncDoc.Section(v, data(id))))
    }
}
