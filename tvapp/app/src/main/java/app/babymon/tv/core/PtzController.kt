package app.babymon.tv.core

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Поворотная камера: у каждой комнаты и режима своё положение (сохраняется вместе с зонами, с эталонным видом).
 * Камеру возвращаем в него: при смене режима/комнаты, после перезагрузки камеры, когда её повернули в Tapo
 * и оставили (2 мин без движения). Встала, а вид не тот (камеру переставили или перенесли в другую комнату) —
 * быстрый обзор по кругу: сравниваем кадры на ходу с эталонами ВСЕХ комнат, на лучшем совпадении останавливаемся
 * и доворачиваем по сдвигу картинки. Координаты поворота — только первая попытка: после переноса камеры
 * (основание стоит иначе) те же числа дают другой вид, поэтому комнату и положение ищем по картинке.
 * На время поворота анализ на паузе, кадры берём чаще (сравнение лёгкое, без нейросети).
 */
class PtzController(private val host: Host, threads: java.util.concurrent.ThreadFactory = java.util.concurrent.Executors.defaultThreadFactory()) {
    interface Host {
        fun cfg(): Config
        fun target(): CamView?
        /** room — комната, чей вид нашёлся обзором, если не текущая (камеру перенесли туда); null — текущая. */
        fun onAligned(found: CamView?, moved: Boolean, searched: Boolean, room: String? = null)
        /** Сохранённые положения других комнат для нынешнего режима — их виды тоже ищем при обзоре. */
        fun otherRooms(): List<Pair<String, CamView>> = emptyList()
        fun setFastFrames(fast: Boolean)
        fun info(msg: String)
        fun roomMatches(): Boolean
        /** Добавить вариант эталона вида для нынешнего света (свет или обстановка другие, камера на месте). */
        fun learnRef(colorful: Boolean, thumb: ByteArray)
        /** В кадре sec секунд не было взрослых и животных (по нейросети; она выключена — true). */
        fun viewQuiet(sec: Double): Boolean = true
        /** Уменьшенный вид с камеры сейчас и цветной ли он (день) — для эталона. */
        fun currentThumb(): Pair<ByteArray, Boolean>?
        /** Выполнить в главном потоке приложения (через delayMs). */
        fun runOnMain(delayMs: Long = 0, r: () -> Unit)
        /** Это устройство само поворачивает камеру (из видеонянь в сети — главное), см. [PtzLeader]. */
        fun ptzLeader(): Boolean = PtzLeader.isLeader(cfg().cameraHost)
        /** Сколько ещё после запуска слушаем, кто в сети главный (до этого сами не поворачиваем). */
        fun ptzStartupLeftMs(): Long = PtzLeader.startupLeftMs()
        /** Камера включила / выключила режим Privacy (объектив закрыт, вместо видео — чёрный кадр с надписью). */
        fun onPrivacy(on: Boolean) {}
        /** Особые точки кадров (XFeat); null — модели нет: тогда по-старому, по уменьшенным картинкам. */
        fun xfeat(): XFeat? = null
        /** Карта места камеры в комнате (null — не снята). */
        fun placeMap(room: String): PlaceMap? = null
        /** Карты всех комнат (комната → карта). */
        fun placeMaps(): Map<String, PlaceMap> = emptyMap()
        fun savePlaceMap(map: PlaceMap) {}
        /** Нынешний кадр серым 320×180 ([XFeat.gray]) и цветной ли он (день, лампа) — для сверки по карте. */
        fun currentGray(): Pair<ByteArray, Boolean>? = null
        /** «Камера стоит правильно»: этот вид (свежий кадр) — эталон положения нынешних комнаты и режима, координаты — эти. */
        fun rememberRef(colorful: Boolean, thumb: ByteArray, x: Float, y: Float): String = ""

    }

    /** Было ли устройство главным в прошлый раз — чтобы сообщить о смене один раз. */
    @Volatile private var wasLeader: Boolean? = null
    private fun leader(): Boolean {
        if (host.ptzStartupLeftMs() > 0) return false      // ещё слушаем маяки — решать рано
        val l = host.ptzLeader()
        if (wasLeader != l) {
            wasLeader = l
            Logger.i(TAG, if (l) "камеру поворачивает это устройство" else "камеру поворачивает другая видеоняня в сети — здесь только по кнопке")
        }
        return l
    }

    private val exec = Executors.newSingleThreadExecutor(threads)
    @Volatile var available: Boolean? = null; private set
    /** Последнее известное положение. */
    @Volatile var pos: Pair<Float, Float>? = null; private set
    /** Камера поворачивается по нашей команде — анализ на паузе. */
    @Volatile var busy = false; private set
    /** Кадр во время поворота: когда пришёл, уменьшенный вид, цветной ли (день) или ИК (ночь), серый 320×180 для XFeat. */
    private class Fr(val t: Long, val thumb: ByteArray, val colorful: Boolean, val gray: ByteArray)
    private val frame = AtomicReference<Fr?>(null)

    private var lastSeen: Pair<Float, Float>? = null
    private var lastChangeAt = 0L
    private var lastSearchAt = -1_000_000L
    private var lastKey: String? = null
    /** Пока открыт редактор зон (камеру настраивают стрелками) — не возвращаем. */
    @Volatile var holdUntil = 0L

    fun hold(on: Boolean) { holdUntil = if (on) Long.MAX_VALUE else monoMs() }

    private fun onvif(c: Config) = Onvif(c.cameraHost, c.cameraUser, c.cameraPass)

    /** Кадр с камеры (только пока busy): уменьшенный вид для сравнения. */
    fun onFrame(rgba: ByteArray, w: Int, h: Int) {
        frame.set(Fr(monoMs(), ViewAlign.thumb(rgba, w, h), ViewAlign.colorful(rgba), XFeat.gray(rgba, w, h)))
    }

    /**
     * Опрос (раз в 2 с из службы). Координаты камеры — только признак движения (изменились / перестали меняться):
     * их числа после перезагрузки Tapo могут означать другое место. На месте ли камера — по картинке: раз в
     * [CHECK_MS] и только при включённом наблюдении нынешний кадр сверяется с эталоном вида.
     */
    fun tick() = exec.execute {
        val c = host.cfg()
        if (c.cameraUser.isEmpty()) return@execute
        // режим Privacy: объектив закрыт — камеру не поворачиваем и карту не трогаем (два опроса подряд — не мигание ИК)
        val pv = host.currentGray()?.first?.let { isPrivacy(it) } == true
        privacyHits = if (pv) privacyHits + 1 else 0
        val on = if (privacy) pv else privacyHits >= 2
        if (on != privacy) {
            privacy = on
            Logger.i(TAG, if (on) "камера в режиме Privacy — не поворачиваю" else "режим Privacy выключен")
            if (!on) { lastCheckAt = -1_000_000L; lastFix = null; away = null; chainQ = null }
            host.onPrivacy(on)
        }
        if (privacy) { place = "Privacy — камера закрыта"; return@execute }
        val p = read(c) ?: return@execute
        val now = monoMs()
        val bm = byMap(c)
        lights = bm?.second?.let { m ->
            val g = m.targets[c.mode.name]
            fun has(l: Boolean) = if (g != null) m.hasLight(l, g.x, g.y) else m.keys.any { it.colorful == l }
            has(true) to has(false)
        }
        if (bm == null || !c.monitorOn) place = ""
        if (bm != null) {
            // по карте: решает только картинка (координаты — лишь для команды поворота и сохранения зон)
            if (!c.monitorOn || now - lastCheckAt < CHECK_MS) return@execute
            val t = host.target() ?: return@execute
            if (!leader()) { place = ""; return@execute }
            lastCheckAt = now
            check(c, t, p, now)
            return@execute
        }
        if (lastSeen == null || !ViewAlign.near(p.first, lastSeen!!.first, 0.003f) || !ViewAlign.near(p.second, lastSeen!!.second, 0.003f)) {
            lastSeen = p; lastChangeAt = now; return@execute       // камера ещё поворачивается — дождёмся остановки
        }
        if (!c.monitorOn || now - lastCheckAt < CHECK_MS) return@execute
        val t = host.target() ?: return@execute
        if (!leader()) return@execute              // поворачивает и запоминает вид другая видеоняня
        lastCheckAt = now
        check(c, t, p, now)
    }

