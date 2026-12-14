package app.babymon.tv.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Дошли ли последние изменения настроек до всех связанных устройств. */
object SyncStatus {
    class PeerState(val name: String, val lastSync: Long)

    /** Обмен идёт раз в минуту: пока не прошло столько, изменение просто ещё в пути. */
    const val GRACE_MS = 90_000L

    /** Устройства, с которыми после изменения [changedAt] не было удачного обмена. */
    fun undelivered(changedAt: Long, peers: List<PeerState>, now: Long): List<PeerState> =
        if (changedAt <= 0 || now - changedAt < GRACE_MS) emptyList() else peers.filter { it.lastSync < changedAt }

    /** Предупреждение для настроек; null — всё доставлено. */
    fun warning(changedAt: Long, peers: List<PeerState>, now: Long): String? {
        val left = undelivered(changedAt, peers, now)
        if (left.isEmpty()) return null
        return "⚠ Изменения настроек не доставлены: " + left.joinToString("; ") { p ->
            "«${p.name}» — " + if (p.lastSync > 0) "нет связи с ${time(p.lastSync, now)}" else "ещё не было обмена"
        } + ". Передадутся, когда устройство появится в сети."
    }

    private fun time(t: Long, now: Long): String {
        val a = Calendar.getInstance().apply { timeInMillis = t }; val b = Calendar.getInstance().apply { timeInMillis = now }
        val sameDay = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return SimpleDateFormat(if (sameDay) "HH:mm" else "dd.MM HH:mm", Locale.getDefault()).format(Date(t))
    }
}
