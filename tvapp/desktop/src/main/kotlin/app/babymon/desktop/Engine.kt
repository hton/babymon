package app.babymon.desktop

import app.babymon.tv.core.CamView
import app.babymon.tv.core.CameraWatch
import app.babymon.tv.core.Config
import app.babymon.tv.core.CryDetector
import app.babymon.tv.core.Logger
import app.babymon.tv.core.Mode
import app.babymon.tv.core.Monitor
import app.babymon.tv.core.PtzController
import app.babymon.tv.core.RoomRecognizer
import app.babymon.tv.core.ViewAlign
import app.babymon.tv.core.XFeat
import app.babymon.tv.core.PlaceMap
import app.babymon.tv.core.monoMs
import java.awt.image.BufferedImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Наблюдение (как MonitorService на Android): камера → анализ движения и нейросеть → уведомления;
 * плач по звуку; поворотная камера; связь с камерой. Работает, пока запущено приложение (окно можно закрыть).
 */
class Engine(private val app: AppState) : Monitor.Listener, PtzController.Host {
    /** Был ли после запуска обмен с другими устройствами (ставит Main). */
    @Volatile var syncReady: () -> Boolean = { true }

    /** Куда показывать уведомления: окна приложения (главное, окно поверх всех) и уведомления macOS. */
    interface Ui {
        /** Тревога: малыш проснулся / в опасной зоне / плачет. */
        fun alert(title: String, text: String)
        /** Служебное сообщение (камера пропала, комната, поворот). urgent — как тревога. */
        fun info(text: String, urgent: Boolean)
    }

    class Status {
        @Volatile var stream = "запуск…"
        @Volatile var connected = false
        @Volatile var fps = 0f
        @Volatile var decodeFps = 0f
        @Volatile var yoloMs = 0L
        @Volatile var lastAlertAt = 0L
        @Volatile var lastAlertReason = ""
        @Volatile var lastInfo = ""
        @Volatile var statsLine = ""
        @Volatile var roomNotice = ""
        @Volatile var newPlaceId = 0
        @Volatile var cameraNotice = ""
        /** Камера в режиме Privacy: текст для главного окна; пусто — нет. */
        @Volatile var privacyNotice = ""
        @Volatile var sound = ""
    }

    @Volatile var ui: Ui? = null
    val status = Status()
    /** «Главный поток» наблюдения: таймеры и изменения настроек по событиям. */
    val main: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(named("engine"))
    val ptz = PtzController(this, named("ptz"))
    private val analysis = Executors.newSingleThreadExecutor(named("analysis"))
    private val yoloExec = Executors.newSingleThreadExecutor(named("yolo"))
    private val busy = AtomicBoolean(false)
    private val yoloBusy = AtomicBoolean(false)

