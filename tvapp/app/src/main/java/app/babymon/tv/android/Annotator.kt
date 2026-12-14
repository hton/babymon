package app.babymon.tv.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import app.babymon.tv.core.Config
import app.babymon.tv.core.Monitor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Кадр с разметкой: красное — движение малыша, серое — исключённое, жёлтое — зоны, рамки YOLO. */
object Annotator {
    fun bitmap(s: Monitor.FrameSnapshot, cfg: Config, activeSec: Double, annotate: Boolean = true): Bitmap {
        val bmp = Bitmap.createBitmap(s.w, s.h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(s.rgba))
        if (!annotate) return bmp
        val c = Canvas(bmp)
        val w = s.w.toFloat(); val h = s.h.toFloat()

        if (s.babyMask != null && s.excludedMask != null) {
            val px = IntArray(s.mw * s.mh)
            for (i in px.indices) px[i] = when {
                s.babyMask[i].toInt() != 0 -> 0x99FF2020.toInt()
                s.excludedMask[i].toInt() != 0 -> 0x80A0A0A0.toInt()
                else -> 0
            }
            val m = Bitmap.createBitmap(px, s.mw, s.mh, Bitmap.Config.ARGB_8888)
            c.drawBitmap(m, null, Rect(0, 0, s.w, s.h), Paint())
            m.recycle()
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
        if (cfg.mode == app.babymon.tv.core.Mode.SAFE) drawGrid(c, s.w, s.h, cfg.zones, 0x40FF3030, 0xE0FF3030.toInt())   // опасные зоны — красным
        else drawGrid(c, s.w, s.h, cfg.zones, 0x30FFD000, 0xC0FFD000.toInt())
        drawGrid(c, s.w, s.h, cfg.ignore, 0x40808080, 0xA0A0A0A0.toInt())
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f; isFakeBoldText = true }
        fun box(d: app.babymon.tv.core.Detection, color: Int, label: String) {
            stroke.color = color; text.color = color
            c.drawRect(d.x1, d.y1, d.x2, d.y2, stroke)
            c.drawText("$label ${"%.2f".format(d.conf)}", d.x1 + 2, maxOf(14f, d.y1 - 3), text)
        }
        s.objects.adults.forEach { box(it, Color.GREEN, "взрослый") }
        s.objects.animals.forEach { box(it, Color.GREEN, if (it.label == "cat") "кошка" else it.label) }
        s.objects.babies.forEach { box(it, Color.RED, "малыш?") }

        val bar = Paint().apply { color = 0xFFFF3030.toInt() }
        c.drawRect(0f, h - 5, (w * (activeSec / cfg.activeSec).coerceIn(0.0, 1.0)).toFloat(), h, bar)
        text.color = Color.WHITE; text.setShadowLayer(3f, 0f, 0f, Color.BLACK)
        c.drawText("малыш %.2f%%   активность %.1f/%.0f с".format(s.babyRatio * 100, activeSec, cfg.activeSec), 6f, h - 10, text)
        return bmp
    }

    /** Клетки сетки: заливка + контур только по внешней границе зоны. */
    fun drawGrid(c: Canvas, w: Int, h: Int, g: app.babymon.tv.core.GridMask, fill: Int, edge: Int) {
        if (!g.any()) return
        val cw = w.toFloat() / g.cols; val ch = h.toFloat() / g.rows
        val pf = Paint().apply { color = fill }
        val pe = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = edge; strokeWidth = 2f }
        for (r in 0 until g.rows) for (col in 0 until g.cols) {
            if (!g[col, r]) continue
            val x = col * cw; val y = r * ch
            c.drawRect(x, y, x + cw, y + ch, pf)
            if (r == 0 || !g[col, r - 1]) c.drawLine(x, y, x + cw, y, pe)
            if (r == g.rows - 1 || !g[col, r + 1]) c.drawLine(x, y + ch, x + cw, y + ch, pe)
            if (col == 0 || !g[col - 1, r]) c.drawLine(x, y, x, y + ch, pe)
            if (col == g.cols - 1 || !g[col + 1, r]) c.drawLine(x + cw, y, x + cw, y + ch, pe)
        }
    }

    fun jpeg(s: Monitor.FrameSnapshot, cfg: Config, activeSec: Double, annotate: Boolean = true, quality: Int = 85): ByteArray {
        val bmp = bitmap(s, cfg, activeSec, annotate)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
