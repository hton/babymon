package app.babymon.tv.core

/** «Проснулся»: суммарное время движения малыша в скользящем окне. Порт babymon/activity.py. */
class ActivityTracker(
    val windowSec: Double = 30.0,
    val activeSec: Double = 8.0,
    val pixelRatio: Float = 0.002f,
    private val maxGap: Double = 1.0,
) {
    private val ts = ArrayDeque<Double>()
    private val act = ArrayDeque<Double>()
    private var sum = 0.0
    private var lastTs: Double? = null

    fun isMoving(ratio: Float) = ratio >= pixelRatio

    fun update(t: Double, ratio: Float): Boolean {
        val dt = lastTs?.let { (t - it).coerceIn(0.0, maxGap) } ?: 0.0
        lastTs = t
        val a = if (isMoving(ratio)) dt else 0.0
        ts.addLast(t); act.addLast(a); sum += a
        while (ts.isNotEmpty() && ts.first() < t - windowSec) {
            ts.removeFirst(); sum -= act.removeFirst()
        }
        return awake
    }

    val activeSeconds get() = maxOf(0.0, sum)
    val awake get() = activeSeconds >= activeSec

    fun reset() { ts.clear(); act.clear(); sum = 0.0 }

    /** Не считать движение с момента since: оно оказалось движением взрослого (нейросеть нашла его с опозданием). */
    fun forget(since: Double) {
        val i = ts.indexOfFirst { it > since }   // кадр в момент since нёс движение до него
        if (i < 0) return
        for (k in i until act.size) { sum -= act[k]; act[k] = 0.0 }
    }
}

/** Что видела YOLO за окно; решение об уведомлении. Порт babymon/policy.py. */
class Evidence(private val windowSec: Double, private val adultKeepSec: Double = windowSec) {
    private val baby = ArrayDeque<Double>()
    private val adult = ArrayDeque<Double>()

    @Synchronized
    fun add(t: Double, babySeen: Boolean, adultSeen: Boolean) {
        if (babySeen) baby.addLast(t)
        if (adultSeen) adult.addLast(t)
        while (baby.isNotEmpty() && baby.first() < t - windowSec) baby.removeFirst()
        // взрослого помним столько, сколько нужно правилу «не уведомлять при взрослом» (оно длиннее окна активности)
        while (adult.isNotEmpty() && adult.first() < t - maxOf(windowSec, adultKeepSec)) adult.removeFirst()
    }

    @Synchronized
    fun clear() { baby.clear() }        // взрослый не «забывается» после решения: он всё ещё рядом

    /** Полный сброс (пропал поток с камеры). */
    @Synchronized
    fun clearAll() { baby.clear(); adult.clear() }

    /** Видели ли взрослого за последние sec секунд. */
    @Synchronized
    fun adultWithin(now: Double, sec: Double) = adult.any { it >= now - sec }

    @Synchronized
    fun decide(now: Double, suppressIfAdultSec: Double): Pair<Boolean, String> {
        if (suppressIfAdultSec > 0 && adult.any { it >= now - suppressIfAdultSec }) return false to "в комнате взрослый"
        if (baby.isNotEmpty()) return true to "малыш двигается (виден на камере)"
        return true to "движение малыша (взрослые и кошки исключены)"
    }
}
