package app.babymon.tv.android

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** Значок-квадрат по центру кнопки (рисуется поверх неё через foreground, фокус пульта остаётся у кнопки). */
abstract class CenterIcon : Drawable() {
    protected val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    protected val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE }

    override fun draw(c: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) * 0.5f
        drawIn(c, b.exactCenterX() - s / 2, b.exactCenterY() - s / 2, s)
    }
    protected abstract fun drawIn(c: Canvas, l: Float, t: Float, s: Float)

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; line.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { fill.colorFilter = cf; line.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Крестовина пульта: кольцо, четыре стрелки и кнопка OK — «повернуть камеру стрелками». */
class DpadIcon : CenterIcon() {
    override fun drawIn(c: Canvas, l: Float, t: Float, s: Float) {
        val cx = l + s / 2; val cy = t + s / 2
        line.strokeWidth = s * 0.07f
        c.drawCircle(cx, cy, s / 2 - line.strokeWidth / 2, line)
        c.drawCircle(cx, cy, s * 0.11f, fill)
        val tip = s * 0.36f; val base = s * 0.2f; val half = s * 0.1f
        for (k in 0 until 4) {
            c.save(); c.rotate(90f * k, cx, cy)
            c.drawPath(Path().apply {
                moveTo(cx, cy - tip); lineTo(cx - half, cy - base); lineTo(cx + half, cy - base); close()
            }, fill)
            c.restore()
        }
    }
}

/** QR-код: три угловых квадрата и несколько точек — «отметить зоны с телефона по QR-коду». */
class QrIcon : CenterIcon() {
    private val dots = listOf(4 to 4, 6 to 4, 5 to 5, 4 to 6, 6 to 6, 3 to 3, 3 to 5, 5 to 3)

    override fun drawIn(c: Canvas, l: Float, t: Float, s: Float) {
        val m = s / 7f                       // сетка 7×7 модулей
        line.strokeWidth = m * 0.7f
        fun finder(x: Int, y: Int) {
            val o = line.strokeWidth / 2
            c.drawRect(RectF(l + x * m + o, t + y * m + o, l + (x + 3) * m - o, t + (y + 3) * m - o), line)
            c.drawRect(RectF(l + (x + 1) * m, t + (y + 1) * m, l + (x + 2) * m, t + (y + 2) * m), fill)
        }
        finder(0, 0); finder(4, 0); finder(0, 4)
        for ((x, y) in dots) c.drawRect(RectF(l + x * m, t + y * m, l + (x + 1) * m, t + (y + 1) * m), fill)
    }
}
