package app.babymon.desktop

import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Arc2D
import java.awt.image.BufferedImage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import app.babymon.tv.core.PtzController
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.Timer
import kotlin.system.exitProcess

/** Главное окно: живое видео во всю ширину, под ним кнопки и строка состояния. */
class MainWindow(private val appUi: AppUi) : JFrame("Видеоняня") {
    private val app get() = appUi.app
    private val engine get() = appUi.engine
    private val video = VideoPanel()
    private val camIcon = StatusIcons.Camera(16)
    private val bellIcon = StatusIcons.Bell(18)
    private val camLbl = JLabel(camIcon)
    private val status = JLabel(" ")
    private val bellLbl = JLabel(bellIcon)
    private val extraLbl = JLabel()
    private val power = JToggleButton()
    private val modeBtn = JButton()
    private val roomBtn = JButton()
    private val analysisBtn = JToggleButton("Разметка")
    private val listenBtn = JToggleButton("Слушать")
    /** «Слушать» включили кнопкой (а не окно тревоги на время показа). */
    val listenPressed get() = listenBtn.isSelected
    private var shownNewPlace = 0
    private var hiddenHintShown = false

    init {
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        // окно закрыли (в строку меню) или свернули в Dock — картинку никто не видит: Мак на лёгком потоке,
        // а при выключенном наблюдении видео отключается (2K процессором — ~40 % Мака, батарея)
        fun shown() = isVisible && extendedState and java.awt.Frame.ICONIFIED == 0
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) = hideToMenuBar()
            override fun windowIconified(e: WindowEvent) = engine.setWindowShown(false)
            override fun windowDeiconified(e: WindowEvent) = engine.setWindowShown(shown())
        })
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentShown(e: java.awt.event.ComponentEvent) = engine.setWindowShown(shown())
            override fun componentHidden(e: java.awt.event.ComponentEvent) = engine.setWindowShown(false)
        })
        minimumSize = Dimension(720, 480)
        size = Dimension(1180, 820)
        setLocationRelativeTo(null)
        contentPane.background = BG

        power.apply {
            icon = PowerIcon(this); toolTipText = "Слежение: ВКЛ — уведомления приходят; ВЫКЛ — пауза, только видео"
            preferredSize = Dimension(80, 34)
            addActionListener { appUi.setMonitoring(!isSelected) }
        }
        modeBtn.addActionListener { chooseMode(modeBtn) }
        roomBtn.addActionListener { chooseRoom(roomBtn) }
        analysisBtn.toolTipText = "Показать, что видит анализ: движение малыша, зоны, найденных взрослых и кошек"
        analysisBtn.addActionListener { video.showAnalysis = analysisBtn.isSelected }
        listenBtn.toolTipText = "Слушать комнату через динамики Mac"
        listenBtn.addActionListener { engine.listening = listenBtn.isSelected }
        val zonesBtn = JButton("Зоны…").apply { addActionListener { openZones() } }
        val settingsBtn = JButton("Настройки…").apply { addActionListener { openSettings() } }

        val buttons = JPanel(FlowLayout(FlowLayout.CENTER, 8, 6)).apply {
            isOpaque = false
            listOf(power, modeBtn, roomBtn, analysisBtn, listenBtn, zonesBtn, settingsBtn).forEach { add(it) }
        }
        for (l in listOf(camLbl, status, bellLbl, extraLbl)) { l.foreground = Color(0xE0, 0xE4, 0xEC); l.font = l.font.deriveFont(13f) }
        camLbl.iconTextGap = 6
        bellLbl.iconTextGap = 5
        // строка состояния: [камера] режим · малыш · звук · [колокольчик с числом уведомлений]; ниже — сообщения
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(camLbl); add(status); add(bellLbl)
        }
        val statusBox = JPanel(BorderLayout()).apply {
            isOpaque = false; border = BorderFactory.createEmptyBorder(2, 14, 10, 14)
            add(row, BorderLayout.NORTH); add(extraLbl, BorderLayout.CENTER)
        }
        val bottom = JPanel(BorderLayout()).apply {
            background = BG
            add(buttons, BorderLayout.NORTH); add(statusBox, BorderLayout.CENTER)
        }
        add(video, BorderLayout.CENTER)
        add(bottom, BorderLayout.SOUTH)
        jMenuBar = menu()
        video.onBannerClick = { video.banner = null }
        Timer(1000) { tick() }.start()
        refreshControls()
    }

    private fun menu() = JMenuBar().apply {
        val cmd = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        add(JMenu("Наблюдение").apply {
            add(JMenuItem("Пауза / продолжить наблюдение").apply {
                accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_P, cmd)
                addActionListener { appUi.setMonitoring(!app.config.monitorOn) }
            })
            add(JMenuItem("Режим…").apply { accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_M, cmd); addActionListener { chooseMode(modeBtn) } })
            add(JMenuItem("Комната…").apply { addActionListener { chooseRoom(roomBtn) } })
            add(JMenuItem("Зоны…").apply { accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_E, cmd); addActionListener { openZones() } })
            addSeparator()
            add(JCheckBoxMenuItem("Разметка").apply {
                accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_R, cmd)
                addActionListener { analysisBtn.doClick() }
            })
            add(JMenuItem("Слушать").apply { accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_L, cmd); addActionListener { listenBtn.doClick() } })
            addSeparator()
            add(JMenuItem("Проверить уведомление").apply { addActionListener { appUi.testAlert() } })
            add(JMenuItem("Кадры уведомлений…").apply { addActionListener { runCatching { java.awt.Desktop.getDesktop().open(AppDir.alerts) } } })
            add(JMenuItem("Проверить обновления…").apply { addActionListener { Updater.checkNow(this@MainWindow) } })
            add(JMenuItem("Журнал работы…").apply { addActionListener { runCatching { java.awt.Desktop.getDesktop().open(AppDir.logs) } } })
            addSeparator()
            add(JMenuItem("Закрыть окно (наблюдение продолжится)").apply {
                accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_W, cmd); addActionListener { hideToMenuBar() }
            })
        })
    }

    fun hideToMenuBar() {
        isVisible = false
        // сообщаем сами: после dispose() система «окно скрыто» не присылает — и видео оставалось 2K
        engine.setWindowShown(false)
        // системное окно убираем совсем: при открытии macOS создаст новое на текущем рабочем столе,
        // а не вернёт на тот, где окно появилось впервые (положение и размер Swing сохраняет)
        dispose()
        engine.listening = false             // окно закрыли — комнату больше не слушают
        listenBtn.isSelected = false
        if (!hiddenHintShown) {
            hiddenHintShown = true
            Notifier.post("Видеоняня работает", "Окно закрыто, наблюдение продолжается. Открыть — значок в строке меню или в Dock.", sound = false)
        }
    }

    fun confirmQuit() {
        val options = arrayOf("Выйти", "Закрыть окно", "Отмена")
        val pane = JOptionPane("Закрыть окно — наблюдение и уведомления продолжатся (значок в строке меню).\nВыйти — наблюдение остановится до следующего запуска.",
            JOptionPane.QUESTION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, options, "Закрыть окно")
        // окно закрыто — вопрос всё равно впереди всех окон и на текущем рабочем столе
        AppUi.foreground()
        val d = pane.createDialog(if (isVisible) this else null, "Выйти из видеоняни?")
        d.isAlwaysOnTop = true
        d.isVisible = true
        d.dispose()
        when (options.indexOf(pane.value)) { 0 -> exitProcess(0); 1 -> if (isVisible) hideToMenuBar() }
    }

    fun about() = JOptionPane.showMessageDialog(this,
        "Видеоняня для Mac ${Version.name}\nНаблюдение за малышом по камере Tapo — без облака, всё на этом компьютере.",
        "О программе", JOptionPane.INFORMATION_MESSAGE)

    /**
     * «Камера стоит правильно»: запомнить нынешний вид и снять карту места (камера сделает круг ~2 мин) — по карте
     * камера потом находит положение комнаты, даже если её координаты сместились (после перезагрузки).
     */
    fun rememberViewAndMap() {
        AppUi.foreground()
        val parent = if (isVisible) this else null
        fun ask(pane: JOptionPane, title: String) { pane.createDialog(parent, title).apply { isAlwaysOnTop = true; isVisible = true; dispose() } }
        val room = app.config.roomName
        if (engine.ptz.available != true || app.rooms().firstOrNull { it.name == room }?.views?.get(app.config.mode.name) == null) {
            ask(JOptionPane("Нужна поворотная камера и сохранённое положение комнаты «$room» для режима «${app.config.mode.title}»\n" +
                "(поверните камеру и сохраните зоны).", JOptionPane.INFORMATION_MESSAGE), "Камера стоит правильно")
            return
        }
        val options = arrayOf("Снять карту", "Отмена")
        val pane = JOptionPane("Запомню нынешний вид для комнаты «$room» и сниму карту комнаты: камера сделает круг\n" +
            "(около 2 минут, анализ на это время на паузе) и вернётся сюда. Лучше, чтобы в кадре никого не было.\n" +
            "Карта нужна отдельно для дня и для ночи — снимите её и при свете, и в темноте.",
            JOptionPane.QUESTION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, options, options[0])
        ask(pane, "Камера стоит правильно?")
        if (pane.value != options[0]) return
        showInfo("Запоминаю вид и снимаю карту — камера сделает круг…")
        engine.ptz.buildMap { r ->
            SwingUtilities.invokeLater { showInfo(r); if (!isVisible) Notifier.post("Видеоняня", r, sound = false) }
        }
    }

    fun openSettings() { if (!isVisible) appUi.showWindow(); SettingsDialog(this, appUi).isVisible = true }
    private fun openZones(layer: Int? = null) { if (!isVisible) appUi.showWindow(); ZoneEditor(this, appUi, layer).isVisible = true }
    fun openZonesFor(layer: Int) = openZones(layer)

    // ---------------- режим и комната ----------------
    private fun chooseMode(anchor: Component) {
        val m = JPopupMenu()
        for (mode in Mode.entries) {
            val cur = mode == app.config.mode
            m.add(JMenuItem("<html><b>${if (cur) "✓ " else ""}${mode.title}</b><br><span style='font-size:90%'>${wrap(mode.description, 70)}</span></html>").apply {
                addActionListener {
                    if (mode == Mode.SAFE && app.config.danger.count() == 0) {
                        app.setMode(mode)
                        val r = JOptionPane.showConfirmDialog(this@MainWindow, "Опасные зоны в комнате «${app.config.roomName}» ещё не отмечены. Отметить сейчас?",
                            "Безопасная зона", JOptionPane.YES_NO_OPTION)
                        if (r == JOptionPane.YES_OPTION) openZones(2)
                    } else app.setMode(mode)
                    appUi.refresh()
                }
            })
        }
        m.show(anchor, 0, -m.preferredSize.height)
    }

    fun chooseRoom(anchor: Component?, title: String? = null) {
        val m = JPopupMenu()
        if (title != null) m.add(JMenuItem(title).apply { isEnabled = false })
        val rooms = app.rooms().map { it.name }
        if (engine.ptz.available == true && app.rooms().firstOrNull { it.name == app.config.roomName }?.views?.get(app.config.mode.name) != null) {
            val cur = app.config.roomName
            m.add(JMenuItem("↩ Повернуть камеру обратно в «$cur»").apply { addActionListener {
                showInfo("Ищу положение комнаты «$cur»…")
                engine.ptz.alignNow { r -> showInfo(r.replaceFirstChar { it.uppercase() }) }
            } })
            m.add(JMenuItem("📌 Камера стоит правильно — запомнить вид и снять карту…").apply { addActionListener { rememberViewAndMap() } })
            m.addSeparator()
        }
        for (r in rooms) m.add(JMenuItem((if (r == app.config.roomName) "● " else "    ") + r).apply {
            addActionListener {
                val view = app.rooms().firstOrNull { it.name == r }?.views?.get(app.config.mode.name)
                if (view != null && app.config.ptzAuto) {
                    // сначала повернуть камеру в положение комнаты; вид запомнить, только когда она на месте
                    app.switchRoom(r, manual = false); app.clearRoomNotice()
                    showInfo("Комната «$r»: поворачиваю камеру в сохранённое положение…")
                    engine.ptz.alignNow { res ->
                        if (res.startsWith("камера в положении") || res.startsWith("камера на месте") || res.startsWith("нашёл") ||
                            res == PtzController.LIGHT_CHANGED) app.switchRoom(r)
                        showInfo(res.replaceFirstChar { it.uppercase() })
                    }
                } else { app.switchRoom(r); showInfo("Комната «$r»: зоны загружены") }
            }
        })
        m.addSeparator()
        m.add(JMenuItem("Новая комната…").apply {
            addActionListener {
                val name = askRoomName(this@MainWindow, rooms) ?: return@addActionListener
                app.saveRoom(name, GridMask(), GridMask())
                openZones()
            }
        })
        if (rooms.size > 1) m.add(JMenuItem("Удалить комнату…").apply {
            addActionListener {
                val name = JOptionPane.showInputDialog(this@MainWindow, "Какую комнату удалить?", "Удалить комнату",
                    JOptionPane.QUESTION_MESSAGE, null, rooms.toTypedArray(), null) as? String ?: return@addActionListener
                val ok = JOptionPane.showConfirmDialog(this@MainWindow, "Удалить комнату «$name»? Её зоны и запомненный вид с камеры будут удалены.",
                    "Удалить комнату", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE)
                if (ok == JOptionPane.YES_OPTION) app.deleteRoom(name)
            }
        })
        if (anchor != null) m.show(anchor, 0, -m.preferredSize.height) else m.show(video, video.width / 2 - 100, video.height / 2 - 100)
    }

    // ---------------- состояние ----------------
    fun refreshControls() {
        val cfg = app.config
        power.isSelected = !cfg.monitorOn      // нажата — пауза
        power.repaint()
        modeBtn.text = "Режим: ${cfg.mode.title}"
        roomBtn.text = "Комната: ${cfg.roomName}"
        listenBtn.isSelected = engine.listening && listenBtn.isSelected
    }

    private var infoText: String? = null
    private var infoUntil = 0L

    fun showInfo(text: String) { infoText = plain(text); infoUntil = System.currentTimeMillis() + 8000; tick() }

    fun showBanner(text: String, sec: Int) { video.banner = plain(text); video.bannerUntil = System.currentTimeMillis() + sec * 1000L; video.repaint() }

    private fun tick() {
        val cfg = app.config
        val st = engine.status
        val m = engine.monitor
        val active = m?.tracker?.activeSeconds ?: 0.0
        val eff = m?.cfg ?: cfg.effective()
        val bars = (active / eff.activeSec * 10).toInt().coerceIn(0, 10)
        val last = st.lastAlertAt.takeIf { it > 0 }?.let { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) }
        val sep = "&nbsp;&nbsp;·&nbsp;&nbsp;"
        val line1 = buildString {
            if (!st.connected) append("<font color='#8A90A0'>${esc(st.stream)}</font>")
            // карта комнаты: ☀ — виды для цветной картинки, ☾ — для ИК (серые — нет); где камера по картинке
            engine.ptz.takeIf { it.available == true }?.let { ptz ->
                val l = ptz.lights
                append(sep)
                if (l == null) append("карты нет")
                else append("<font color='${if (l.first) "#FFCC00" else "#8A90A0"}'>☀</font><font color='${if (l.second) "#FFCC00" else "#8A90A0"}'>☾</font>")
                ptz.place.takeIf { it.isNotEmpty() }?.let { append(" ").append(esc(it)) }
            }
            if (!cfg.monitorOn) append(sep).append("<font color='#FFCC00'>⏸ Пауза</font>")
            else if (cfg.mode == Mode.SAFE) {
                if (cfg.danger.count() == 0) append(sep).append("<font color='#FF8080'>опасные зоны не отмечены — кнопка «Зоны»</font>")
                else append(sep).append("У опасных зон: ").append("●".repeat(bars)).append("○".repeat(10 - bars))
            } else append(sep).append("Малыш: ").append("●".repeat(bars)).append("○".repeat(10 - bars))
                .append(" ${"%.0f".format(active)}/${eff.activeSec.toInt()} с")
            st.sound.takeIf { it.isNotEmpty() }?.let { append(sep).append("Звук: ${esc(it)}") }
            append(sep)
        }
        camIcon.connected = st.connected; camLbl.toolTipText = if (st.connected) "Камера подключена" else "Камера: ${st.stream}"
        camLbl.text = if (st.connected) "" else " "
        bellIcon.count = m?.alerts ?: 0
        bellLbl.text = if (last != null) "последнее $last" else ""
        bellLbl.toolTipText = "Уведомлений: ${m?.alerts ?: 0}"; bellLbl.repaint(); camLbl.repaint()
        val extra = listOfNotNull(st.cameraNotice.takeIf { it.isNotEmpty() }, st.privacyNotice.takeIf { it.isNotEmpty() && st.cameraNotice.isEmpty() }, st.roomNotice.takeIf { it.isNotEmpty() },
            infoText.takeIf { System.currentTimeMillis() < infoUntil }).joinToString("<br>") { esc(plain(it)) }
        status.text = "<html>&nbsp;" + line1.removePrefix(sep) + "</html>"
        extraLbl.text = if (extra.isNotEmpty()) "<html><font color='#FFD080'>$extra</font></html>" else ""

        // в центре кадра — почему нет видео
        val cam = engine.camera
        video.center = when {
            cfg.cameraUser.isEmpty() -> "Камера не настроена\n\n«Настройки» → адрес камеры, логин и пароль\n(Tapo → Расширенные настройки → Учётная запись камеры)"
            cam?.problem != null -> cam.problem
            cam != null && cam.latest.get() == null -> "Подключение к камере…"
            else -> null
        }
        video.source = cam
        video.engine = engine
        // камера в незнакомом месте — один раз спрашиваем, где она
        if (st.newPlaceId != shownNewPlace && st.roomNotice.isNotEmpty() && isActive) {
            shownNewPlace = st.newPlaceId
            chooseRoom(null, "Камера в незнакомом месте. Где она сейчас?")
        }
        refreshControls()
    }

    companion object {
        val BG = Color(0x16, 0x18, 0x1D)
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")
        /** Swing рисует не все эмодзи — в окне пишем без них. */
        fun plain(s: String): String = s.replace(Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{FE0F}\\x{200D}]"), "").replace(Regex("^\\s+"), "")
        fun wrap(s: String, n: Int): String {
            val out = StringBuilder(); var len = 0
            for (w in s.split(" ")) { if (len + w.length > n) { out.append("<br>"); len = 0 }; out.append(esc(w)).append(' '); len += w.length + 1 }
            return out.toString()
        }

        fun askRoomName(parent: Component, existing: List<String>): String? {
            val free = AppState.ROOM_NAMES.filter { it !in existing }
            val v = JOptionPane.showInputDialog(parent, "Название комнаты:", "Новая комната", JOptionPane.QUESTION_MESSAGE,
                null, null, free.firstOrNull() ?: "") as? String
            return v?.trim()?.take(40)?.takeIf { it.isNotEmpty() }
        }
    }
}

