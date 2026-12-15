package app.babymon.tv.core

/** Находка YOLO. box — x1,y1,x2,y2 в пикселях кадра анализа. */
data class Detection(val label: String, val conf: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float)

class SceneObjects(
    val adults: List<Detection> = emptyList(),
    val animals: List<Detection> = emptyList(),
    val babies: List<Detection> = emptyList(),   // маленький «человек» в зоне малыша — вероятно, сам малыш
)

/**
 * Раскладывает находки YOLO на взрослых, малышей и животных.
 *
 * По одному размеру рамки взрослого от малыша не отличить: полулежащий взрослый за малышом и ползущий
 * ближе к камере малыш бывают одной высоты, а сама высота зависит от расстояния до камеры. Поэтому:
 *  1. стоящий (выше STANDING кадра) — взрослый;
 *  2. двое рядом (рамки касаются) и один заметно крупнее (площадь в PAIR_RATIO раз) — крупный взрослый,
 *     меньший — малыш (если он невысокий; в «Сне» — ещё и в зоне малыша);
 *  3. один: там же, где недавно (MEMORY_SEC) был малыш, и невысокий — малыш (малыш на месте, взрослый
 *     рядом нейросетью не найден);
 *  4. иначе: выше adultMinHeight — взрослый. Ниже: в «Безопасной зоне» (babyAnywhere: малыш бодрствует,
 *     зоны — опасные, не его) — малыш, лучше лишняя тревога, чем пропущенная; в «Сне» — малыш, только если
 *     он в зоне сна (маленький вне её — взрослый вдалеке). Без зон в «Сне» все люди — взрослые.
 * Помнит последнюю рамку малыша — один экземпляр на наблюдение, вызывается из одного потока.
 */
class PersonSplitter {
    private var lastBaby: Detection? = null
    private var lastBabyTs = Double.NEGATIVE_INFINITY

    fun split(
        ts: Double, dets: List<Detection>, frameW: Int, frameH: Int, zones: ByteArray, zw: Int, zh: Int, zonesDefined: Boolean,
        animalClasses: List<String>, adultMinHeight: Float, babyAnywhere: Boolean = false, babyInsideMin: Float = 0.6f,
    ): SceneObjects {
        val animals = dets.filter { it.label in animalClasses }
        val people = dets.filter { it.label == "person" }
        fun h(d: Detection) = (d.y2 - d.y1) / frameH
        fun area(d: Detection) = (d.x2 - d.x1) * (d.y2 - d.y1)
        fun inZone(d: Detection) = zonesDefined && insideFraction(d, frameW, frameH, zones, zw, zh) >= babyInsideMin
        fun mayBeBaby(d: Detection) = h(d) < BABY_MAX && (babyAnywhere || inZone(d))
        val role = HashMap<Detection, Boolean>()   // true — малыш
        for (d in people) if (h(d) >= STANDING) role[d] = false
        // двое рядом: крупный — взрослый, меньший — малыш
        val sitting = people.filter { it !in role }.sortedByDescending { area(it) }
        for (i in sitting.indices) for (j in i + 1 until sitting.size) {
            val a = sitting[i]; val b = sitting[j]
            if (!touch(a, b) || area(a) < PAIR_RATIO * area(b)) continue
            if (a !in role) role[a] = false
            if (b !in role) role[b] = mayBeBaby(b)
        }
        val memory = lastBaby?.takeIf { ts - lastBabyTs <= MEMORY_SEC }
        for (d in people) if (d !in role) role[d] = when {
            memory != null && overlap(d, memory) >= MEMORY_OVERLAP && h(d) < BABY_MAX -> babyAnywhere || zonesDefined
            h(d) >= adultMinHeight -> false
            else -> babyAnywhere || inZone(d)
        }
        val babies = people.filter { role[it] == true }
        val adults = people.filter { role[it] != true }
        babies.maxByOrNull { it.conf }?.let { lastBaby = it; lastBabyTs = ts }
        return SceneObjects(adults, animals, babies)
    }

