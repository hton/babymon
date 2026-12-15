package app.babymon.tv.core

import java.util.Base64
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * «Отпечаток» сцены: кадр 32×18 и его контуры, каждое нормировано (среднее 0, разброс 1) —
 * не зависит от общей яркости и контраста. Метка даты сверху и логотип внизу слева не учитываются.
 * Сходство 1 — та же картинка, ~0 — ничего общего. На кадрах камеры: та же точка ≈ 0.6–0.85
 * (с человеком у объектива ≈ 0.5), другая точка ≈ 0.13–0.15.
 */
object SceneFingerprint {
    const val W = 32
    const val H = 18
    private val MASK = BooleanArray(W * H) { i -> val x = i % W; val y = i / W; !(y < 2 || (y >= H - 3 && x < 7)) }
    val N = MASK.count { it }

    fun compute(gray: ByteArray, w: Int, h: Int): FloatArray {
        val sw = W * 2; val sh = H * 2
        val small = FloatArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            val x0 = x * w / sw; val x1 = maxOf(x0 + 1, (x + 1) * w / sw)
            val y0 = y * h / sh; val y1 = maxOf(y0 + 1, (y + 1) * h / sh)
            var s = 0; var n = 0
            for (yy in y0 until y1) for (xx in x0 until x1) { s += gray[yy * w + xx].toInt() and 0xff; n++ }
            small[y * sw + x] = s.toFloat() / n
        }
        val thumb = FloatArray(W * H); val grad = FloatArray(W * H)
        for (y in 0 until sh) for (x in 0 until sw) {
            fun p(xx: Int, yy: Int) = small[yy.coerceIn(0, sh - 1) * sw + xx.coerceIn(0, sw - 1)]
            // Собель 3×3
            val gx = (p(x + 1, y - 1) + 2 * p(x + 1, y) + p(x + 1, y + 1)) - (p(x - 1, y - 1) + 2 * p(x - 1, y) + p(x - 1, y + 1))
            val gy = (p(x - 1, y + 1) + 2 * p(x, y + 1) + p(x + 1, y + 1)) - (p(x - 1, y - 1) + 2 * p(x, y - 1) + p(x + 1, y - 1))
            val c = (y / 2) * W + x / 2
            thumb[c] += small[y * sw + x] / 4
            grad[c] += sqrt(gx * gx + gy * gy) / 4
        }
        for (i in grad.indices) grad[i] = ln(1 + grad[i])
        // убираем общий для всех комнат «светлый верх — тёмный пол», оставляем детали сцены
        return zNorm(highPass(thumb)) + zNorm(highPass(grad))
    }

    /** a минус его размытие 5×5 (края — повтор крайних клеток). */
    private fun highPass(a: FloatArray): FloatArray = FloatArray(a.size) { i ->
        val x = i % W; val y = i / W
        var s = 0f
        for (dy in -2..2) for (dx in -2..2) s += a[(y + dy).coerceIn(0, H - 1) * W + (x + dx).coerceIn(0, W - 1)]
        a[i] - s / 25f
    }

    private fun zNorm(a: FloatArray): FloatArray {
        val v = FloatArray(N); var k = 0
        for (i in a.indices) if (MASK[i]) v[k++] = a[i]
        val mean = v.average().toFloat()
        val sd = sqrt(v.fold(0.0) { s, x -> s + (x - mean) * (x - mean) } / N).toFloat() + 1e-6f
        for (i in v.indices) v[i] = (v[i] - mean) / sd
        return v
    }

    fun similarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != 2 * N || b.size != 2 * N) return 0f
        var s1 = 0.0; var s2 = 0.0
        for (i in 0 until N) s1 += a[i] * b[i]
        for (i in N until 2 * N) s2 += a[i] * b[i]
        return (0.5 * (s1 / N + s2 / N)).toFloat()
    }

    fun encode(f: FloatArray): String =
        Base64.getEncoder().encodeToString(ByteArray(f.size) { i -> Math.round((f[i].coerceIn(-4f, 4f) + 4f) / 8f * 255f).toByte() })

    fun decode(s: String): FloatArray? = runCatching {
        val b = Base64.getDecoder().decode(s)
        require(b.size == 2 * N)
        FloatArray(b.size) { i -> (b[i].toInt() and 0xff) / 255f * 8f - 4f }
    }.getOrNull()
}

