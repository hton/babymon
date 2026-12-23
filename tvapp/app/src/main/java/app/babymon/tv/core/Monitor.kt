package app.babymon.tv.core

/**
 * Весь конвейер анализа без привязки к Android: кадр → движение → «чьё оно» → активность → событие.
 * YOLO подключается снаружи (асинхронно): монитор говорит, когда стоит её запустить (wantDetection),
 * а результаты приходят в onDetections(). Так видеопоток не ждёт медленную нейросеть.
 */
class Monitor(val cfg: Config, private val listener: Listener) {

    interface Listener {
        fun onAlert(event: AlertEvent)
        fun onSuppressed(reason: String) {}
        fun onInfo(msg: String) {}
        fun onRoom(event: RoomRecognizer.Event) {}
    }

    class AlertEvent(val ts: Double, val reason: String, val activeSec: Double, val frame: FrameSnapshot?)

    /** Последний проанализированный кадр с разметкой — для экрана ТВ, веб-страницы и Telegram. */
    class FrameSnapshot(
        val rgba: ByteArray, val w: Int, val h: Int,
        val babyMask: ByteArray?, val excludedMask: ByteArray?, val mw: Int, val mh: Int,
        val objects: SceneObjects, val babyRatio: Float, val activeSec: Double,
    )

    class Stats {
        var frames = 0; var babyFrames = 0; var exclFrames = 0
        var detections = 0; var adultSeen = 0; var animalSeen = 0; var babySeen = 0
        fun reset() { frames = 0; babyFrames = 0; exclFrames = 0; detections = 0; adultSeen = 0; animalSeen = 0; babySeen = 0 }
    }

    val motion = MotionDetector(cfg.historySec, cfg.varThreshold, cfg.globalResetRatio, cfg.warmupSec, cfg.absorbSec)
    val attributor = MotionAttributor(cfg.zones, cfg.ignore, cfg.minBlobPx, cfg.margin, cfg.holdSec,
        cfg.maxBlobRatio, cfg.edgeBlobRatio, cfg.disturbRatio, cfg.disturbHoldSec)
    /** Узнавание комнаты по картинке (отпечатки комнат задаёт приложение). */
    val rooms = RoomRecognizer(cfg.roomName) { listener.onRoom(it) }
    val tracker = ActivityTracker(cfg.windowSec, cfg.activeSec, cfg.pixelRatio)
    // взрослого помним и для плача: голос взрослого бывает похож на плач (ADULT_CRY_SEC)
    val evidence = Evidence(cfg.windowSec, maxOf(cfg.suppressIfAdultSec, ADULT_CRY_SEC))

    /** Взрослый в кадре в последние sec секунд (по нейросети). */
    fun adultSeenWithin(now: Double, sec: Double = ADULT_CRY_SEC) = evidence.adultWithin(now, sec)
    val stats = Stats()

    @Volatile var lastObjects = SceneObjects(); private set
    @Volatile var lastSnapshot: FrameSnapshot? = null; private set
    @Volatile var alerts = 0; private set
    /** Наблюдение выключили — счётчик уведомлений с нуля. */
    fun resetAlerts() { alerts = 0 }
    @Volatile var suppressed = 0; private set
    @Volatile var pausedUntilWall = 0L        // System.currentTimeMillis()
    private var quietUntil = -1e9
    private var lastDetTs = -1e9
    @Volatile private var lastCrowdTs = -1e9

    /**
     * sec секунд в кадре не было взрослых и животных — можно запомнить вид комнаты (эталон положения камеры).
     * Нейросеть не работала последние 30 с (выключена) — судить не по чему, не мешаем.
     */
    fun quietFor(now: Double, sec: Double): Boolean = now - lastCrowdTs >= sec || now - lastDetDoneTs > 30.0
    private var anyMotion = false
    private var nearZones = ByteArray(0)   // зоны малыша + запас вокруг (кэш под размер кадра)

