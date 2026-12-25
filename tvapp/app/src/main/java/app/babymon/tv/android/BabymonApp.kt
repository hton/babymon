package app.babymon.tv.android

import android.app.Application
import android.content.Context
import app.babymon.tv.core.Config
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.RoomRecognizer
import app.babymon.tv.core.SceneFingerprint

class BabymonApp : Application() {
    lateinit var store: ConfigStore
        private set
    /** Карты места камеры (день / ночь) — снимаются по кнопке «Камера стоит правильно». */
    val maps by lazy { app.babymon.tv.core.MapStore(java.io.File(filesDir, "maps")) }
    @Volatile var config: Config = Config()
        private set

    override fun onCreate() {
        super.onCreate()
        guardPlayerThreads()
        app.babymon.tv.core.Logger.sink = { l, tag, msg, t ->
            when (l) {
                app.babymon.tv.core.Logger.Level.I -> android.util.Log.i(tag, msg)
                app.babymon.tv.core.Logger.Level.W -> android.util.Log.w(tag, msg, t)
                app.babymon.tv.core.Logger.Level.E -> android.util.Log.e(tag, msg, t)
            }
        }
        store = ConfigStore(this)
        config = store.load()
        registerActivityLifecycleCallbacks(visibility)
        sync = SyncManager(this).also { sm -> store.onChange = { sm.localChanged() }; sm.start() }
        MonitorService.start(this)
    }

