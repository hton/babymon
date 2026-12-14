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

    /** Значок паузы: две полосы (жёлтые — наблюдение на паузе, серые — идёт). */
    override fun draw(c: Canvas) {
        val b = bounds
        val h = minOf(b.width(), b.height()) * 0.42f
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        p.style = Paint.Style.FILL
        val w = h * 0.3f; val gap = h * 0.22f
        c.drawRoundRect(RectF(cx - gap / 2 - w, cy - h / 2, cx - gap / 2, cy + h / 2), w * 0.25f, w * 0.25f, p)
        c.drawRoundRect(RectF(cx + gap / 2, cy - h / 2, cx + gap / 2 + w, cy + h / 2), w * 0.25f, w * 0.25f, p)
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