    /**
     * Стоит ли сейчас запускать YOLO: движение есть в зонах малыша или рядом с ними и прошло interval.
     * Движение вдали от зон на уведомление не влияет — нейросеть там не нужна (это основная экономия процессора).
     */
    fun wantDetection(ts: Double): Boolean =
        !paused && cfg.detectorEnabled && anyMotion && ts - lastDetTs >= cfg.detectIntervalSec

    /** Наблюдение выключено: кадры смотрим (комната, снимки для редактора зон), но не решаем об уведомлениях. */
    @Volatile var paused = false

    fun markDetectionStarted(ts: Double) { lastDetTs = ts }

    private var lastDetDoneTs = -1e9
    /** Время последнего обработанного кадра: ответ нейросети приходит позже кадра, на котором она работала. */
    @Volatile private var lastFrameTs = -1e9
    /** Нашли взрослого — с этого момента движение было его (применяется в потоке анализа). */
    @Volatile private var forgetSince = Double.NaN
    private var waitingSince = -1e9
    /** Кто из людей малыш — с памятью, где он был (вызывается только из потока нейросети). */
    private val persons = PersonSplitter()

    fun onDetections(ts: Double, dets: List<Detection>, frameW: Int, frameH: Int, mw: Int, mh: Int) {
        lastDetDoneTs = ts
        attributor.masksFor(mw, mh)
        val o = persons.split(ts, dets, frameW, frameH, attributor.zonesMask, mw, mh, attributor.zonesDefined,
            cfg.animalClasses, cfg.adultMinHeight, babyAnywhere = cfg.mode == Mode.SAFE)
        lastObjects = o
        // рамка живёт holdSec от прихода ответа, а не от кадра (нейросеть думает 1,5–2 с)
        attributor.update(maxOf(ts, lastFrameTs), o, frameW, frameH)
        if (o.adults.isNotEmpty()) forgetSince = ts - ADULT_LOOKBACK_SEC
        if (o.adults.isNotEmpty() || o.animals.isNotEmpty()) lastCrowdTs = ts
        evidence.add(ts, o.babies.isNotEmpty(), o.adults.isNotEmpty())
        synchronized(stats) {
            stats.detections++
            if (o.adults.isNotEmpty()) stats.adultSeen++
            if (o.animals.isNotEmpty()) stats.animalSeen++
            if (o.babies.isNotEmpty()) stats.babySeen++
        }
    }

    private fun motionNearZones(fg: ByteArray, w: Int, h: Int): Int {
        if (!attributor.zonesDefined) return Masks.count(fg)
        if (nearZones.size != w * h) {
            attributor.masksFor(w, h)
            // запас ~10% ширины кадра: взрослого/кошку видим заранее, ещё на подходе к коврику
            nearZones = Masks.dilate(attributor.zonesMask, w, h, maxOf(2, w / 10))
        }
        var n = 0
        for (i in fg.indices) if (fg[i].toInt() != 0 && nearZones[i].toInt() != 0) n++
        return n
    }

    /**
     * gray — кадр для детектора движения (procWidth), rgba — кадр анализа целиком (для снимков), может быть null.
     */
    /**
     * Кадров не было дольше нескольких секунд (камеру выключали, переносили, пропадал Wi-Fi).
     * Старый фон и накопленная активность больше не годятся; комнату проверяем заново.
     */
    fun onStreamGap(ts: Double) {
        motion.restart()
        tracker.reset(); evidence.clearAll()
        rooms.onStreamGap(ts)
    }