    companion object {
        const val STANDING = 0.45f
        const val BABY_MAX = 0.35f
        const val PAIR_RATIO = 1.3f
        const val MEMORY_SEC = 10.0
        const val MEMORY_OVERLAP = 0.3f

        /** Рамки касаются или почти (зазор меньше четверти высоты меньшей). */
        private fun touch(a: Detection, b: Detection): Boolean {
            val gap = 0.25f * minOf(a.y2 - a.y1, b.y2 - b.y1)
            return a.x1 - gap < b.x2 && b.x1 - gap < a.x2 && a.y1 - gap < b.y2 && b.y1 - gap < a.y2
        }

        /** Доля меньшей рамки, накрытая другой. */
        private fun overlap(a: Detection, b: Detection): Float {
            val ix = maxOf(0f, minOf(a.x2, b.x2) - maxOf(a.x1, b.x1)); val iy = maxOf(0f, minOf(a.y2, b.y2) - maxOf(a.y1, b.y1))
            val m = minOf((a.x2 - a.x1) * (a.y2 - a.y1), (b.x2 - b.x1) * (b.y2 - b.y1))
            return if (m <= 0f) 0f else ix * iy / m
        }
    }
}

/** Разбор одной находки без памяти (для тестов и разовых снимков). */
fun splitDetections(
    dets: List<Detection>, frameW: Int, frameH: Int, zones: ByteArray, zw: Int, zh: Int, zonesDefined: Boolean,
    animalClasses: List<String>, adultMinHeight: Float, babyInsideMin: Float = 0.6f, babyAnywhere: Boolean = false,
): SceneObjects = PersonSplitter().split(0.0, dets, frameW, frameH, zones, zw, zh, zonesDefined, animalClasses,
    adultMinHeight, babyAnywhere, babyInsideMin)

private fun insideFraction(d: Detection, fw: Int, fh: Int, zones: ByteArray, zw: Int, zh: Int): Float {
    val x1 = (d.x1 / fw * zw).toInt().coerceIn(0, zw); val x2 = (d.x2 / fw * zw).toInt().coerceIn(0, zw)
    val y1 = (d.y1 / fh * zh).toInt().coerceIn(0, zh); val y2 = (d.y2 / fh * zh).toInt().coerceIn(0, zh)
    if (x2 <= x1 || y2 <= y1) return 0f
    var c = 0
    for (y in y1 until y2) for (x in x1 until x2) if (zones[y * zw + x].toInt() != 0) c++
    return c.toFloat() / ((x2 - x1) * (y2 - y1))
}

class Attribution(
    val babyRatio: Float,
    val excludedRatio: Float,
    val babyMask: ByteArray,
    val excludedMask: ByteArray,
    val blobsBaby: Int,
    val blobsExcluded: Int,
)

/**
 * «Чьё это движение?» Исключаем взрослых, кошек и всё, что не может быть малышом;
 * остаток в зонах малыша — его движение. Порт babymon/attribution.py.
 */
