package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.random.Random

class PlaceMapTest {
    // ---------- без нейросети ----------

    @Test fun tiltCurveRoundTrip() {
        val c = PlaceMap.Calib(-0.43f, floatArrayOf(0f, -0.5f, -1f), floatArrayOf(0f, -0.5f, -0.85f))
        for (y in listOf(0.3f, 0f, -0.2f, -0.5f, -0.75f, -1f, -1.2f)) assertEquals(y, c.inv(c.f(y)), 1e-4f)
        assertEquals(-0.675f, c.f(-0.75f), 1e-4f)                   // между рядами — по прямой
        assertEquals(-0.85f - 0.2f * 0.7f, c.f(-1.2f), 1e-4f)       // за нижним рядом — наклон последнего отрезка
    }

    private fun feats(seed: Int, n: Int = 40): Feats {
        val r = Random(seed)
        val desc = FloatArray(64 * n) { r.nextFloat() - 0.5f }
        for (i in 0 until n) { var q = 0f; for (c in 0 until 64) q += desc[i * 64 + c] * desc[i * 64 + c]; val k = 1f / kotlin.math.sqrt(q); for (c in 0 until 64) desc[i * 64 + c] *= k }
        return Feats(n, FloatArray(2 * n) { r.nextFloat() * 300 }, desc)
    }

