package app.babymon.tv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraWatchTest {
    @Test fun offlineOnceThenReminderThenBack() {
        val ev = ArrayList<CameraWatch.Event>()
        val w = CameraWatch { ev.add(it) }
        w.start(0)
        var t = 0L
        while (t < 30_000) { w.onFrame(t); w.tick(t); t += 500 }          // кадры идут
        assertEquals(0, ev.size)
        val lastFrame = t - 500
        // камеру выключили: 9 с — тишина, на 10 с — одно сообщение
        while (t < lastFrame + 9_000) { w.tick(t); t += 1000 }
        assertEquals(0, ev.size)
        while (t < lastFrame + 30 * 60_000L) { w.tick(t); t += 5000 }
        assertEquals(listOf(CameraWatch.Event.Offline(lastFrame, false)), ev)
        while (t < lastFrame + 62 * 60_000L) { w.tick(t); t += 5000 }
        assertEquals(CameraWatch.Event.Offline(lastFrame, true), ev.last())
        ev.clear()
        // камера вернулась: перерыв + «снова на связи»
        assertEquals(t - lastFrame, w.onFrame(t))
        assertEquals(listOf(CameraWatch.Event.Gap(t - lastFrame), CameraWatch.Event.Back(t - lastFrame)), ev)
    }

    @Test fun shortGapNoNotification() {
        val ev = ArrayList<CameraWatch.Event>()
        val w = CameraWatch { ev.add(it) }
        w.start(0); w.onFrame(1000)
        for (t in 2000L..9_000L step 1000) w.tick(t)
        assertEquals(CameraWatch.Event.Gap(8_500), CameraWatch.Event.Gap(w.onFrame(9_500)!!))
        assertEquals(listOf<CameraWatch.Event>(CameraWatch.Event.Gap(8_500)), ev)
    }

    @Test fun neverConnectedNotifiesFromStart() {
        val ev = ArrayList<CameraWatch.Event>()
        val w = CameraWatch { ev.add(it) }
        w.start(5000)
        for (t in 5000L..20_000L step 1000) w.tick(t)
        assertEquals(listOf<CameraWatch.Event>(CameraWatch.Event.Offline(5000, false)), ev)
    }

    @Test fun streamStallWhileCameraAnswersIsQuietUntil30s() {
        val ev = ArrayList<CameraWatch.Event>()
        var up = true
        val w = CameraWatch(probe = { up }) { ev.add(it) }
        w.start(0); w.onFrame(1000)
        for (t in 2000L..20_000L step 2000) w.tick(t)                   // 19 с без кадров, камера отвечает
        assertEquals(listOf<CameraWatch.Event>(CameraWatch.Event.Stall(1000)), ev)
        w.onFrame(21_000)                                                // переподключились — тишина
        assertEquals(listOf<CameraWatch.Event>(CameraWatch.Event.Stall(1000), CameraWatch.Event.Gap(20_000)), ev)
        ev.clear()
        for (t in 22_000L..52_000L step 2000) w.tick(t)                 // поток мёртв, камера в сети: через 30 с — сообщение
        assertEquals(listOf(CameraWatch.Event.Stall(21_000), CameraWatch.Event.Offline(21_000, false, reachable = true)), ev)
        ev.clear(); up = false
        w.onFrame(53_000)
        for (t in 54_000L..64_000L step 2000) w.tick(t)                 // камера пропала совсем — сразу на 10 с
        assertEquals(CameraWatch.Event.Offline(53_000, false, reachable = false), ev.last())
    }
}
