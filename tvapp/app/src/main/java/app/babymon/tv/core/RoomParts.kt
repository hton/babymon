package app.babymon.tv.core

/**
 * Комната в синхронизации — по частям, у каждой своя метка времени: зоны, положения поворота, виды для узнавания.
 * Иначе мелкая правка одной части на одном устройстве (Mac запомнил вид комнаты) затирала более свежую другую
 * (приставка нашла новое положение поворота): побеждала вся запись комнаты целиком.
 * Общая запись "room:" остаётся — для старых версий и как признак, что комната есть (удалена — data == null).
 */
object RoomParts {
    const val ROOM = "room:"
    const val ZONES = "zones:"
    const val VIEWS = "views:"
    const val FP = "fp:"
    val PARTS = listOf(ZONES, VIEWS, FP)

    /** Ключ относится к комнате (общая запись или её часть). */
    fun isRoomKey(k: String) = k.startsWith(ROOM) || PARTS.any { k.startsWith(it) }

    /** Для части комнаты — ключ общей записи этой комнаты, иначе null. */
    fun roomKeyOf(k: String): String? = PARTS.firstOrNull { k.startsWith(it) }?.let { ROOM + k.removePrefix(it) }

    /**
     * Метка времени для части, которой в документе ещё не было: та же, что у общей записи комнаты
     * (после обновления приложения часть появляется у каждого устройства — новая метка «сейчас» сделала бы
     * победителем устройство, обновлённое последним, с его возможно устаревшими данными).
     */
    fun firstVersion(k: String, before: Map<String, SyncDoc.Section>, now: Long): Long =
        roomKeyOf(k)?.let { before[it]?.v } ?: now
}