/** Видео во весь размер с сохранением пропорций; поверх — надпись в центре и плашка тревоги сверху. */
class VideoPanel : JComponent() {
    @Volatile var source: CameraSource? = null
    @Volatile var engine: Engine? = null
    var showAnalysis = false
        set(v) { field = v; analysisAt = 0; repaint() }
    var center: String? = null
        set(v) { if (field != v) { field = v; repaint() } }
    var banner: String? = null
        set(v) { field = v; repaint() }
    var bannerUntil = 0L
    var onBannerClick: () -> Unit = {}
    private var shown: BufferedImage? = null
    private var analysis: BufferedImage? = null
    private var analysisAt = 0L
    private var bannerRect = Rectangle()

    init {
        isOpaque = true
        background = Color.BLACK
        // кадры — до 15 в секунду; рисуем, только когда пришёл новый
        Timer(33) {
            if (!isShowing) return@Timer
            val now = System.currentTimeMillis()
            if (banner != null && now > bannerUntil) banner = null
            if (showAnalysis) {
                if (now - analysisAt > 400) { analysisAt = now; analysis = engine?.snapshotImage(annotate = true); repaint() }
            } else {
                val img = source?.latest?.get()
                if (img !== shown) { shown = img; repaint() }
            }
        }.start()
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (banner != null && bannerRect.contains(e.point)) onBannerClick() }
        })
        cursor = Cursor.getDefaultCursor()
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        g.color = Color.BLACK; g.fillRect(0, 0, width, height)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val img = if (showAnalysis) analysis else source?.latest?.get()
        if (img != null) {
            val r = fit(img.width, img.height, width, height)
            g.drawImage(img, r.x, r.y, r.width, r.height, null)
        }
        center?.let { drawBox(g, it, width / 2, height / 2, Color(0, 0, 0, 0xC0), 20f) }
        banner?.let { t ->
            g.font = font.deriveFont(Font.BOLD, 22f)
            val text = "$t     (щелчок — скрыть)"
            val h = 56
            bannerRect = Rectangle(0, 0, width, h)
            g.color = Color(0xB0, 0x00, 0x20, 0xE8); g.fill(bannerRect)
            g.color = Color.WHITE
            val fm = g.fontMetrics
            g.drawString(text, maxOf(12, (width - fm.stringWidth(text)) / 2), (h + fm.ascent - fm.descent) / 2)
        }
    }

    private fun drawBox(g: Graphics2D, text: String, cx: Int, cy: Int, bg: Color, size: Float) {
        g.font = font.deriveFont(Font.PLAIN, size)
        val fm = g.fontMetrics
        val lines = text.split("\n")
        val w = lines.maxOf { fm.stringWidth(it) } + 64
        val h = lines.size * fm.height + 40
        g.color = bg; g.fillRoundRect(cx - w / 2, cy - h / 2, w, h, 16, 16)
        g.color = Color.WHITE
        lines.forEachIndexed { i, l -> g.drawString(l, cx - fm.stringWidth(l) / 2, cy - h / 2 + 20 + fm.ascent + i * fm.height) }
    }

    companion object {
        fun fit(iw: Int, ih: Int, w: Int, h: Int): Rectangle {
            val s = minOf(w.toDouble() / iw, h.toDouble() / ih)
            val dw = (iw * s).toInt(); val dh = (ih * s).toInt()
            return Rectangle((w - dw) / 2, (h - dh) / 2, dw, dh)
        }
    }
}

