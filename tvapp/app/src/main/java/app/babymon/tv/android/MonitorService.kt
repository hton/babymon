package app.babymon.tv.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.babymon.tv.core.Config
import app.babymon.tv.core.CameraWatch
import app.babymon.tv.core.CryDetector
import app.babymon.tv.core.Monitor
import app.babymon.tv.core.RoomRecognizer
import app.babymon.tv.core.PtzController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Круглосуточное наблюдение: работает в фоне независимо от того, что открыто на ТВ.
 * Держит процессор и Wi-Fi бодрыми (wake lock + wifi lock), запускается после перезагрузки.
 */
class MonitorService : Service(), Monitor.Listener, PtzController.Host {

    /** Состояние для экранов приложения. */
    class Status {
        @Volatile var stream = "запуск…"
        @Volatile var connected = false
        @Volatile var fps = 0f
        @Volatile var decodeFps = 0f      // кадров из декодера в секунду (камера шлёт 15)
        @Volatile var yoloMs = 0L
        @Volatile var lastAlertAt = 0L
        @Volatile var lastAlertReason = ""
        @Volatile var lastInfo = ""
        @Volatile var unknownChat = 0L
        @Volatile var unknownAt = 0L
        @Volatile var lastStartAt = 0L     // кто-то из получателей нажал Start у бота (для экрана подключения)
        @Volatile var statsLine = ""
        /** Сообщение о комнате для главного экрана («новое место», «сдвинули»); пусто — всё в порядке. */
        @Volatile var roomNotice = ""
        /** Растёт при каждом «новом месте» — главный экран один раз спрашивает «Где сейчас камера?». */
        @Volatile var newPlaceId = 0
        /** Камера недоступна (дольше минуты): текст для главного экрана; пусто — связь есть. */
        @Volatile var cameraNotice = ""
        /** Камера в режиме Privacy: текст для главного экрана; пусто — нет. */
        @Volatile var privacyNotice = ""
        /** Звук комнаты для главного экрана: «тихо», «шум», «плач?». */
        @Volatile var sound = ""
    }

