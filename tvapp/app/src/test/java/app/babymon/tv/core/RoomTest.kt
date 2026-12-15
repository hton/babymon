package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Узнавание комнаты. Кадры камеры берутся из папки BABYMON_FRAMES (снимки дома в проект не кладём);
 * нет папки — тест пропускается.
 *   A-*.jpg   — камера в одной точке (16:16)
 *   now-*.jpg — камера в другой точке (18:52), в том числе с человеком перед камерой
 */
class RoomTest {
    private val dir = File(System.getenv("BABYMON_FRAMES") ?: "/nonexistent")

    private class Frame(val gray: ByteArray, val rgba: ByteArray, val colorful: Boolean)

    private fun load(name: String, mirror: Boolean = false, grayOnly: Boolean = false): Frame {
        val img = ImageIO.read(File(dir, name))
        val w = 320; val h = 180
        val small = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        small.createGraphics().apply {
            setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            if (mirror) drawImage(img, w, 0, -w, h, null) else drawImage(img, 0, 0, w, h, null)
            dispose()
        }
        val gray = ByteArray(w * h); val rgba = ByteArray(w * h * 4)
        var chroma = 0L
        for (y in 0 until h) for (x in 0 until w) {
            val p = small.getRGB(x, y)
            var r = (p shr 16) and 0xff; var g = (p shr 8) and 0xff; var b = p and 0xff
            val l = (r * 77 + g * 150 + b * 29) shr 8
            if (grayOnly) { r = l; g = l; b = l }
            gray[y * w + x] = l.toByte()
            val i = (y * w + x) * 4
            rgba[i] = r.toByte(); rgba[i + 1] = g.toByte(); rgba[i + 2] = b.toByte(); rgba[i + 3] = -1
            chroma += kotlin.math.abs(r - g) + kotlin.math.abs(g - b)
        }
        return Frame(gray, rgba, chroma / (w * h) >= 6)
    }

    private fun fp(f: Frame) = SceneFingerprint.compute(f.gray, 320, 180)

