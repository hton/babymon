package app.babymon.desktop

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon

/** Значки строки состояния: камера (цвет — есть ли связь) и колокольчик с числом уведомлений. */
object StatusIcons {
    val GREEN = Color(0x4C, 0xD9, 0x64)
    val GRAY = Color(0x8A, 0x90, 0xA0)
    private val BELL = Color(0xE0, 0xE4, 0xEC)
    private val BELL_ON = Color(0xFF, 0xCC, 0x00)
    private val INK = Color(0x15, 0x18, 0x1E)

    private fun Graphics.smooth() = (create() as Graphics2D).apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    }

    class Camera(private val h: Int) : Icon {
        @Volatile var connected = false
        override fun getIconWidth() = h * 13 / 10
        override fun getIconHeight() = h
        override fun paintIcon(c: Component?, g0: Graphics, x: Int, y: Int) {
            val g = g0.smooth(); val w = iconWidth.toDouble(); val hh = h.toDouble()
            g.color = if (connected) GREEN else GRAY
            g.fill(RoundRectangle2D.Double(x + 0.0, y + hh * 0.22, w * 0.68, hh * 0.56, hh * 0.2, hh * 0.2))
            g.fill(Path2D.Double().apply {
                moveTo(x + w * 0.64, y + hh * 0.5); lineTo(x + w, y + hh * 0.24); lineTo(x + w, y + hh * 0.76); closePath()
            })
            g.dispose()
        }
    }

    class Bell(private val h: Int) : Icon {
        @Volatile var count = 0
        override fun getIconWidth() = h
        override fun getIconHeight() = h
        override fun paintIcon(c: Component?, g0: Graphics, x0: Int, y0: Int) {
            val g = g0.smooth(); val s = h.toDouble()
            fun x(f: Double) = x0 + s * f
            fun y(f: Double) = y0 + s * f
            g.color = if (count > 0) BELL_ON else BELL
            g.fill(Path2D.Double().apply {
                moveTo(x(0.06), y(0.82)); lineTo(x(0.16), y(0.66)); lineTo(x(0.16), y(0.44))
                curveTo(x(0.16), y(0.10), x(0.84), y(0.10), x(0.84), y(0.44))
                lineTo(x(0.84), y(0.66)); lineTo(x(0.94), y(0.82)); closePath()
            })
            g.fill(Ellipse2D.Double(x(0.43), y(0.02), s * 0.14, s * 0.14))
            g.fill(Ellipse2D.Double(x(0.41), y(0.81), s * 0.18, s * 0.18))
            val t = if (count > 99) "99+" else count.toString()
            g.color = INK
            g.font = Font(Font.SANS_SERIF, Font.BOLD, (s * when (t.length) { 1 -> 0.46; 2 -> 0.36; else -> 0.26 }).toInt())
            val fm = g.fontMetrics
            g.drawString(t, (x(0.5) - fm.stringWidth(t) / 2.0).toFloat(), (y(0.50) + (fm.ascent - fm.descent) / 2.0).toFloat())
            g.stroke = BasicStroke(1f)
            g.dispose()
        }
    }
}
