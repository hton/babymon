package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/** Синтетические звуки 8 кГц: тихая комната, плач, взрослая речь, громкий хлопок. */
class CryDetectorTest {
    private val sr = 8000
    private val rnd = Random(1)

    private fun noise(sec: Double, amp: Double) = ShortArray((sec * sr).toInt()) { (rnd.nextGaussian() * amp * 32767).toInt().toShort() }

    /** Голос: основной тон f0 с «дрожанием» и 6 гармониками, сериями on/off сек, плюс фоновый шум. */
    private fun voice(sec: Double, f0: Double, amp: Double, on: Double, off: Double): ShortArray {
        val n = (sec * sr).toInt(); var ph = 0.0
        return ShortArray(n) { i ->
            val t = i.toDouble() / sr
            val inBurst = (t % (on + off)) < on
            val f = f0 * (1 + 0.04 * sin(2 * PI * 5 * t))
            ph += 2 * PI * f / sr
            var v = 0.0
            if (inBurst) for (h in 1..6) v += sin(h * ph) / h
            ((v * amp / 1.5 + rnd.nextGaussian() * 0.003) * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun run(vararg parts: ShortArray): List<Double> {
        val alerts = ArrayList<Double>()
        val d = CryDetector(onCry = { alerts.add(it) })
        for (p in parts) d.process(p)
        return alerts
    }

    @Test fun quietRoomNoAlert() = assertEquals(0, run(noise(120.0, 0.003)).size)

    @Test fun babyCryAlerts() {
        val alerts = run(noise(30.0, 0.003), voice(15.0, 450.0, 0.3, on = 1.2, off = 0.4))
        assertEquals(1, alerts.size)
    }

    @Test fun shortSquealNoAlert() =
        assertEquals(0, run(noise(30.0, 0.003), voice(1.5, 500.0, 0.3, on = 1.5, off = 0.0), noise(20.0, 0.003)).size)

    @Test fun adultSpeechNoAlert() =
        assertEquals(0, run(noise(30.0, 0.003), voice(60.0, 140.0, 0.3, on = 0.8, off = 0.3), voice(60.0, 220.0, 0.3, on = 0.6, off = 0.3)).size)

    @Test fun loudNoiseNoAlert() =
        assertEquals(0, run(noise(30.0, 0.003), noise(10.0, 0.2), noise(20.0, 0.003)).size)

    @Test fun quietCryInNoisyRoomStillHeard() {
        // фон погромче (вентилятор/улица), плач тише — но на 12+ дБ выше фона
        val alerts = run(noise(40.0, 0.01), voice(12.0, 420.0, 0.12, on = 1.0, off = 0.4))
        assertEquals(1, alerts.size)
    }

    @Test fun cooldownAfterAlert() {
        val alerts = run(noise(30.0, 0.003), voice(60.0, 450.0, 0.3, on = 1.2, off = 0.4))
        assertEquals("одно уведомление за минуту плача (пауза 2 мин)", 1, alerts.size)
    }

    @Test fun alawDecode() {
        assertTrue(CryDetector.alawToPcm(0xD5).toInt() in 0..16)          // «ноль» A-law
        assertTrue(CryDetector.alawToPcm(0x2A) < -30000)                    // максимум отрицательный
        assertTrue(CryDetector.alawToPcm(0xAA) > 30000)                     // максимум положительный
    }

    @Test fun micOffDetected() {
        val d = CryDetector(onCry = {})
        d.process(ShortArray(8000 * 60) { 8 })           // минута ровных отсчётов — ещё не повод (шумоподавление Tapo)
        assertTrue(!d.micOff)
        d.process(ShortArray(8000 * 250) { 8 })          // 5 минут без единого звука с подключения — микрофон выключен
        assertTrue(d.micOff)
        d.process(noise(1.0, 0.003))
        assertTrue(!d.micOff)
    }

    @Test fun quietRoomIsNotMicOff() {
        // замерено на C220: в тихой комнате точные нули по 20 с и дольше между звуками
        val d = CryDetector(onCry = {})
        d.process(noise(1.0, 0.003))
        d.process(ShortArray(8000 * 600))                // 10 минут тишины после звука
        assertTrue(!d.micOff)
    }

    @Test fun crackleIsNotNoise() {
        val d = CryDetector(onCry = {})
        d.process(noise(5.0, 0.001))                                   // тихий фон комнаты
        assertTrue(!d.noisy)
        val crackle = noise(5.0, 0.001)
        for (k in 0 until 10) for (i in 0 until 200) crackle[k * 4000 + i] = (if (i % 2 == 0) 20000 else -20000).toShort()  // щелчки 25 мс
        d.process(crackle)
        assertTrue(!d.noisy)
        d.process(noise(1.0, 0.2))                                     // громко держится — шум
        assertTrue(d.noisy)
    }
}
