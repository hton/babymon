package app.babymon.desktop

import app.babymon.tv.core.CamView
import app.babymon.tv.core.Config
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import app.babymon.tv.core.RoomRecognizer
import app.babymon.tv.core.SceneFingerprint
import app.babymon.tv.core.monoMs
import kotlin.math.abs

/**
 * Настройки и комнаты приложения (как BabymonApp на Android): сохранение, переключение комнат и режимов,
 * положения поворотной камеры. Наблюдение (Engine) перезапускается, когда меняются настройки.
 */
class AppState(val store: ConfigStore) {
    /** Карты места камеры (день / ночь) — снимаются по кнопке «Камера стоит правильно». */
    val maps = app.babymon.tv.core.MapStore(java.io.File(AppDir.root, "maps"))
    @Volatile var config: Config = store.load(); private set
    @Volatile var engine: Engine? = null
    /** Комнату выбрал человек — при перезапуске наблюдения не перепроверяем её по картинке. */
    @Volatile var skipRoomCheckOnce = false
    /** Что-то поменялось в настройках или комнатах — окна обновят подписи. */
    @Volatile var onUpdated: (() -> Unit)? = null

    fun rooms(): MutableList<ConfigStore.Room> = store.loadRooms(config)

    @Synchronized
    fun applySynced(cfg: Config, rooms: List<ConfigStore.Room>) {
        store.saveRooms(rooms)
        if (cfg != config) { skipRoomCheckOnce = true; updateConfig(cfg) }
        else engine?.monitor?.rooms?.rooms = rooms.associate { it.name to it.fingerprints.toMutableList() }.toMutableMap()
        onUpdated?.invoke()
    }

    fun updateConfig(cfg: Config) {
        config = cfg
        store.save(cfg)
        engine?.restartPipeline()
        onUpdated?.invoke()
    }

    private fun currentView(): FloatArray? = engine?.monitor?.rooms?.freshView(monoMs() / 1000.0)
    fun clearRoomNotice() { engine?.status?.roomNotice = "" }

