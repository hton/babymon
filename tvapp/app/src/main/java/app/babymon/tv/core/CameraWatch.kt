package app.babymon.tv.core

/**
 * Следит за связью с камерой по приходу кадров (время — мс, монотонное).
 * - Перерыв в кадрах дольше GAP_MS → Gap: картинка после перерыва может быть уже другой
 *   (камеру выключали и переносили) — фон движения и комнату нужно определить заново.
 * - Кадров нет дольше OFFLINE_MS (10 с) → Offline (одно сообщение), потом напоминание раз в REMIND_MS.
 * - Кадры пошли после сообщения Offline → Back.
 */
class CameraWatch(
    private val offlineMs: Long = OFFLINE_MS,
    private val remindMs: Long = REMIND_MS,
    private val onEvent: (Event) -> Unit,
) {
    sealed class Event {
        /** Связи нет с since (мс). reminder — повторное напоминание. */
        data class Offline(val since: Long, val reminder: Boolean) : Event()
        data class Back(val downMs: Long) : Event()
        data class Gap(val gapMs: Long) : Event()
    }

    private var startedAt = -1L
    private var lastFrame = -1L
    private var notifiedAt = -1L     // когда отправили «нет связи» (-1 — не отправляли)

    val offline get() = notifiedAt >= 0
    /** С какого момента нет кадров (или с запуска, если кадров ещё не было). */
    val silentSince get() = if (lastFrame >= 0) lastFrame else startedAt

    @Synchronized
    fun start(now: Long) { startedAt = now; lastFrame = -1; notifiedAt = -1 }

    /** Пришёл кадр. Возвращает длину перерыва (мс), если кадров не было дольше GAP_MS, иначе null. */
    @Synchronized
    fun onFrame(now: Long): Long? {
        val gap = if (lastFrame >= 0 && now - lastFrame > GAP_MS) now - lastFrame else null
        if (gap != null) onEvent(Event.Gap(gap))
        if (notifiedAt >= 0) { onEvent(Event.Back(now - silentSince)); notifiedAt = -1 }
        lastFrame = now
        return gap
    }

    @Synchronized
    fun tick(now: Long) {
        if (startedAt < 0) return
        val since = silentSince
        if (now - since < offlineMs) return
        if (notifiedAt < 0) { notifiedAt = now; onEvent(Event.Offline(since, false)) }
        else if (now - notifiedAt >= remindMs) { notifiedAt = now; onEvent(Event.Offline(since, true)) }
    }

    companion object {
        const val GAP_MS = 8_000L
        // малыш может проснуться и упасть за минуту — о пропаже камеры сообщаем быстро (короткие сбои Wi-Fi тоже попадут)
        const val OFFLINE_MS = 10_000L
        const val REMIND_MS = 60 * 60_000L
    }
}
