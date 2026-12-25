package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.random.Random

class ViewMapTest {
    /**
     * Синтетическая «комната»: панорама с пятнами. Камера в (px, py) видит окно 640×360: поворот на 1 — сдвиг на
     * 2,4 ширины кадра (картинка уезжает вправо — окно влево), наклон на 1 — 0,85 высоты (выше — окно вверх).
     */
    private val pxPerPan = (ViewMap.WIDTHS_PER_PAN * 640).toInt()
    private val pxPerTilt = (0.85f * 360).toInt()
    private val pano: Array<IntArray> by lazy {
        val pw = 2 * pxPerPan + 640; val ph = 2 * pxPerTilt + 360; val rnd = Random(5)
        val img = Array(ph) { IntArray(pw) { 120 } }
        repeat(1400) {
            val cx = rnd.nextInt(pw); val cy = rnd.nextInt(ph); val r = 8 + rnd.nextInt(50); val v = rnd.nextInt(256)
            for (y in maxOf(0, cy - r) until minOf(ph, cy + r)) for (x in maxOf(0, cx - r) until minOf(pw, cx + r))
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) < r * r) img[y][x] = v
        }
        img
    }

    private fun view(px: Float, py: Float, seed: Int = 1): ByteArray {
        val x0 = ((1f - px) * pxPerPan).toInt(); val y0 = ((1f - py) * pxPerTilt).toInt()
        val rnd = Random(seed)
        val rgba = ByteArray(640 * 360 * 4)
        for (y in 0 until 360) for (x in 0 until 640) {
            val v = (pano[y0 + y][x0 + x] + rnd.nextInt(-6, 7)).coerceIn(0, 255).toByte()
            val i = (y * 640 + x) * 4; rgba[i] = v; rgba[i + 1] = v; rgba[i + 2] = v; rgba[i + 3] = -1
        }
        return ViewAlign.thumb(rgba, 640, 360)
    }

    private fun map(): ViewMap = ViewMap(PtzController.MAP_ROWS.flatMap { y ->
        (0..8).map { -1f + it * PtzController.MAP_STEP }.map { x -> ViewMap.Key(x, y, view(x, y)) }
    })

    @Test fun locatesAnyViewByPicture() {
        val m = map()
        assertEquals(0.85f, m.tiltScale.first(), 0.05f)            // масштаб наклона карта меряет сама
        val rnd = Random(9)
        var sure = 0
        repeat(14) { i ->
            val px = -0.95f + rnd.nextFloat() * 1.9f; val py = -1f + rnd.nextFloat()
            val f = m.locate(view(px, py, seed = 100 + i))!!
            if (f.sure) {
                sure++
                assertEquals("поворот для ($px, $py)", px, f.x, 0.02f)
                assertEquals("наклон для ($px, $py)", py, f.y, 0.2f)
            }
        }
        assertTrue("уверенно $sure из 14", sure >= 11)
    }

    @Test fun unknownPlaceIsNotSure() {
        // совсем другая комната (другие пятна) — уверенного ответа нет
        val other = Random(77).let { r -> ByteArray(ViewAlign.W * ViewAlign.H) { (if ((it / 7 + r.nextInt(3)) % 2 == 0) 40 else 200).toByte() } }
        val f = map().locate(other)
        assertTrue("$f", f == null || !f.sure)
    }

    @Test fun encodeDecodeAndStore() {
        val m = ViewMap(listOf(ViewMap.Key(0.25f, -0.5f, view(0.25f, -0.5f)), ViewMap.Key(0.5f, -0.5f, view(0.5f, -0.5f))))
        val b = m.encode()
        val back = ViewMap.decode(b)!!
        assertEquals(2, back.keys.size)
        assertEquals(0.5f, back.keys[1].x, 0f)
        assertTrue(back.keys[0].thumb.contentEquals(m.keys[0].thumb))
        assertEquals(m.id, back.id)
        assertNull(ViewMap.decode(ByteArray(10)))

        val dir = Files.createTempDirectory("maps").toFile()
        try {
            val store = MapStore(dir)
            var changed: String? = null
            store.onLocalChange = { colorful, id -> assertTrue(colorful); changed = id }
            store.save(true, m)
            assertEquals(m.id, changed)
            assertEquals(m.id, MapStore(dir).id(true))           // с диска
            assertNull(store.get(false))
            assertNotNull(store.blob(m.id))
            // с другого устройства: метка должна совпасть с содержимым
            assertFalse(store.putSynced(false, "0000000000000000", b))
            assertTrue(store.putSynced(false, m.id, b))
            assertEquals(m.id, store.id(false))
        } finally { dir.deleteRecursively() }
    }

    @Test fun syncCarriesOnlyTheLabel() {
        val dir = Files.createTempDirectory("maps").toFile()
        try {
            val store = MapStore(dir)
            var doc = SyncDoc()
            doc = MapSync.stamp(doc, true, "abc123", 1000L)
            assertEquals("abc123", MapSync.idOf(doc.sections["map:day"]?.data))
            assertTrue(doc.sections["map:day"]!!.data!!.length < 40)
            assertEquals(listOf(true to "abc123"), MapSync.missing(doc, store))
            // новая метка — новее прежней (даже если часы отстают)
            val again = MapSync.stamp(doc, true, "def456", 10L)
            assertTrue(again.sections["map:day"]!!.v > doc.sections["map:day"]!!.v)
        } finally { dir.deleteRecursively() }
    }

    @Test fun panDifferenceAcrossTheEdge() {
        assertEquals(0.1f, ViewMap.dPan(0.95f, 0.85f), 1e-5f)
        // за краем хода: −1,0 и +1,06 — почти одно место на круге (2,16)
        assertTrue(abs(ViewMap.dPan(-1.0f, 1.06f) - 0.1f) < 1e-4f)
    }
}