    @Test fun encodeDecodeAndStore() {
        val m = PlaceMap("Спальня", listOf(PlaceMap.Key(0.1f, -0.5f, true, false, feats(1)), PlaceMap.Key(0.35f, -0.5f, false, true, feats(2))),
            PlaceMap.Calib(-0.43f, floatArrayOf(0f, -0.5f), floatArrayOf(0f, -0.5f)), mapOf("SLEEP" to PlaceMap.Target(0.1f, -0.5f, 0.12f, -0.48f)))
        val d = PlaceMap.decode(m.encode())!!
        assertEquals("Спальня", d.room)
        assertEquals(2, d.keys.size)
        assertTrue(d.keys[0].colorful && !d.keys[0].learned && !d.keys[1].colorful && d.keys[1].learned)
        assertEquals(m.keys[0].feats.xy[3], d.keys[0].feats.xy[3], 1f / 16)
        // описания после сжатия до байта почти те же
        var dot = 0f; for (c in 0 until 64) dot += m.keys[1].feats.desc[c] * d.keys[1].feats.desc[c]
        assertTrue(dot > 0.99f)
        assertEquals(PlaceMap.Target(0.1f, -0.5f, 0.12f, -0.48f), d.targets["SLEEP"])
        assertEquals(m.id, d.id)
        assertNull(PlaceMap.decode(byteArrayOf(1, 2, 3)))

        val dir = Files.createTempDirectory("maps").toFile()
        try {
            val s = MapStore(dir)
            var changed: Pair<String, String>? = null
            s.onLocalChange = { r, id -> changed = r to id }
            s.save("Спальня", m)
            assertEquals("Спальня" to m.id, changed)
            assertEquals(m.id, MapStore(dir).id("Спальня"))
            assertEquals(setOf("Спальня"), MapStore(dir).all().keys)
            val other = MapStore(Files.createTempDirectory("maps2").toFile())
            assertFalse(other.putSynced("Спальня", "чужая", m.encode()))
            assertFalse(other.putSynced("Зал", m.id, m.encode()))        // карта другой комнаты
            assertTrue(other.putSynced("Спальня", m.id, MapStore(dir).blob(m.id)!!))
            assertEquals(m.id, other.id("Спальня"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun learnedViewsAreBounded() {
        var m = PlaceMap("К", listOf(PlaceMap.Key(0f, 0f, true, false, feats(1))), PlaceMap.Calib.DEFAULT)
        repeat(PlaceMap.MAX_LEARNED + 5) { m = m.withLearned(PlaceMap.Key(0f, 0f, false, true, feats(10 + it))) }
        assertEquals(1 + PlaceMap.MAX_LEARNED, m.keys.size)
        assertFalse(m.keys[0].learned)
        assertTrue(m.hasLight(false, 0.1f, 0.1f))
        assertFalse(m.hasLight(false, 0.5f, 0f))
    }

    @Test fun syncCarriesOnlyTheLabel() {
        val dir = Files.createTempDirectory("maps").toFile()
        try {
            val s = MapStore(dir)
            val doc = MapSync.stamp(SyncDoc(emptyMap()), "Спальня", "abc", 1000L)
            assertEquals(listOf("Спальня" to "abc"), MapSync.missing(doc, s))
            assertEquals("abc", MapSync.idOf(doc.sections["map:r:Спальня"]?.data))
        } finally { dir.deleteRecursively() }
    }

    // ---------- с нейросетью (ONNX Runtime с моделью есть только в тестах Mac) ----------

    private val xf: XFeat? by lazy {
        val dirs = listOf("../app/src/main/assets", "src/main/assets")
        fun model(n: String) = dirs.map { File(it, n) }.firstOrNull { it.isFile }?.readBytes()
        runCatching { XFeat(model(XFeat.MODEL)!!, model(XFeat.MATCHER)!!) }.getOrNull()
    }

    /**
     * Синтетическая комната: панорама с пятнами, линиями и прямоугольниками. Камера в (px, py) видит окно 640×360:
     * поворот на 1 — 1/0,43 ширины кадра (при росте поворота картинка уходит вправо — окно влево, как у Tapo), наклон на 1 —
     * 0,85 высоты (выше — окно вверх).
     */
    private val pxPerPan = (640 / 0.43f).toInt()
    private val pxPerTilt = (0.85f * 360).toInt()
    private val pano: Array<IntArray> by lazy {
        val pw = (3.3f * pxPerPan).toInt() + 640; val ph = 2 * pxPerTilt + 360; val rnd = Random(5)
        val img = Array(ph) { y -> IntArray(pw) { x -> 110 + ((x / 7 + y / 11) % 5) * 3 } }
        repeat(2600) {
            val cx = rnd.nextInt(pw); val cy = rnd.nextInt(ph); val v = rnd.nextInt(256)
            when (rnd.nextInt(3)) {
                0 -> { val r = 4 + rnd.nextInt(30)
                    for (y in maxOf(0, cy - r) until minOf(ph, cy + r)) for (x in maxOf(0, cx - r) until minOf(pw, cx + r))
                        if ((x - cx) * (x - cx) + (y - cy) * (y - cy) < r * r) img[y][x] = v }
                1 -> { val w = 6 + rnd.nextInt(60); val h = 6 + rnd.nextInt(60)
                    for (y in cy until minOf(ph, cy + h)) for (x in cx until minOf(pw, cx + w)) img[y][x] = v }
                else -> { val len = 20 + rnd.nextInt(120); val dx = rnd.nextFloat() - 0.5f; val dy = rnd.nextFloat() - 0.5f
                    for (t in 0 until len) { val x = (cx + dx * t * 2).toInt(); val y = (cy + dy * t * 2).toInt()
                        if (x in 0 until pw - 1 && y in 0 until ph - 1) { img[y][x] = v; img[y][x + 1] = v; img[y + 1][x] = v } } }
            }
        }
        img
    }

    private fun view(px: Float, py: Float, seed: Int = 1): ByteArray {
        val x0 = ((2.2f - px) * pxPerPan).toInt(); val y0 = ((1f - py) * pxPerTilt).toInt()
        val rnd = Random(seed)
        val rgba = ByteArray(640 * 360 * 4)
        for (y in 0 until 360) for (x in 0 until 640) {
            val v = (pano[y0 + y][x0 + x] + rnd.nextInt(-6, 7)).coerceIn(0, 255).toByte()
            val i = (y * 640 + x) * 4; rgba[i] = v; rgba[i + 1] = v; rgba[i + 2] = v; rgba[i + 3] = -1
        }
        return XFeat.gray(rgba, 640, 360)
    }

    private fun map(x: XFeat, xs: List<Float> = (0..8).map { -1f + it * 0.25f }): PlaceMap {
        val keys = PtzController.MAP_ROWS.flatMap { y -> xs.map { px -> PlaceMap.Key(px, y, true, false, x.extract(view(px, y))) } }
        return PlaceMap("К", keys, PlaceMap.calibrate(x, keys, 0.25f))
    }

    @Test fun locatesViewsByKeypoints() {
        val x = xf
        assumeTrue("нет ONNX Runtime или модели", x != null)
        val m = map(x!!)
        assertEquals(-0.43f, m.calib.panPerWidth, 0.03f)
        assertEquals(-0.425f, m.calib.rowF[1], 0.04f)                     // наклон 0,5 → 0,85 × 0,5 высоты
        val rnd = Random(9)
        var sure = 0
        repeat(14) { i ->
            val px = -0.95f + rnd.nextFloat() * 1.9f; val py = -1f + rnd.nextFloat()
            val f = m.locate(x, x.extract(view(px, py, seed = 100 + i)))
            if (f != null && f.sure) {
                sure++
                assertEquals("поворот для ($px, $py)", px, f.x, 0.01f)
                assertEquals("наклон для ($px, $py)", py, f.y, 0.05f)
            }
        }
        assertTrue("узнано $sure из 14", sure >= 12)
        // около цели — тот же ответ по нескольким кадрам карты
        val near = m.locate(x, x.extract(view(0.1f, -0.6f, seed = 7)), 0.1f to -0.5f)
        assertNotNull(near); assertTrue(near!!.sure)
        assertEquals(0.1f, near.x, 0.01f)
    }

    @Test fun unknownPlaceIsNotSure() {
        val x = xf
        assumeTrue("нет ONNX Runtime или модели", x != null)
        // карта — левая часть панорамы, вид — правая (за картой)
        val m = map(x!!, (0..4).map { -1f + it * 0.25f })
        repeat(4) { i ->
            val f = m.locate(x, x.extract(view(1.2f + i * 0.15f, -0.5f, seed = 50 + i)))
            assertTrue("ложно узнал вид ${1.2f + i * 0.15f}: $f", f == null || !f.sure)
        }
    }
}
