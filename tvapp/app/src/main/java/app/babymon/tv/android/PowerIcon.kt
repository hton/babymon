package app.babymon.tv.android

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * Переключатель слежения на кнопке: зелёная «таблетка» с кружком справа и «ВКЛ» — слежение идёт,
 * серая с кружком слева и «ВЫКЛ» — пауза. Рисуется поверх кнопки (фокус пульта остаётся у кнопки).
 */
class PowerIcon(on: Boolean = true) : Drawable() {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
    }
    var on: Boolean = on
        set(v) { field = v; invalidateSelf() }

    override fun draw(c: Canvas) {
        val b = bounds
        // таблетка 2:1 по центру кнопки
        val h = minOf(b.height() * 0.62f, b.width() * 0.34f)
        val w = h * 2.5f
        val l = b.exactCenterX() - w / 2; val t = b.exactCenterY() - h / 2
        track.color = if (on) 0xFF2E9E5B.toInt() else 0xFF5A6070.toInt()
        c.drawRoundRect(RectF(l, t, l + w, t + h), h / 2, h / 2, track)
        val r = h / 2 - h * 0.1f
        val kx = if (on) l + w - h / 2 else l + h / 2
        c.drawCircle(kx, t + h / 2, r, knob)
        // надпись — на свободной стороне
        text.textSize = h * 0.38f
        val tx = if (on) l + (w - h) / 2 + h * 0.04f else l + h + (w - h) / 2 - h * 0.04f
        c.drawText(if (on) "ВКЛ" else "ВЫКЛ", tx, t + h / 2 - (text.ascent() + text.descent()) / 2, text)
    }

    override fun setAlpha(alpha: Int) { track.alpha = alpha; knob.alpha = alpha; text.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { track.colorFilter = cf; knob.colorFilter = cf; text.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
