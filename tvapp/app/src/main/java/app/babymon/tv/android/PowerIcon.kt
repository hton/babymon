package app.babymon.tv.android

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** Значок «питание» (дуга и черта) по центру кнопки — символа ⏻ нет в шрифтах Android 9. */
class PowerIcon(color: Int) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; this.color = color }
    var color: Int
        get() = p.color
        set(v) { p.color = v; invalidateSelf() }

    override fun draw(c: Canvas) {
        val b = bounds
        val r = minOf(b.width(), b.height()) * 0.22f
        val cx = b.exactCenterX(); val cy = b.exactCenterY() + r * 0.08f
        p.strokeWidth = r * 0.24f
        c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -60f, 300f, false, p)
        c.drawLine(cx, cy - r * 1.25f, cx, cy - r * 0.2f, p)
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
