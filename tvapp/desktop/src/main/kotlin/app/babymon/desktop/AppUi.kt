package app.babymon.desktop

import app.babymon.tv.core.Logger
import java.awt.AWTException
import java.awt.BasicStroke
import java.awt.CheckboxMenuItem
import java.awt.Color
import java.awt.Frame
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.io.File
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.geom.Arc2D
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * Окна и уведомления: главное окно, окно тревоги поверх всех окон, значок в строке меню,
 * уведомления macOS. Получает события наблюдения (Engine.Ui) из любых потоков.
 */
class AppUi(val app: AppState, val engine: Engine, val sync: SyncManager, private val awake: KeepAwake) : Engine.Ui {
    val window = MainWindow(this)
    private var alertWindow: AlertWindow? = null
    private var tray: TrayIcon? = null
    private var trayPower: CheckboxMenuItem? = null
    private var trayStatus: MenuItem? = null

    init {
        installTray()
        app.onUpdated = { SwingUtilities.invokeLater { refresh() } }
        Timer(2000) { updateTray() }.start()
    }

    fun showWindow() {
        foreground()
        window.isVisible = true
        if (window.extendedState and Frame.ICONIFIED != 0) window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
        window.toFront(); window.requestFocus()
        engine.setWindowShown(true)
    }

    companion object {
        /** Сделать видеоняню активным приложением: иначе её окно открывается позади окон другой программы. */
        fun foreground() { runCatching { java.awt.Desktop.getDesktop().requestForeground(true) } }
    }

    fun refresh() { window.refreshControls(); updateTray() }

    fun setMonitoring(on: Boolean) {
        app.setMonitoring(on)
        awake.update(on)
        refresh()
    }

    // ---------------- события наблюдения ----------------
    override fun alert(title: String, text: String) = SwingUtilities.invokeLater {
        val cfg = app.config
        window.showBanner("$title  $text", cfg.popupSec)
        Notifier.post(title, text, sound = cfg.chimeVolume > 0)
        Chime.play(cfg.chimeVolume)
        if (cfg.tvPopup) showAlertWindow(title, text, cfg.popupSec, cfg.popupSound)
    }

    override fun info(text: String, urgent: Boolean) = SwingUtilities.invokeLater {
        window.showInfo(text)
        Notifier.post(if (urgent) "Видеоняня: внимание" else "Видеоняня", text, sound = urgent)
        if (urgent) Chime.play(app.config.chimeVolume)
    }

    /** Окно с камерой поверх всех окон (как окно поверх фильма на ТВ). Звук комнаты — пока оно открыто. */
    private fun showAlertWindow(title: String, text: String, sec: Int, sound: Boolean) {
        alertWindow?.close()
        val listenedBefore = engine.listening
        if (sound) engine.listening = true
        alertWindow = AlertWindow(engine, title, text, sec, onOpen = { showWindow() }) {
            if (sound && !listenedBefore && !window.listenPressed) engine.listening = false
            alertWindow = null
            window.refreshControls()
        }
    }

    fun testAlert() = alert("Проверка уведомления", "так будет выглядеть тревога")

    // ---------------- значок в строке меню ----------------
    private fun installTray() {
        if (!SystemTray.isSupported()) return
        val menu = PopupMenu()
        trayStatus = MenuItem("Видеоняня").apply { isEnabled = false }
        menu.add(trayStatus)
        menu.addSeparator()
        menu.add(MenuItem("Открыть видеоняню").apply { addActionListener { SwingUtilities.invokeLater { showWindow() } } })
        trayPower = CheckboxMenuItem("Пауза", !app.config.monitorOn).apply {
            addItemListener { SwingUtilities.invokeLater { setMonitoring(!state) } }
        }
        menu.add(trayPower)
        menu.addSeparator()
        menu.add(MenuItem("Настройки…").apply { addActionListener { SwingUtilities.invokeLater { window.openSettings() } } })
        menu.add(MenuItem("Проверить обновления…").apply { addActionListener { SwingUtilities.invokeLater { foreground(); Updater.checkNow(window) } } })
        menu.add(MenuItem("📌 Камера стоит правильно — запомнить вид и снять карту…").apply {
            addActionListener { SwingUtilities.invokeLater { window.rememberViewAndMap() } }
        })
        menu.addSeparator()
        menu.add(MenuItem("Выйти из видеоняни").apply { addActionListener { SwingUtilities.invokeLater { window.confirmQuit() } } })
        val icon = TrayIcon(trayImage(), "Видеоняня", menu).apply { isImageAutoSize = true }
        try { SystemTray.getSystemTray().add(icon); tray = icon } catch (e: AWTException) { Logger.w("Babymon", "значок в строке меню: ${e.message}") }
        updateTray()
    }

    private fun updateTray() {
        val st = engine.status
        val on = app.config.monitorOn
        trayPower?.state = !on
        trayStatus?.label = when {
            !st.connected -> "Камера: ${st.stream}"
            !on -> "⏸ Пауза"
            else -> "Наблюдение идёт · ${app.config.mode.title}"
        }
        tray?.toolTip = "Видеоняня — " + (trayStatus?.label ?: "")
    }

    /** Значок: люлька с глазком камеры. Серый — виден и на светлой, и на тёмной строке меню. */
    private fun trayImage(): BufferedImage {
        val s = 44
        val img = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(0x80, 0x80, 0x86)
        g.stroke = BasicStroke(3.5f)
        g.draw(Arc2D.Double(5.0, 12.0, 34.0, 26.0, 20.0, 140.0, Arc2D.OPEN))   // «крыша» — люлька
        g.drawOval(9, 14, 26, 22)
        g.fillOval(17, 20, 10, 10)
        g.dispose()
        return img
    }
}

/**
 * Уведомления macOS от имени «Видеоняни»: помощник Contents/Helpers/Notify.app (Swift, UNUserNotificationCenter).
 * Нажатие на уведомление открывает видеоняню. Вне .app (разработка) — через osascript.
 */
object Notifier {
    private val helper: File? = System.getProperty("jpackage.app-path")?.let { File(it) }
        ?.let { generateSequence(it) { f -> f.parentFile }.firstOrNull { f -> f.name.endsWith(".app") } }
        ?.resolve("Contents/Helpers/Notify.app/Contents/MacOS/notify")?.takeIf { it.canExecute() }

    fun post(title: String, text: String, sound: Boolean) {
        val cmd = if (helper != null) listOfNotNull(helper.path, title, text, if (sound) "sound" else null)
        else {
            fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            listOf("osascript", "-e", "display notification ${q(text)} with title ${q(title)}" + if (sound) " sound name \"Glass\"" else "")
        }
        runCatching { ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
            .onFailure { Logger.w("Babymon", "уведомление macOS: ${it.message}") }
    }
}