    private val main = Handler(Looper.getMainLooper())
    val mainHandler: Handler get() = main
    /** Поворотная камера: положение для режима, возврат, поиск вида. */
    val ptz = PtzController(this, lowPriority("ptz", android.os.Process.THREAD_PRIORITY_BACKGROUND))
    // низкий приоритет: если приставке не хватает процессора, первым его получает то, что смотрят на ТВ
    private val analysis = Executors.newSingleThreadExecutor(lowPriority("analysis", android.os.Process.THREAD_PRIORITY_BACKGROUND))
    private val yoloExec = Executors.newSingleThreadExecutor(lowPriority("yolo", android.os.Process.THREAD_PRIORITY_LOWEST))
    private val busy = AtomicBoolean(false)
    private val yoloBusy = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile var monitor: Monitor? = null; private set
    @Volatile var cfg: Config = Config(); private set
    private var gl: GlFrameReader? = null
    private var rtsp: RtspSource? = null
    private var yolo: YoloDetector? = null
    private var telegram: TelegramClient? = null
    val status = Status()
    /** Связь с камерой: одна на всё время работы службы (переживает перезапуск конвейера). */
    private val camWatch = CameraWatch(probe = { CameraWatch.tcpReachable(cfg.cameraHost, cfg.cameraPort) }, onEvent = ::onCameraEvent)
    /** Проверка камеры по сети ждёт ответа до 1,5 с — в своём потоке, не в потоке интерфейса. */
    private val watchExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "camera-watch").apply { isDaemon = true } }

    // ---------------- звук ----------------
    @Volatile private var cry: CryDetector? = null
    @Volatile private var lastAudioAt = 0L
    private var micOffNotified = false
    private var micLiveTicks = 0
    private var pipelineAt = 0L
    /** Слушать комнату через динамики ТВ (кнопка «Слушать» на главном экране). */
    var listening: Boolean
        get() = rtsp?.listen == true
        set(v) { rtsp?.listen = v }

    /** Копия звука из плеера анализа (PCM 16 бит) → распознавание плача. Вызывается в потоке плеера. */
    private val audioTap = object : androidx.media3.exoplayer.audio.TeeAudioProcessor.AudioBufferSink {
        private var channels = 1
        private var buf = ShortArray(0)
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            channels = maxOf(1, channelCount)
            val ok = encoding == androidx.media3.common.C.ENCODING_PCM_16BIT
            if (!ok) Log.w(TAG, "звук: неожиданный формат $encoding — плач не распознаётся")
            cry = if (ok && cfg.cryDetect) CryDetector(sampleRateHz, onCry = ::onCry) else null
            Log.i(TAG, "звук с камеры: $sampleRateHz Гц, каналов $channelCount")
        }
        override fun handleBuffer(buffer: java.nio.ByteBuffer) {
            lastAudioAt = SystemClock.elapsedRealtime()
            val d = cry ?: return
            val sb = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val frames = sb.remaining() / channels
            if (buf.size < frames) buf = ShortArray(frames)
            for (i in 0 until frames) {
                var v = 0
                for (c in 0 until channels) v += sb.get(i * channels + c)
                buf[i] = (v / channels).toShort()
            }
            d.process(buf, frames)
        }
    }

    /** Строка «Звук: …» для главного экрана. */
    private fun soundStatus(): String {
        val now = SystemClock.elapsedRealtime()
        if (!status.connected) return ""
        if (now - lastAudioAt > 10_000) return if (now - pipelineAt > 15_000) "нет звука с камеры — включите микрофон в приложении Tapo" else "…"
        val c = cry
        if (c != null && c.micOff) return "микрофон камеры выключен — включите его в приложении Tapo"
        // короткая полная тишина бывает у камеры и в тихой комнате — это «тихо», не повод для тревоги
        if (c != null && c.flatSeconds > 0) return "тихо"
        val what = when {
            c == null -> "есть"
            c.crySeconds >= 1.0 -> "плач?"
            c.noisy -> "шум"
            else -> "тихо"
        }
        val amp = rtsp?.takeIf { it.listen }?.let { " · усиление ×${"%.0f".format(it.gain.gain)}" } ?: ""
        return what + amp
    }

    private fun onCry(seconds: Double) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        if (!cfg.monitorOn) return
        // только что было уведомление по движению — второе не шлём
        if (System.currentTimeMillis() - status.lastAlertAt < 60_000) { Log.i(TAG, "плач (${seconds.toInt()} с) — уже уведомили по движению"); return }
        // взрослый в кадре последние 20 с — громкий высокий голос, скорее всего, его (или малыш уже не один)
        if (cfg.cryIgnoreIfAdult && monitor?.adultSeenWithin(SystemClock.elapsedRealtime() / 1000.0) == true) {
            Log.i(TAG, "плач (${seconds.toInt()} с) — рядом взрослый, не уведомляю"); return
        }
        status.lastAlertAt = System.currentTimeMillis()
        status.lastAlertReason = "плач"
        Log.i(TAG, "УВЕДОМЛЕНИЕ: плач по звуку (${"%.1f".format(seconds)} с за 10 с)")
        val caption = "😢 Малыш плачет?\nСлышен плач, $time"
        val jpeg = snapshotJpeg(annotate = false)
        alertTelegram()?.let { tg -> if (jpeg != null) tg.sendPhoto(jpeg, caption) else tg.sendMessage(caption) }
        if (cfg.tvPopup) main.post { AlertPopup.show(this, cfg, "Малыш плачет?", "слышен плач, $time") }
        else { SoftChime.play(cfg.chimeVolume); if (Platform.phone) main.post { PhoneAlerts.info(this, "👶 Малыш плачет? Слышен плач, $time") } }
    }
    private var framesWindow = 0
    private var framesInPrev = 0
    private var windowStart = SystemClock.elapsedRealtime()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        goForeground()
        acquireLocks()
        camWatch.start(SystemClock.elapsedRealtime())
        startPipeline()
        main.postDelayed(statsTick, 10_000)
        main.postDelayed(cameraTick, 2_000)
        main.postDelayed(ptzTick, 5_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        ptz.shutdown()
        stopPipeline()
        // «Выход» останавливает службу, а процесс может жить дальше: потоки и нейросеть (≈ десятки МБ вне Java)
        // при следующем запуске создались бы заново — освобождаем. Закрываем после текущего распознавания.
        val y = yolo; yolo = null
        yoloExec.execute { runCatching { y?.close() } }
        // сверку по карте прерываем (shutdown выше); сеть закрываем, когда текущий кадр точно досчитан
        val x = xf; xf = null
        if (x != null) Thread { runCatching { Thread.sleep(5000); x.close() } }.start()
        yoloExec.shutdown(); analysis.shutdown()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        instance = null
        super.onDestroy()
    }

    // ---------------- конвейер ----------------
    @Synchronized
    fun startPipeline() {
        val app = BabymonApp.of(this)
        cfg = app.config
        val prev = monitor?.rooms
        val mon = Monitor(cfg.effective(), this)     // анализ под текущий режим (Сон / Безопасная зона)
        if (prev != null) mon.rooms.seedView(prev.lastQuiet, prev.lastQuietTs)
        // узнавание комнаты: отпечатки всех комнат; при запуске проверяем, где камера (если комнату не выбрали только что вручную)
        mon.rooms.rooms = app.rooms().associate { it.name to it.fingerprints.toMutableList() }.toMutableMap()
        mon.rooms.autoSwitch = cfg.autoRoom
        if (cfg.autoRoom && !app.skipRoomCheckOnce) mon.rooms.checkOnStart(SystemClock.elapsedRealtime() / 1000.0)
        if (!app.sync.startupSynced) {
            mon.rooms.holdUntil = SystemClock.elapsedRealtime() / 1000.0 + RoomRecognizer.SYNC_WAIT_SEC
            mon.rooms.ready = { app.sync.startupSynced }
        }
        app.skipRoomCheckOnce = false
        mon.paused = !cfg.monitorOn
        monitor = mon
        ptz.onConfig(cfg)
        // Telegram — только на ТВ: телефон сам и есть получатель уведомлений
        if (Platform.tv) telegram = TelegramClient(cfg.telegramToken, cfg.telegramChatIds).also { tg ->
            tg.startPolling(::onCommand) { cid, text -> onUnknownChat(tg, cid, text) }
        }
        if (cfg.detectorEnabled && yolo == null) {
            yolo = runCatching { YoloDetector(this) }.onFailure { Log.e(TAG, "YOLO не загрузилась", it) }.getOrNull()
        }
        if (cfg.cameraUser.isEmpty() || cfg.cameraHost.isEmpty()) {
            status.stream = "камера не настроена — откройте «Настройки»"
            status.connected = false
            return
        }
        ensureCamera()
    }

    /**
     * Видео с камеры нужно, если наблюдение включено или приложение на экране. Наблюдение выключено и приложение
     * ушло в фон (на ТВ — YouTube, на телефоне — погас экран) дольше 10 с — отключаемся от камеры совсем.
     */
    private fun videoWanted() = cfg.monitorOn || ptzVideo || BabymonApp.of(this).uiVisible ||
        SystemClock.elapsedRealtime() - hiddenAt < HIDE_GRACE_MS
    private var hiddenAt = 0L

    @Synchronized
    private fun ensureCamera() {
        if (cfg.cameraUser.isEmpty() || cfg.cameraHost.isEmpty()) return
        val want = videoWanted()
        if (want == (gl != null)) return
        if (!want) {
            rtsp?.stop(); rtsp = null
            gl?.release(); gl = null
            status.stream = "видео остановлено: наблюдение выключено, приложение не на экране"; status.connected = false
            Log.i(TAG, status.stream)
            return
        }
        camWatch.start(SystemClock.elapsedRealtime())
        monitor?.onStreamGap(SystemClock.elapsedRealtime() / 1000.0)
        pipelineAt = SystemClock.elapsedRealtime()
        val reader = GlFrameReader(ANALYSIS_W, ANALYSIS_H, if (ptzVideo) 100L else (1000 / cfg.analysisFps).toLong()) { rgba, w, h -> onFrame(rgba, w, h) }
        gl = reader
        reader.start { surface ->
            rtsp = RtspSource(this, cfg.rtspUrl(cfg.analysisStream), surface, { reader.lastFrameAt }, audioTap) { s ->
                status.stream = s
                status.connected = s == "подключено"
            }.also { it.muted = !BabymonApp.of(this).uiVisible && Platform.phone; it.start() }
        }
    }

    /** Включить/выключить наблюдение без переподключения к камере. */
    fun setMonitoring(on: Boolean) {
        cfg = cfg.copy(monitorOn = on)
        monitor?.let { it.paused = !on; it.tracker.reset(); if (!on) it.resetAlerts() }
        main.post { ensureCamera() }        // выключили, когда приложение не на экране, — видео больше не нужно
    }

    /** Приложение на экране / ушло в фон (или погас экран). На телефоне звук комнаты слышен только на экране. */
    fun onUiVisible(visible: Boolean) {
        rtsp?.muted = Platform.phone && !visible
        if (visible) main.post { ensureCamera() }                       // на экране — видео сразу
        else { hiddenAt = SystemClock.elapsedRealtime(); main.postDelayed({ ensureCamera() }, HIDE_GRACE_MS + 500) }
    }

    @Synchronized
    fun stopPipeline() {
        rtsp?.stop(); rtsp = null
        cry = null
        gl?.release(); gl = null
        telegram?.stop(); telegram = null
        monitor = null
    }

    fun restartPipeline() = main.post { stopPipeline(); startPipeline() }

    /** Кадр 640x360 RGBA с GPU. Анализ — в своём потоке; если он занят прошлым кадром, кадр пропускаем. */
    private fun onFrame(rgba: ByteArray, w: Int, h: Int) {
        val mon = monitor ?: return
        if (!busy.compareAndSet(false, true)) return
        analysis.execute {
            try {
                val nowMs = SystemClock.elapsedRealtime()
                val ts = nowMs / 1000.0
                // перерыв в кадрах (камеру выключали/переносили) — начать анализ и проверку комнаты заново
                // кадры считаются живыми только при установленной связи (при закрытии плеера бывает «застрявший» кадр)
                if (status.connected) camWatch.onFrame(nowMs)?.let { gap -> Log.i(TAG, "кадров не было ${gap / 1000} с — фон и комната заново"); mon.onStreamGap(ts); ptz.onStreamGap() }
                // камера поворачивается по нашей команде: анализ на паузе, кадры — только для сверки вида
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
                        } catch (t: Throwable) {
                            Log.e(TAG, "YOLO", t)
                        } finally { yoloBusy.set(false) }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "анализ кадра", t)
            } finally { busy.set(false) }
        }
    }

    private val statsTick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            status.fps = framesWindow * 1000f / maxOf(1, now - windowStart)
            val inNow = gl?.framesIn ?: 0
            status.decodeFps = (inNow - framesInPrev).coerceAtLeast(0) * 1000f / maxOf(1, now - windowStart)
            framesInPrev = inNow
            framesWindow = 0; windowStart = now
            monitor?.let { m ->
                synchronized(m.stats) {
                    val s = m.stats
                    if (s.frames > 0) status.statsLine = "движение малыша ${100 * s.babyFrames / s.frames}% кадров, " +
                        "взрослых/кошек ${100 * s.exclFrames / s.frames}%; YOLO ${s.detections}× " +
                        "(взрослый ${s.adultSeen}, животное ${s.animalSeen}), ${status.yoloMs} мс"
                    Log.i(TAG, "%.1f к/с (декодер %.0f к/с) | %s | активность %.1f/%.0f с".format(status.fps, status.decodeFps, status.statsLine,
                        m.tracker.activeSeconds, cfg.activeSec))
                    s.reset()
                }
            }
            main.postDelayed(this, 10_000)
        }
    }

    private val cameraTick = object : Runnable {
        override fun run() {
            if (gl != null && cfg.cameraUser.isNotEmpty() && cfg.cameraHost.isNotEmpty()) { val now = SystemClock.elapsedRealtime(); watchExec.execute { camWatch.tick(now) } }
            status.sound = soundStatus()
            // микрофон выключен — один раз сообщаем: иначе кажется, что плач отслеживается
            val micOff = cry?.micOff == true
            if (micOff && !micOffNotified && cfg.cryDetect) {
                micOffNotified = true
                notifyUser("🔇 Микрофон камеры выключен — плач не распознаётся и «Слушать» молчит. " +
                    "Включите его: приложение Tapo → камера → ⚙️ Настройки → «Микрофон».")
            }
            // снова предупредим, только если микрофон заработал по-настоящему (живой звук минуту подряд), а потом опять пропал
            val live = !micOff && cry != null && (cry?.levelDb ?: -200.0) > -100
            micLiveTicks = if (live) micLiveTicks + 1 else 0
            if (micLiveTicks >= 30) micOffNotified = false
            main.postDelayed(this, 2_000)
        }
    }

    /** Камера пропала / вернулась. Gap обрабатывается в потоке анализа (см. onFrame). */
    private fun onCameraEvent(e: CameraWatch.Event) {
        val clock = { elapsed: Long -> SimpleDateFormat("HH:mm", Locale.getDefault())
            .format(Date(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - elapsed))) }
        when (e) {
            is CameraWatch.Event.Offline -> {
                val mins = (SystemClock.elapsedRealtime() - e.since) / 60_000
                val text = if (!e.reminder && e.reachable)
                    "⚠️ Видео с камеры не идёт с ${clock(e.since)}: камера в сети, но картинку не отдаёт. Наблюдение приостановлено — " +
                        "переподключаюсь. Если не пройдёт — перезапустите камеру (выключить и включить питание)."
                else if (!e.reminder)
                    "⚠️ Камера недоступна с ${clock(e.since)}. Наблюдение приостановлено — жду, когда она снова появится в сети. " +
                        "Проверьте питание и Wi-Fi камеры."
                else "⚠️ Камера всё ещё недоступна (${mins} мин, с ${clock(e.since)}). Наблюдение не ведётся."
                status.cameraNotice = if (e.reachable) "⚠ Видео не идёт с ${clock(e.since)} — переподключаюсь" else "⚠ Камера недоступна с ${clock(e.since)} — жду связи"
                if (cfg.monitorOn) notifyUser(text, urgent = true)
            }
            is CameraWatch.Event.Back -> {
                status.cameraNotice = ""
                if (cfg.monitorOn) notifyUser("✅ Камера снова на связи (не было ${formatDuration(e.downMs)}). Наблюдение продолжается.")
            }
            is CameraWatch.Event.Stall -> Log.w(TAG, "кадров нет, но камера отвечает по сети — завис поток, переподключаюсь (без уведомления)")
            is CameraWatch.Event.Gap -> Unit
        }
    }

    private fun formatDuration(ms: Long): String {
        val m = ms / 60_000
        return if (m < 1) "${ms / 1000} с" else if (m < 60) "$m мин" else "${m / 60} ч ${m % 60} мин"
    }

    // ---------------- поворотная камера ----------------
    private val ptzTick = object : Runnable {
        override fun run() { ptz.tick(); main.postDelayed(this, PtzController.POLL_MS) }
    }

    override fun cfg(): app.babymon.tv.core.Config = cfg
    override fun target(): app.babymon.tv.core.CamView? =
        BabymonApp.of(this).rooms().firstOrNull { it.name == cfg.roomName }?.views?.get(cfg.mode.name)
    override fun otherRooms(): List<Pair<String, app.babymon.tv.core.CamView>> =
        BabymonApp.of(this).rooms().filter { it.name != cfg.roomName }.mapNotNull { r -> r.views[cfg.mode.name]?.let { r.name to it } }
    /** Камеру поворачиваем (возврат, карта) — видео нужно, даже если наблюдение выключено и приложение не на экране. */
    @Volatile private var ptzVideo = false
    override fun setFastFrames(fast: Boolean) {
        ptzVideo = fast
        gl?.minIntervalMs = if (fast) 100L else (1000 / cfg.analysisFps).toLong()
        if (fast) main.post { ensureCamera() } else { hiddenAt = SystemClock.elapsedRealtime(); main.postDelayed({ ensureCamera() }, HIDE_GRACE_MS + 500) }
    }
    override fun placeMap(room: String) = BabymonApp.of(this).maps.get(room)
    override fun placeMaps() = BabymonApp.of(this).maps.all()
    override fun savePlaceMap(map: app.babymon.tv.core.PlaceMap) = BabymonApp.of(this).maps.save(map.room, map)
    override fun currentGray(): Pair<ByteArray, Boolean>? = monitor?.lastSnapshot?.let {
        app.babymon.tv.core.XFeat.gray(it.rgba, it.w, it.h) to app.babymon.tv.core.ViewAlign.colorful(it.rgba)
    }
    /** Особые точки (XFeat) для сверки положения камеры по карте — загружаются при первой сверке, ≈ 10 МБ. */
    @Volatile private var xf: app.babymon.tv.core.XFeat? = null
    @Volatile private var xfFailed = false
    @Synchronized override fun xfeat(): app.babymon.tv.core.XFeat? {
        if (xf == null && !xfFailed) xf = runCatching {
            app.babymon.tv.core.XFeat(assets.open(app.babymon.tv.core.XFeat.MODEL).use { it.readBytes() },
                assets.open(app.babymon.tv.core.XFeat.MATCHER).use { it.readBytes() })
        }.onFailure { xfFailed = true; Log.e(TAG, "XFeat не загрузилась — положение камеры по уменьшенным картинкам", it) }.getOrNull()
        return xf
    }
    override fun info(msg: String) { Log.i(PtzController.TAG, msg); status.lastInfo = msg }

    override fun onPrivacy(on: Boolean) {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        status.privacyNotice = if (on) "⚠ Камера в режиме Privacy с $time — малыша не видно" else ""
        if (!cfg.monitorOn) return
        if (on) notifyUser("⚠️ Камера включила режим Privacy ($time): объектив закрыт, малыша не видно. Наблюдение не ведётся, пока его не выключат.", urgent = true)
        else notifyUser("✅ Режим Privacy выключен — наблюдение продолжается.")
    }

    /** Уменьшенный вид с камеры сейчас — эталон положения (сохраняется с зонами). */
    override fun runOnMain(delayMs: Long, r: () -> Unit) { main.postDelayed(r, delayMs) }
    override fun currentThumb(): Pair<ByteArray, Boolean>? = monitor?.lastSnapshot?.let {
        app.babymon.tv.core.ViewAlign.thumb(it.rgba, it.w, it.h) to app.babymon.tv.core.ViewAlign.colorful(it.rgba)
    }

    /** Камера сейчас видит свою комнату (узнавание по свежему спокойному кадру). */
    override fun roomMatches(): Boolean {
        val r = monitor?.rooms ?: return false
        val v = r.freshView(SystemClock.elapsedRealtime() / 1000.0, 30.0) ?: return false
        return r.score(cfg.roomName, v) >= app.babymon.tv.core.RoomRecognizer.STAY
    }

    /**
     * «Камера стоит правильно» (кадр снят перед обходом карты): вид — единственный эталон этого света, координаты —
     * нынешние (после перезагрузки камеры прежние числа могли означать другое место).
     */
    override fun rememberRef(colorful: Boolean, thumb: ByteArray, x: Float, y: Float): String {
        val room = cfg.roomName; val mode = cfg.mode.name
        val done = java.util.concurrent.CountDownLatch(1)
        var ok = false
        main.post {
            try {
                val app = BabymonApp.of(this)
                app.rooms().firstOrNull { it.name == room }?.views?.get(mode)?.let { v ->
                    app.updateCamView(room, mode, v.withRef(colorful, thumb).copy(x = x, y = y), force = true); ok = true
                }
            } finally { done.countDown() }
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        if (!ok) return "Положение для этого режима не сохранено — вид не запомнен"
        Log.i(PtzController.TAG, "по кнопке запомнил ${if (colorful) "дневной" else "ночной"} вид положения «$mode»")
        return "Запомнил вид камеры для ${if (colorful) "дня" else "ночи"} в комнате «$room»"
    }

    override fun viewQuiet(sec: Double): Boolean = monitor?.quietFor(SystemClock.elapsedRealtime() / 1000.0, sec) ?: false
    override fun learnRef(colorful: Boolean, thumb: ByteArray) {
        val room = cfg.roomName; val mode = cfg.mode.name
        main.post {
            val app = BabymonApp.of(this)
            val v = app.rooms().firstOrNull { it.name == room }?.views?.get(mode) ?: return@post
            run { app.updateCamView(room, mode, v.addRef(colorful, thumb), force = true)
                Log.i(PtzController.TAG, "запомнил ${if (colorful) "дневной" else "ночной"} вид положения «$mode»") }
        }
    }

    override fun onAligned(found: app.babymon.tv.core.CamView?, moved: Boolean, searched: Boolean, room: String?) {
        val current = cfg.roomName; val mode = cfg.mode
        val other = room != null && room != current      // обзор нашёл вид другой комнаты — камеру перенесли туда
        val room = room ?: current
        // после поворота фон другой: анализ начинаем заново (как после перерыва в кадрах)
        if (moved) analysis.execute { monitor?.onStreamGap(SystemClock.elapsedRealtime() / 1000.0) }
        // уточнённое положение сохраняем до следующего опроса (иначе он сочтёт камеру «не на месте» и повернёт снова)
        if (found != null) {
            val done = java.util.concurrent.CountDownLatch(1)
            main.post { try { BabymonApp.of(this).updateCamView(room, mode.name, found) } finally { done.countDown() } }
            if (other) main.post { BabymonApp.of(this).switchRoom(room, manual = false, viewConfirmed = true) }
            done.await(3, java.util.concurrent.TimeUnit.SECONDS)
            // вид совпал с эталоном — камера на месте: когда кадр успокоится, запомнить вид комнаты, если он не узнаётся
            main.postDelayed({ if (cfg.roomName == room) BabymonApp.of(this).confirmView(room) }, 20_000)
        }
        when {
            searched && found != null && other -> { status.roomNotice = ""; notifyUser("📷 Камера в комнате «$room» — нашёл её вид, зоны подставлены автоматически.") }
            searched && found != null -> { status.roomNotice = ""; notifyUser("📷 Камеру сдвигали — нашёл вид комнаты «$room» и повернул камеру обратно.") }
            searched -> {
                // ни одна из комнат не нашлась — пусть человек скажет, где камера
                status.roomNotice = "📷 Камера в незнакомом месте — выберите комнату (кнопка «Комната»)"
                status.newPlaceId++
                notifyUser("📷 Обзором по кругу не нашёл ни одну из комнат. ${Platform.pick("На телевизоре", "В приложении")} выберите, где камера: " +
                    "кнопка «Комната» — существующая комната или «Новая комната». Пока действуют зоны «$current».")
            }
            moved -> info("📷 Камера повёрнута в положение режима «${mode.title}»")
        }
    }

    // ---------------- события ----------------
    override fun onAlert(event: Monitor.AlertEvent) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        status.lastAlertAt = System.currentTimeMillis()
        status.lastAlertReason = event.reason
        Log.i(TAG, "УВЕДОМЛЕНИЕ: ${event.reason} (${"%.0f".format(event.activeSec)} с)")
        val safe = cfg.mode == app.babymon.tv.core.Mode.SAFE
        val title = if (safe) "Малыш в опасной зоне!" else "Малыш проснулся?"
        val caption = (if (safe) "⚠️ " else "👶 ") + "$title\n${event.reason}, $time"
        val jpeg = event.frame?.let { Annotator.jpeg(it, monitor?.cfg ?: cfg, event.activeSec) }
        jpeg?.let { saveAlertFrame(it) }
        alertTelegram()?.let { tg -> if (jpeg != null) tg.sendPhoto(jpeg, caption) else tg.sendMessage(caption) }
        if (cfg.tvPopup) main.post { AlertPopup.show(this, cfg, title, "${event.reason}, $time") }
        else { SoftChime.play(cfg.chimeVolume); if (Platform.phone) main.post { PhoneAlerts.info(this, "$title ${event.reason}, $time") } }
    }

    /** Кадр уведомления с разметкой (что сочли малышом, кого исключили) — последние 30, чтобы разбирать ложные тревоги. */
    private fun saveAlertFrame(jpeg: ByteArray) = runCatching {
        val dir = java.io.File(filesDir, "alerts").apply { mkdirs() }
        java.io.File(dir, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jpg").writeBytes(jpeg)
        dir.listFiles()?.sortedBy { it.name }?.dropLast(30)?.forEach { it.delete() }
    }

    /** Узнавание комнаты: переключение зон, «новое место», «камеру сдвинули», запоминание вида. */
    override fun onRoom(event: RoomRecognizer.Event) {
        val app = BabymonApp.of(this)
        when (event) {
            is RoomRecognizer.Event.Learn -> { app.addFingerprint(event.room, event.fp); Log.i(TAG, "комната «${event.room}»: запомнен ещё один вид") }
            is RoomRecognizer.Event.Switch -> {
                Log.i(TAG, "камера в комнате «${event.room}» (сходство ${"%.2f".format(event.score)})")
                status.roomNotice = ""
                notifyUser("📷 Камера в комнате «${event.room}» — её зоны подставлены автоматически.")
                main.post { app.switchRoom(event.room, manual = false) }
            }
            is RoomRecognizer.Event.NewPlace -> {
                if (cfg.ptzAuto && target()?.let { it.thumb ?: it.night } != null && ptz.available == true && !ptz.searchedRecently()) {
                    ptz.onViewShifted(); return
                }
                status.roomNotice = "📷 Камера в незнакомом месте — выберите комнату (кнопка «Комната»)"
                status.newPlaceId++
                notifyUser("📷 Камера в незнакомом месте. ${Platform.pick("На телевизоре", "В приложении")} выберите, где она сейчас: кнопка «Комната» — " +
                    "существующая комната или «Новая комната». Пока действуют зоны «${cfg.roomName}».")
            }
            is RoomRecognizer.Event.Shifted -> {
                // поворотная камера с сохранённым видом: сначала попробуем найти его сами
                if (cfg.ptzAuto && target()?.let { it.thumb ?: it.night } != null && ptz.available == true) { ptz.onViewShifted(); return }
                status.roomNotice = "📷 Камеру сдвинули? Проверьте зоны комнаты «${event.room}»"
                notifyUser("📷 Похоже, камеру сдвинули в комнате «${event.room}». Проверьте зоны: кнопка «Зоны».")
            }
        }
    }

    /** Служебное сообщение: на ТВ — Telegram + всплывающая строка; на телефоне — уведомление (urgent — как тревога). */
    private fun notifyUser(text: String, urgent: Boolean = false) {
        status.lastInfo = text
        Log.i(TAG, text)
        alertTelegram()?.sendMessage(text)
        if (urgent) SoftChime.play(cfg.chimeVolume)          // предупреждение — со звуком
        if (Platform.phone) main.post {
            if (urgent && cfg.tvPopup && !MainActivity.visible) PhoneAlerts.show(this, "Видеоняня: внимание", text)
            else PhoneAlerts.info(this, text)
        }
        main.post { android.widget.Toast.makeText(applicationContext, text, android.widget.Toast.LENGTH_LONG).show() }
    }

    override fun onSuppressed(reason: String) { Log.i(TAG, "уведомление подавлено: $reason"); status.lastInfo = "подавлено: $reason" }
    override fun onInfo(msg: String) { Log.i(TAG, msg); status.lastInfo = msg }

    fun snapshotJpeg(annotate: Boolean): ByteArray? {
        val m = monitor ?: return null
        val s = m.lastSnapshot ?: return null
        return Annotator.jpeg(s, m.cfg, m.tracker.activeSeconds, annotate)
    }

    fun snapshotBitmap(annotate: Boolean, cfgOverride: Config? = null): android.graphics.Bitmap? {
        val m = monitor ?: return null
        val s = m.lastSnapshot ?: return null
        return Annotator.bitmap(s, cfgOverride ?: m.cfg, m.tracker.activeSeconds, annotate)
    }

    /** Бот для рассылки уведомлений; null — Telegram не настроен или рассылка выключена в настройках. */
    private fun alertTelegram() = telegram?.takeIf { cfg.telegramAlerts }

    fun testTelegram(token: String, chatIds: List<Long>) =
        TelegramClient(token, chatIds).sendMessage("✅ Видеоняня: проверка связи")

    private fun onCommand(chatId: Long, text: String) {
        val tg = telegram ?: return
        val parts = text.split(" ")
        val m = monitor
        when (parts[0].substringBefore("@").lowercase()) {
            "/start", "/help" -> { if (parts[0].startsWith("/start")) status.lastStartAt = System.currentTimeMillis(); tg.sendMessage("Видеоняня на связи. chat_id: $chatId\n\n$HELP", chatId) }
            "/snap" -> snapshotJpeg(annotate = false)?.let { tg.sendPhoto(it, "📷 " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()), chatId) }
                ?: tg.sendMessage("Кадра пока нет: ${status.stream}", chatId)
            "/status" -> tg.sendMessage(statusText(), chatId)
            "/pause" -> {
                val mins = parts.getOrNull(1)?.toIntOrNull() ?: 60
                m?.pausedUntilWall = System.currentTimeMillis() + mins * 60_000L
                tg.sendMessage("⏸ Уведомления выключены на $mins мин.", chatId)
            }
            "/resume" -> { m?.pausedUntilWall = 0; tg.sendMessage("▶️ Уведомления снова включены.", chatId) }
            else -> tg.sendMessage(HELP, chatId)
        }
    }

    /**
     * Пока получателей нет, первый написавший боту /start становится получателем — без ввода chat_id.
     * Дальше новые люди только видны в «Настройках» (кнопка «Добавить chat_id») — чужой не подпишется сам.
     */
    private fun onUnknownChat(tg: TelegramClient, cid: Long, text: String) {
        val app = BabymonApp.of(this)
        if (app.config.telegramChatIds.isEmpty() && text.trim().startsWith("/start")) {
            tg.sendMessage("✅ Готово: уведомления видеоняни будут приходить сюда.\n\n$HELP", cid)
            Log.i(TAG, "первый получатель добавлен автоматически")
            status.lastStartAt = System.currentTimeMillis()
            main.post { app.updateConfig(app.config.copy(telegramChatIds = listOf(cid))) }
            return
        }
        status.unknownChat = cid; status.unknownAt = System.currentTimeMillis()
        tg.sendMessage("Этот чат пока не подключён. Подтвердите его на телевизоре: Настройки → «Добавить chat_id».", cid)
        Log.i(TAG, "сообщение от неизвестного chat_id")
    }

    fun statusText(): String {
        val m = monitor
        val paused = m?.let { ((it.pausedUntilWall - System.currentTimeMillis()) / 60000).coerceAtLeast(0) } ?: 0
        return "Камера: ${status.stream}, ${"%.1f".format(status.fps)} к/с\n" +
            "Активность малыша: ${"%.1f".format(m?.tracker?.activeSeconds ?: 0.0)} из ${cfg.activeSec.toInt()} с\n" +
            "Уведомлений: ${m?.alerts ?: 0}, подавлено: ${m?.suppressed ?: 0}\n" +
            (if (paused > 0) "Пауза ещё $paused мин." else "Уведомления включены.")
    }

    // ---------------- служебное ----------------
    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Наблюдение", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Видеоняня работает")
            .setContentText("Наблюдение за камерой включено")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 1, n, type)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "babymon:monitor").apply { setReferenceCounted(false); acquire() }
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "babymon:wifi").apply { setReferenceCounted(false); acquire() }
    }

    companion object {
        /** Приложение ушло с экрана — видео отключаем через 10 с (вдруг вернутся). */
        const val HIDE_GRACE_MS = 10_000L
        private const val TAG = "Babymon"
        private const val CHANNEL = "monitor"
        const val ANALYSIS_W = 640
        const val ANALYSIS_H = 360
        const val HELP = "Команды:\n/snap — снимок\n/status — состояние\n/pause [мин] — пауза уведомлений\n/resume — включить уведомления"

        @Volatile var instance: MonitorService? = null

        fun lowPriority(name: String, prio: Int) = java.util.concurrent.ThreadFactory { r ->
            Thread({ android.os.Process.setThreadPriority(prio); r.run() }, name)
        }

        /**
         * Запустить наблюдение. Android 12+ запрещает запуск такой службы, пока приложение «в фоне» — в том числе
         * в момент создания процесса при запуске с иконки (окна ещё нет). Отказ не роняет приложение:
         * службу запустит экран приложения, как только появится (MainActivity.onStart), или загрузка устройства.
         */
        fun start(ctx: Context): Boolean = runCatching {
            if (instance == null) ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java))
            true
        }.getOrElse { Log.w(TAG, "наблюдение пока не запущено (${it.javaClass.simpleName}) — запустит экран приложения"); false }
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, MonitorService::class.java))

        /** RGBA w×h → яркость gw×gh (усреднение блоков). */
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
