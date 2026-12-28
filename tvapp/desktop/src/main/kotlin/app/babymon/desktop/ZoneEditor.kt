package app.babymon.desktop

import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * Зоны мышью: кадр с камеры и сетка 64×36. Ведите мышью — клетки отмечаются, обведённый контур закрашивается сам.
 * Правая кнопка (или «Стирать») — стирает. Слои: зона сна (жёлтая), опасная зона (красная), игнор (серый).
 * Поворотная камера — полупрозрачные стрелки по краям кадра или клавиши-стрелки (Shift — крупный шаг).
 */
class ZoneEditor(owner: MainWindow, private val appUi: AppUi, layer0: Int?) : JDialog(owner, "Зоны", true) {
    private val app get() = appUi.app
    private var roomName = app.config.roomName
    private val grid = GridPanel(app.config.zones.copy(), app.config.ignore.copy(), app.config.danger.copy())
    private val roomBtn = JButton()
    private val info = JLabel(" ")
    private val ptzInfo = JLabel(" ")
    private var ptzMoving = false
    private val refresh = Timer(1000) { appUi.engine.snapshotImage(annotate = false)?.let { grid.frame = it; grid.repaint() } }

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        size = Dimension(1150, 820)
        setLocationRelativeTo(owner)
        grid.layer = layer0 ?: if (app.config.mode == Mode.SAFE) 2 else 0