    fun process(ts: Double, gray: ByteArray, gw: Int, gh: Int, rgba: ByteArray?, fw: Int, fh: Int, keepSnapshot: Boolean) {
        val m = motion.process(ts, gray, gw, gh)
        if (m.reset) {
            attributor.disturbedUntil = ts + cfg.warmupSec + cfg.disturbHoldSec
            listener.onInfo("Резкая смена кадра (${(m.globalRatio * 100).toInt()}%): свет, ИК или кто-то у камеры")
        }
        anyMotion = motionNearZones(m.fg, gw, gh) >= cfg.minBlobPx
        lastFrameTs = ts
        val a = attributor.attribute(ts, m.fg, gw, gh)
        tracker.update(ts, a.babyRatio)
        val f = forgetSince
        if (!f.isNaN()) { forgetSince = Double.NaN; tracker.forget(f) }
        synchronized(stats) {
            stats.frames++
            if (a.babyRatio >= cfg.pixelRatio) stats.babyFrames++
            if (a.excludedRatio > 0) stats.exclFrames++
        }
        if (keepSnapshot && rgba != null) {
            lastSnapshot = FrameSnapshot(rgba, fw, fh, a.babyMask, a.excludedMask, gw, gh, lastObjects, a.babyRatio, tracker.activeSeconds)
        }
        // «Безопасная зона» без отмеченных опасных зон: пустая зона значила бы «весь кадр» — не тревожим зря
        val armed = !paused && (cfg.mode != Mode.SAFE || cfg.zones.count() > 0)
        if (armed && tracker.awake && ts >= quietUntil) {
            if (needFreshDetection(ts)) Unit else decide(ts)
        } else if (!armed) tracker.reset()
        // комната: только по спокойным кадрам (люди и движение искажают отпечаток)
        val quiet = !m.warmingUp && !m.reset && Masks.count(m.fg) < gw * gh / 100
        rooms.onFrame(ts, gray, gw, gh, quiet, m.reset, if (rgba != null && quiet) isColorful(rgba) else null)
    }

    /** Цветной кадр или ИК (ночью камера даёт серое изображение: R≈G≈B). */
    private fun isColorful(rgba: ByteArray) = ViewAlign.colorful(rgba)

    /**
     * Перед уведомлением — свежий взгляд нейросети: нет ли в кадре взрослого (особенно сразу после запуска,
     * пока модель грузится, и в «Безопасной зоне», где решение быстрое). Ждём не дольше MAX_WAIT_SEC — если
     * нейросеть не отвечает, тревога важнее.
     */
    private fun needFreshDetection(ts: Double): Boolean {
        if (!cfg.detectorEnabled) return false
        val fresh = ts - lastDetDoneTs <= maxOf(2.0, cfg.detectIntervalSec + 1.0)
        if (fresh) { waitingSince = -1e9; return false }
        if (waitingSince < 0) waitingSince = ts
        if (ts - waitingSince >= MAX_WAIT_SEC) { waitingSince = -1e9; return false }
        return true
    }

    private fun decide(ts: Double) {
        var (alert, reason) = evidence.decide(ts, cfg.suppressIfAdultSec)
        if (cfg.mode == Mode.SAFE) reason = "малыш в опасной зоне"
        val active = tracker.activeSeconds
        tracker.reset(); evidence.clear()
        if (alert && System.currentTimeMillis() < pausedUntilWall) { alert = false; reason = "уведомления на паузе" }
        if (!alert) {
            suppressed++
            // «опасная зона»: взрослый отошёл — снова следим почти сразу; «сон»: короткая пауза, чтобы не дёргаться
            quietUntil = ts + if (cfg.mode == Mode.SAFE) 3.0 else minOf(60.0, cfg.cooldownSec)
            listener.onSuppressed(reason)
            return
        }
        alerts++
        quietUntil = ts + cfg.cooldownSec
        listener.onAlert(AlertEvent(ts, reason, active, lastSnapshot))
    }

    companion object {
        const val ADULT_CRY_SEC = 20.0
        const val MAX_WAIT_SEC = 5.0
        /** Найденный взрослый: его движение снимаем со счёта малыша с кадра проверки минус столько секунд. */
        const val ADULT_LOOKBACK_SEC = 1.0
    }
}