/**
 * Узнаёт, в какой комнате стоит камера, по отпечаткам сцены, запомненным для каждой комнаты.
 * Проверка — раз в 30 с, сразу после резкой смены всего кадра (камеру перенесли, включили свет, ИК) и при запуске;
 * решение принимается, только если два спокойных кадра подряд (с интервалом ≥ 5 с) дают одинаковый вывод.
 * Перенос камеры всегда даёт резкую смену кадра. Если её не было, а вид постепенно изменился (сумерки) —
 * камеру не трогали: вид запоминается, сообщений нет. «Новое место»/«сдвинули» сообщаются один раз.
 * Смена цветного режима на ИК (или обратно) — это свет, а не перенос: комната остаётся, её ночной вид запоминается.
 */
class RoomRecognizer(var current: String, private val onEvent: (Event) -> Unit) {
    sealed class Event {
        data class Switch(val room: String, val score: Float) : Event()
        data class NewPlace(val bestScore: Float) : Event()
        data class Shifted(val room: String, val score: Float) : Event()
        class Learn(val room: String, val fp: FloatArray) : Event()
    }

    /** Отпечатки комнат: имя → до MAX_FP вариантов (день, вечер, ИК…). */
    var rooms: MutableMap<String, MutableList<FloatArray>> = mutableMapOf()
    var autoSwitch = true
    /**
     * При запуске: до holdUntil (или пока ready() не скажет «готово») комнату по картинке не решаем —
     * ждём первого обмена с другими устройствами: камеру могли перенести, а новая комната уже заведена там.
     */
    @Volatile var holdUntil = Double.NEGATIVE_INFINITY
    @Volatile var ready: () -> Boolean = { true }
    /** Последний спокойный кадр — для сохранения отпечатка, когда пользователь сохраняет зоны. */
    @Volatile var lastQuiet: FloatArray? = null; private set
    /** Когда снят lastQuiet (секунды, те же часы, что ts). */
    @Volatile var lastQuietTs = Double.NaN; private set
    /** Вид, известный до перезапуска наблюдения (смена настроек/зон), — пока не появится свежий. */
    fun seedView(fp: FloatArray?, ts: Double) { if (lastQuiet == null && fp != null) { lastQuiet = fp; lastQuietTs = ts } }
    /** Свежий вид с камеры (не старше maxAgeSec) или null. */
    fun freshView(now: Double, maxAgeSec: Double = 120.0): FloatArray? =
        lastQuiet?.takeIf { !lastQuietTs.isNaN() && now - lastQuietTs <= maxAgeSec }

    /** Перерыв в кадрах: камеру могли перенести — прежний вид больше не верен, проверяем комнату заново. */
    fun onStreamGap(ts: Double) { lastQuiet = null; lastQuietTs = Double.NaN; checkOnStart(ts) }

    private var pendingSince = Double.NaN     // ждём решения после смены кадра / запуска
    private var colorBefore: Boolean? = null
    private var lastColor: Boolean? = null
    private var candidate: String? = null
    private var candidateTs = 0.0
    private var lastFpTs = -1e9
    private var lastResetTs = -1e9
    private var lastLearnTs = -1e9
    private var learnAfter = Double.NaN
    private var lastCheckTs = -1e9
    private var movedPossible = false         // была резкая смена кадра (или запуск) после последней уверенной проверки
    private var lastNotified: String? = null  // чтобы не повторять «новое место» каждые 30 с

    /** Проверить комнату при запуске (не нужно, если пользователь только что выбрал её вручную). */
    fun checkOnStart(ts: Double) { pendingSince = ts; colorBefore = null; candidate = null; movedPossible = true }

    /**
     * quiet — в кадре почти нет движения; reset — детектор движения отметил резкую смену всего кадра;
     * colorful — цветной кадр (false — ИК/ночь, null — неизвестно).
     */
    fun onFrame(ts: Double, gray: ByteArray, w: Int, h: Int, quiet: Boolean, reset: Boolean, colorful: Boolean?) {
        if (reset) {
            pendingSince = ts; colorBefore = lastColor; candidate = null; lastResetTs = ts; movedPossible = true
        }
        if (!quiet || ts - lastFpTs < FP_EVERY_SEC) return
        lastFpTs = ts
        val fp = SceneFingerprint.compute(gray, w, h)
        lastQuiet = fp; lastQuietTs = ts
        if (colorful != null) lastColor = colorful

        val own = rooms[current]
        if (own.isNullOrEmpty() && pendingSince.isNaN()) { learn(ts, fp); return }   // у комнаты ещё нет отпечатка

        if (!pendingSince.isNaN()) {
            if (ts < holdUntil && !ready()) return
            if (ts - pendingSince < SETTLE_SEC) return
            if (ts - pendingSince > GIVE_UP_SEC) { pendingSince = Double.NaN; return }
            val d = decide(fp, colorful)
            if (d != candidate || ts - candidateTs < CONFIRM_SEC) {
                if (d != candidate) { candidate = d; candidateTs = ts }
                return
            }
            pendingSince = Double.NaN; candidate = null; lastCheckTs = ts
            act(d, ts, fp)
            return
        }
        if (!learnAfter.isNaN()) { if (ts >= learnAfter) { learnAfter = Double.NaN; learn(ts, fp) }; return }
        // плановая проверка раз в CHECK_EVERY_SEC: следующий спокойный кадр (≥ 5 с) её подтвердит
        if (ts - lastCheckTs >= CHECK_EVERY_SEC) {
            lastCheckTs = ts
            pendingSince = ts - SETTLE_SEC; colorBefore = lastColor
            candidate = decide(fp, colorful); candidateTs = ts
        }
    }

