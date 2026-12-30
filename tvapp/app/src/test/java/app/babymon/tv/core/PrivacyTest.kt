package app.babymon.tv.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyTest {
    private val w = XFeat.GW; private val h = XFeat.GH

    @Test fun blackFrameWithCaptionIsPrivacy() {
        val g = ByteArray(w * h)
        // надпись посередине: несколько строк белых точек
        for (y in 85 until 92) for (x in 100 until 205 step 2) g[y * w + x] = 230.toByte()
        assertTrue(PtzController.isPrivacy(g))
    }

    @Test fun darkNightRoomIsNot() {
        val r = java.util.Random(1)
        // тёмная ИК-комната: шум 10..70 и строка даты сверху
        val g = ByteArray(w * h) { (10 + r.nextInt(60)).toByte() }
        for (x in 10 until 120) g[6 * w + x] = 220.toByte()
        assertFalse(PtzController.isPrivacy(g))
    }

    @Test fun blackFrameWithDateIsNot() {
        val g = ByteArray(w * h)
        for (x in 10 until 120) g[6 * w + x] = 220.toByte()     // объектив закрыт рукой, но дата камеры видна
        assertFalse(PtzController.isPrivacy(g))
    }
}