    /** Последняя сверка картинки. */
    private var lastCheckAt = -1_000_000L
    /** Где стояла камера, когда вид последний раз совпал с эталоном (сброс — перерыв связи: ноль мог сместиться). */
    @Volatile private var goodPos: Pair<Float, Float>? = null
    /**
     * Возврат не удался (вид не нашёлся): где камера осталась. Отсюда сама больше не ищет, пока её не повернут,
     * не выберут комнату или не нажмут «Камера стоит правильно» — иначе крутилась бы снова и снова.
     */
    @Volatile private var lost: Pair<Float, Float>? = null
    private fun same(a: Pair<Float, Float>?, b: Pair<Float, Float>) = a != null && abs(a.first - b.first) < 0.005f && abs(a.second - b.second) < 0.005f

    /** Сверка нынешнего кадра с эталоном вида: на месте — ничего; камеру повернули — вернуть по картинке. */
    private fun check(c: Config, t: CamView, p: Pair<Float, Float>, now: Long) {
        byMap(c)?.let { (xf, map) -> checkByMap(c, t, now, xf, map); return }
        val (thumb, colorful) = host.currentThumb() ?: return
        val refs = t.refs(colorful)
        if (refs.isEmpty()) { maybeLearn(t, thumb, colorful, now); return }     // эталона для этого света нет
        // по одному эталону, до первого совпадения (сверка на приставке — около 0,1 с на эталон)
        fun inPlace(m: ViewAlign.Match) = m.good && abs(m.panFix) < 0.01f && abs(m.tiltFixAt(p.second)) < 0.03f
        var m = ViewAlign.match(refs[0], thumb, upper = true)
        for (r in refs.drop(1)) { if (inPlace(m)) break; ViewAlign.match(r, thumb, upper = true).let { if (inPlace(it) || it.score > m.score) m = it } }
        if (inPlace(m)) {
            goodPos = p; lost = null
            staleRef = m.upper
            maybeLearn(t, thumb, colorful, now)
            return
        }
        if (same(goodPos, p)) {
            // камера не двигалась с тех пор, как вид совпадал: свет, обстановка или кто-то в кадре — не крутим;
            // вид запомним как вариант, когда в кадре никого не будет
            pendingLearn = true
            maybeLearn(t, thumb, colorful, now)
            return
        }
        // камеру повернули (или вид с запуска ни разу не совпал): вернуть, когда постоит (люди в кадре не мешают)
        if (!c.ptzAuto || now < holdUntil) return
        if (now - lastChangeAt < (c.ptzReturnSec * 1000).toLong()) return
        if (same(lost, p)) return
        Logger.i(TAG, "вид не совпадает с эталоном (совпадение %.2f, поправка %.3f / %.3f)".format(m.score, m.panFix, m.tiltFixAt(p.second)))
        Logger.i(TAG, "итог: " + align(c, t, "вид не совпадает — камеру повернули"))
    }

    /** Карта комнаты и сеть для неё есть — положение решает только картинка. */
    private fun byMap(c: Config): Pair<XFeat, PlaceMap>? {
        val map = host.placeMap(c.roomName) ?: return null
        val xf = host.xfeat() ?: return null
        return xf to map
    }

    /**
     * Сверка по карте комнаты (особые точки XFeat; на приставке около 0,4 с раз в [CHECK_MS]) — только по картинке:
     * - узнала нужное место — ничего;
     * - узнала другое место на двух сверках подряд (стоит там не меньше «Возвращать камеру через») — вернуть,
     *   кто бы ни был в кадре и как бы её ни повернули (рукой координаты камеры не меняются);
     * - не узнала — не крутим (другой свет или кадр закрыт).
     * Карта пополняется видом при новом свете по «цепочке»: камера была на месте, и с тех пор картинка не сдвигалась
     * (переключение подсветки — между двумя сверками); в кадре никого — вид у цели записывается.
     */
    private fun checkByMap(c: Config, t: CamView, now: Long, xf: XFeat, map: PlaceMap) {
        val (gray, colorful) = host.currentGray() ?: return
        val q = xf.extract(gray)
        if (colorful) irSince = -1L else if (irSince < 0) irSince = now
        val mode = c.mode.name
        val tg = map.targets[mode]
        val goal = tg?.takeIf { it.stamp == stamp(t) }?.let { it.x to it.y }
        // около цели или прежнего места (несколько кадров карты); не узнала — по всей карте, не чаще раза в минуту
        var fix = (goal ?: lastFix)?.let { map.locate(xf, q, it) }?.takeIf { it.sure }
        if (fix == null && (goal == null && lastFix == null || now - lastFullAt >= 60_000L)) {
            lastFullAt = now
            fix = map.locate(xf, q)?.takeIf { it.sure }
        }
        lastFix = fix?.let { it.x to it.y }
        if (goal == null) {
            // положение режима сохранили заново (зоны, кнопка) или подтвердили эталоном — цель там, где камера сейчас;
            // записываем, только если у этого места есть кадры карты этого света (иначе наклон по картинке неточен)
            if (fix != null && (tg != null || pin == mode)) {
                if (map.hasLight(colorful, fix.x, fix.y)) {
                    pin = null; waitPin = false
                    host.savePlaceMap(map.withTarget(mode, PlaceMap.Target(fix.x, fix.y, stamp(t))))
                    host.info("Карта: положение режима «${c.mode.title}» записано по картинке")
                    Logger.i(TAG, "карта: положение режима «$mode» — (%.3f, %.2f)".format(fix.x, fix.y))
                    away = null; chainStart(q, colorful, now)
                } else {
                    if (!waitPin) host.info("Карта: положение режима «${c.mode.title}» сохранено — в карту запишу, когда будет ${if (colorful) "ИК-подсветка" else "цветная картинка"} (для этого света видов у места нет)")
                    waitPin = true
                    place = "положение запишу в карту при ${if (colorful) "ИК" else "цветной картинке"}"
                }
            } else place = "положение режима не на карте"
            return
        }
        // свет, для которого у цели есть кадры карты; нет (ночь при дневной карте) — наклон по картинке неточен
        val sameLight = map.hasLight(colorful, goal.first, goal.second)
        if (fix != null) {
            val dx = abs(PlaceMap.dPan(fix.x, goal.first)); val dy = abs(fix.y - goal.second)
            // на месте — с запасом на шум оценки и люфт (у упора наклон по картинке гуляет на ±0,03); доводка при возврате точнее
            if (if (sameLight) dx < AWAY_X && dy < AWAY_Y else dx < AWAY_X_WEAK) {
                away = null; lostFix = null
                place = "на месте"
                if (sameLight) {
                    chainStart(q, colorful, now)
                    nightMap(c, map, colorful, goal, now)
                } else learnLight(c, map, xf, q, colorful, goal, now)
                return
            }
        } else {
            away = null
            place = if (!colorful && !sameLight) "вид не узнан — ночных видов на карте нет" else "вид не узнан — кадр закрыт или свет другой?"
            learnLight(c, map, xf, q, colorful, goal, now)          // цепочка «на месте» цела — «на месте»
            return
        }
        // в другом месте: вернуть, когда постоит там (две сверки подряд одно и то же место)
        chainQ = null
        val a = away
        if (a == null || abs(PlaceMap.dPan(a.first.first, fix.x)) > 0.02f || abs(a.first.second - fix.y) > 0.06f) {
            away = (fix.x to fix.y) to now; place = "повёрнута"; return
        }
        lostFix?.let { if (abs(PlaceMap.dPan(it.first, fix.x)) < 0.02f && abs(it.second - fix.y) < 0.06f) { place = "повёрнута — не смог вернуть, поверните камеру сами"; return } }
        if (!c.ptzAuto) { place = "повёрнута (автовозврат выключен)"; return }
        if (now < holdUntil) { place = "повёрнута"; return }
        val left = (c.ptzReturnSec * 1000).toLong() - (now - a.second)
        if (left > 0) { place = "повёрнута — верну через ${(left + 999) / 1000} с"; return }
        Logger.i(TAG, "по карте камера не на месте: смотрит (%.3f, %.2f), нужно (%.3f, %.2f)".format(fix.x, fix.y, goal.first, goal.second))
        lostFix = fix.x to fix.y        // не выйдет — отсюда больше не пробует (удачный возврат сбросит)
        place = "возвращаю…"
        Logger.i(TAG, "итог: " + align(c, t, "камеру повернули"))
    }