    fun score(room: String, fp: FloatArray): Float = rooms[room]?.maxOfOrNull { SceneFingerprint.similarity(it, fp) } ?: 0f

    private fun decide(fp: FloatArray, colorful: Boolean?): String {
        val cur = score(current, fp)
        val best = rooms.keys.filter { it != current }.maxByOrNull { score(it, fp) }
        val bestScore = best?.let { score(it, fp) } ?: 0f
        val colorFlip = colorBefore != null && colorful != null && colorBefore != colorful
        return when {
            best != null && bestScore >= SWITCH && bestScore > cur + MARGIN -> "switch:$best"
            rooms[current].isNullOrEmpty() -> "adopt"           // у комнаты ещё нет отпечатка — запоминаем
            cur >= STAY -> "stay"
            colorFlip -> "lighting"
            maxOf(cur, bestScore) < NEW_PLACE -> "new"
            else -> "shifted"
        }
    }

    private fun act(d: String, ts: Double, fp: FloatArray) {
        if (!movedPossible) {
            // резкой смены кадра и перерыва в кадрах не было.
            when {
                // уверенно другая известная комната (подтверждено двумя кадрами) — камеру всё-таки перенесли
                d.startsWith("switch:") -> movedPossible = true
                // та же комната, свет поменялся — подучиваемся (не чаще раза в 10 мин)
                d == "stay" -> { if (score(current, fp) < 0.8f && ts - lastLearnTs > 600) learn(ts, fp); return }
                // незнакомая картинка без признаков переноса (кто-то заслонил камеру, сумерки) — ничего не запоминаем
                else -> return
            }
        }
        if (d == "new" || d == "shifted") {
            if (d != lastNotified) {
                lastNotified = d
                if (d == "new") onEvent(Event.NewPlace(rooms.keys.maxOfOrNull { score(it, fp) } ?: 0f))
                else onEvent(Event.Shifted(current, score(current, fp)))
            }
            return      // проверяем дальше раз в 30 с: вдруг камеру вернут или переставят
        }
        movedPossible = false; lastNotified = null
        when {
            d.startsWith("switch:") -> {
                val room = d.removePrefix("switch:")
                val s = score(room, fp)
                if (autoSwitch) { current = room; onEvent(Event.Switch(room, s)) }
            }
            d == "adopt" -> learn(ts, fp)
            d == "stay" -> if (score(current, fp) < 0.8f) learn(ts, fp)   // свет поменялся — запомним и этот вид
            d == "lighting" -> learnAfter = ts + 30                         // ИК включился/выключился — запомним ночной вид
        }
    }

    private fun learn(ts: Double, fp: FloatArray) {
        lastLearnTs = ts
        val list = rooms.getOrPut(current) { mutableListOf() }
        if (list.size >= MAX_FP) list.removeAt(1)    // первый (сохранённый вместе с зонами) не трогаем
        list.add(fp)
        onEvent(Event.Learn(current, fp))
    }

    companion object {
        const val SWITCH = 0.45f
        const val STAY = 0.40f
        const val NEW_PLACE = 0.25f
        const val MARGIN = 0.15f
        const val MAX_FP = 8
        const val FP_EVERY_SEC = 4.0
        const val SETTLE_SEC = 6.0
        const val CONFIRM_SEC = 5.0
        const val GIVE_UP_SEC = 180.0
        const val CHECK_EVERY_SEC = 30.0
        /** Сколько при запуске ждать обмена с другими устройствами, прежде чем решать, где камера. */
        const val SYNC_WAIT_SEC = 15.0
    }
}
