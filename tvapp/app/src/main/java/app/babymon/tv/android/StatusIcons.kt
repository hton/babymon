package app.babymon.tv.android

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan

/** Значки строки состояния: камера (цвет — есть ли связь) и колокольчик с числом уведомлений. */
object StatusIcons {
    const val GREEN = 0xFF4CD964.toInt()
    const val GRAY = 0xFF8A90A0.toInt()
    private const val BELL = 0xFFE0E4EC.toInt()
    private const val BELL_ON = 0xFFFFCC00.toInt()
    private const val INK = 0xFF15181E.toInt()

    /** Добавить значок высотой ~1,3 строки. */
    fun SpannableStringBuilder.icon(d: Drawable, textPx: Float): SpannableStringBuilder {
        val h = (textPx * 1.35f).toInt()
        d.setBounds(0, 0, (h * d.intrinsicWidth / d.intrinsicHeight.toFloat()).toInt(), h)
        val start = length
        append(" ")
        setSpan(ImageSpan(d, ImageSpan.ALIGN_BOTTOM), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return this
    }

    fun camera(connected: Boolean): Drawable = Camera(if (connected) GREEN else GRAY)
    fun bell(count: Int): Drawable = Bell(count, if (count > 0) BELL_ON else BELL)

    private abstract class Icon(private val w: Int, private val h: Int) : Drawable() {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun getIntrinsicWidth() = w
        override fun getIntrinsicHeight() = h
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Видеокамера: корпус и объектив-раструб. */
    private class Camera(private val color: Int) : Icon(130, 100) {
        override fun draw(c: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            p.color = color; p.style = Paint.Style.FILL
            c.drawRoundRect(RectF(b.left + 0f, b.top + h * 0.22f, b.left + w * 0.68f, b.top + h * 0.78f), h * 0.1f, h * 0.1f, p)
            c.drawPath(Path().apply {
                moveTo(b.left + w * 0.64f, b.top + h * 0.5f)
                lineTo(b.left + w, b.top + h * 0.24f); lineTo(b.left + w, b.top + h * 0.76f); close()
            }, p)
        }
    }

    /** Колокольчик с числом внутри. */
    private class Bell(private val count: Int, private val color: Int) : Icon(100, 100) {
        override fun draw(c: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            fun x(f: Float) = b.left + w * f
            fun y(f: Float) = b.top + h * f
            p.color = color; p.style = Paint.Style.FILL
            c.drawPath(Path().apply {
                moveTo(x(0.06f), y(0.82f)); lineTo(x(0.16f), y(0.66f)); lineTo(x(0.16f), y(0.44f))
                cubicTo(x(0.16f), y(0.10f), x(0.84f), y(0.10f), x(0.84f), y(0.44f))
                lineTo(x(0.84f), y(0.66f)); lineTo(x(0.94f), y(0.82f)); close()
            }, p)
            c.drawCircle(x(0.5f), y(0.09f), h * 0.07f, p)
            c.drawCircle(x(0.5f), y(0.90f), h * 0.09f, p)
            val s = if (count > 99) "99+" else count.toString()
            p.color = INK; p.typeface = Typeface.DEFAULT_BOLD; p.textAlign = Paint.Align.CENTER
            p.textSize = h * when (s.length) { 1 -> 0.46f; 2 -> 0.36f; else -> 0.26f }
            c.drawText(s, x(0.5f), y(0.50f) - (p.descent() + p.ascent()) / 2, p)
        }
    }
}
