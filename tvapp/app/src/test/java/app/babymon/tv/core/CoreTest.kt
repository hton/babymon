package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class CoreTest {
    private val fps = 10

    private fun feed(t: ActivityTracker, start: Double, seconds: Double, ratio: Float): Boolean {
        var awake = false
        for (i in 0 until (seconds * fps).toInt()) awake = t.update(start + i.toDouble() / fps, ratio) || awake
        return awake
    }

    // ---------- активность ----------
    @Test fun shortTwitchDoesNotWake() {
        val t = ActivityTracker(30.0, 8.0, 0.01f)
        feed(t, 0.0, 20.0, 0f)
        assertFalse(feed(t, 20.0, 2.0, 0.05f))
        assertFalse(feed(t, 22.0, 10.0, 0f))
    }

    @Test fun sustainedMotionWakes() {
        val t = ActivityTracker(30.0, 8.0, 0.01f)
        feed(t, 0.0, 5.0, 0f)
        assertTrue(feed(t, 5.0, 9.0, 0.05f))
    }

    @Test fun scatteredTwitchesExpire() {
        val t = ActivityTracker(30.0, 8.0, 0.01f)
        var ts = 0.0
        repeat(10) {
            assertFalse(feed(t, ts, 2.0, 0.05f)); assertFalse(feed(t, ts + 2, 38.0, 0f)); ts += 40
        }
    }

    @Test fun frameGapsCapped() {
        val t = ActivityTracker(30.0, 8.0, 0.01f)
        t.update(0.0, 0.05f)
        assertFalse(t.update(20.0, 0.05f))
    }

    // ---------- маски ----------
    @Test fun polygonMask() {
        val m = Masks.fromPolygons(100, 100, listOf(Config.poly(0.1f, 0.1f, 0.5f, 0.1f, 0.5f, 0.5f, 0.1f, 0.5f)), false)
        assertEquals(1600, Masks.count(m))   // квадрат 40x40
        assertEquals(10000, Masks.count(Masks.fromPolygons(100, 100, emptyList(), true)))
        assertEquals(0, Masks.count(Masks.fromPolygons(100, 100, emptyList(), false)))
    }

    @Test fun componentsAndOpen() {
        val w = 50; val h = 50
        val m = ByteArray(w * h)
        rect(m, w, 5, 5, 15, 15); rect(m, w, 30, 30, 40, 35); m[48 * w + 2] = 1   // два пятна + шумовой пиксель
        val opened = Masks.open3(m, w, h)
        val blobs = Components.find(opened, w, h)
        assertEquals(2, blobs.size)
        assertEquals(setOf(100, 50), blobs.map { it.area }.toSet())
    }

    @Test fun gridMask() {
        val g = GridMask(4, 2)
        assertEquals(32, Masks.count(g.toMask(8, 4, emptyIsFull = true)))
        assertEquals(0, Masks.count(g.toMask(8, 4, emptyIsFull = false)))
        g.toggle(1, 0); g.toggle(3, 1)
        val m = g.toMask(8, 4, emptyIsFull = true)
        assertEquals(8, Masks.count(m))                    // 2 клетки по 2x2 пикселя
        assertEquals(1, m[0 * 8 + 2].toInt()); assertEquals(1, m[3 * 8 + 7].toInt())
        assertEquals(g, GridMask.decode(g.encode()))
        // клетки по центрам полигона: левая половина кадра
        val half = GridMask.fromPolygons(listOf(Config.poly(0f, 0f, 0.5f, 0f, 0.5f, 1f, 0f, 1f)), 4, 2)
        assertEquals(4, half.count()); assertTrue(half[1, 1]); assertFalse(half[2, 0])
        // старая сетка 32×18 → 16×9
        val old = GridMask.fromPolygons(listOf(Config.poly(0f, 0f, 0.5f, 0f, 0.5f, 1f, 0f, 1f)), 32, 18)
        val r = old.resample(16, 9)
        assertEquals(72, r.count()); assertTrue(r[7, 8]); assertFalse(r[8, 0])
    }

    @Test fun fillEnclosedOutline() {
        val g = GridMask(10, 8)
        // ромб из диагональных линий вокруг (5,4) — замкнут для хода по 4 направлениям
        listOf(5 to 1, 6 to 2, 7 to 3, 8 to 4, 7 to 5, 6 to 6, 5 to 7, 4 to 6, 3 to 5, 2 to 4, 3 to 3, 4 to 2).forEach { (c, r) -> g[c, r] = true }
        val before = g.count()
        val filled = g.fillEnclosed()
        assertTrue(filled > 0); assertTrue(g[5, 4]); assertTrue(g[4, 4]); assertFalse(g[0, 0]); assertFalse(g[9, 7])
        assertEquals(before + filled, g.count())
        // незамкнутый контур (разрыв) — ничего не закрашиваем
        val open = GridMask(10, 8)
        for (c in 2..7) { open[c, 2] = true; open[c, 6] = true }
        for (r in 2..6) open[2, r] = true
        assertEquals(0, open.fillEnclosed())
    }

    // ---------- кто есть кто ----------
    private val W = 320; private val H = 180
    private val mat = Config.poly(0.3f, 0.5f, 0.9f, 0.5f, 0.9f, 0.95f, 0.3f, 0.95f)

    private fun rect(m: ByteArray, w: Int, x1: Int, y1: Int, x2: Int, y2: Int) {
        for (y in y1 until y2) for (x in x1 until x2) m[y * w + x] = 1
    }

    private fun fg(vararg r: IntArray): ByteArray {
        val m = ByteArray(W * H); for (x in r) rect(m, W, x[0], x[1], x[2], x[3]); return m
    }

    @Test fun splitDetectionsRules() {
        val zones = Masks.fromPolygons(640, 360, listOf(mat), false)
        val dets = listOf(
            Detection("person", .8f, 50f, 20f, 150f, 300f),     // высокий — взрослый
            Detection("person", .5f, 300f, 250f, 400f, 300f),   // маленький в зоне — малыш
            Detection("person", .5f, 20f, 20f, 60f, 60f),       // маленький вне зоны — взрослый вдалеке
            Detection("cat", .7f, 400f, 100f, 450f, 150f),
        )
        val o = splitDetections(dets, 640, 360, zones, 640, 360, true, listOf("cat"), 0.22f)
        assertEquals(2, o.adults.size); assertEquals(1, o.babies.size); assertEquals(1, o.animals.size)
        val noZones = splitDetections(dets, 640, 360, Masks.fromPolygons(640, 360, emptyList(), true), 640, 360, false, listOf("cat"), 0.22f)
        assertEquals(3, noZones.adults.size); assertEquals(0, noZones.babies.size)
    }

    @Test fun personSplitterRealScenes() {
        // рамки — с кадров камеры (доли кадра 640×360); «Безопасная зона», опасная зона у правого края
        fun d(x1: Float, y1: Float, x2: Float, y2: Float, c: Float = .6f) = Detection("person", c, x1 * 640, y1 * 360, x2 * 640, y2 * 360)
        val danger = Masks.fromPolygons(640, 360, listOf(Config.poly(0.9f, 0f, 1f, 0f, 1f, 1f, 0.9f, 1f)), false)
        val h = Config().adultMinHeight
        fun safe(sp: PersonSplitter, t: Double, vararg ds: Detection) =
            sp.split(t, ds.toList(), 640, 360, danger, 640, 360, true, listOf("cat"), h, babyAnywhere = true)
        // взрослый полулёжа за малышом и малыш ближе к камере — почти одной высоты (0.26), взрослый шире
        val adult = d(0.49f, 0.43f, 0.79f, 0.69f); val baby = d(0.50f, 0.61f, 0.71f, 0.87f)
        safe(PersonSplitter(), 0.0, adult, baby).let { assertEquals(listOf(adult), it.adults); assertEquals(listOf(baby), it.babies) }
        // тот же взрослый один (малыша нейросеть не нашла) — взрослый, а не малыш (ошибка 0.8.19)
        safe(PersonSplitter(), 0.0, d(0.49f, 0.41f, 0.78f, 0.70f)).let { assertEquals(1, it.adults.size); assertEquals(0, it.babies.size) }
        // стоящий взрослый
        safe(PersonSplitter(), 0.0, d(0.76f, 0.03f, 0.87f, 0.60f)).let { assertEquals(1, it.adults.size) }
        // малыш один ползёт вне опасной зоны (0.22) — малыш; привстал там же (0.30) — по памяти всё ещё малыш
        val sp = PersonSplitter()
        assertEquals(1, safe(sp, 0.0, d(0.36f, 0.60f, 0.58f, 0.82f)).babies.size)
        assertEquals(1, safe(sp, 5.0, d(0.36f, 0.55f, 0.60f, 0.85f)).babies.size)
        // память — 10 с: через 20 с такая же рамка без подтверждения — взрослый
        assertEquals(1, safe(PersonSplitter().also { safe(it, 0.0, d(0.36f, 0.60f, 0.58f, 0.82f)) }, 20.0, d(0.36f, 0.55f, 0.60f, 0.85f)).adults.size)
        // «Сон»: невысокий вне зоны сна — взрослый вдалеке (зона сна здесь — правый край)
        val sleep = PersonSplitter().split(0.0, listOf(d(0.36f, 0.60f, 0.58f, 0.82f)), 640, 360, danger, 640, 360, true, listOf("cat"), h)
        assertEquals(0, sleep.babies.size)
    }

    @Test fun excludesAdultBlobKeepsBaby() {
        val at = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5, margin = 0f, maxBlobRatio = 1f, edgeBlobRatio = 1f, disturbRatio = 1f)
        at.update(0.0, SceneObjects(adults = listOf(Detection("person", .9f, 50f, 25f, 100f, 150f))), W, H)
        val a = at.attribute(0.5, fg(intArrayOf(75, 50, 130, 100), intArrayOf(200, 130, 220, 145)), W, H)
        assertEquals(1, a.blobsExcluded); assertEquals(1, a.blobsBaby)
        assertEquals(20f * 15 / (W * H), a.babyRatio, 1e-6f)
    }

    @Test fun exclusionExpires() {
        val at = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5, margin = 0f, holdSec = 2.0)
        at.update(0.0, SceneObjects(animals = listOf(Detection("cat", .8f, 0f, 0f, 50f, 50f))), W, H)
        val f = fg(intArrayOf(10, 10, 25, 25))
        assertEquals(0f, at.attribute(1.0, f, W, H).babyRatio)
        assertTrue(at.attribute(5.0, f, W, H).babyRatio > 0)
    }

    @Test fun bigEdgeAndDisturbanceRules() {
        val at = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5)
        assertEquals(0f, at.attribute(0.0, fg(intArrayOf(100, 50, 150, 100)), W, H).babyRatio)   // 2500 px ≈ 4.3% — крупно
        val at2 = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5, maxBlobRatio = 1f)
        assertEquals(0f, at2.attribute(0.0, fg(intArrayOf(0, 50, 20, 100)), W, H).babyRatio)    // 1000 px у края
        val at3 = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5, maxBlobRatio = 1f, edgeBlobRatio = 1f)
        val big = fg(intArrayOf(0, 0, 320, 50), intArrayOf(200, 130, 220, 145))
        val small = fg(intArrayOf(200, 130, 220, 145))
        assertEquals(0f, at3.attribute(0.0, big, W, H).babyRatio)
        assertEquals(0f, at3.attribute(1.0, small, W, H).babyRatio)    // ещё «возмущено»
        assertTrue(at3.attribute(3.0, small, W, H).babyRatio > 0)
    }

    @Test fun fragmentsNearForeignBlobExcluded() {
        val at = MotionAttributor(GridMask(), GridMask(), minBlobPx = 5, maxBlobRatio = 1f, disturbRatio = 1f)
        val a = at.attribute(0.0, fg(intArrayOf(0, 50, 30, 180), intArrayOf(33, 100, 40, 108), intArrayOf(200, 130, 215, 140)), W, H)
        assertEquals(1, a.blobsBaby)
        assertEquals(15f * 10 / (W * H), a.babyRatio, 1e-6f)
    }

    @Test fun zonesAndIgnore() {
        val ign = Config.poly(0f, 0f, 0.4f, 0f, 0.4f, 0.06f, 0f, 0.06f)
        val at = MotionAttributor(GridMask.fromPolygons(listOf(mat)), GridMask.fromPolygons(listOf(ign)), minBlobPx = 5)
        val a = at.attribute(0.0, fg(intArrayOf(5, 1, 100, 8), intArrayOf(10, 50, 40, 80), intArrayOf(150, 125, 170, 140)), W, H)
        assertEquals(1, a.blobsBaby); assertEquals(0, a.blobsExcluded)
    }

    // ---------- решение ----------
    @Test fun evidence() {
        val ev = Evidence(30.0)
        ev.add(10.0, babySeen = false, adultSeen = true)
        assertTrue(ev.decide(20.0, 0.0).first)
        assertEquals(false to "в комнате взрослый", ev.decide(20.0, 60.0))
        assertTrue(ev.decide(100.0, 60.0).first)
    }

    // ---------- YOLO: пост-обработка ----------
    @Test fun yoloPostprocess() {
        val n = 3
        val out = FloatArray(84 * n)
        fun set(i: Int, cx: Float, cy: Float, w: Float, h: Float, cls: Int, s: Float) {
            out[i] = cx; out[n + i] = cy; out[2 * n + i] = w; out[3 * n + i] = h; out[(4 + cls) * n + i] = s
        }
        set(0, 320f, 320f, 100f, 200f, 0, 0.9f)   // человек
        set(1, 322f, 318f, 100f, 200f, 0, 0.6f)   // дубль — уйдёт в NMS
        set(2, 100f, 400f, 40f, 30f, 15, 0.5f)    // кошка
        val lb = Yolo.Letterbox(640, 1f, 0f, 140f) // кадр 640x360 в 640x640
        val d = Yolo.postprocess(out, n, lb, 640, 360, 0.3f)
        assertEquals(2, d.size)
        val p = d.first { it.label == "person" }
        assertEquals(270f, p.x1, 0.01f); assertEquals(80f, p.y1, 0.01f)
        assertEquals("cat", d.first { it.label != "person" }.label)
    }

    @Test fun yoloPreprocessLetterbox() {
        val rgba = ByteArray(64 * 36 * 4) { 255.toByte() }
        val buf = FloatBuffer.allocate(3 * 64 * 64)
        val lb = Yolo.preprocess(rgba, 64, 36, 64, buf)
        assertEquals(14f, lb.padY, 0.01f)
        assertEquals(114f / 255f, buf.get(0), 1e-6f)          // поле
        assertEquals(1f, buf.get(20 * 64 + 10), 1e-6f)       // картинка
    }

    @Test fun yoloPreprocessSmoothsWhenShrinking() {
        // вертикальные полосы в 1 пиксель (чёрная/белая) при уменьшении вдвое — серый, а не одна из полос
        val w = 64; val h = 36
        val rgba = ByteArray(w * h * 4) { i -> if ((i / 4) % w % 2 == 0) 0 else 255.toByte() }
        val buf = FloatBuffer.allocate(3 * 32 * 32)
        val lb = Yolo.preprocess(rgba, w, h, 32, buf)
        val v = buf.get((lb.padY.toInt() + 5) * 32 + 10)
        assertEquals(0.5f, v, 0.01f)
    }

    @Test fun yoloOnlyForMotionNearZones() {
        // зона малыша — левая четверть кадра; движение справа нейросеть не запускает, рядом с зоной — запускает
        val cfg = Config(zones = GridMask.fromPolygons(listOf(Config.poly(0f, 0f, 0.25f, 0f, 0.25f, 1f, 0f, 1f))), ignore = GridMask())
        val mon = Monitor(cfg, object : Monitor.Listener { override fun onAlert(event: Monitor.AlertEvent) {} })
        fun frame(bx: Int?) = ByteArray(W * H) { i -> val x = i % W; val y = i / W
            (if (bx != null && x in bx until bx + 20 && y in 80 until 100) 200 else 60).toByte() }
        var t = 0.0
        repeat(40) { mon.process(t, frame(null), W, H, null, 0, 0, false); t += 0.5 }   // фон
        mon.process(t, frame(260), W, H, null, 0, 0, false)
        assertFalse("движение далеко от зоны", mon.wantDetection(t))
        t += 0.5
        mon.process(t, frame(30), W, H, null, 0, 0, false)
        assertTrue("движение в зоне", mon.wantDetection(t))
    }

    // ---------- сквозной тест на синтетическом «ночном» видео (как tools/make_test_video.py) ----------
    @Test fun syntheticNightVideoGivesOneAlertAtTheRightTime() = runSynthetic(15)
    @Test fun syntheticAt5fps() = runSynthetic(5)
    @Test fun syntheticAt2fps() = runSynthetic(2)

    private fun runSynthetic(f: Int) {
        val cfg = Config(zones = GridMask.fromPolygons(listOf(Config.poly(0.281f, 0.25f, 0.734f, 0.25f, 0.734f, 0.833f, 0.281f, 0.833f))),
            ignore = GridMask(), detectorEnabled = false, maxBlobRatio = 0.08f)  // синтетический «малыш» крупнее настоящего
        val alerts = ArrayList<Double>()
        val mon = Monitor(cfg, object : Monitor.Listener { override fun onAlert(event: Monitor.AlertEvent) { alerts.add(event.ts) } })
        val rnd = Random(0)
        for (i in 0 until 120 * f) {
            val t = i.toDouble() / f
            val g = syntheticFrame(t, rnd)
            mon.process(t, g, W, H, null, 0, 0, false)
        }
        println("$f к/с: уведомление в ${alerts.joinToString { "%.1f".format(it) }} с (малыш начал двигаться на 60-й)")
        assertEquals("$f к/с, уведомлений: $alerts", 1, alerts.size)
        assertTrue("$f к/с, время уведомления ${alerts[0]}", alerts[0] in 66.0..76.0)
        assertEquals(1, mon.motion.resets)  // смена освещения на 40-й секунде
    }

    /** Прогон синтетического видео в режиме «Безопасная зона» с заданными опасными зонами; время уведомлений. */
    private fun runSafe(danger: GridMask, f: Int = 2, adultAt: (Double) -> Boolean = { false }): List<Pair<Double, String>> {
        val cfg = Config(mode = Mode.SAFE, danger = danger, ignore = GridMask(), detectorEnabled = false, maxBlobRatio = 0.08f)
        val alerts = ArrayList<Pair<Double, String>>()
        val mon = Monitor(cfg.effective(), object : Monitor.Listener { override fun onAlert(event: Monitor.AlertEvent) { alerts.add(event.ts to event.reason) } })
        val rnd = Random(0)
        for (i in 0 until 120 * f) {
            val t = i.toDouble() / f
            // взрослый у левого края кадра (не там, где малыш) — нейросеть видит его раз в 4 с
            if (adultAt(t) && i % (4 * f) == 0) mon.onDetections(t, listOf(Detection("person", .8f, 0f, 0f, 40f, H.toFloat())), W, H, W, H)
            mon.process(t, syntheticFrame(t, rnd), W, H, null, 0, 0, false)
        }
        return alerts
    }

    private val rightZone = GridMask.fromPolygons(listOf(Config.poly(0.66f, 0.35f, 0.80f, 0.35f, 0.80f, 0.75f, 0.66f, 0.75f)))

    @Test fun safeModeQuietWhileAdultAround() =
        // взрослый в комнате всё время, пока малыш у опасной зоны — под присмотром, уведомлений нет
        assertEquals(emptyList<Pair<Double, String>>(), runSafe(rightZone) { it in 50.0..90.0 })

    @Test fun safeModeAlertsSoonAfterAdultLeaves() {
        // взрослый ушёл на 60-й (последний раз виден на 60-й): через 10 с без взрослого — снова тревога, не через минуту
        val alerts = runSafe(rightZone) { it in 50.0..61.0 }
        println("взрослый ушёл: уведомления в ${alerts.map { "%.1f".format(it.first) }}")
        assertTrue("$alerts", alerts.isNotEmpty() && alerts[0].first in 70.0..76.0)
    }

    @Test fun safeModeAlertsFastWhenBabyEntersDangerZone() {
        // опасная зона справа от «малыша» — туда он дотягивается при движении (с 60-й секунды)
        val alerts = runSafe(GridMask.fromPolygons(listOf(Config.poly(0.66f, 0.35f, 0.80f, 0.35f, 0.80f, 0.75f, 0.66f, 0.75f))))
        println("безопасная зона: уведомления в ${alerts.map { "%.1f".format(it.first) }}")
        assertTrue("$alerts", alerts.isNotEmpty())
        // «малыш» начинает двигаться на 60-й, но сначала уходит влево; до опасной зоны дотягивается на 63.5-й
        assertTrue("за ≈1 с после касания зоны: ${alerts[0].first}", alerts[0].first in 63.5..65.5)
        assertEquals("малыш в опасной зоне", alerts[0].second)
        assertTrue("пауза 60 с между уведомлениями: $alerts", alerts.zipWithNext().all { (a, b) -> b.first - a.first >= 60 })
    }

    @Test fun safeModeQuietWhenDangerZoneElsewhere() =
        assertEquals(emptyList<Pair<Double, String>>(), runSafe(GridMask.fromPolygons(listOf(Config.poly(0.0f, 0.0f, 0.15f, 0.0f, 0.15f, 0.2f, 0.0f, 0.2f)))))

    @Test fun safeModeWithoutDangerZonesNeverAlerts() =
        assertEquals("пустые опасные зоны ≠ весь кадр", emptyList<Pair<Double, String>>(), runSafe(GridMask()))

    internal fun syntheticFrame(t: Double, rnd: Random): ByteArray {
        val bright = if (t < 40) 70 else 120
        val img = IntArray(W * H) { bright }
        val (x1, y1, x2, y2) = listOf(90, 45, 235, 150)
        for (x in x1..x2) for (dy in 0..1) { img[(y1 + dy) * W + x] = bright + 60; img[(y2 - dy) * W + x] = bright + 60 }
        for (y in y1..y2) for (dx in 0..1) { img[y * W + x1 + dx] = bright + 60; img[y * W + x2 - dx] = bright + 60 }
        var cx = 160.0; var cy = 100.0; var ang = 0.0
        if (t >= 20 && t < 22) cx += 3 * sin(t * 20)
        if (t >= 60 && t < 85) { cx += 30 * sin(t * 1.3); cy += 15 * sin(t * 2.1); ang = Math.toRadians(40 * sin(t * 0.9)) }
        val ca = cos(ang); val sa = sin(ang)
        for (y in 0 until H) for (x in 0 until W) {
            val dx = x - cx; val dy = y - cy
            val u = dx * ca + dy * sa; val v = -dx * sa + dy * ca
            if ((u * u) / (27.5 * 27.5) + (v * v) / (14.0 * 14.0) <= 1) img[y * W + x] = bright + 80
            val hx = x - (cx + 30); if (hx * hx + dy * dy <= 81) img[y * W + x] = bright + 90
        }
        return ByteArray(W * H) { i ->
            val gauss = (rnd.nextDouble() + rnd.nextDouble() + rnd.nextDouble() - 1.5) * 2 * 3.0  // ≈ N(0, 3)
            (img[i] + gauss).toInt().coerceIn(0, 255).toByte()
        }
    }

    @Test fun adultSuppressionIsTenSecondsInSleep() {
        // старое сохранённое 60 с и значение с телефона старой версии — всё равно 10 с; выключено — 0
        assertEquals(Config.ADULT_SUPPRESS_SEC, Config(suppressIfAdultSec = 60.0).effective().suppressIfAdultSec, 0.0)
        assertEquals(0.0, Config(suppressIfAdultSec = 0.0).effective().suppressIfAdultSec, 0.0)
        val ev = Evidence(30.0, 20.0)
        ev.add(100.0, babySeen = false, adultSeen = true)
        assertFalse(ev.decide(109.0, Config.ADULT_SUPPRESS_SEC).first)
        assertTrue(ev.decide(111.0, Config.ADULT_SUPPRESS_SEC).first)
    }

    @Test fun trackerForgetsMotionThatWasAdult() {
        val t = ActivityTracker(30.0, 8.0, 0.002f)
        var ts = 0.0
        while (ts <= 10.0) { t.update(ts, 0.01f); ts += 0.5 }      // 10 с «движения малыша»
        assertEquals(10.0, t.activeSeconds, 1e-6)
        t.forget(7.0)                                              // с 7 с это был взрослый
        assertEquals(7.0, t.activeSeconds, 1e-6)
        t.update(10.5, 0.01f)
        assertEquals(7.5, t.activeSeconds, 1e-6)
    }

    @Test fun sleepModeHoldsAdultLongerWithMargin() {
        val e = Config().effective()
        assertTrue(e.holdSec >= 6.0)
        assertTrue(e.margin >= 0.25f)
    }
}
