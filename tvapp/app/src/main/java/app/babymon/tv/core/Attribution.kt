package app.babymon.tv.core

/** Находка YOLO. box — x1,y1,x2,y2 в пикселях кадра анализа. */
data class Detection(val label: String, val conf: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float)

class SceneObjects(
    val adults: List<Detection> = emptyList(),
    val animals: List<Detection> = emptyList(),
    val babies: List<Detection> = emptyList(),   // маленький «человек» в зоне малыша — вероятно, сам малыш
)

/**
 * Раскладывает находки YOLO. Человек — взрослый, если он высокий или вне зон малыша.
 * Без заданных зон отличить малыша от сидящего взрослого нельзя — тогда все люди считаются взрослыми.
 */
fun splitDetections(
    dets: List<Detection>, frameW: Int, frameH: Int, zones: ByteArray, zw: Int, zh: Int, zonesDefined: Boolean,
    animalClasses: List<String>, adultMinHeight: Float, babyInsideMin: Float = 0.6f,
): SceneObjects {
    val adults = ArrayList<Detection>(); val animals = ArrayList<Detection>(); val babies = ArrayList<Detection>()
    for (d in dets) {
        when {
            d.label in animalClasses -> animals.add(d)
            d.label == "person" -> {
                val height = (d.y2 - d.y1) / frameH
                if (zonesDefined && height < adultMinHeight && insideFraction(d, frameW, frameH, zones, zw, zh) >= babyInsideMin)
                    babies.add(d) else adults.add(d)
            }
        }
    }
    return SceneObjects(adults, animals, babies)
}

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