    /** Метка сохранённого положения режима: первые эталоны дня и ночи (сохранили зоны или нажали кнопку — другая). */
    private fun stamp(t: CamView): Int = (t.refs(true).firstOrNull()?.contentHashCode() ?: 0) * 31 + (t.refs(false).firstOrNull()?.contentHashCode() ?: 0)

    /** Камера в режиме Privacy (по картинке). */
    @Volatile var privacy = false; private set
    private var privacyHits = 0

    /** Где камера по картинке — для строки состояния («на месте», «повёрнута — верну через 12 с»…); пусто — не следим. */
    @Volatile var place = ""
    /** Карта комнаты: есть ли виды для цветной картинки и для ИК около положения режима; null — карты нет. */
    @Volatile var lights: Pair<Boolean, Boolean>? = null

    /** Где по карте камера была на прошлой сверке (null — не узнана). */
    @Volatile private var lastFix: Pair<Float, Float>? = null
    private var lastFullAt = -1_000_000L
    /** Камера в другом месте: где и с какой сверки. */
    private var away: Pair<Pair<Float, Float>, Long>? = null
    /** Возврат по карте не удался отсюда: сама больше не пробует, пока камеру не повернут или не нажмут кнопку. */
    @Volatile private var lostFix: Pair<Float, Float>? = null
    /** Режим, чьё положение подтверждено эталоном (старым способом) — следующая сверка запишет его в карту. */
    @Volatile private var pin: String? = null
    /** Возврат старым способом идёт для режима без положения на карте; совпадёт эталон — станет [pin]. */
    @Volatile private var pinCandidate: String? = null
    /** Положение режима ждёт света, для которого у места есть кадры (сообщение — один раз). */
    private var waitPin = false

    /**
     * Цепочка «камера на месте»: последний кадр, на котором она была на месте (или кадр после него, не сдвинутый),
     * его свет и когда. Обрывается, если картинка сдвинулась или камеру узнали в другом месте.
     */
    private var chainQ: Feats? = null
    private var chainLight = true
    private var chainAt = 0L
    private var lastLearnAt = -1_000_000L

    private fun chainStart(q: Feats, colorful: Boolean, now: Long) { chainQ = q; chainLight = colorful; chainAt = now }

    /** Продлить цепочку новым кадром: 0 — оборвана, 1 — цела, 2 — цела и картинка не сдвинулась (тот же свет). */
    private fun chainStep(xf: XFeat, q: Feats, colorful: Boolean, now: Long): Int {
        val cq = chainQ ?: return 0
        if (colorful != chainLight) {
            // свет переключился (подсветка, лампа): между двумя сверками — камера та же, если прошлая была в цепочке
            if (now - chainAt > CHECK_MS * 5 / 2) { chainQ = null; return 0 }
            chainStart(q, colorful, now)
            Logger.i(TAG, "карта: свет сменился (${if (colorful) "цветная картинка" else "ИК"}), камера на месте")
            return 1
        }
        val h = xf.match(q, listOf(cq))[0]
        if (h.n >= 25) {
            if (abs(h.ox) > 0.02f || abs(h.oy) > 0.04f) { chainQ = null; Logger.i(TAG, "карта: картинка сдвинулась — камеру трогали"); return 0 }
            chainStart(q, colorful, now)
            return if (h.n >= 40 && abs(h.ox) <= 0.01f && abs(h.oy) <= 0.02f) 2 else 1
        }
        // общих точек мало (кадр закрыт) — цепочка держится, но не дольше 10 мин
        if (now - chainAt > 10 * 60_000L) { chainQ = null; return 0 }
        return 1
    }

    /**
     * Вид при новом свете: у цели нет кадров карты этого света, цепочка «на месте» цела, две сверки подряд картинка
     * та же, в кадре нет людей и животных (нейросеть 15 с не видела) — записать кадр у цели. Не чаще раза в 2 мин.
     */
    private fun learnLight(c: Config, map: PlaceMap, xf: XFeat, q: Feats, colorful: Boolean, goal: Pair<Float, Float>, now: Long) {
        val st = chainStep(xf, q, colorful, now)
        if (st == 0) return
        place = "на месте"
        if (map.hasLight(colorful, goal.first, goal.second)) return
        if (st < 2 || now < holdUntil || now - lastLearnAt < 2 * 60_000L) return
        if (!host.viewQuiet(15.0)) { place = "на месте — вид для ${if (colorful) "дня" else "ночи"} запишу, когда в кадре никого"; return }
        lastLearnAt = now
        host.savePlaceMap(map.withLearned(PlaceMap.Key(goal.first, goal.second, colorful, learned = true, feats = q)))
        host.info("Карта: камера на месте, свет сменился — записал вид для ${if (colorful) "дня" else "ночи"}")
    }

    /** С какой сверки подряд горит ИК-подсветка (кадр без цвета); -1 — сейчас цветной. */
    private var irSince = -1L
    /** Последняя попытка ночной карты (комната → когда): неудача — снова не раньше чем через час. */
    private val nightTried = HashMap<String, Long>()