    @Synchronized
    fun saveRoom(name: String, zones: GridMask, ignore: GridMask, danger: GridMask? = null) {
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == name }
        val oldFp = rooms.getOrNull(i)?.fingerprints.orEmpty()
        val view = currentView()
        val dz = danger?.copy() ?: rooms.getOrNull(i)?.danger ?: GridMask()
        var views = rooms.getOrNull(i)?.views.orEmpty()
        val e = engine
        val pos = e?.ptz?.takeIf { it.available == true }?.pos
        if (pos != null) {
            val old = views[config.mode.name]?.takeIf { abs(it.x - pos.first) < 0.01f && abs(it.y - pos.second) < 0.01f }
            val (thumb, colorful) = e.currentThumb() ?: (null to true)
            val base = old?.copy(x = pos.first, y = pos.second) ?: CamView(pos.first, pos.second, null)
            views = views + (config.mode.name to base.withRef(colorful, thumb))
        }
        val room = ConfigStore.Room(name, zones.copy(), ignore.copy(), if (view != null) listOf(view) else oldFp, dz, views)
        if (i >= 0) rooms[i] = room else rooms.add(room)
        store.saveRooms(rooms)
        skipRoomCheckOnce = true
        clearRoomNotice()
        updateConfig(config.copy(roomName = name, zones = room.zones, ignore = room.ignore, danger = room.danger))
    }

    @Synchronized
    /** viewConfirmed — комнату нашли по эталону поворота (вид точно её): не перепроверять по отпечаткам сразу. */
    fun switchRoom(name: String, manual: Boolean = true, viewConfirmed: Boolean = false) {
        val rooms = rooms()
        val cur = rooms.indexOfFirst { it.name == config.roomName }
        if (cur >= 0) rooms[cur] = rooms[cur].copy(zones = config.zones, ignore = config.ignore, danger = config.danger)
        val i = rooms.indexOfFirst { it.name == name }
        if (i < 0) return
        if (manual) {
            val view = currentView()
            if (view != null) {
                val fps = rooms[i].fingerprints
                val best = fps.maxOfOrNull { SceneFingerprint.similarity(it, view) } ?: 0f
                rooms[i] = rooms[i].copy(fingerprints = when {
                    best >= RoomRecognizer.STAY -> fps
                    fps.isNotEmpty() && best >= RoomRecognizer.NEW_PLACE -> (fps + listOf(view)).takeLast(RoomRecognizer.MAX_FP)
                    else -> listOf(view)
                })
                for (j in rooms.indices) if (j != i) {
                    val kept = rooms[j].fingerprints.filter { SceneFingerprint.similarity(it, view) < RoomRecognizer.SWITCH }
                    if (kept.size != rooms[j].fingerprints.size) rooms[j] = rooms[j].copy(fingerprints = kept)
                }
            }
            clearRoomNotice()
        }
        store.saveRooms(rooms)
        val r = rooms[i]
        skipRoomCheckOnce = manual || viewConfirmed
        updateConfig(config.copy(roomName = r.name, zones = r.zones, ignore = r.ignore, danger = r.danger))
    }

    /**
     * Камера точно в сохранённом положении комнаты (вид совпал с эталоном поворота). Если комната по нынешнему виду
     * не узнаётся (например, её выбрали вручную, пока камера была повёрнута), — запомнить этот вид.
     */
    @Synchronized
    fun confirmView(name: String) {
        val view = currentView() ?: return
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == name }
        if (i < 0) return
        val fps = rooms[i].fingerprints
        if ((fps.maxOfOrNull { SceneFingerprint.similarity(it, view) } ?: 0f) >= RoomRecognizer.STAY) return
        rooms[i] = rooms[i].copy(fingerprints = (fps + listOf(view)).takeLast(RoomRecognizer.MAX_FP))
        store.saveRooms(rooms)
    }

    @Synchronized
    fun addFingerprint(name: String, fp: FloatArray) {
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == name }
        if (i < 0) return
        val list = rooms[i].fingerprints.toMutableList()
        if (list.size >= RoomRecognizer.MAX_FP) list.removeAt(1)
        list.add(fp)
        rooms[i] = rooms[i].copy(fingerprints = list)
        store.saveRooms(rooms)
    }

    @Synchronized
    fun updateCamView(room: String, mode: String, cv: CamView, force: Boolean = false) {
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == room }
        if (i < 0) return
        val old = rooms[i].views[mode] ?: return
        val dx = cv.x - old.x; val dy = cv.y - old.y
        if (!force && abs(dx) < 0.003f && abs(dy) < 0.003f) return
        rooms[i] = rooms[i].copy(views = rooms[i].views.mapValues { (k, v) ->
            if (k == mode) cv.copy(thumb = cv.thumb ?: old.thumb, night = cv.night ?: old.night)
            else v.copy(x = (v.x + dx).coerceIn(-1f, 1f), y = (v.y + dy).coerceIn(-1f, 1f))
        })
        store.saveRooms(rooms)
    }

    /** Наблюдение вкл/выкл (выкл — только просмотр и поворот камеры). Своё у каждого устройства, не синхронизируется. */
    fun setMonitoring(on: Boolean) {
        if (config.monitorOn == on) return
        config = config.copy(monitorOn = on)
        store.save(config)
        engine?.setMonitoring(on)
        onUpdated?.invoke()
    }

    fun setMode(mode: Mode) { if (config.mode != mode) { skipRoomCheckOnce = true; updateConfig(config.copy(mode = mode)) } }

    @Synchronized
    fun deleteRoom(name: String) {
        val rooms = rooms().filter { it.name != name }
        if (rooms.isEmpty()) return
        store.saveRooms(rooms)
        if (config.roomName == name) switchRoom(rooms.first().name)
        onUpdated?.invoke()
    }

    companion object {
        val ROOM_NAMES = listOf("Гостиная", "Спальня", "Детская", "Кухня", "Дача", "Бабушка")
    }
}
