package app.babymon.tv.core

import java.nio.FloatBuffer

/** Пред- и постобработка YOLO11/YOLO26 (выход [1, 84, N]: cx, cy, w, h + 80 классов COCO). Без зависимостей от Android. */
object Yolo {
    val COCO = mapOf(0 to "person", 14 to "bird", 15 to "cat", 16 to "dog")

    class Letterbox(val size: Int, val scale: Float, val padX: Float, val padY: Float)

    /**
     * RGBA (w*h*4) → тензор 1x3xSxS с «леттербоксом» (серые поля 114), значения 0..1.
     * Уменьшение — билинейное, как cv2.INTER_LINEAR при обучении модели: при выборке «по ближайшему пикселю»
     * уверенность падала заметно (на кадре с камеры 0,48 вместо 0,65).
     */
    fun preprocess(rgba: ByteArray, w: Int, h: Int, size: Int, out: FloatBuffer): Letterbox {
        val scale = minOf(size.toFloat() / w, size.toFloat() / h)
        val nw = (w * scale).toInt(); val nh = (h * scale).toInt()
        val padX = (size - nw) / 2f; val padY = (size - nh) / 2f
        val plane = size * size
        val arr = FloatArray(3 * plane) { 114f / 255f }
        val px0 = padX.toInt(); val py0 = padY.toInt()
        // по горизонтали: два соседних столбца и вес правого
        val x0 = IntArray(nw); val x1 = IntArray(nw); val fx = FloatArray(nw)
        for (x in 0 until nw) {
            val sx = ((x + 0.5f) / scale - 0.5f).coerceIn(0f, (w - 1).toFloat())
            x0[x] = sx.toInt(); x1[x] = minOf(w - 1, x0[x] + 1); fx[x] = sx - x0[x]
        }
        val k = 1f / 255f
        for (y in 0 until nh) {
            val sy = ((y + 0.5f) / scale - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val ya = sy.toInt(); val yb = minOf(h - 1, ya + 1); val fy = sy - ya
            val ra = ya * w; val rb = yb * w
            val row = (y + py0) * size + px0
            for (x in 0 until nw) {
                val a = (ra + x0[x]) * 4; val b = (ra + x1[x]) * 4; val c = (rb + x0[x]) * 4; val d = (rb + x1[x]) * 4
                val wx = fx[x]
                val di = row + x
                for (ch in 0 until 3) {
                    val top = (rgba[a + ch].toInt() and 0xff) * (1 - wx) + (rgba[b + ch].toInt() and 0xff) * wx
                    val bot = (rgba[c + ch].toInt() and 0xff) * (1 - wx) + (rgba[d + ch].toInt() and 0xff) * wx
                    arr[ch * plane + di] = (top * (1 - fy) + bot * fy) * k
                }
            }
        }
        out.rewind(); out.put(arr); out.rewind()
        return Letterbox(size, scale, padX, padY)
    }

    /**
     * out — плоский массив [84 * n] (как отдаёт ONNX Runtime для [1,84,n]).
     * Возвращает находки интересующих классов в координатах исходного кадра.
     */
    fun postprocess(out: FloatArray, n: Int, lb: Letterbox, frameW: Int, frameH: Int,
                    conf: Float, classes: Map<Int, String> = COCO, iou: Float = 0.45f): List<Detection> {
        val cand = ArrayList<Detection>()
        for (i in 0 until n) {
            var best = -1; var bestScore = conf
            for ((c, _) in classes) {
                val s = out[(4 + c) * n + i]
                if (s > bestScore) { bestScore = s; best = c }
            }
            if (best < 0) continue
            val cx = out[i]; val cy = out[n + i]; val bw = out[2 * n + i]; val bh = out[3 * n + i]
            val x1 = ((cx - bw / 2 - lb.padX) / lb.scale).coerceIn(0f, frameW.toFloat())
            val y1 = ((cy - bh / 2 - lb.padY) / lb.scale).coerceIn(0f, frameH.toFloat())
            val x2 = ((cx + bw / 2 - lb.padX) / lb.scale).coerceIn(0f, frameW.toFloat())
            val y2 = ((cy + bh / 2 - lb.padY) / lb.scale).coerceIn(0f, frameH.toFloat())
            cand.add(Detection(classes.getValue(best), bestScore, x1, y1, x2, y2))
        }
        return nms(cand, iou)
    }

    fun nms(dets: List<Detection>, iou: Float): List<Detection> {
        val sorted = dets.sortedByDescending { it.conf }
        val keep = ArrayList<Detection>()
        for (d in sorted) if (keep.none { it.label == d.label && iou(it, d) > iou }) keep.add(d)
        return keep
    }

    fun iou(a: Detection, b: Detection): Float {
        val ix = maxOf(0f, minOf(a.x2, b.x2) - maxOf(a.x1, b.x1))
        val iy = maxOf(0f, minOf(a.y2, b.y2) - maxOf(a.y1, b.y1))
        val inter = ix * iy
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0) 0f else inter / union
    }
}