    /**
     * Ночная карта около положения режима — сама, один раз на комнату: камера на месте по ночному кадру у цели, а
     * ночного обхода ещё не было, дневные кадры есть; включено наблюдение (сверка идёт только тогда) и автоповорот;
     * ИК горит 2 мин; в кадре 15 с никого. Обход ±[MAP_STEP] по повороту и ±0,5 по наклону (до 9 кадров, около 40 с),
     * потом назад.
     */
    private fun nightMap(c: Config, map: PlaceMap, colorful: Boolean, goal: Pair<Float, Float>, now: Long) {
        if (colorful || !map.keys.any { it.colorful }) return
        if (map.keys.any { !it.colorful && !it.learned && abs(PlaceMap.dPan(it.x, goal.first)) <= 0.15f && abs(it.y - goal.second) <= 0.3f }) return
        nightTried[map.room]?.let { if (now - it < 60 * 60_000L) return }
        if (!c.ptzAuto || now < holdUntil || irSince < 0 || now - irSince < 2 * 60_000L) return
        if (!host.viewQuiet(15.0)) { place = "на месте — ночную карту сниму, когда в кадре никого"; return }
        nightTried[map.room] = now
        val xf = host.xfeat() ?: return
        val o = onvif(c)
        val t0 = monoMs()
        var start: Pair<Float, Float>? = null
        place = "снимаю ночную карту…"
        host.info("Карта: снимаю ночные виды около положения камеры (около 40 с)")
        try {
            busy = true; host.setFastFrames(true)
            val s = read(c) ?: throw IllegalStateException("камера не отвечает")
            start = s
            Logger.i(TAG, "ночная карта: обход около положения режима начат")
            val rows = listOf(s.second + 0.5f, s.second, s.second - 0.5f).map { it.coerceIn(-1f, 1f) }
                .fold(listOf<Float>()) { acc, y -> if (acc.any { abs(it - y) < 0.1f }) acc else acc + y }
            val cols = listOf(s.first - MAP_STEP, s.first, s.first + MAP_STEP).filter { it in -1f..1f }
            val keys = ArrayList<PlaceMap.Key>()
            for (y in rows) for (x in cols) {
                approach(o, x, y)
                val p = o.position() ?: (x to y)
                val f = videoStill(monoMs() + lagMs, 8000) ?: throw IllegalStateException("картинка не устоялась")
                if (f.colorful) throw IllegalStateException("включился свет")
                // место кадра на карте: цель плюс поворот от исходного положения (там камера на месте по картинке)
                var kx = goal.first + (p.first - s.first)
                if (kx > 1f) kx -= PlaceMap.TURN else if (kx < -1f) kx += PlaceMap.TURN
                keys += PlaceMap.Key(kx, goal.second + (p.second - s.second), false, learned = false, feats = xf.extract(f.gray))
            }
            approach(o, s.first, s.second)
            host.savePlaceMap(PlaceMap(map.room, map.keys + keys, map.calib, map.targets))
            Logger.i(TAG, "ночная карта: ${keys.size} кадров, ${sec(t0)}")
            host.info("Карта: ночные виды около положения камеры сняты (${keys.size} кадров, ${sec(t0)})")
        } catch (e: Exception) {
            Logger.w(TAG, "ночная карта: ${e.message}")
            host.info("Карта: ночные виды снять не получилось — ${e.message}; попробую через час")
            start?.let { s -> runCatching { approach(o, s.first, s.second) } }
        }
        busy = false; host.setFastFrames(false)
        place = "на месте"
        lastCheckAt = monoMs(); chainQ = null
    }

    /** Режим или комната сменились (или запуск): сразу в положение. Не поменялись — не трогаем. */
    fun onConfig(c: Config) {
        val key = c.roomName + "/" + c.mode.name
        if (key == lastKey) return
        lastKey = key
        // и когда камера уже по координатам на месте — сверяем вид (основание могли переставить)
        request("режим «${c.mode.title}», комната «${c.roomName}»", search = true)
    }

    /**
     * Поток с камеры прервался (перезагрузка камеры — после неё положение может быть другим, а ноль координат
     * Tapo — сместиться: те же числа, другой вид). Прежнее «вид совпадал здесь» больше не верно — следующая
     * сверка картинки решит заново.
     */
    fun onStreamGap() = exec.execute { goodPos = null; lastFix = null; away = null; chainQ = null; lastCheckAt = -1_000_000L }

    /** Вид не совпадает с комнатой, хотя положение то же — камеру переставили: ищем. */
    fun onViewShifted() = exec.execute {
        // с картой комнаты на месте ли камера решает сверка по карте — узнавание комнаты по уменьшенным картинкам не нужно
        if (byMap(host.cfg()) == null) request("вид не совпадает с комнатой", search = true, auto = true)
    }

    /** Обзор недавно не нашёл вид комнаты — пусть человек решает, где камера. Удачный обзор не мешает следующему. */
    fun searchedRecently() = monoMs() - lastSearchAt < 10 * 60_000L

    /** Поискать положение сейчас (кнопка). */
    fun alignNow(done: ((String) -> Unit)? = null) = exec.execute {
        val c = host.cfg(); val t = host.target()
        val r = when {
            c.cameraUser.isEmpty() -> "камера не настроена"
            privacy -> "включён режим Privacy — камера закрыта, поворачивать не буду"
            t == null -> "для режима «${c.mode.title}» положение ещё не сохранено: поверните камеру и сохраните зоны"
            read(c) == null -> "камера не отвечает на команды поворота"
            else -> { lastSearchAt = -1_000_000L; lost = null; lostFix = null; align(c, t, "по кнопке", force = true) }
        }
        done?.let { host.runOnMain { it(r) } }
    }

    private fun request(why: String, search: Boolean = false, auto: Boolean = false): Unit = exec.execute {
        val c = host.cfg()
        if (!c.ptzAuto || c.cameraUser.isEmpty()) return@execute
        if (privacy) { Logger.i(TAG, "$why — камера в режиме Privacy, не поворачиваю"); return@execute }
        // только запустились: сначала услышим, кто в сети главный, потом решим (поворот не теряем)
        val wait = host.ptzStartupLeftMs()
        if (wait > 0) { host.runOnMain(wait + 500) { request(why, search, auto) }; return@execute }
        if (!leader()) return@execute
        val t = host.target() ?: return@execute
        val p = read(c) ?: return@execute
        if (auto && same(lost, p)) return@execute       // уже искали отсюда и не нашли — ждём человека
        if (!auto) lostFix = null                        // режим или комната сменились — по карте пробуем снова
        align(c, t, why, force = search)
    }

    /** Поворот на шаг (кнопки в редакторе зон). dx>0 — вправо, dy>0 — вверх. */
    fun nudge(dx: Float, dy: Float, done: () -> Unit) = exec.execute {
        val c = host.cfg()
        runCatching {
            val o = onvif(c)
            val p = o.position() ?: return@runCatching
            // + по ONVIF у Tapo — картинка уезжает вправо, то есть камера смотрит левее
            pos = p
            // напрямую, без проезда за цель (точность доводки теперь даёт сверка по картинке) — вдвое быстрее
            val x = (p.first - dx).coerceIn(-1f, 1f); val y = (p.second + dy).coerceIn(-1f, 1f)
            o.moveTo(x, y); waitStill(o, x, y)
        }.onFailure { Logger.w(TAG, "поворот: ${it.message}") }
        host.runOnMain { done() }
    }

    /**
     * Эталона для нынешнего света нет (зоны сохраняли днём, а сейчас ночь — или наоборот): камера стоит на месте
     * ≥ 15 с и комната узнаётся по картинке — запоминаем этот вид.
     */
    private fun maybeLearn(t: CamView, thumb: ByteArray, colorful: Boolean, now: Long) {
        if (now - lastChangeAt < 15_000 || now < holdUntil) return
        val prev = prevThumb; prevThumb = thumb
        val refs = t.refs(colorful)
        // запоминаем: эталона для этого света нет (и комната узнаётся), совпал только верх кадра (перестелили
        // постель) или ни один эталон не совпал, хотя камера не двигалась с тех пор, как вид совпадал (другой свет)
        if (refs.isEmpty()) { if (!host.roomMatches() && !pendingLearn) return }
        else if (!staleRef && !pendingLearn) return
        // в кадре никого: нейросеть 15 с не видела взрослых и животных, и две сверки подряд вид тот же
        if (!host.viewQuiet(15.0) || prev == null || ViewAlign.same(prev, thumb) < STILL_SAME) return
        val best = refs.map { ViewAlign.match(it, thumb, upper = true) }.maxByOrNull { it.score }
        if (best != null && best.good) {
            if (!best.upper) { staleRef = false; pendingLearn = false; return }        // уже совпадает целиком
            if (abs(best.panFix) > 0.01f || abs(best.tiltFix) > 0.03f) return          // верх сдвинут — не то место
        }
        staleRef = false; pendingLearn = false
        host.learnRef(colorful, thumb)
        host.info(if (refs.isEmpty()) "Запомнил вид комнаты для ${if (colorful) "дня" else "ночи"}"
            else "Свет или обстановка в комнате другие, камера на месте — запомнил ещё один вариант её вида")
    }