    @Volatile var monitor: Monitor? = null; private set
    @Volatile var cfg: Config = Config(); private set
    @Volatile var camera: CameraSource? = null; private set
    private var yolo: YoloDetector? = null
    private val camWatch = CameraWatch(probe = { CameraWatch.tcpReachable(cfg.cameraHost, cfg.cameraPort) }, onEvent = ::onCameraEvent)
    /** Проверка камеры по сети ждёт ответа до 1,5 с — в своём потоке, не в потоке интерфейса. */
    private val watchExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "camera-watch").apply { isDaemon = true } }
    val listener = Listener()

    // ---------------- звук ----------------
    @Volatile private var cry: CryDetector? = null
    @Volatile private var cryRate = 0
    @Volatile private var lastAudioAt = 0L
    private var micOffNotified = false
    private var micLiveTicks = 0
    private var pipelineAt = 0L

    var listening: Boolean
        get() = listener.enabled
        set(v) { listener.enabled = v }

    private fun onAudio(pcm: ShortArray, n: Int, rate: Int, channels: Int) {
        lastAudioAt = monoMs()
        val mono = if (channels == 1) pcm else ShortArray(n / channels) { i ->
            var v = 0; for (c in 0 until channels) v += pcm[i * channels + c]; (v / channels).toShort()
        }
        val frames = n / channels
        if (!cfg.cryDetect) cry = null
        else if (cry == null || cryRate != rate) {
            cry = CryDetector(rate, onCry = ::onCry); cryRate = rate
            Logger.i(TAG, "звук с камеры: $rate Гц, каналов $channels")
        }
        cry?.process(mono, frames)
        listener.feed(pcm, n, rate, channels)
    }

    private fun soundStatus(): String {
        val now = monoMs()
        if (!status.connected) return ""
        if (now - lastAudioAt > 10_000) return if (now - pipelineAt > 15_000) "нет звука с камеры — включите микрофон в приложении Tapo" else "…"
        val c = cry
        if (c != null && c.micOff) return "микрофон камеры выключен — включите его в приложении Tapo"
        if (c != null && c.flatSeconds > 0) return "тихо"
        val what = when {
            c == null -> "есть"
            c.crySeconds >= 1.0 -> "плач?"
            c.noisy -> "шум"
            else -> "тихо"
        }
        val amp = if (listener.enabled) " · усиление ×${"%.0f".format(listener.gain)}" else ""
        return what + amp
    }

    private fun onCry(seconds: Double) {
        val time = clock()
        if (!cfg.monitorOn) return
        if (System.currentTimeMillis() - status.lastAlertAt < 60_000) { Logger.i(TAG, "плач (${seconds.toInt()} с) — уже уведомили по движению"); return }
        if (cfg.cryIgnoreIfAdult && monitor?.adultSeenWithin(monoMs() / 1000.0) == true) {
            Logger.i(TAG, "плач (${seconds.toInt()} с) — рядом взрослый, не уведомляю"); return
        }
        status.lastAlertAt = System.currentTimeMillis()
        status.lastAlertReason = "плач"
        Logger.i(TAG, "УВЕДОМЛЕНИЕ: плач по звуку (${"%.1f".format(seconds)} с за 10 с)")
        ui?.alert("Малыш плачет?", "слышен плач, $time")
    }

    private var framesWindow = 0
    private var framesInPrev = 0
    private var windowStart = monoMs()

    fun start() {
        camWatch.start(monoMs())
        main.execute { startPipeline() }
        main.scheduleWithFixedDelay({ guard { statsTick() } }, 10, 10, TimeUnit.SECONDS)
        main.scheduleWithFixedDelay({ guard { cameraTick() } }, 2, 2, TimeUnit.SECONDS)
        main.scheduleWithFixedDelay({ guard { ptz.tick() } }, 5_000, PtzController.POLL_MS, TimeUnit.MILLISECONDS)
    }

    fun shutdown() {
        ptz.shutdown()
        stopPipeline()
        main.shutdownNow()
        val y = yolo; yolo = null
        yoloExec.execute { runCatching { y?.close() } }
        yoloExec.shutdown(); analysis.shutdown()
    }

    // ---------------- конвейер ----------------
    @Synchronized
    fun startPipeline() {
        cfg = app.config
        val prev = monitor?.rooms
        val mon = Monitor(cfg.effective(), this)
        if (prev != null) mon.rooms.seedView(prev.lastQuiet, prev.lastQuietTs)
        mon.rooms.rooms = app.rooms().associate { it.name to it.fingerprints.toMutableList() }.toMutableMap()
        mon.rooms.autoSwitch = cfg.autoRoom
        if (cfg.autoRoom && !app.skipRoomCheckOnce) mon.rooms.checkOnStart(monoMs() / 1000.0)
        if (!syncReady()) {   // при запуске сначала ждём обмена с другими устройствами (до 15 с)
            mon.rooms.holdUntil = monoMs() / 1000.0 + RoomRecognizer.SYNC_WAIT_SEC
            mon.rooms.ready = syncReady
        }
        app.skipRoomCheckOnce = false
        mon.paused = !cfg.monitorOn
        monitor = mon
        ptz.onConfig(cfg)
        if (cfg.detectorEnabled && yolo == null) {
            yolo = runCatching { YoloDetector() }.onFailure { Logger.e(TAG, "YOLO не загрузилась", it) }.getOrNull()
        }
        if (cfg.cameraUser.isEmpty() || cfg.cameraHost.isEmpty()) {
            status.stream = "камера не настроена — откройте «Настройки»"
            status.connected = false
            return
        }
        ensureCamera()
    }
    private var camUrl: String? = null

    /** Окно видеоняни на экране (не закрыто в строку меню и не свёрнуто в Dock). */
    @Volatile private var windowShown = true
    @Volatile private var hiddenAt = 0L
    fun setWindowShown(shown: Boolean) {
        if (shown == windowShown) return
        windowShown = shown; hiddenAt = monoMs()
        Logger.i(TAG, if (shown) "окно на экране" else "окно закрыто или свёрнуто — через 10 с видео полегче")
        if (shown) main.execute { guard { ensureCamera() } }      // открыли — сразу полное видео
    }

    /**
     * Какой поток нужен: окно открыто — для просмотра (2K, если выбрано); окно закрыто дольше 10 с — только для
     * анализа (640×360, как на ТВ: раскодировать 2K процессором — ~40 % Mac без пользы); наблюдение выключено и
     * окно закрыто — видео не нужно совсем.
     */
    private fun wantedStream(): String? = when {
        windowShown || monoMs() - hiddenAt < HIDE_GRACE_MS -> cfg.viewStream
        cfg.monitorOn || ptzVideo -> cfg.analysisStream
        else -> null
    }

    /** Подключиться к нужному потоку камеры (или отключиться); тот же — ничего не делаем. */
    @Synchronized
    private fun ensureCamera() {
        if (cfg.cameraUser.isEmpty() || cfg.cameraHost.isEmpty()) return
        val stream = wantedStream()
        val url = stream?.let { cfg.rtspUrl(it) }
        val cam = camera
        // камера та же — не переподключаемся (у Tapo мало трансляций, и переподключение заметно на экране)
        if (cam != null && camUrl == url) { cam.analysisIntervalMs = frameIntervalMs(); return }
        if (cam == null && url == null) return
        cam?.stop(); camera = null; camUrl = null
        if (cam != null) { Logger.i(TAG, if (url == null) "видео остановлено: наблюдение выключено, окно закрыто" else "видео: поток $stream"); }
        monitor?.onStreamGap(monoMs() / 1000.0)        // другой поток или перерыв — фон движения заново
        if (url == null) {
            status.stream = "видео остановлено: наблюдение выключено, окно закрыто"; status.connected = false
            return
        }
        camWatch.start(monoMs())
        pipelineAt = monoMs()
        camUrl = url
        camera = CameraSource(url, cfg.cameraHost, cfg.cameraPort, ::onFrame, ::onAudio) { s, connected ->
            status.stream = s; status.connected = connected
        }.also { it.analysisIntervalMs = frameIntervalMs(); it.start() }
    }

    /** Камеру поворачиваем (возврат, карта): кадры чаще и видео нужно, даже если наблюдение выключено и окно закрыто. */
    @Volatile private var ptzVideo = false
    private fun frameIntervalMs() = if (ptzVideo) 100L else (1000 / cfg.analysisFps).toLong()

    fun setMonitoring(on: Boolean) {
        cfg = cfg.copy(monitorOn = on)
        monitor?.let { it.paused = !on; it.tracker.reset(); if (!on) it.resetAlerts() }
        main.execute { guard { ensureCamera() } }      // выключили при закрытом окне — видео больше не нужно
    }

    @Synchronized
    fun stopPipeline() {
        camera?.stop(); camera = null; camUrl = null
        cry = null
        monitor = null
    }

    /** Настройки поменялись: анализ — заново с ними; камера переподключается, только если поменялся её адрес. */
    fun restartPipeline() { main.execute { guard { startPipeline() } } }

    /** Кадр 640×360 RGBA. Анализ — в своём потоке; занят прошлым кадром — кадр пропускаем. */
    private fun onFrame(rgba: ByteArray, w: Int, h: Int) {
        val mon = monitor ?: return
        if (!busy.compareAndSet(false, true)) return
        analysis.execute {
            try {
                val nowMs = monoMs()
                val ts = nowMs / 1000.0
                if (status.connected) camWatch.onFrame(nowMs)?.let { gap ->
                    Logger.i(TAG, "кадров не было ${gap / 1000} с — фон и комната заново"); mon.onStreamGap(ts); ptz.onStreamGap()
                }
                if (ptz.busy) { ptz.onFrame(rgba, w, h); return@execute }
                val gw = cfg.procWidth; val gh = gw * h / w
                val gray = toGray(rgba, w, h, gw, gh)
                mon.process(ts, gray, gw, gh, rgba, w, h, keepSnapshot = true)
                framesWindow++
                val y = yolo
                if (y != null && mon.wantDetection(ts) && yoloBusy.compareAndSet(false, true)) {
                    mon.markDetectionStarted(ts)
                    yoloExec.execute {
                        try {
                            val dets = y.detect(rgba, w, h, cfg.detectConf)
                            status.yoloMs = y.lastMs
                            mon.onDetections(ts, dets, w, h, gw, gh)
                        } catch (t: Throwable) { Logger.e(TAG, "YOLO", t) } finally { yoloBusy.set(false) }
                    }
                }
            } catch (t: Throwable) {
                Logger.e(TAG, "анализ кадра", t)
            } finally { busy.set(false) }
        }
    }

    private fun statsTick() {
        val now = monoMs()
        status.fps = framesWindow * 1000f / maxOf(1, now - windowStart)
        val inNow = camera?.framesIn ?: 0
        status.decodeFps = (inNow - framesInPrev).coerceAtLeast(0) * 1000f / maxOf(1, now - windowStart)
        framesInPrev = inNow
        framesWindow = 0; windowStart = now
        monitor?.let { m ->
            synchronized(m.stats) {
                val s = m.stats
                if (s.frames > 0) status.statsLine = "движение малыша ${100 * s.babyFrames / s.frames}% кадров, " +
                    "взрослых/кошек ${100 * s.exclFrames / s.frames}%; YOLO ${s.detections}× " +
                    "(взрослый ${s.adultSeen}, животное ${s.animalSeen}), ${status.yoloMs} мс"
                Logger.i(TAG, "%.1f к/с (видео %.0f к/с) | %s | активность %.1f/%.0f с".format(status.fps, status.decodeFps, status.statsLine,
                    m.tracker.activeSeconds, cfg.activeSec))
                s.reset()
            }
        }
    }

    private fun cameraTick() {
        ensureCamera()                                   // окно закрыли 10 с назад — на лёгкий поток или стоп
        if (camera != null && cfg.cameraUser.isNotEmpty() && cfg.cameraHost.isNotEmpty()) { val now = monoMs(); watchExec.execute { guard { camWatch.tick(now) } } }
        status.sound = soundStatus()
        val micOff = cry?.micOff == true
        if (micOff && !micOffNotified && cfg.cryDetect) {
            micOffNotified = true
            notifyUser("🔇 Микрофон камеры выключен — плач не распознаётся и «Слушать» молчит. " +
                "Включите его: приложение Tapo → камера → ⚙️ Настройки → «Микрофон».")
        }
        val live = !micOff && cry != null && (cry?.levelDb ?: -200.0) > -100
        micLiveTicks = if (live) micLiveTicks + 1 else 0
        if (micLiveTicks >= 30) micOffNotified = false
    }

    private fun onCameraEvent(e: CameraWatch.Event) {
        val clockAt = { elapsed: Long -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(System.currentTimeMillis() - (monoMs() - elapsed))) }
        when (e) {
            is CameraWatch.Event.Offline -> {
                val mins = (monoMs() - e.since) / 60_000
                val text = if (!e.reminder && e.reachable)
                    "⚠️ Видео с камеры не идёт с ${clockAt(e.since)}: камера в сети, но картинку не отдаёт. Наблюдение приостановлено — " +
                        "переподключаюсь. Если не пройдёт — перезапустите камеру (выключить и включить питание)."
                else if (!e.reminder) "⚠️ Камера недоступна с ${clockAt(e.since)}. Наблюдение приостановлено — жду, когда она снова появится в сети."
                    else "⚠️ Камера всё ещё недоступна ($mins мин, с ${clockAt(e.since)}). Наблюдение не ведётся."
                status.cameraNotice = if (e.reachable) "⚠ Видео не идёт с ${clockAt(e.since)} — переподключаюсь" else "⚠ Камера недоступна с ${clockAt(e.since)} — жду связи"
                if (cfg.monitorOn) notifyUser(text, urgent = true)
            }
            is CameraWatch.Event.Back -> {
                status.cameraNotice = ""
                if (cfg.monitorOn) notifyUser("✅ Камера снова на связи (не было ${formatDuration(e.downMs)}). Наблюдение продолжается.")
            }
            is CameraWatch.Event.Stall -> Logger.w(TAG, "кадров нет, но камера отвечает по сети — завис поток, переподключаюсь (без уведомления)")
            is CameraWatch.Event.Gap -> Unit
        }
    }

    private fun formatDuration(ms: Long): String {
        val m = ms / 60_000
        return if (m < 1) "${ms / 1000} с" else if (m < 60) "$m мин" else "${m / 60} ч ${m % 60} мин"
    }

    // ---------------- поворотная камера ----------------
    override fun cfg(): Config = cfg
    override fun target(): CamView? = app.rooms().firstOrNull { it.name == cfg.roomName }?.views?.get(cfg.mode.name)
    override fun otherRooms(): List<Pair<String, CamView>> =
        app.rooms().filter { it.name != cfg.roomName }.mapNotNull { r -> r.views[cfg.mode.name]?.let { r.name to it } }
    override fun setFastFrames(fast: Boolean) {
        ptzVideo = fast
        camera?.analysisIntervalMs = frameIntervalMs()
        if (fast) main.execute { guard { ensureCamera() } }
    }
    override fun placeMap(room: String) = app.maps.get(room)
    override fun placeMaps() = app.maps.all()
    override fun savePlaceMap(map: PlaceMap) = app.maps.save(map.room, map)
    override fun currentGray(): Pair<ByteArray, Boolean>? = monitor?.lastSnapshot?.let { XFeat.gray(it.rgba, it.w, it.h) to ViewAlign.colorful(it.rgba) }
    /** Особые точки (XFeat) для сверки положения камеры по карте — загружаются при первой сверке. */
    @Volatile private var xf: XFeat? = null
    @Volatile private var xfFailed = false
    @Synchronized override fun xfeat(): XFeat? {
        if (xf == null && !xfFailed) xf = runCatching {
            fun res(n: String) = Engine::class.java.getResourceAsStream("/$n")!!.use { it.readBytes() }
            XFeat(res(XFeat.MODEL), res(XFeat.MATCHER))
        }.onFailure { xfFailed = true; Logger.e(TAG, "XFeat не загрузилась — положение камеры по уменьшенным картинкам", it) }.getOrNull()
        return xf
    }

    /**
     * «Камера стоит правильно» (кадр снят перед обходом карты): вид — единственный эталон этого света, координаты —
     * нынешние (после перезагрузки камеры прежние числа могли означать другое место).
     */
    override fun rememberRef(colorful: Boolean, thumb: ByteArray, x: Float, y: Float): String {
        val room = cfg.roomName; val mode = cfg.mode.name
        val ok = main.submit<Boolean> {
            val v = app.rooms().firstOrNull { it.name == room }?.views?.get(mode) ?: return@submit false
            app.updateCamView(room, mode, v.withRef(colorful, thumb).copy(x = x, y = y), force = true); true
        }.get(3, TimeUnit.SECONDS)
        if (!ok) return "Положение для этого режима не сохранено — вид не запомнен"
        Logger.i(PtzController.TAG, "по кнопке запомнил ${if (colorful) "дневной" else "ночной"} вид положения «$mode»")
        return "Запомнил вид камеры для ${if (colorful) "дня" else "ночи"} в комнате «$room»"
    }
    override fun info(msg: String) { Logger.i(PtzController.TAG, msg); status.lastInfo = msg }

    override fun onPrivacy(on: Boolean) {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        status.privacyNotice = if (on) "⚠ Камера в режиме Privacy с $time — малыша не видно" else ""
        if (!cfg.monitorOn) return
        if (on) notifyUser("⚠️ Камера включила режим Privacy ($time): объектив закрыт, малыша не видно. Наблюдение не ведётся, пока его не выключат.", urgent = true)
        else notifyUser("✅ Режим Privacy выключен — наблюдение продолжается.")
    }
    override fun runOnMain(delayMs: Long, r: () -> Unit) { runCatching { main.schedule({ guard(r) }, delayMs, TimeUnit.MILLISECONDS) } }

    override fun currentThumb(): Pair<ByteArray, Boolean>? = monitor?.lastSnapshot?.let { ViewAlign.thumb(it.rgba, it.w, it.h) to ViewAlign.colorful(it.rgba) }

    override fun roomMatches(): Boolean {
        val r = monitor?.rooms ?: return false
        val v = r.freshView(monoMs() / 1000.0, 30.0) ?: return false
        return r.score(cfg.roomName, v) >= RoomRecognizer.STAY
    }

    override fun viewQuiet(sec: Double): Boolean = monitor?.quietFor(monoMs() / 1000.0, sec) ?: false
    override fun learnRef(colorful: Boolean, thumb: ByteArray) {
        val room = cfg.roomName; val mode = cfg.mode.name
        main.execute {
            val v = app.rooms().firstOrNull { it.name == room }?.views?.get(mode) ?: return@execute
            run {
                app.updateCamView(room, mode, v.addRef(colorful, thumb), force = true)
                Logger.i(PtzController.TAG, "запомнил ${if (colorful) "дневной" else "ночной"} вид положения «$mode»")
            }
        }
    }

    override fun onAligned(found: CamView?, moved: Boolean, searched: Boolean, room: String?) {
        val current = cfg.roomName; val mode = cfg.mode
        val other = room != null && room != current      // обзор нашёл вид другой комнаты — камеру перенесли туда
        val room = room ?: current
        if (moved) analysis.execute { monitor?.onStreamGap(monoMs() / 1000.0) }
        if (found != null) {
            val done = CountDownLatch(1)
            main.execute { try { app.updateCamView(room, mode.name, found) } finally { done.countDown() } }
            if (other) main.execute { app.switchRoom(room, manual = false, viewConfirmed = true) }
            done.await(3, TimeUnit.SECONDS)
            // вид совпал с эталоном — камера на месте: когда кадр успокоится, запомнить вид комнаты, если он не узнаётся
            Thread { Thread.sleep(20_000); main.execute { if (cfg.roomName == room) app.confirmView(room) } }.apply { isDaemon = true }.start()
        }
        when {
            searched && found != null && other -> { status.roomNotice = ""; notifyUser("📷 Камера в комнате «$room» — нашёл её вид, зоны подставлены автоматически.") }
            searched && found != null -> { status.roomNotice = ""; notifyUser("📷 Камеру сдвигали — нашёл вид комнаты «$room» и повернул камеру обратно.") }
            searched -> {
                // ни одна из комнат не нашлась — пусть человек скажет, где камера
                status.roomNotice = "📷 Камера в незнакомом месте — выберите комнату (кнопка «Комната»)"
                status.newPlaceId++
                notifyUser("📷 Обзором по кругу не нашёл ни одну из комнат. Выберите, где камера: кнопка «Комната» — " +
                    "существующая комната или «Новая комната». Пока действуют зоны «$current».")
            }
            moved -> info("📷 Камера повёрнута в положение режима «${mode.title}»")
        }
    }

    // ---------------- события ----------------
    override fun onAlert(event: Monitor.AlertEvent) {
        val time = clock()
        status.lastAlertAt = System.currentTimeMillis()
        status.lastAlertReason = event.reason
        Logger.i(TAG, "УВЕДОМЛЕНИЕ: ${event.reason} (${"%.0f".format(event.activeSec)} с)")
        val safe = cfg.mode == Mode.SAFE
        val title = if (safe) "Малыш в опасной зоне!" else "Малыш проснулся?"
        event.frame?.let { f -> runCatching { saveAlertFrame(Annotator.jpeg(Annotator.image(f, monitor?.cfg ?: cfg, event.activeSec))) } }
        ui?.alert(title, "${event.reason}, $time")
    }

    /** Кадр уведомления с разметкой — последние 30 (разбирать ложные тревоги). */
    private fun saveAlertFrame(jpeg: ByteArray) {
        val dir = AppDir.alerts
        File(dir, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jpg").writeBytes(jpeg)
        dir.listFiles()?.sortedBy { it.name }?.dropLast(30)?.forEach { it.delete() }
    }

    override fun onRoom(event: RoomRecognizer.Event) {
        when (event) {
            is RoomRecognizer.Event.Learn -> { app.addFingerprint(event.room, event.fp); Logger.i(TAG, "комната «${event.room}»: запомнен ещё один вид") }
            is RoomRecognizer.Event.Switch -> {
                Logger.i(TAG, "камера в комнате «${event.room}» (сходство ${"%.2f".format(event.score)})")
                status.roomNotice = ""
                notifyUser("📷 Камера в комнате «${event.room}» — её зоны подставлены автоматически.")
                main.execute { app.switchRoom(event.room, manual = false) }
            }
            is RoomRecognizer.Event.NewPlace -> {
                if (cfg.ptzAuto && target()?.let { it.thumb ?: it.night } != null && ptz.available == true && !ptz.searchedRecently()) {
                    ptz.onViewShifted(); return
                }
                status.roomNotice = "📷 Камера в незнакомом месте — выберите комнату (кнопка «Комната»)"
                status.newPlaceId++
                notifyUser("📷 Камера в незнакомом месте. Выберите, где она сейчас: кнопка «Комната» — " +
                    "существующая комната или «Новая комната». Пока действуют зоны «${cfg.roomName}».")
            }
            is RoomRecognizer.Event.Shifted -> {
                if (cfg.ptzAuto && target()?.let { it.thumb ?: it.night } != null && ptz.available == true) { ptz.onViewShifted(); return }
                status.roomNotice = "📷 Камеру сдвинули? Проверьте зоны комнаты «${event.room}»"
                notifyUser("📷 Похоже, камеру сдвинули в комнате «${event.room}». Проверьте зоны: кнопка «Зоны».")
            }
        }
    }

    private fun notifyUser(text: String, urgent: Boolean = false) {
        status.lastInfo = text
        Logger.i(TAG, text)
        ui?.info(text, urgent)
    }

    override fun onSuppressed(reason: String) { Logger.i(TAG, "уведомление подавлено: $reason"); status.lastInfo = "подавлено: $reason" }
    override fun onInfo(msg: String) { Logger.i(TAG, msg); status.lastInfo = msg }

    /** Последний кадр анализа (640×360) — с разметкой или без. */
    fun snapshotImage(annotate: Boolean, cfgOverride: Config? = null): BufferedImage? {
        val m = monitor ?: return null
        val s = m.lastSnapshot ?: return null
        return Annotator.image(s, cfgOverride ?: m.cfg, m.tracker.activeSeconds, annotate)
    }

    private fun clock() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private fun guard(r: () -> Unit) { try { r() } catch (t: Throwable) { Logger.e(TAG, "ошибка", t) } }

    companion object {
        /** Окно закрыли — поток меняем через 10 с (вдруг откроют снова: без лишнего переподключения). */
        const val HIDE_GRACE_MS = 10_000L
        private const val TAG = "Babymon"

        fun named(name: String) = ThreadFactory { r -> Thread(r, name).apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }

        fun toGray(rgba: ByteArray, w: Int, h: Int, gw: Int, gh: Int): ByteArray {
            val out = ByteArray(gw * gh)
            val sx = w / gw; val sy = h / gh
            val n = sx * sy
            for (y in 0 until gh) for (x in 0 until gw) {
                var s = 0
                for (dy in 0 until sy) {
                    var i = ((y * sy + dy) * w + x * sx) * 4
                    for (dx in 0 until sx) {
                        val r = rgba[i].toInt() and 0xff; val g = rgba[i + 1].toInt() and 0xff; val b = rgba[i + 2].toInt() and 0xff
                        s += (r * 77 + g * 150 + b * 29) shr 8
                        i += 4
                    }
                }
                out[y * gw + x] = (s / n).toByte()
            }
            return out
        }
    }
}
