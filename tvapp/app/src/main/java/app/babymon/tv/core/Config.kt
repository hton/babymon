package app.babymon.tv.core

/** Режим наблюдения. */
enum class Mode(val title: String, val icon: String, val description: String) {
    /** Малыш спит — уведомить, когда проснулся (долгое движение в зоне сна). */
    SLEEP("Сон", "🌙",
        "Малыш спит. Уведомление, когда он проснулся: двигается в зоне сна (кроватка, люлька) дольше 8 секунд. " +
            "Короткие шевеления во сне не будят. Плач по звуку — тоже уведомление."),
    /** Малыш бодрствует — уведомить сразу, как только он полез в опасное место (окно, компьютер, розетки). */
    SAFE("Безопасная зона", "🛡",
        "Малыш играет. Уведомление через 1–2 секунды, если он полез в опасное место: окно, компьютер, розетки, лестница " +
            "(красные зоны комнаты). Взрослых и кошек нейросеть не считает."),
}

/** Точка полигона в нормированных координатах кадра (0..1). */
data class Pt(val x: Float, val y: Float)
typealias Polygon = List<Pt>

/** Все настройки. Значения по умолчанию — те же, что в Python-прототипе (babymon/config.py). */
data class Config(
    // камера
    val cameraHost: String = "192.168.2.132",
    val cameraPort: Int = 554,
    val cameraUser: String = "",
    val cameraPass: String = "",
    val analysisStream: String = "stream2",   // 640x360 — для анализа
    val viewStream: String = "stream1",       // 2K — для просмотра на ТВ

    // зоны — клетки сетки поверх кадра (отмечаются пультом в приложении)
    val zones: GridMask = GridMask.fromPolygons(DEFAULT_ZONES),
    val ignore: GridMask = GridMask.fromPolygons(DEFAULT_IGNORE),

    // движение
    val analysisFps: Float = 2f,              // кадров анализа в секунду: 2 хватает для движения малыша и бережёт приставку
    val procWidth: Int = 320,                 // ширина кадра для детектора движения
    val historySec: Double = 35.0,             // за сколько секунд фон «забывает» старое (≈500 кадров при 15 к/с)
    val varThreshold: Float = 25f,
    val pixelRatio: Float = 0.002f,           // доля кадра с движением малыша = «активный» кадр
    val minBlobPx: Int = 8,                   // в пикселях обработки (320x180)
    val maxBlobRatio: Float = 0.03f,
    val edgeBlobRatio: Float = 0.01f,
    val disturbRatio: Float = 0.10f,
    val disturbHoldSec: Double = 2.0,
    val globalResetRatio: Float = 0.5f,
    val warmupSec: Double = 3.0,
    val absorbSec: Double = 4.0,              // пиксель «движется» дольше — значит, предмет переставили, а не малыш

    // активность
    val windowSec: Double = 30.0,
    val activeSec: Double = 8.0,

    // уведомления
    val cooldownSec: Double = 300.0,
    val suppressIfAdultSec: Double = 0.0,
    val tvPopup: Boolean = true,
    val popupSec: Int = 30,
    val chimeVolume: Int = 3,                 // мягкий сигнал на ТВ: 0 — без звука, 10 — громко
    val roomName: String = "Гостиная",        // текущая комната (набор зон)
    val autoRoom: Boolean = true,             // узнавать комнату по картинке и подставлять её зоны
    val monitorOn: Boolean = true,            // наблюдение включено (выкл — только просмотр видео и поворот камеры); у каждого устройства своё
    val ptzAuto: Boolean = true,              // поворачивать камеру в положение режима (сохраняется с зонами)
    val ptzReturnSec: Double = 10.0,          // камеру повернули и она стоит — вернуть через столько секунд
    // режимы
    val mode: Mode = Mode.SLEEP,
    val danger: GridMask = GridMask(),        // опасные зоны текущей комнаты (режим «Безопасная зона»)
    val safeActiveSec: Double = 1.5,          // малыш двигается в опасной зоне столько секунд…
    val safeWindowSec: Double = 4.0,          // …за последние столько — уведомление
    val safeCooldownSec: Double = 60.0,       // пауза после уведомления «опасная зона»
    val safeDetectIntervalSec: Double = 1.0,  // нейросеть чаще: быстрее отличить взрослого у окна от малыша
    val safeSuppressIfAdultSec: Double = 10.0, // взрослый виден в последние N с — малыш под присмотром, не тревожим (0 — выкл)
    val cryDetect: Boolean = true,            // уведомлять о плаче по звуку с камеры
    val cryIgnoreIfAdult: Boolean = true,     // взрослый в кадре — громкий голос скорее его, о плаче не уведомляем
    val popupSound: Boolean = true,           // звук комнаты в окне уведомления поверх фильма

    // YOLO
    val detectorEnabled: Boolean = true,
    val detectIntervalSec: Double = 2.0,
    val detectConf: Float = 0.3f,
    val holdSec: Double = 3.0,
    val margin: Float = 0.15f,
    /** Одиночный человек выше этой доли кадра (и не там, где недавно был малыш) — взрослый. См. PersonSplitter. */
    val adultMinHeight: Float = 0.25f,
    val animalClasses: List<String> = listOf("cat", "dog", "bird"),

    // Telegram
    val telegramToken: String = "",
    val telegramChatIds: List<Long> = emptyList(),
    /** Рассылать уведомления в Telegram; выключено — бот только отвечает на команды. */
    val telegramAlerts: Boolean = true,
) {
    fun rtspUrl(stream: String, encodeCredentials: Boolean = true): String {
        if (cameraUser.isEmpty()) return "rtsp://$cameraHost:$cameraPort/$stream"
        val u = if (encodeCredentials) pctEncode(cameraUser) else cameraUser
        val p = if (encodeCredentials) pctEncode(cameraPass) else cameraPass
        return "rtsp://$u:$p@$cameraHost:$cameraPort/$stream"
    }

    /**
     * Настройки анализа для текущего режима. В «Безопасной зоне» зоной внимания становятся опасные зоны,
     * а пороги — короткими: реагировать надо за секунды, а не ждать, пока малыш «проснётся».
     */
    fun effective(): Config = when (mode) {
        // «Не уведомлять, если в комнате взрослый» — флаг: время всегда ADULT_SUPPRESS_SEC
        // (раньше сохранялось 60 с — одна ложная находка, например кот, глушила уведомления на минуту)
        // рамку взрослого помним 6 с и с запасом 25%: нейросеть видит его не на каждой проверке (сидит, лежит, наклонился),
        // а между проверками его движение иначе засчитывается малышу
        Mode.SLEEP -> copy(suppressIfAdultSec = if (suppressIfAdultSec > 0) ADULT_SUPPRESS_SEC else 0.0,
            holdSec = maxOf(holdSec, 6.0), margin = maxOf(margin, 0.25f))
        Mode.SAFE -> copy(zones = danger, activeSec = safeActiveSec, windowSec = safeWindowSec,
            cooldownSec = safeCooldownSec, detectIntervalSec = minOf(detectIntervalSec, safeDetectIntervalSec),
            suppressIfAdultSec = safeSuppressIfAdultSec,
            // нейросеть находит взрослого не на каждом кадре: его рамку помним дольше и с запасом,
            // иначе движение взрослого у окна между обнаружениями засчитывается как малыш
            holdSec = maxOf(holdSec, 6.0), margin = maxOf(margin, 0.25f))
    }

    companion object {
        /** Сколько секунд после последней находки взрослого малыш считается под присмотром (режим «Сон»). */
        const val ADULT_SUPPRESS_SEC = 10.0
        fun poly(vararg xy: Float): Polygon = xy.toList().chunked(2).map { Pt(it[0], it[1]) }

        val DEFAULT_ZONES = listOf(
            poly(0.113f, 0.575f, 0.278f, 0.444f, 0.648f, 0.522f, 0.805f, 0.556f, 0.856f, 0.894f, 0.469f, 0.792f, 0.234f, 0.681f), // коврик
            poly(0.0f, 0.347f, 0.109f, 0.319f, 0.117f, 0.444f, 0.102f, 0.542f, 0.0f, 0.556f),                                     // люлька
        )
        val DEFAULT_IGNORE = listOf(poly(0.0f, 0.0f, 0.37f, 0.0f, 0.37f, 0.055f, 0.0f, 0.055f)) // метка времени Tapo

        /** Процентное кодирование для userinfo в URL (пароль может содержать @ : / и т.п.). */
        fun pctEncode(s: String): String {
            val sb = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                if (ch.isLetterOrDigit() && c < 128 || ch in "-._~") sb.append(ch)
                else sb.append('%').append("%02X".format(c))
            }
            return sb.toString()
        }
    }
}