    @Test fun fingerprintSeparatesCameraPositions() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val a = listOf("A-1616.jpg", "A2-1616.jpg").map { fp(load(it)) }
        val now = (0..5).map { fp(load("now-$it.jpg")) }
        val same = (1..4).map { SceneFingerprint.similarity(now[0], now[it]) }
        val other = now.map { SceneFingerprint.similarity(a[0], it) }
        val withPerson = SceneFingerprint.similarity(now[0], now[5])
        println("та же точка: ${same.map { "%.2f".format(it) }}, с человеком у камеры: ${"%.2f".format(withPerson)}, другая точка: ${other.map { "%.2f".format(it) }}")
        same.forEach { assertTrue("та же точка $it", it >= RoomRecognizer.SWITCH + 0.1f) }
        assertTrue("с человеком у камеры $withPerson", withPerson >= RoomRecognizer.STAY)
        other.forEach { assertTrue("другая точка $it", it < RoomRecognizer.NEW_PLACE - 0.05f) }
        assertTrue(SceneFingerprint.similarity(a[0], a[1]) > 0.9f)
        // кодирование для хранения в настройках почти не теряет точности
        val back = SceneFingerprint.decode(SceneFingerprint.encode(now[0]))!!
        assertTrue(SceneFingerprint.similarity(now[0], back) > 0.98f)
    }

    /** Прогон кадров через распознаватель: кадр каждые 0.5 с, первый — с «резкой сменой кадра» (если reset). */
    private fun run(rec: RoomRecognizer, f: Frame, seconds: Double, t0: Double, reset: Boolean = true): Double {
        var t = t0
        var first = reset
        while (t < t0 + seconds) {
            rec.onFrame(t, f.gray, 320, 180, quiet = !first, reset = first, colorful = f.colorful)
            first = false; t += 0.5
        }
        return t
    }

    @Test fun recognizerSwitchesStaysAndDetectsNewPlace() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val events = ArrayList<RoomRecognizer.Event>()
        val rec = RoomRecognizer("Детская") { events.add(it) }
        rec.rooms = mutableMapOf(
            "Гостиная" to mutableListOf(fp(load("A-1616.jpg"))),
            "Детская" to mutableListOf(fp(load("now-0.jpg"))),
        )
        // камера в Детской, люди ходят — остаёмся
        var t = run(rec, load("now-2.jpg"), 30.0, 0.0)
        assertTrue("лишние события: $events", events.none { it is RoomRecognizer.Event.Switch || it is RoomRecognizer.Event.NewPlace })
        // камеру перенесли в Гостиную
        t = run(rec, load("A2-1616.jpg"), 30.0, t)
        val sw = events.filterIsInstance<RoomRecognizer.Event.Switch>()
        assertEquals(listOf("Гостиная"), sw.map { it.room })
        assertEquals("Гостиная", rec.current)
        // камеру поставили в незнакомое место (зеркальная картинка — другая сцена)
        events.clear()
        run(rec, load("now-1.jpg", mirror = true), 30.0, t)
        println("незнакомое место: $events")
        assertTrue("ждём «новое место»: $events", events.any { it is RoomRecognizer.Event.NewPlace || it is RoomRecognizer.Event.Shifted })
        assertTrue(events.none { it is RoomRecognizer.Event.Switch })
    }

    @Test fun nightModeIsLightingNotMove() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val events = ArrayList<RoomRecognizer.Event>()
        val rec = RoomRecognizer("Детская") { events.add(it) }
        rec.rooms = mutableMapOf("Детская" to mutableListOf(fp(load("now-0.jpg"))), "Гостиная" to mutableListOf(fp(load("A-1616.jpg"))))
        var t = run(rec, load("now-1.jpg"), 20.0, 0.0)
        // включился ИК: картинка серая и темнее — комната та же, переключений и «нового места» нет
        val night = load("now-3.jpg", grayOnly = true)
        for (i in night.gray.indices) night.gray[i] = ((night.gray[i].toInt() and 0xff) * 0.45).toInt().toByte()
        t = run(rec, night, 60.0, t)
        println("ночь: $events")
        assertTrue(events.none { it is RoomRecognizer.Event.Switch || it is RoomRecognizer.Event.NewPlace })
        assertEquals("Детская", rec.current)
    }

    @Test fun roomWithoutFingerprintIsLearnedNotNewPlace() {
        val events = ArrayList<RoomRecognizer.Event>()
        val rec = RoomRecognizer("Гостиная") { events.add(it) }
        rec.checkOnStart(0.0)
        val g = ByteArray(320 * 180) { i -> ((i % 320) / 3 + (i / 320) / 2).toByte() }
        var t = 0.0
        while (t < 30) { rec.onFrame(t, g, 320, 180, quiet = true, reset = false, colorful = true); t += 0.5 }
        assertTrue("ждём запоминания: $events", events.any { it is RoomRecognizer.Event.Learn })
        assertTrue(events.none { it is RoomRecognizer.Event.NewPlace || it is RoomRecognizer.Event.Shifted })
    }

    @Test fun startupWaitsForSyncBeforeDecidingRoom() {
        // камеру перенесли; пока не было обмена с другими устройствами, о «новом месте» не сообщаем
        // (в тесте окно 30 с — длиннее обычного решения, ~16 с)
        val HOLD = 30.0
        val known = ByteArray(320 * 180) { i -> ((i % 320) / 3 + (i / 320) / 2).toByte() }
        val other = ByteArray(320 * 180) { i -> (if (((i % 320) / 20 + (i / 320) / 20) % 2 == 0) 30 else 220).toByte() }
        fun go(ready: () -> Boolean): List<Pair<Double, RoomRecognizer.Event>> {
            val ev = ArrayList<Pair<Double, RoomRecognizer.Event>>()
            var t = 0.0
            val rec = RoomRecognizer("Детская") { ev.add(t to it) }
            rec.rooms = mutableMapOf("Детская" to mutableListOf(SceneFingerprint.compute(known, 320, 180)))
            rec.checkOnStart(0.0)
            rec.holdUntil = HOLD; rec.ready = ready
            while (t < 60) { rec.onFrame(t, other, 320, 180, quiet = true, reset = false, colorful = true); t += 0.5 }
            return ev
        }
        val waiting = go { false }
        assertTrue("ждём «новое место»: $waiting", waiting.any { it.second is RoomRecognizer.Event.NewPlace })
        assertTrue("решение раньше обмена: $waiting", waiting.all { it.first >= HOLD })
        val synced = go { true }
        assertTrue("после обмена ждать не нужно: $synced", synced.first().first < HOLD)
    }

    @Test fun periodicCheckEvery30sWithoutSpam() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val events = ArrayList<Pair<Double, RoomRecognizer.Event>>()
        var now = 0.0
        val rec = RoomRecognizer("Детская") { events.add(now to it) }
        rec.rooms = mutableMapOf("Детская" to mutableListOf(fp(load("now-0.jpg"))), "Гостиная" to mutableListOf(fp(load("A-1616.jpg"))))
        rec.checkOnStart(0.0)
        // запуск в Детской: всё спокойно
        val d = load("now-1.jpg"); var t = 0.0
        while (t < 40) { now = t; rec.onFrame(t, d.gray, 320, 180, true, false, d.colorful); t += 0.5 }
        assertTrue("$events", events.none { it.second is RoomRecognizer.Event.Switch || it.second is RoomRecognizer.Event.NewPlace })
        // незнакомое место после резкой смены кадра — сообщение одно за 2 минуты, хотя проверка идёт раз в 30 с
        val m = load("now-2.jpg", mirror = true)
        val tMove = t
        var first = true
        while (t < tMove + 120) { now = t; rec.onFrame(t, m.gray, 320, 180, !first, first, m.colorful); first = false; t += 0.5 }
        val np = events.filter { it.second is RoomRecognizer.Event.NewPlace }
        assertEquals("одно сообщение: $events", 1, np.size)
        assertTrue("быстро после переноса: ${np[0].first - tMove}", np[0].first - tMove <= 20)
        // камеру поставили в Гостиную — узнаём на ближайшей проверке (≤ 30 с + подтверждение), без резкой смены кадра тоже
        val g = load("A-1616.jpg")
        val tG = t
        while (t < tG + 60) { now = t; rec.onFrame(t, g.gray, 320, 180, true, false, g.colorful); t += 0.5 }
        val sw = events.filter { it.second is RoomRecognizer.Event.Switch }
        assertEquals(listOf("Гостиная"), sw.map { (it.second as RoomRecognizer.Event.Switch).room })
        assertTrue("за ${sw[0].first - tG} с", sw[0].first - tG <= 40)
    }

    @Test fun withoutCameraMoveUnknownViewIsIgnoredButKnownRoomSwitches() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val events = ArrayList<RoomRecognizer.Event>()
        val rec = RoomRecognizer("Детская") { events.add(it) }
        rec.rooms = mutableMapOf("Детская" to mutableListOf(fp(load("now-0.jpg"))), "Гостиная" to mutableListOf(fp(load("A-1616.jpg"))))
        var t = run(rec, load("now-1.jpg"), 30.0, 0.0)           // после смены кадра уверенно «Детская»
        events.clear()
        val known = rec.rooms["Детская"]!!.size
        // незнакомая картинка без резкой смены кадра (кто-то заслонил, сумерки) — ни сообщений, ни запоминания
        t = run(rec, load("now-2.jpg", mirror = true), 90.0, t, reset = false)
        assertTrue("$events", events.isEmpty())
        assertEquals(known, rec.rooms["Детская"]!!.size)
        // а уверенно узнанная другая комната — переключаемся, даже если смену кадра не заметили
        run(rec, load("A-1616.jpg"), 60.0, t, reset = false)
        assertEquals("$events", listOf("Гостиная"), events.filterIsInstance<RoomRecognizer.Event.Switch>().map { it.room })
    }

    @Test fun streamGapRechecksRoom() {
        assumeTrue("нет кадров камеры (BABYMON_FRAMES)", dir.isDirectory)
        val events = ArrayList<RoomRecognizer.Event>()
        val rec = RoomRecognizer("Гостиная") { events.add(it) }
        rec.rooms = mutableMapOf("Детская" to mutableListOf(fp(load("now-0.jpg"))), "Гостиная" to mutableListOf(fp(load("A-1616.jpg"))))
        var t = run(rec, load("A2-1616.jpg"), 40.0, 0.0)
        assertTrue(rec.freshView(t) != null)
        // камеру выключили и перенесли: 2 минуты без кадров, потом сразу другая картинка без «резкой смены» в детекторе
        t += 120
        rec.onStreamGap(t)
        assertTrue("старый вид забыт", rec.freshView(t) == null)
        val d = load("now-1.jpg")
        val tGap = t
        while (t < tGap + 30) { rec.onFrame(t, d.gray, 320, 180, true, false, d.colorful); t += 0.5 }
        assertEquals("$events", listOf("Детская"), events.filterIsInstance<RoomRecognizer.Event.Switch>().map { it.room })
        // незнакомое место после перерыва — сообщение «новое место»
        events.clear(); rec.onStreamGap(t + 60); t += 60
        val m = load("now-2.jpg", mirror = true); val t2 = t
        while (t < t2 + 30) { rec.onFrame(t, m.gray, 320, 180, true, false, m.colorful); t += 0.5 }
        assertEquals("$events", 1, events.filterIsInstance<RoomRecognizer.Event.NewPlace>().size)
    }
}