    /** Карта подтвердила, что камера на месте, но ни один эталон не совпал: запомнить нынешний вид, когда в кадре станет пусто. */
    @Volatile private var pendingLearn = false
    /** Когда обзор не нашёл вид, а камера стояла в своих координатах: повторный обзор по кнопке не раньше 10 мин. */
    private var failedAtTargetAt = -1_000_000L

    /** Последняя сверка совпала только верхней половиной — эталон устарел, обновим, когда всё стихнет. */
    @Volatile private var staleRef = false
    private var prevThumb: ByteArray? = null

    private fun read(c: Config): Pair<Float, Float>? {
        val p = runCatching { onvif(c).position() }.onFailure { Logger.w(TAG, "положение: ${it.message}") }.getOrNull()
        available = p != null
        if (p != null) pos = p
        return p
    }

    private fun atTarget(p: Pair<Float, Float>, t: CamView) = ViewAlign.near(p.first, t.x, 0.01f) && ViewAlign.near(p.second, t.y, 0.01f)

    /** Повернуть в положение t, проверить вид, при необходимости найти. Возвращает итог для человека. */
    private fun align(c: Config, t: CamView, why: String, force: Boolean = false): String {
        val o = onvif(c)
        var start = read(c) ?: return "камера не отвечает"
        Logger.i(TAG, "возврат камеры в вид комнаты: $why")
        // камера стояла там, где вид совпадал (ноль координат с тех пор не менялся): не совпало — свет другой
        val stayed = same(goodPos, start)
        busy = true; host.setFastFrames(true)
        val t0 = monoMs()
        // свежий кадр до поворота: по нему узнаем, когда видео покажет поворот
        // видео могло быть выключено (наблюдение выключено, приложение не на экране) — подключение занимает секунды
        while (monoMs() - t0 < 10_000 && (frame.get()?.t ?: 0L) < t0) Thread.sleep(50)
        if ((frame.get()?.t ?: 0L) < t0) frame.set(null)
        byMap(c)?.let { (xf, pmap) ->
            val tg = pmap.targets[c.mode.name]?.takeIf { it.stamp == stamp(t) }
            if (tg != null) return alignByPlace(o, c, t, xf, pmap, tg.x to tg.y, t0)
            // положения режима на карте ещё нет: старым способом (координаты — первая прикидка, решает эталон);
            // совпало — следующая сверка запишет его в карту по картинке
            pinCandidate = c.mode.name
        }
        try {
            // 1) по картинке, не трогая координаты: вид виден отсюда (камеру сдвинули немного) — доворачиваем
            val light0 = frame.get()?.colorful ?: true
            val refs0 = t.refs(light0)
            if (refs0.isNotEmpty()) {
                before = null; bigMove = false; cmdAt = monoMs()
                runCatching { refine(o, refs0, start.first, start.second, t) }.getOrNull()?.let {
                    val moved = abs(it.x - start.first) > 0.002f || abs(it.y - start.second) > 0.002f
                    finish(it, moved, false)
                    return if (moved) "камера в положении режима — довернул по картинке (${sec(t0)})" else "камера на месте"
                }
            }
            // 2) карты комнаты нет: сохранённые координаты: сохранённые координаты — только первая прикидка, куда смотреть; решает картинка
            var moved = !atTarget(start, t)
            if (moved) goTo(o, t.x, t.y) else { before = null; bigMove = false; cmdAt = monoMs() }
            // эталон для нынешнего света; его нет — встаём по координатам (вид запомним, когда комната узнается)
            val colorful = frame.get()?.colorful ?: true
            val refs = t.refs(colorful)
            // эталоны других комнат для нынешнего света: камеру могли перенести в одну из них
            val others = host.otherRooms().flatMap { (room, v) -> v.refs(colorful).map { Candidate(room, it, v) } }
            if (refs.isEmpty() && others.isEmpty()) { finish(null, moved, false); return "камера повёрнута (эталона для ${if (colorful) "дня" else "ночи"} пока нет)" }
            if (refs.isNotEmpty() && moved) refine(o, refs, t.x, t.y, t)?.let {
                finish(it, true, false); return "камера в положении режима (${sec(t0)})"
            }
            // вид не тот: обзор (не чаще раза в 10 мин, если не по кнопке)
            if (!force && monoMs() - lastSearchAt < 10 * 60_000L) {
                finish(null, moved, false); return "вид не совпадает с сохранённым"
            }
            // камера уже стояла в своих координатах и недавно обзор ничего не нашёл — не крутим снова
            if (stayed && monoMs() - failedAtTargetAt < 10 * 60_000L) {
                finish(null, moved, false)
                return LIGHT_CHANGED
            }
            val found = search(o, refs.map { Candidate(null, it, t) } + others, t.y)
            if (found != null) {
                lastSearchAt = -1_000_000L
                finish(found.second, true, true, found.first)
                return if (found.first == null) "нашёл вид комнаты за ${sec(t0)} и повернул камеру"
                else "камера в комнате «${found.first}» — нашёл её вид за ${sec(t0)}"
            }
            lastSearchAt = monoMs()      // не нашёл: следующий автоматический обзор не раньше чем через 10 мин
            o.moveTo(start.first, start.second); waitStill(o, start.first, start.second)
            moved = true
            if (stayed) {
                // стояла там, где вид совпадал: другой свет или обстановка — или координаты камеры сместились (после
                // перезагрузки Tapo ноль бывает другим). По координатам вид НЕ запоминаем — решает человек (кнопка)
                failedAtTargetAt = monoMs()
                finish(null, moved, false)           // не «незнакомое место»: координаты свои
                return LIGHT_CHANGED.also { host.info("📷 ${it.replaceFirstChar { c -> c.uppercase() }}") }
            }
            finish(null, moved, true)
            return "вид комнаты не найден (обзор ${sec(t0)}) — камеру перенесли?"
        } catch (e: Unreliable) {
            Logger.w(TAG, "поворот: ${e.message}")
            runCatching { approach(o, t.x, t.y) }     // сверке не верим — встаём точно по координатам
            finish(null, true, false)
            return "видео с камеры запаздывает — положение не уточнено"
        } catch (e: Exception) {
            Logger.w(TAG, "поворот: ${e.message}")
            finish(null, false, false)
            return "камера не отвечает на команды поворота"
        }
    }