/** Переключатель слежения: зелёная «таблетка», кружок справа, «ВКЛ» — идёт; серая, кружок слева, «ВЫКЛ» — пауза (кнопка нажата). */
class PowerIcon(private val b: JToggleButton) : Icon {
    override fun getIconWidth() = 60
    override fun getIconHeight() = 24
    override fun paintIcon(c: Component?, g0: Graphics, x: Int, y: Int) {
        val g = g0.create() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val on = !b.isSelected
        val w = 60.0; val h = 24.0
        g.color = if (on) Color(0x2E, 0x9E, 0x5B) else Color(0x5A, 0x60, 0x70)
        g.fill(java.awt.geom.RoundRectangle2D.Double(x.toDouble(), y.toDouble(), w, h, h, h))
        val r = h / 2 - 2.5
        val kx = if (on) x + w - h / 2 else x + h / 2
        g.color = Color.WHITE
        g.fill(java.awt.geom.Ellipse2D.Double(kx - r, y + h / 2 - r, 2 * r, 2 * r))
        g.font = g.font.deriveFont(java.awt.Font.BOLD, 9.5f)
        val label = if (on) "ВКЛ" else "ВЫКЛ"
        val fm = g.fontMetrics
        val area = w - h                                   // свободная от кружка часть
        val ax = if (on) x.toDouble() else x + h
        g.drawString(label, (ax + (area - fm.stringWidth(label)) / 2 + (if (on) 1 else -1)).toFloat(),
            (y + (h - fm.height) / 2 + fm.ascent).toFloat())
        g.dispose()
    }
}
