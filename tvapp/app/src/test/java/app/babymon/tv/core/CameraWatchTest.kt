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
}