    /**
     * Возврат по карте комнаты: где камера сейчас — по картинке (сначала около прежнего места, потом по всей карте),
     * поворачиваем на разницу до цели от нынешнего положения — сдвиг нуля координат камеры не мешает. Не узнала,
     * где она, — сверка с картами других комнат (камеру перенесли), затем поворот на полкадра и снова (полный круг —
     * около 11 шагов). Не нашлась нигде — стоит и ждёт человека (без повторов по кругу).
     */
    private fun alignByPlace(o: Onvif, c: Config, t: CamView, xf: XFeat, map: PlaceMap, goal: Pair<Float, Float>, t0: Long): String {
        var moved = false
        try {
            var steps = 0
            var p0: Pair<Float, Float>? = null
            // не вышло — назад, откуда начали: в чужом месте камеру не оставляем
            fun back() = p0?.let { s -> if (moved) runCatching { approach(o, s.first, s.second) } }
            // вернулась туда, откуда начала: «камера повёрнута» не сообщаем, анализ не сбрасываем
            fun failed(@Suppress("UNUSED_PARAMETER") u: Any?, why: String): String {
                finish(null, false, false)
                place = "не смог вернуть — поверните камеру сами"
                host.info("📷 Не смог вернуть камеру: $why")
                return why
            }
            var prevDist = Float.MAX_VALUE
            before = null; bigMove = false; cmdAt = monoMs()
            repeat(16) {
                // сначала устоявшаяся картинка, потом положение: камеру могли ещё поворачивать (видео запаздывает)
                val fr = stillFrame()
                val p = stillPosition(o) ?: run { finish(null, moved, false); return "камера не отвечает" }
                if (p0 == null) p0 = p
                val q = xf.extract(fr.gray)
                val fix = lastFix?.let { map.locate(xf, q, it) }?.takeIf { it.sure } ?: map.locate(xf, q)?.takeIf { it.sure }
                lastFix = fix?.let { it.x to it.y }
                Logger.i(TAG, "карта: %s".format(fix?.let { "смотрит (%.3f, %.2f), нужно (%.3f, %.2f), точек %d, кадров %d".format(it.x, it.y, goal.first, goal.second, it.score, it.votes) } ?: "место не узнано"))
                if (fix == null) {
                    otherRoom(o, xf, q, p, c, t0)?.let { return it }
                    // вид не узнан — по кругу не ищем
                    return failed(back(), "по карте место не узнано — камера оставлена, где была")
                }
                // нет кадров карты этого света у цели (ночь при дневной карте) — наклон по картинке неточен, доводим поворот
                val sameLight = map.hasLight(fr.colorful, goal.first, goal.second)
                val dx = PlaceMap.dPan(goal.first, fix.x); val dy = if (sameLight) goal.second - fix.y else 0f
                if (abs(dx) < IN_X && abs(dy) < IN_Y) {
                    if (sameLight) chainStart(q, fr.colorful, monoMs())
                    away = null; lostFix = null; place = "на месте"
                    finish(t.copy(x = p.first, y = p.second), moved, false)
                    return if (moved) "камера в положении режима — по карте (${sec(t0)})" else "камера на месте"
                }
                // поворот должен приближать картинку к цели; нет (упор, люфт) или шагов много — стоп, без подёргиваний
                val dist = abs(dx) + abs(dy) / 4
                if (steps >= MAX_STEPS || dist > prevDist * 0.7f) {
                    return failed(back(), "по карте камера не доходит до положения режима (осталось %.3f / %.2f) — оставлена, где была".format(dx, dy))
                }
                prevDist = dist; steps++
                // к цели от нынешнего положения (команда камере — в её координатах); за краем хода — с другой стороны круга
                var gx = p.first + dx
                if (gx > 1f) gx -= PlaceMap.TURN else if (gx < -1f) gx += PlaceMap.TURN
                goTo(o, gx.coerceIn(-1f, 1f), (p.second + dy).coerceIn(-1f, 1f)); moved = true
            }
            return failed(back(), "по карте положение не найдено — камера оставлена, где была")
        } catch (e: Unreliable) {
            Logger.w(TAG, "карта: ${e.message}")
            finish(null, moved, false)
            return "видео с камеры запаздывает — положение не уточнено"
        } catch (e: Exception) {
            Logger.w(TAG, "карта: ${e.message}")
            finish(null, moved, false)
            return "камера не отвечает на команды поворота"
        }
    }

    /** Вид узнан на карте другой комнаты (камеру перенесли туда): повернуть в положение её режима (если оно на карте). */
    private fun otherRoom(o: Onvif, xf: XFeat, q: Feats, p: Pair<Float, Float>, c: Config, t0: Long): String? {
        for ((room, v) in host.otherRooms()) {
            val m = host.placeMaps()[room] ?: continue
            val f = m.locate(xf, q)?.takeIf { it.sure } ?: continue
            Logger.i(TAG, "карта: вид узнан на карте комнаты «$room»")
            lastFix = null; away = null; chainQ = null
            val g = m.targets[c.mode.name]?.takeIf { it.stamp == stamp(v) }
            if (g == null) {
                finish(v.copy(x = p.first, y = p.second), false, true, room)
                return "камера в комнате «$room» — узнал по карте (положение режима там по карте ещё не задано)"
            }
            var gx = p.first + PlaceMap.dPan(g.x, f.x)
            if (gx > 1f) gx -= PlaceMap.TURN else if (gx < -1f) gx += PlaceMap.TURN
            val gy = (p.second + g.y - f.y).coerceIn(-1f, 1f)
            goTo(o, gx.coerceIn(-1f, 1f), gy)
            finish(v.copy(x = gx.coerceIn(-1f, 1f), y = gy), true, true, room)
            return "камера в комнате «$room» — узнал по карте за ${sec(t0)}"
        }
        return null
    }

    /**
     * «Камера стоит правильно»: запомнить нынешний вид (свежий устоявшийся кадр) и снять карту места.
     * Обход — ряды [MAP_ROWS], в каждом слева направо через
     * [MAP_STEP] (всегда с одной стороны — люфт одинаков), в каждой точке устоявшийся кадр. Потом — назад.
     * Около 1,5–2 мин; анализ на это время на паузе.
     */
    fun buildMap(done: (String) -> Unit) = exec.execute {
        val c = host.cfg()
        val t0 = monoMs()
        var start: Pair<Float, Float>? = null
        var remembered = ""
        val o = onvif(c)
        val r = try {
            if (c.cameraUser.isEmpty()) throw IllegalStateException("камера не настроена")
            val start0 = read(c) ?: throw IllegalStateException("камера не отвечает на команды поворота")
            start = start0
            busy = true; host.setFastFrames(true)
            while (monoMs() - t0 < 10_000 && (frame.get()?.t ?: 0L) < t0) Thread.sleep(100)
            if ((frame.get()?.t ?: 0L) < t0) throw IllegalStateException("нет видео с камеры")
            // эталон — по свежему кадру (видео могло быть выключено: старый кадр не годится); свет карты — его же
            val here = videoStill(monoMs(), 8000) ?: throw IllegalStateException("картинка не устоялась")
            val colorful = here.colorful
            val xf = host.xfeat() ?: throw IllegalStateException("нет модели для карты")
            remembered = host.rememberRef(colorful, here.thumb, start0.first, start0.second)
            goodPos = start0; lost = null
            Logger.i(TAG, "карта: обход начат")
            val keys = ArrayList<PlaceMap.Key>()
            for (y in MAP_ROWS) {
                o.moveTo(-1f, y); waitStill(o, -1f, y)
                var i = 0
                while (true) {
                    val x = (-1f + i++ * MAP_STEP).takeIf { it <= 1.0001f } ?: break
                    o.moveTo(x, y); waitStill(o, x, y)
                    val p = o.position() ?: (x to y)
                    // кадр, снятый после остановки (видео запаздывает), и устоявшийся
                    val f = videoStill(monoMs() + lagMs, 8000) ?: throw IllegalStateException("картинка не устоялась")
                    val q = xf.extract(f.gray)
                    keys += PlaceMap.Key(p.first, p.second, f.colorful, learned = false, feats = q)
                }
            }
            val calib = PlaceMap.calibrate(xf, keys, MAP_STEP)
            // координаты обхода и есть координаты карты: положение режима — где камера стояла (вид — только что запомненный)
            val st = host.target()?.let { stamp(it) } ?: 0
            val map = PlaceMap(c.roomName, keys, calib, mapOf(c.mode.name to PlaceMap.Target(start0.first, start0.second, st)))
            host.savePlaceMap(map)
            lastFix = start0; away = null; lostFix = null; chainQ = null; place = "на месте"
            host.info("Карта комнаты «${c.roomName}» для ${if (colorful) "дня" else "ночи"} снята: ${keys.size} кадров за ${sec(t0)}")
            Logger.i(TAG, "карта: ${keys.size} кадров, ${if (colorful) "день" else "ночь"}, ширина кадра %.3f, наклон %s, ${sec(t0)}".format(
                calib.panPerWidth, calib.rowY.indices.joinToString { "%.2f→%.2f".format(calib.rowY[it], calib.rowF[it]) }))
            "$remembered. Карта комнаты для ${if (colorful) "дня" else "ночи"} снята за ${sec(t0)}"
        } catch (e: Exception) {
            Logger.w(TAG, "карта: ${e.message}")
            (if (remembered.isNotEmpty()) "$remembered, но к" else "К") + "арту снять не получилось: ${e.message}"
        }
        start?.let { s -> runCatching { approach(o, s.first, s.second) } }
        if (busy) finish(null, true, false)
        host.runOnMain { done(r.replaceFirstChar { it.uppercase() }) }
    }

