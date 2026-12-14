package app.babymon.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.Timer

/**
 * Окно тревоги поверх всех окон (в углу экрана): живое видео, что случилось, «Открыть» и «Закрыть».
 * Закрывается само через sec секунд.
 */
class AlertWindow(engine: Engine, title: String, text: String, sec: Int,
                  private val onOpen: () -> Unit, private val onClosed: () -> Unit) : JWindow() {
    private val video = VideoPanel().apply { source = engine.camera; this.engine = engine }
    private val timer = Timer(sec * 1000) { close() }.apply { isRepeats = false }
    private var closed = false

    init {
        isAlwaysOnTop = true
        type = Type.POPUP
        val head = JPanel(BorderLayout()).apply {
            background = Color(0xB0, 0x00, 0x20)
            border = BorderFactory.createEmptyBorder(8, 12, 8, 12)
            add(JLabel(MainWindow.plain(title)).apply { foreground = Color.WHITE; font = font.deriveFont(Font.BOLD, 18f) }, BorderLayout.NORTH)
            add(JLabel(MainWindow.plain(text)).apply { foreground = Color.WHITE; font = font.deriveFont(14f) }, BorderLayout.SOUTH)
        }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 6)).apply {
            background = MainWindow.BG
            add(JButton("Открыть видеоняню").apply { addActionListener { onOpen(); close() } })
            add(JButton("Закрыть").apply { addActionListener { close() } })
        }
        contentPane.add(head, BorderLayout.NORTH)
        contentPane.add(video, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        video.preferredSize = Dimension(480, 270)
        video.addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { onOpen(); close() } })
        pack()
        val b = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        setLocation(b.x + b.width - width - 20, b.y + 20)
        isVisible = true
        toFront()
        timer.start()
    }

    fun close() {
        if (closed) return
        closed = true
        timer.stop()
        dispose()
        onClosed()
    }
}
