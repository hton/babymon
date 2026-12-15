package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random

class ViewAlignTest {
    /** «Панорама» с крупными пятнами; вид камеры — окно 640×360 из неё. */
    private val pano: Array<IntArray> by lazy {
        val pw = 2400; val ph = 900; val rnd = Random(3)
        val img = Array(ph) { IntArray(pw) { 120 } }
        repeat(400) {
            val cx = rnd.nextInt(pw); val cy = rnd.nextInt(ph); val r = 10 + rnd.nextInt(60); val v = rnd.nextInt(256)
            for (y in maxOf(0, cy - r) until minOf(ph, cy + r)) for (x in maxOf(0, cx - r) until minOf(pw, cx + r))
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) < r * r) img[y][x] = v
        }
        img
    }

    private fun view(x0: Int, y0: Int, rnd: Random = Random(1)): ByteArray {
        val rgba = ByteArray(640 * 360 * 4)
        for (y in 0 until 360) for (x in 0 until 640) {
            val v = (pano[y0 + y][x0 + x] + rnd.nextInt(-6, 7)).coerceIn(0, 255).toByte()
            val i = (y * 640 + x) * 4; rgba[i] = v; rgba[i + 1] = v; rgba[i + 2] = v; rgba[i + 3] = -1
        }
        return ViewAlign.thumb(rgba, 640, 360)
    }

    /** Нижняя половина кадра — другая (перестелили постель, человек внизу), верх тот же. */
    private fun newBedding(t: ByteArray): ByteArray {
        val rnd = Random(42); val out = t.copyOf()
        for (y in ViewAlign.H / 2 until ViewAlign.H) for (x in 0 until ViewAlign.W)
            out[y * ViewAlign.W + x] = (if (((x / 6) + (y / 3) + rnd.nextInt(2)) % 2 == 0) 30 else 220).toByte()
        return out
    }

    @Test fun newBeddingMatchesByUpperHalfOnly() {
        val ref = view(800, 300)
        val cur = newBedding(view(800, 300, Random(9)))
        assertTrue("по всему кадру не совпадает", !ViewAlign.match(ref, cur).good)
        val m = ViewAlign.match(ref, cur, upper = true)
        assertTrue("по верху совпадает: $m", m.good && m.upper)
        assertEquals(0f, m.dx, 0.012f); assertEquals(0f, m.dy, 0.02f)
        // камеру действительно повернули — верх показывает сдвиг, а не «на месте»
        val turned = ViewAlign.match(ref, newBedding(view(800 + 200, 300, Random(5))), upper = true)
        assertTrue("сдвиг виден: $turned", turned.good && abs(turned.dx + 200 / 640f) < 0.02f)
        // совсем другое место — не совпадает и по верху
        assertTrue(!ViewAlign.match(ref, newBedding(view(100, 50, Random(11))), upper = true).good)
    }

    @Test fun findsShift() {
        val ref = view(800, 300)
        for ((sx, sy) in listOf(0 to 0, 160 to 0, -250 to 40, 60 to -70, 300 to 90)) {
            // камера смотрит правее на sx: картинка эталона сдвинулась влево на sx
            val m = ViewAlign.match(ref, view(800 + sx, 300 + sy, Random(sx + 7)))
            assertTrue("$sx,$sy → $m", m.good)
            assertEquals("dx при $sx", -sx / 640f, m.dx, 0.012f)
            assertEquals("dy при $sy", -sy / 360f, m.dy, 0.02f)
        }
    }

    @Test fun otherViewIsNotGood() {
        val m = ViewAlign.match(view(100, 100), view(1700, 400))
        assertTrue("$m", !m.good)
    }

    @Test fun encodeRoundTrip() {
        val t = view(500, 200)
        assertTrue(ViewAlign.decode(ViewAlign.encode(t))!!.contentEquals(t))
    }

    /** Настоящие кадры с камеры (если есть, вне проекта): поворот +0,1 и наклон +0,2 — поправка обратная. */
    @Test fun realCameraCalibration() {
        val dir = System.getenv("BABYMON_PTZ")?.let(::File)?.takeIf { it.isDirectory } ?: return
        fun t(n: String) = ImageIO.read(File(dir, "$n.png")).let { im ->
            val rgba = ByteArray(im.width * im.height * 4)
            for (y in 0 until im.height) for (x in 0 until im.width) {
                val c = im.getRGB(x, y); val i = (y * im.width + x) * 4
                rgba[i] = (c shr 16).toByte(); rgba[i + 1] = (c shr 8).toByte(); rgba[i + 2] = c.toByte()
            }
            ViewAlign.thumb(rgba, im.width, im.height)
        }
        val pan = ViewAlign.match(t("a0"), t("a1"))
        println("поворот +0.1: $pan, поправка ${pan.panFix}")
        assertTrue(pan.good); assertEquals(-0.1f, pan.panFix, 0.015f); assertEquals(0f, pan.tiltFix, 0.03f)
        val tilt = ViewAlign.match(t("t0"), t("t1"))
        println("наклон +0.2: $tilt, поправка ${tilt.tiltFix}")
        assertTrue(tilt.good); assertEquals(-0.2f, tilt.tiltFix, 0.04f); assertEquals(0f, tilt.panFix, 0.015f)
        assertTrue(ViewAlign.match(t("a0"), t("a2")).let { it.good && kotlin.math.abs(it.panFix) < 0.01f })
    }
}