    private fun finish(found: CamView?, moved: Boolean, searched: Boolean, room: String? = null) {
        busy = false; host.setFastFrames(false)
        // вид совпал (или карта подтвердила место): здесь камера на месте, пока её не повернут
        if (found != null && room == null) { goodPos = pos; pinCandidate?.let { pin = it } }
        pinCandidate = null
        lost = if (found != null) null else pos
        lastCheckAt = monoMs()
        host.onAligned(found, moved, searched, room)
    }

    /** Что ищем обзором: эталон вида комнаты (room == null — текущая) и её сохранённое положение. */
    private class Candidate(val room: String?, val ref: ByteArray, val view: CamView)

    private fun sec(t0: Long) = "${(monoMs() - t0 + 500) / 1000} с"

    /** Видео не показывает поворот / поправки не сходятся: доверять сверке нельзя (без обзора). */
    private class Unreliable(msg: String) : Exception(msg)

    /** Кадр до последней команды и когда она дана — чтобы узнать, что видео уже показывает новое положение. */
    private var before: ByteArray? = null
    private var cmdAt = 0L
    private var bigMove = false

    private fun goTo(o: Onvif, x: Float, y: Float) {
        val p = pos
        // перед поворотом картинка должна стоять — тогда её изменение точно наш поворот, а не старое движение в видео
        before = videoStill(monoMs() - 500, 6000)?.thumb; cmdAt = monoMs()
        bigMove = p == null || abs(p.first - x) >= 0.03f || abs(p.second - y) >= 0.08f
        approach(o, x, y)
    }

    /**
     * У механики люфт ≈ 0,016 (≈ 3°): при смене направления первые градусы картинка не двигается. Поэтому к цели
     * всегда подъезжаем с одной стороны (снизу по обеим осям): если цель «ниже» — сначала проезжаем за неё.
     */
    private fun approach(o: Onvif, x: Float, y: Float) {
        val p = pos
        if (p != null && (x < p.first - 0.002f || y < p.second - 0.002f)) {
            val bx = minOf(x, p.first) - BACKLASH; val by = minOf(y, p.second) - BACKLASH
            o.moveTo(bx, by); waitStill(o, bx.coerceAtLeast(-1f), by.coerceAtLeast(-1f))
        }
        o.moveTo(x, y); waitStill(o, x, y)
    }

    /** Положение, когда камера стоит (два опроса подряд одинаковы), не дольше 10 с. */
    private fun stillPosition(o: Onvif): Pair<Float, Float>? {
        val until = monoMs() + 10_000
        var prev = o.position() ?: return null
        while (monoMs() < until) {
            Thread.sleep(300)
            val p = o.position() ?: continue
            if (abs(p.first - prev.first) < 0.001f && abs(p.second - prev.second) < 0.001f) { pos = p; lastSeen = p; return p }
            prev = p
        }
        pos = prev; return prev
    }

    /** Ждём, пока камера доедет (или перестанет двигаться), не дольше 15 с. */
    private fun waitStill(o: Onvif, x: Float, y: Float) {
        val until = monoMs() + 15_000
        var prev: Pair<Float, Float>? = null
        while (monoMs() < until) {
            Thread.sleep(200)
            val p = o.position() ?: continue
            pos = p
            if (abs(p.first - x) < 0.004f && abs(p.second - y) < 0.004f) break
            if (prev != null && abs(p.first - prev.first) < 0.001f && abs(p.second - prev.second) < 0.001f) break
            prev = p
        }
        lastSeen = pos; lastChangeAt = monoMs()
    }

    /** Видео не меняется ≥ STILL_MS (кадры после since): картинка устоялась. */
    private fun videoStill(since: Long, timeoutMs: Long): Fr? {
        val until = monoMs() + timeoutMs
        var anchor: Fr? = null
        while (monoMs() < until) {
            val f = frame.get()
            if (f != null && f.t > since && f !== anchor) {
                when {
                    anchor == null -> anchor = f
                    ViewAlign.same(anchor.thumb, f.thumb) <= STABLE -> anchor = f
                    f.t - anchor.t >= STILL_MS -> return f
                }
            }
            Thread.sleep(50)
        }
        return null
    }

    /**
     * Кадр, который точно снят после остановки камеры. Видео идёт с задержкой (бывает и несколько секунд):
     * перед поворотом картинка стояла (goTo), значит, первое её изменение — наш поворот; ждём его,
     * потом — пока картинка снова простоит секунду.
     */
    private fun stillFrame(): Fr {
        val b = before
        var seen = monoMs()
        if (bigMove && b != null) {
            val until = cmdAt + 15_000
            var changedAt = 0L
            while (changedAt == 0L && monoMs() < until) {
                val f = frame.get()
                if (f != null && f.t > cmdAt && ViewAlign.same(b, f.thumb) < 0.9f) changedAt = f.t
                else Thread.sleep(50)
            }
            if (changedAt == 0L) throw Unreliable("видео не показывает поворот")
            lagMs = changedAt - cmdAt
            seen = changedAt
        } else Thread.sleep(minOf(lagMs, 4000L))
        return videoStill(seen, 15_000) ?: throw Unreliable("картинка не устоялась")
    }

    /** Задержка видео (замеряется по первому кадру, где виден поворот). */
    @Volatile private var lagMs = VIDEO_LAG_MS

