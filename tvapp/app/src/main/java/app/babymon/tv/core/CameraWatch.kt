package app.babymon.tv.core

/**
 * Следит за связью с камерой по приходу кадров (время — мс, монотонное).
 * - Перерыв в кадрах дольше GAP_MS → Gap: картинка после перерыва может быть уже другой
 *   (камеру выключали и переносили) — фон движения и комнату нужно определить заново.
 * - Кадров нет дольше OFFLINE_MS (10 с): спрашиваем probe, отвечает ли камера по сети.
 *   Не отвечает → Offline (одно сообщение), потом напоминание раз в REMIND_MS.
 *   Отвечает → завис только поток (сбой Wi-Fi приставки, потеря пакетов), его переподключают — Stall, без уведомления;
 *   если кадров нет и через STREAM_DEAD_MS (30 с) → всё-таки Offline(reachable = true): «камера в сети, но видео не идёт».
 * - Кадры пошли после сообщения Offline → Back.
 * tick с probe может ждать сеть до секунды — вызывать не из потока интерфейса.
 */
class CameraWatch(
    private val offlineMs: Long = OFFLINE_MS,
    private val remindMs: Long = REMIND_MS,
    private val streamDeadMs: Long = STREAM_DEAD_MS,
    private val probe: (() -> Boolean)? = null,
    private val onEvent: (Event) -> Unit,
) {
    sealed class Event {
        /** Связи нет с since (мс). reminder — повторное напоминание. reachable — камера отвечает, но видео не идёт. */
        data class Offline(val since: Long, val reminder: Boolean, val reachable: Boolean = false) : Event()
        /** Кадров нет, но камера в сети — переподключаем поток, не тревожим (только запись в журнал, один раз). */
        data class Stall(val since: Long) : Event()
        data class Back(val downMs: Long) : Event()
        data class Gap(val gapMs: Long) : Event()
    }

    private var startedAt = -1L
    private var lastFrame = -1L
    private var notifiedAt = -1L     // когда отправили «нет связи» (-1 — не отправляли)
    private var stallSince = -1L     // о зависании потока с этого момента уже записали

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
        stallSince = -1
        lastFrame = now
        return gap
    }

    /** Проверка сети — вне блокировки: кадры (onFrame) из потока анализа не ждут ответа камеры. */
    fun tick(now: Long) {
        val since = synchronized(this) {
            if (startedAt < 0 || now - silentSince < offlineMs) return
            if (notifiedAt >= 0) {
                if (now - notifiedAt >= remindMs) { notifiedAt = now; onEvent(Event.Offline(silentSince, true)) }
                return
            }
            silentSince
        }
        val reachable = probe?.invoke() == true
        synchronized(this) {
            if (silentSince != since || notifiedAt >= 0) return      // пока проверяли — кадры пошли
            if (reachable && now - since < streamDeadMs) {
                if (stallSince != since) { stallSince = since; onEvent(Event.Stall(since)) }
                return
            }
            notifiedAt = now; onEvent(Event.Offline(since, false, reachable))
        }
    }

    companion object {
        const val GAP_MS = 8_000L
        // малыш может проснуться и упасть за минуту — о пропаже камеры сообщаем быстро (короткие сбои Wi-Fi тоже попадут)
        const val OFFLINE_MS = 10_000L
        const val REMIND_MS = 60 * 60_000L
        /** Камера отвечает, но кадров нет столько — переподключения не помогают, сообщаем. */
        const val STREAM_DEAD_MS = 30_000L

        /** Отвечает ли камера по сети: TCP-подключение к порту RTSP (без входа и без видео). */
        fun tcpReachable(host: String, port: Int, timeoutMs: Int = 1500): Boolean = runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), timeoutMs) }
        }.isSuccess
    }
}