class MotionAttributor(
    private val zonesGrid: GridMask,
    private val ignoreGrid: GridMask,
    private val minBlobPx: Int = 8,
    private val margin: Float = 0.15f,
    private val holdSec: Double = 3.0,
    private val maxBlobRatio: Float = 0.03f,
    private val edgeBlobRatio: Float = 0.01f,
    private val disturbRatio: Float = 0.10f,
    private val disturbHoldSec: Double = 2.0,
) {
    private class Exclusion(val label: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float, val until: Double)

    private val exclusions = ArrayList<Exclusion>()
    var disturbedUntil = -1e9
    private var mw = 0
    private var mh = 0
    var zonesMask = ByteArray(0); private set
    private var ignoreMask = ByteArray(0)
    val zonesDefined get() = zonesGrid.any()

    fun masksFor(w: Int, h: Int) {
        if (w != mw || h != mh) {
            mw = w; mh = h
            zonesMask = zonesGrid.toMask(w, h, emptyIsFull = true)
            ignoreMask = ignoreGrid.toMask(w, h, emptyIsFull = false)
        }
    }

    /** Запомнить рамки взрослых и животных на holdSec секунд (frameW/H — кадр, в котором работала YOLO). */
    @Synchronized
    fun update(ts: Double, objects: SceneObjects, frameW: Int, frameH: Int) {
        for (d in objects.adults + objects.animals) {
            exclusions.add(Exclusion(d.label, d.x1 / frameW, d.y1 / frameH, d.x2 / frameW, d.y2 / frameH, ts + holdSec))
        }
        exclusions.removeAll { it.until < ts }
    }

    @Synchronized
    private fun exclusionMask(ts: Double, w: Int, h: Int): ByteArray {
        val m = ByteArray(w * h)
        for (e in exclusions) {
            if (e.until < ts) continue
            val mx = (e.x2 - e.x1) * margin; val my = (e.y2 - e.y1) * margin
            val x1 = ((e.x1 - mx) * w).toInt().coerceIn(0, w - 1); val x2 = ((e.x2 + mx) * w).toInt().coerceIn(0, w - 1)
            val y1 = ((e.y1 - my) * h).toInt().coerceIn(0, h - 1); val y2 = ((e.y2 + my) * h).toInt().coerceIn(0, h - 1)
            for (y in y1..y2) for (x in x1..x2) m[y * w + x] = 1
        }
        return m
    }

    fun attribute(ts: Double, fg: ByteArray, w: Int, h: Int): Attribution {
        masksFor(w, h)
        val total = (w * h).toFloat()
        val motion = fg.copyOf()
        var moving = 0
        for (i in motion.indices) {
            if (ignoreMask[i].toInt() != 0) motion[i] = 0
            if (motion[i].toInt() != 0) moving++
        }
        if (moving / total > disturbRatio) disturbedUntil = ts + disturbHoldSec
        val disturbed = ts < disturbedUntil

        val excl = exclusionMask(ts, w, h)
        val blobs = Components.find(motion, w, h, minBlobPx)
        val otherFull = ByteArray(w * h)
        val candidates = ArrayList<Pair<Blob, Boolean>>()
        for (b in blobs) {
            var touchesExcl = false
            var inZone = false
            for (p in b.pixels) {
                if (excl[p].toInt() != 0) touchesExcl = true
                if (zonesMask[p].toInt() != 0) inZone = true
            }
            val isOther = disturbed ||
                b.area > maxBlobRatio * total ||                          // слишком крупно для малыша
                (b.touchesEdge(w, h) && b.area > edgeBlobRatio * total) ||  // входит в кадр / у камеры
                touchesExcl                                                 // касается рамки взрослого/кошки
            if (isOther) for (p in b.pixels) otherFull[p] = 1
            if (inZone) candidates.add(b to isOther)
        }
        // мелкие обрывки рядом с «чужим» пятном — его же края
        val nearOther = if (Masks.count(otherFull) > 0) Masks.dilate(otherFull, w, h, maxOf(1, w / 80)) else null

        val baby = ByteArray(w * h); val excluded = ByteArray(w * h)
        var nb = 0; var ne = 0; var babyPx = 0; var exclPx = 0
        for ((b, other0) in candidates) {
            var other = other0
            if (!other && nearOther != null) other = b.pixels.any { nearOther[it].toInt() != 0 }
            for (p in b.pixels) {
                if (zonesMask[p].toInt() == 0) continue
                if (other) { excluded[p] = 1; exclPx++ } else { baby[p] = 1; babyPx++ }
            }
            if (other) ne++ else nb++
        }
        return Attribution(babyPx / total, exclPx / total, baby, excluded, nb, ne)
    }
}