    /**
     * Сверить вид и довернуть по сдвигу картинки (до 2 раз). null — вид не совпал.
     * loose — после обзора: остановились с промахом (задержка видео в этот момент бывает больше замеренной),
     * поэтому первому кадру хватает слабого совпадения, чтобы довернуть; засчитывается только хорошее.
     */
    private fun refine(o: Onvif, refs: List<ByteArray>, x0: Float, y0: Float, t0view: CamView, loose: Boolean = false): CamView? {
        var x = x0; var y = y0
        var prevFix = Float.MAX_VALUE
        repeat(3) { i ->
            val cur = stillFrame().thumb
            // верхняя половина — только у своего положения (вблизи цели), не при обзоре: меньше ложных совпадений
            val m = refs.map { ViewAlign.match(it, cur, upper = !loose) }.maxBy { it.score }
            if (m.upper) staleRef = true else if (m.good) staleRef = false
            val tiltFix = m.tiltFixAt(y)
            Logger.i(TAG, "сверка вида: совпадение ${"%.2f".format(m.score)}${if (m.upper) " (по верху кадра)" else ""}, поправка ${"%.3f".format(m.panFix)} / ${"%.3f".format(tiltFix)}, задержка видео $lagMs мс")
            val small = abs(m.panFix) < 0.008f && abs(tiltFix) < 0.02f
            if (m.good && small) return t0view.copy(x = x, y = y)
            if (!m.good && !(loose && i == 0 && m.score >= LOOSE && !small)) return null
            if (i == 2) throw Unreliable("поправка не сошлась за 3 шага")
            // после доворота поправка должна уменьшиться; нет — кадры не те (видео отстаёт), не крутим дальше
            val fix = abs(m.panFix) + abs(tiltFix) / 4
            if (fix > prevFix * 0.6f) throw Unreliable("поправка не уменьшается")
            prevFix = fix
            x = (x + m.panFix).coerceIn(-1f, 1f); y = (y + tiltFix).coerceIn(-1f, 1f)
            goTo(o, x, y)
        }
        return t0view.copy(x = x, y = y)
    }

    /**
     * Обзор: едем к ближнему краю, потом к дальнему, на наклоне эталона, и сравниваем каждый кадр с эталоном.
     * Где была камера в момент кадра — по опросу положения с поправкой на задержку видео (замеряем в начале
     * каждого прохода: когда картинка тронулась). После первого совпадения ещё несколько кадров ищем лучшее
     * (ближе к центру — точнее), по нему останавливаемся, доворачиваем и проверяем.
     */
    private fun search(o: Onvif, cands: List<Candidate>, y: Float): Pair<String?, CamView>? {
        val p0 = o.position() ?: return null
        val ends = if (p0.first >= 0) listOf(1f, -1f) else listOf(-1f, 1f)
        for (end in ends) {
            val track = ArrayList<Pair<Long, Float>>()
            val still = videoStill(monoMs() - 500, 4000)
            val legStart = monoMs()
            o.moveTo(end, y)
            var lag = -1L
            var lastFrameT = still?.t ?: 0L
            var best: Pair<Float, Float>? = null          // (совпадение, где смотрит эталон)
            var bestCand: Candidate? = null
            var bestAt = 0L
            var stopped = 0
            val until = legStart + 20_000
            while (monoMs() < until) {
                o.position()?.let { p ->
                    val now = monoMs()
                    if (track.isNotEmpty() && abs(p.first - track.last().second) < 0.001f) stopped++ else stopped = 0
                    track.add(now to p.first); pos = p
                }
                val f = frame.get()
                if (f != null && f.t > lastFrameT) {
                    lastFrameT = f.t
                    if (lag < 0) {
                        // задержка видео: первый кадр, где картинка тронулась
                        if (still == null || ViewAlign.same(still.thumb, f.thumb) < 0.9f) { lag = f.t - legStart; lagMs = lag }
                    }
                    if (lag >= 0) for (c in cands) {
                        val m = ViewAlign.match(c.ref, f.thumb, maxDx = 0.5f, maxDy = 0.35f)
                        if (m.good && (best == null || m.score > best.first)) {
                            best = m.score to (at(track, f.t - lag) + m.panFix)
                            bestTilt = (y + m.tiltFixAt(y)).coerceIn(-1f, 1f); bestAt = f.t; bestCand = c
                        }
                    }
                }
                // совпадение было и уже 1,5 с не улучшается — останавливаемся и встаём туда
                if (best != null && lastFrameT - bestAt > 1500) break
                if (stopped >= 3 && abs(track.last().second - end) < 0.01f && (lag < 0 || lastFrameT - legStart > lag + 1500)) break
                Thread.sleep(80)
            }
            val b = best ?: continue
            val c = bestCand!!
            o.stop()
            val x = b.second.coerceIn(-1f, 1f)
            Logger.i(TAG, "обзор: лучшее совпадение ${"%.2f".format(b.first)} → ${"%.3f".format(x)} (задержка видео $lag мс)" +
                (c.room?.let { ", вид комнаты «$it»" } ?: ""))
            goTo(o, x, bestTilt)
            runCatching { refine(o, listOf(c.ref), x, bestTilt, c.view, loose = true) }.getOrNull()?.let { return c.room to it }
        }
        return null
    }

    private var bestTilt = 0f

    /** Положение камеры в момент t (по опросу, линейно). */
    private fun at(track: List<Pair<Long, Float>>, t: Long): Float {
        if (t <= track.first().first) return track.first().second
        for (i in 1 until track.size) if (track[i].first >= t) {
            val (t0, x0) = track[i - 1]; val (t1, x1) = track[i]
            return x0 + (x1 - x0) * (t - t0).toFloat() / maxOf(1L, t1 - t0)
        }
        return track.last().second
    }

    fun shutdown() = exec.shutdownNow()

    companion object {
        const val TAG = "BabymonPtz"
        /** Опрос положения: повернули — вернём через 1–2 опроса после остановки (≤ 10 с). */
        const val POLL_MS = 2_000L
        /** Соседние кадры настолько похожи — картинка устоялась (шум сжатия, дыхание, мелкие движения — не помеха). */
        const val STABLE = 0.93f
        const val STILL_MS = 1000L
        const val BACKLASH = 0.03f      // люфт ≈ 0,016 — проезжаем за цель на 0,03
        const val VIDEO_LAG_MS = 600L
        /** После обзора: столько хватает, чтобы довернуть по сдвигу (засчитывается только ViewAlign.GOOD). */
        const val LOOSE = 0.25f
        const val LIGHT_CHANGED = "камера не двигалась, но вид не похож на запомненный (другой свет или обстановка). " +
            "Если камера смотрит правильно — «Комната» → «Камера стоит правильно»"
        /** Карта: ряды наклона и шаг поворота обхода (поворот на 0,25 — 0,6 ширины кадра, наклон на 0,5 — около 0,4 высоты). */
        val MAP_ROWS = listOf(0f, -0.5f, -1f)
        const val MAP_STEP = 0.25f
        /** По карте камера на месте, если отличается от цели меньше (≈ 2 % ширины и 3 % высоты кадра). */
        const val IN_X = 0.01f
        const val IN_Y = 0.03f
        /** Сверка: камеру повернули, только если отличие больше (≈ 5 % ширины, 7 % высоты кадра) — меньшее шум и люфт. */
        const val AWAY_X = 0.02f
        const val AWAY_Y = 0.08f
        /** То же, когда у цели нет кадров карты этого света (ночь при дневной карте): только поворот, с запасом. */
        const val AWAY_X_WEAK = 0.05f

        /**
         * Кадр режима Privacy: почти весь чёрный (только надпись посередине, даже строки даты нет). Ночная картинка с
         * ИК такой не бывает — на ней комната и дата сверху.
         */
        fun isPrivacy(gray: ByteArray): Boolean {
            var bright = 0
            for (b in gray) if ((b.toInt() and 0xff) > 24) bright++
            if (bright > gray.size / 33) return false
            // верхняя полоса (дата и время камеры) — тёмная
            for (i in 0 until XFeat.GW * 16) if ((gray[i].toInt() and 0xff) > 60) return false
            return true
        }
        /** Возврат по карте: не больше шагов доворота (каждый должен приближать к цели). */
        const val MAX_STEPS = 4
        /** Сверка картинки с эталоном (при включённом наблюдении). */
        const val CHECK_MS = 10_000L
        /** Две сверки подряд вид почти тот же — в кадре никто не двигается. */
        const val STILL_SAME = 0.9f
    }
}