        val layers = ButtonGroup()
        fun layerBtn(t: String, l: Int) = JRadioButton(t, grid.layer == l).apply { layers.add(this); addActionListener { grid.layer = l; grid.repaint(); updateInfo() } }
        val tools = ButtonGroup()
        val draw = JRadioButton("Рисовать", true).apply { tools.add(this); addActionListener { grid.erase = false } }
        val erase = JRadioButton("Стирать").apply { tools.add(this); addActionListener { grid.erase = true } }
        roomBtn.addActionListener { pickRoom() }
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 8, 6)).apply {
            add(roomBtn)
            add(JLabel("   Слой:")); add(layerBtn("Зона сна", 0)); add(layerBtn("Опасная зона", 2)); add(layerBtn("Игнор", 1))
            add(JLabel("   Мышь:")); add(draw); add(erase)
            add(JButton("Очистить слой").apply { addActionListener { grid.current().clear(); grid.repaint(); updateInfo() } })
        }
        val bottom = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 10, 8, 10)
            info.font = info.font.deriveFont(12f); ptzInfo.font = ptzInfo.font.deriveFont(12f)
            val texts = JPanel(BorderLayout()).apply { add(info, BorderLayout.NORTH); add(ptzInfo, BorderLayout.SOUTH) }
            add(texts, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                add(JButton("Отмена").apply { addActionListener { dispose() } })
                add(JButton("Сохранить").apply { addActionListener { save() }; this@ZoneEditor.rootPane.defaultButton = this })
            }, BorderLayout.EAST)
        }
        contentPane.add(top, BorderLayout.NORTH)
        contentPane.add(grid, BorderLayout.CENTER)
        contentPane.add(bottom, BorderLayout.SOUTH)

        grid.onChange = { updateInfo() }
        grid.onFilled = { n -> info.text = "Контур замкнут — закрашено $n клеток" }
        grid.onArrow = { dx, dy, coarse -> ptzStep(dx, dy, coarse) }
        grid.ptzEnabled = appUi.engine.ptz.available == true
        // клавиши-стрелки поворачивают камеру
        val im = rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
        fun key(code: Int, shift: Boolean, dx: Float, dy: Float) {
            val name = "ptz$code$shift"
            im.put(KeyStroke.getKeyStroke(code, if (shift) KeyEvent.SHIFT_DOWN_MASK else 0), name)
            rootPane.actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) { ptzStep(dx, dy, shift) } })
        }
        for (s in listOf(false, true)) { key(KeyEvent.VK_LEFT, s, -1f, 0f); key(KeyEvent.VK_RIGHT, s, 1f, 0f); key(KeyEvent.VK_UP, s, 0f, 1f); key(KeyEvent.VK_DOWN, s, 0f, -1f) }

        addWindowListener(object : WindowAdapter() {
            override fun windowOpened(e: WindowEvent) { appUi.engine.ptz.hold(true); refresh.start(); refresh.actionListeners.forEach { it.actionPerformed(null) } }
            override fun windowClosed(e: WindowEvent) { refresh.stop(); appUi.engine.ptz.hold(false) }
        })
        updateInfo(); updatePtz()
    }

    private fun updateInfo() {
        roomBtn.text = "Комната: $roomName ▾"
        info.text = "Зона сна (жёлтая): ${grid.zones.count()} клеток (пусто — весь кадр) · опасные (красные): ${grid.danger.count()} · " +
            "игнор (серый): ${grid.ignore.count()}.  Ведите мышью; правая кнопка — стереть; обведённый контур закрасится сам."
    }

    private fun updatePtz() {
        val ptz = appUi.engine.ptz
        ptzInfo.text = when (ptz.available) {
            true -> "Поворот: стрелки на кадре или клавиши ← → ↑ ↓ (Shift — крупнее); положение сохранится с зонами режима «${app.config.mode.title}»." +
                (ptz.pos?.let { " Сейчас ${"%.3f".format(it.first)} / ${"%.3f".format(it.second)}" } ?: "")
            false -> "Камера не отвечает на команды поворота (ONVIF) — стрелки не работают"
            null -> "Проверяю, поворачивается ли камера…"
        }
        grid.ptzEnabled = ptz.available == true
        grid.repaint()
    }

    /** Нажатия, пока камера едет, не теряются: складываются и уходят одним поворотом. */
    private var pendX = 0f
    private var pendY = 0f
    private fun ptzStep(dx: Float, dy: Float, coarse: Boolean) {
        if (appUi.engine.ptz.available != true) return
        val k = if (coarse) COARSE else 1f
        move(dx * STEP_X * k, dy * STEP_Y * k)
    }
    private fun move(dx: Float, dy: Float) {
        if (ptzMoving) { pendX += dx; pendY += dy; return }
        ptzMoving = true
        appUi.engine.ptz.nudge(dx, dy) { SwingUtilities.invokeLater {
            ptzMoving = false; updatePtz()
            if (pendX != 0f || pendY != 0f) { val x = pendX; val y = pendY; pendX = 0f; pendY = 0f; move(x, y) }
        } }
    }

    private fun pickRoom() {
        val rooms = app.rooms().map { it.name }
        val items = rooms + "Новая комната…"
        val v = JOptionPane.showInputDialog(this, "Зоны какой комнаты правим?", "Комната", JOptionPane.QUESTION_MESSAGE, null,
            items.toTypedArray(), roomName) as? String ?: return
        if (v == "Новая комната…") {
            val name = MainWindow.askRoomName(this, rooms) ?: return
            roomName = name
            grid.load(GridMask(), GridMask(), GridMask())
            info.text = "Новая комната «$name»: отметьте зоны и сохраните"
        } else {
            val room = app.rooms().firstOrNull { it.name == v }
            roomName = v
            grid.load(room?.zones ?: GridMask(), room?.ignore ?: GridMask(), room?.danger ?: GridMask())
            updateInfo()
        }
        updateInfo()
    }

    private fun save() {
        app.saveRoom(roomName, grid.zones, grid.ignore, grid.danger)
        appUi.window.showInfo("Зоны комнаты «$roomName» сохранены")
        dispose()
    }

    companion object {
        const val STEP_X = 0.012f    // ≈ 2°, 3 % ширины кадра (как на ТВ)
        const val STEP_Y = 0.035f
        const val COARSE = 6f
    }
}

