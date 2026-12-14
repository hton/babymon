package app.babymon.tv.core

import java.util.concurrent.ConcurrentHashMap

/**
 * Кто из видеонянь в сети сам поворачивает камеру. Две няни, у которых сохранено чуть разное положение,
 * иначе возвращают камеру каждая к себе — она ходит туда-сюда. Решение одно на всех, без переговоров:
 * из устройств с той же камерой, чей маяк слышен последние [TIMEOUT_MS], главное — с наименьшим рангом
 * (приставка, затем Mac, затем телефон), при равенстве — с меньшим id. Пропал главный — через минуту
 * управление переходит следующему. По кнопке (возврат, стрелки) поворачивать может любое устройство.
 * Первые [STARTUP_MS] после запуска устройство главным себя не считает: маяки других ещё не услышаны
 * (иначе только что запущенный Mac успевал повернуть камеру к себе, пока приставка не объявилась).
 */
object PtzLeader {
    data class Heard(val kind: String, val camera: String, val at: Long)

    const val TIMEOUT_MS = 60_000L
    /** Маяки — раз в 5 с: за это время главное устройство успевает объявиться 2–3 раза. */
    const val STARTUP_MS = 15_000L
    @Volatile private var startedAt = Long.MIN_VALUE / 2
    private val heard = ConcurrentHashMap<String, Heard>()
    @Volatile var myId: String = ""
    @Volatile var myKind: String = "tv"

    fun rank(kind: String) = when (kind) { "tv" -> 0; "mac" -> 1; "phone" -> 2; else -> 3 }

    /** Маяк другого устройства: id, вид (tv/mac/phone), адрес его камеры. */
    fun heard(id: String, kind: String, camera: String, now: Long = monoMs()) {
        if (id != myId) heard[id] = Heard(kind, camera, now)
    }

    /** Главное ли это устройство для камеры camera; если нет — кто главный (id), иначе null. */
    fun leaderFor(camera: String, now: Long = monoMs()): String? {
        heard.entries.removeIf { now - it.value.at > TIMEOUT_MS }
        var best = myId; var bestRank = rank(myKind)
        for ((id, h) in heard) {
            if (h.camera != camera) continue
            val r = rank(h.kind)
            if (r < bestRank || (r == bestRank && id < best)) { best = id; bestRank = r }
        }
        return if (best == myId) null else best
    }

    fun isLeader(camera: String, now: Long = monoMs()) = startupLeftMs(now) == 0L && leaderFor(camera, now) == null

    /** Синхронизация запущена — начинаем слушать маяки. */
    fun started(now: Long = monoMs()) { startedAt = now }

    /** Сколько ещё слушаем маяки после запуска, прежде чем решать, кто главный (0 — уже решаем). */
    fun startupLeftMs(now: Long = monoMs()) = maxOf(0L, startedAt + STARTUP_MS - now)

    /** Для тестов. */
    fun reset() { heard.clear(); startedAt = Long.MIN_VALUE / 2 }
}