    /** Видно ли приложение (хоть один экран). Экран телефона погас — все экраны остановлены. */
    @Volatile var uiVisible = false
        private set
    private var started = 0
    private val visibility = object : ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: android.app.Activity) { started++; update() }
        override fun onActivityStopped(a: android.app.Activity) { started = maxOf(0, started - 1); update() }
        private fun update() {
            val v = started > 0
            if (v != uiVisible) { uiVisible = v; MonitorService.instance?.onUiVisible(v) }
        }
        override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
        override fun onActivityResumed(a: android.app.Activity) {}
        override fun onActivityPaused(a: android.app.Activity) {}
        override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
        override fun onActivityDestroyed(a: android.app.Activity) {}
    }

    lateinit var sync: SyncManager
        private set

    /** Пришли настройки с другого устройства: сохранить; наблюдение перезапускать, только если поменялось что-то кроме комнат. */
    @Synchronized
    fun applySynced(cfg: Config, rooms: List<ConfigStore.Room>) {
        store.saveRooms(rooms)
        if (cfg != config) { skipRoomCheckOnce = true; updateConfig(cfg) }
        else MonitorService.instance?.monitor?.rooms?.rooms = rooms.associate { it.name to it.fingerprints.toMutableList() }.toMutableMap()
    }

    /** Сохранить настройки и перезапустить наблюдение с ними. */
    fun updateConfig(cfg: Config) {
        config = cfg
        store.save(cfg)
        MonitorService.instance?.restartPipeline()
    }

    // ---------- комнаты: у каждой свои зоны и «отпечатки» вида с камеры ----------
    fun rooms(): MutableList<ConfigStore.Room> = store.loadRooms(config)

    /** Комнату выбрал человек — при перезапуске наблюдения не перепроверяем её по картинке. */
    @Volatile var skipRoomCheckOnce = false

    /** Отпечаток текущего вида с камеры (последний спокойный кадр). */
    private fun currentView(): FloatArray? =
        MonitorService.instance?.monitor?.rooms?.freshView(android.os.SystemClock.elapsedRealtime() / 1000.0)

    fun clearRoomNotice() { MonitorService.instance?.status?.roomNotice = "" }

    /**
     * Сохранить зоны в комнату name и сделать её текущей. Вид с камеры в этот момент становится
     * эталоном комнаты (старые отпечатки сбрасываются: зоны размечены под то, что видно сейчас).
     */
    @Synchronized
    fun saveRoom(name: String, zones: GridMask, ignore: GridMask, danger: GridMask? = null) {
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == name }
        val old = rooms.getOrNull(i)?.fingerprints.orEmpty()
        val view = currentView()
        val dz = danger?.copy() ?: rooms.getOrNull(i)?.danger ?: GridMask()
        // положение поворотной камеры для текущего режима: зоны размечены под то, что видно из него
        var views = rooms.getOrNull(i)?.views.orEmpty()
        val svc = MonitorService.instance
        val pos = svc?.ptz?.takeIf { it.available == true }?.pos
        if (pos != null) {
            // эталон — в ячейку текущего света (день/ночь); второй оставляем, только если положение то же
            val old = views[config.mode.name]?.takeIf { kotlin.math.abs(it.x - pos.first) < 0.01f && kotlin.math.abs(it.y - pos.second) < 0.01f }
            val (thumb, colorful) = svc.currentThumb() ?: (null to true)
            val base = old?.copy(x = pos.first, y = pos.second) ?: app.babymon.tv.core.CamView(pos.first, pos.second, null)
            views = views + (config.mode.name to base.withRef(colorful, thumb))
        }
        val room = ConfigStore.Room(name, zones.copy(), ignore.copy(), if (view != null) listOf(view) else old, dz, views)
        if (i >= 0) rooms[i] = room else rooms.add(room)
        store.saveRooms(rooms)
        skipRoomCheckOnce = true
        clearRoomNotice()
        updateConfig(config.copy(roomName = name, zones = room.zones, ignore = room.ignore, danger = room.danger))
    }

    /**
     * Перейти в другую комнату: подставить её зоны. manual — выбрал человек (иначе — узнали по картинке).
     * Выбор человеком значит «камера сейчас здесь»: текущий вид запоминается для этой комнаты, чтобы в следующий раз
     * узнать её самому. Если прежние отпечатки на этот вид не похожи (комнату создали, пока камера стояла в другом
     * месте), они заменяются.
     */
    @Synchronized
    /** viewConfirmed — комнату нашли по эталону поворота (вид точно её): не перепроверять по отпечаткам сразу. */
    fun switchRoom(name: String, manual: Boolean = true, viewConfirmed: Boolean = false) {
        val rooms = rooms()
        val cur = rooms.indexOfFirst { it.name == config.roomName }
        if (cur >= 0) rooms[cur] = rooms[cur].copy(zones = config.zones, ignore = config.ignore, danger = config.danger)   // ничего не потерять
        val i = rooms.indexOfFirst { it.name == name }
        if (i < 0) return
        if (manual) {
            val view = currentView()
            if (view != null) {
                val fps = rooms[i].fingerprints
                val best = fps.maxOfOrNull { SceneFingerprint.similarity(it, view) } ?: 0f
                rooms[i] = rooms[i].copy(fingerprints = when {
                    best >= RoomRecognizer.STAY -> fps                                  // и так узнаётся
                    fps.isNotEmpty() && best >= RoomRecognizer.NEW_PLACE -> (fps + listOf(view)).takeLast(RoomRecognizer.MAX_FP)
                    else -> listOf(view)                                                // прежний вид — явно не отсюда
                })
                // этот же вид у других комнат — ошибка прошлых сохранений: убираем, чтобы комнаты не путались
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

    /** Запомнить ещё один вид комнаты (другой свет, ночь). Первый — эталон — сохраняется всегда. */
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

    /**
     * Положение для режима уточнено (камеру переставили — нашли вид обзором). Остальные режимы комнаты
     * сдвигаем на столько же: основание камеры одно.
     */
    @Synchronized
    fun updateCamView(room: String, mode: String, cv: app.babymon.tv.core.CamView, force: Boolean = false) {
        val rooms = rooms()
        val i = rooms.indexOfFirst { it.name == room }
        if (i < 0) return
        val old = rooms[i].views[mode] ?: return
        val dx = cv.x - old.x; val dy = cv.y - old.y
        if (!force && kotlin.math.abs(dx) < 0.003f && kotlin.math.abs(dy) < 0.003f) return
        rooms[i] = rooms[i].copy(views = rooms[i].views.mapValues { (k, v) ->
            if (k == mode) cv.copy(thumb = cv.thumb ?: old.thumb, night = cv.night ?: old.night) else v.copy(x = (v.x + dx).coerceIn(-1f, 1f), y = (v.y + dy).coerceIn(-1f, 1f))
        })
        store.saveRooms(rooms)
    }

    /** Наблюдение вкл/выкл (выкл — только просмотр и поворот камеры). Без перезапуска потока. */
    fun setMonitoring(on: Boolean) {
        if (config.monitorOn == on) return
        config = config.copy(monitorOn = on)
        store.save(config)
        MonitorService.instance?.setMonitoring(on)
    }

    /** Переключить режим наблюдения (Сон / Безопасная зона). */
    fun setMode(mode: app.babymon.tv.core.Mode) { if (config.mode != mode) { skipRoomCheckOnce = true; updateConfig(config.copy(mode = mode)) } }

    @Synchronized
    fun deleteRoom(name: String) {
        val rooms = rooms().filter { it.name != name }
        if (rooms.isEmpty()) return
        store.saveRooms(rooms)
        if (config.roomName == name) switchRoom(rooms.first().name)
    }

    /**
     * Плеер RTSP (Media3) при обрыве связи иногда разбирает «обрывок» данных и бросает исключение в своём потоке —
     * это роняло всё приложение. Такие ошибки только записываем: сломанный плеер заменит сторож переподключения
     * (RtspSource, кадров нет 8 с). Ошибки остальных потоков обрабатываются как обычно.
     */
    private fun guardPlayerThreads() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name.startsWith("ExoPlayer") || e.stackTrace.any { it.className.startsWith("androidx.media3.exoplayer.rtsp") })
                android.util.Log.e("Babymon", "сбой плеера в потоке ${t.name} — переподключимся", e)
            else prev?.uncaughtException(t, e)
        }
    }

    companion object {
        fun of(ctx: Context) = ctx.applicationContext as BabymonApp
        val ROOM_NAMES = listOf("Гостиная", "Спальня", "Детская", "Кухня", "Дача", "Бабушка")
    }
}