/** Кадр + сетка зон; мышь рисует; полупрозрачные стрелки поворота камеры по краям. */
class GridPanel(zones0: GridMask, ignore0: GridMask, danger0: GridMask) : JComponent() {
    var zones = zones0; private set
    var ignore = ignore0; private set
    var danger = danger0; private set
    var layer = 0           // 0 — сон, 1 — игнор, 2 — опасно
    var erase = false
    var frame: BufferedImage? = null
    var ptzEnabled = false
    var onChange: () -> Unit = {}
    var onFilled: (Int) -> Unit = {}
    var onArrow: (Float, Float, Boolean) -> Unit = { _, _, _ -> }
    private var lastCol = -1; private var lastRow = -1
    private var stroking = false; private var strokeErase = false
    private val arrows = mutableListOf<Triple<Polygon, Pair<Float, Float>, Rectangle>>()
    private var hover: Int = -1

    fun current() = when (layer) { 0 -> zones; 2 -> danger; else -> ignore }
    fun load(z: GridMask, i: GridMask, d: GridMask) { zones = z.copy(); ignore = i.copy(); danger = d.copy(); repaint(); onChange() }

    init {
        preferredSize = Dimension(960, 540)
        val m = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val a = arrowAt(e.x, e.y)
                if (a >= 0) { val (dx, dy) = arrows[a].second; onArrow(dx, dy, e.isShiftDown); return }
                stroking = true; strokeErase = erase || SwingUtilities.isRightMouseButton(e) || e.isControlDown
                lastCol = -1; cell(e.x, e.y)
            }
            override fun mouseDragged(e: MouseEvent) { if (stroking) cell(e.x, e.y) }
            override fun mouseReleased(e: MouseEvent) {
                if (!stroking) return
                stroking = false; lastCol = -1
                if (!strokeErase) { val n = current().fillEnclosed(); if (n > 0) onFilled(n) }
                repaint(); onChange()
            }
            override fun mouseMoved(e: MouseEvent) { val a = arrowAt(e.x, e.y); if (a != hover) { hover = a; repaint() } }
            override fun mouseExited(e: MouseEvent) { if (hover != -1) { hover = -1; repaint() } }
        }
        addMouseListener(m); addMouseMotionListener(m)
    }

    private fun arrowAt(x: Int, y: Int) = if (!ptzEnabled) -1 else arrows.indexOfFirst { it.third.contains(x, y) }

    private fun area(): Rectangle = VideoPanel.fit(16, 9, width, height)

    private fun cell(x: Int, y: Int) {
        val a = area()
        val col = ((x - a.x).toDouble() / a.width * zones.cols).toInt()
        val row = ((y - a.y).toDouble() / a.height * zones.rows).toInt()
        if (col !in 0 until zones.cols || row !in 0 until zones.rows) { lastCol = -1; return }
        val on = !strokeErase
        if (lastCol < 0) current()[col, row] = on
        else {
            val n = maxOf(kotlin.math.abs(col - lastCol), kotlin.math.abs(row - lastRow), 1)
            for (i in 1..n) current()[lastCol + (col - lastCol) * i / n, lastRow + (row - lastRow) * i / n] = on
        }
        lastCol = col; lastRow = row
        repaint()
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        g.color = Color.BLACK; g.fillRect(0, 0, width, height)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val a = area()
        val f = frame
        if (f != null) g.drawImage(f, a.x, a.y, a.width, a.height, null)
        else { g.color = Color.WHITE; g.font = font.deriveFont(20f); g.drawString("Ожидание кадра с камеры…", a.x + 40, a.y + a.height / 2) }
        val cw = a.width.toDouble() / zones.cols; val ch = a.height.toDouble() / zones.rows
        val pZone = Color(0xFF, 0xD0, 0x00, 0x66); val pZoneFaint = Color(0xFF, 0xD0, 0x00, 0x26)
        val pDanger = Color(0xFF, 0x30, 0x30, 0x77); val pDangerFaint = Color(0xFF, 0x30, 0x30, 0x30)
        val pIgnore = Color(0x70, 0x70, 0x70, 0x88)
        for (r in 0 until zones.rows) for (c in 0 until zones.cols) {
            val x = (a.x + c * cw).toInt(); val y = (a.y + r * ch).toInt()
            val w = (a.x + (c + 1) * cw).toInt() - x; val h = (a.y + (r + 1) * ch).toInt() - y
            if (ignore[c, r]) { g.color = pIgnore; g.fillRect(x, y, w, h) }
            if (zones[c, r]) { g.color = if (layer == 2) pZoneFaint else pZone; g.fillRect(x, y, w, h) }
            if (danger[c, r]) { g.color = if (layer == 0) pDangerFaint else pDanger; g.fillRect(x, y, w, h) }
        }
        g.color = Color(255, 255, 255, 0x38)
        for (c in 0..zones.cols) { val x = (a.x + c * cw).toInt(); g.drawLine(x, a.y, x, a.y + a.height) }
        for (r in 0..zones.rows) { val y = (a.y + r * ch).toInt(); g.drawLine(a.x, y, a.x + a.width, y) }
        // плашка слоя
        val label = when (layer) { 0 -> "Зона сна"; 2 -> "Опасная зона"; else -> "Игнор" } + if (erase) " · стираю" else " · рисую"
        g.font = font.deriveFont(Font.BOLD, 16f)
        val tw = g.fontMetrics.stringWidth(label)
        g.color = Color(0, 0, 0, 0xC0); g.fillRoundRect(a.x + a.width - tw - 30, a.y + 10, tw + 20, 30, 10, 10)
        g.color = if (erase) Color(0xFF, 0x70, 0x70) else Color.WHITE
        g.drawString(label, a.x + a.width - tw - 20, a.y + 31)
        drawArrows(g, a)
    }

    /** Стрелки поворота: полупрозрачные, по середине краёв кадра — видео не закрывают. */
    private fun drawArrows(g: Graphics2D, a: Rectangle) {
        arrows.clear()
        if (!ptzEnabled) return
        val s = 26; val m = 14
        fun add(cx: Int, cy: Int, dx: Float, dy: Float) {
            val p = Polygon()
            when {
                dx < 0 -> { p.addPoint(cx - s / 2, cy); p.addPoint(cx + s / 2, cy - s / 2); p.addPoint(cx + s / 2, cy + s / 2) }
                dx > 0 -> { p.addPoint(cx + s / 2, cy); p.addPoint(cx - s / 2, cy - s / 2); p.addPoint(cx - s / 2, cy + s / 2) }
                dy > 0 -> { p.addPoint(cx, cy - s / 2); p.addPoint(cx - s / 2, cy + s / 2); p.addPoint(cx + s / 2, cy + s / 2) }
                else -> { p.addPoint(cx, cy + s / 2); p.addPoint(cx - s / 2, cy - s / 2); p.addPoint(cx + s / 2, cy - s / 2) }
            }
            arrows.add(Triple(p, dx to dy, Rectangle(cx - s - 6, cy - s - 6, 2 * s + 12, 2 * s + 12)))
        }
        add(a.x + m + s, a.y + a.height / 2, -1f, 0f)
        add(a.x + a.width - m - s, a.y + a.height / 2, 1f, 0f)
        add(a.x + a.width / 2, a.y + m + s, 0f, 1f)
        add(a.x + a.width / 2, a.y + a.height - m - s, 0f, -1f)
        arrows.forEachIndexed { i, (p, _, r) ->
            g.color = if (i == hover) Color(0x2D, 0x7D, 0xF6, 0xB0) else Color(0, 0, 0, 0x55)
            g.fillOval(r.x, r.y, r.width, r.height)
            g.color = Color(255, 255, 255, 0xD0); g.stroke = BasicStroke(2f)
            g.drawOval(r.x, r.y, r.width, r.height)
            g.fillPolygon(p)
        }
    }
}
