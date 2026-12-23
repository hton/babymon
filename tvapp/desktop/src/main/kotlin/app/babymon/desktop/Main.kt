package app.babymon.desktop

import app.babymon.tv.core.Logger
import java.awt.Desktop
import java.awt.desktop.AppReopenedListener
import java.awt.desktop.QuitStrategy
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.system.exitProcess

/**
 * Видеоняня для macOS: живое видео, наблюдение (движение малыша, опасные зоны, плач), уведомления,
 * поворот камеры и синхронизация настроек с ТВ и телефонами. Закрыли окно — наблюдение продолжается
 * (значок в строке меню); «Выход» — останавливает.
 */
fun main() {
    System.setProperty("apple.awt.application.name", "Видеоняня")
    System.setProperty("apple.awt.application.appearance", "system")
    System.setProperty("apple.laf.useScreenMenuBar", "true")
    setupLog()
    if (!singleInstance()) {
        Logger.i("Babymon", "уже запущена — показываю окно")
        File(AppDir.root, "show").writeText("1")     // работающая копия увидит и покажет окно
        exitProcess(0)
    }
    Logger.i("Babymon", "Видеоняня для Mac ${Version.name} (${Version.build}) запускается")
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    // в Java нет русского перевода стандартных кнопок диалогов
    mapOf("OptionPane.yesButtonText" to "Да", "OptionPane.noButtonText" to "Нет", "OptionPane.cancelButtonText" to "Отмена",
        "OptionPane.okButtonText" to "OK").forEach { (k, v) -> UIManager.put(k, v) }

    val store = ConfigStore(Prefs(File(AppDir.root, "config.json")))
    val app = AppState(store)
    val engine = Engine(app)
    app.engine = engine
    val sync = SyncManager(app, Prefs(File(AppDir.root, "sync.json")))
    store.onChange = { sync.localChanged() }
    engine.syncReady = { sync.startupSynced }
    val awake = KeepAwake()

    SwingUtilities.invokeLater {
        val ui = AppUi(app, engine, sync, awake)
        engine.ui = ui
        val shutdown = {
            Logger.i("Babymon", "выход")
            awake.stop()
            engine.shutdown()
            sync.stop()
        }
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { shutdown() } })
        if (Desktop.isDesktopSupported()) {
            val d = Desktop.getDesktop()
            runCatching { d.setQuitStrategy(QuitStrategy.NORMAL_EXIT) }
            runCatching { d.setPreferencesHandler { ui.window.openSettings() } }
            runCatching { d.setAboutHandler { ui.window.about() } }
            runCatching { d.addAppEventListener(AppReopenedListener { ui.showWindow() }) }
        }
        engine.start()
        // окно при закрытии убирается совсем (dispose) — без этого потока Java могла бы решить, что приложение
        // больше не нужно, и завершиться; видеоняня живёт в строке меню до «Выйти»
        Thread({ java.util.concurrent.CountDownLatch(1).await() }, "keep-alive").apply { isDaemon = false; start() }
        sync.start()
        awake.update(app.config.monitorOn)
        ui.showWindow()
        Updater.checkOnStart(ui.window)
        // для проверки сборки: BABYMON_SHOT=файл.png — раз в 5 с снимок главного окна (без прав на запись экрана)
        System.getenv("BABYMON_SHOT")?.takeIf { it.isNotEmpty() }?.let { path ->
            javax.swing.Timer(5000) {
                java.awt.Window.getWindows().filter { it.isShowing && it.width > 0 }.forEachIndexed { i, w ->
                    val img = java.awt.image.BufferedImage(w.width, w.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    val g = img.createGraphics(); w.paint(g); g.dispose()
                    javax.imageio.ImageIO.write(img, "png", File(if (i == 0) path else path.removeSuffix(".png") + "-$i.png"))
                }
            }.start()
            when (System.getenv("BABYMON_OPEN")) {
                "zones" -> javax.swing.Timer(12000) { ui.window.openZonesFor(0) }.apply { isRepeats = false }.start()
                "settings" -> javax.swing.Timer(3000) { ui.window.openSettings() }.apply { isRepeats = false }.start()
                "alert" -> javax.swing.Timer(12000) { ui.testAlert() }.apply { isRepeats = false }.start()
            }
        }
        // для проверки нагрузки: BABYMON_OPEN=hide — через 15 с окно закрывается в строку меню
        if (System.getenv("BABYMON_OPEN") == "hide") javax.swing.Timer(15000) { ui.window.hideToMenuBar() }.apply { isRepeats = false }.start()
        // вторая копия попросила показать окно
        javax.swing.Timer(1000) {
            val f = File(AppDir.root, "show")
            if (f.exists()) { f.delete(); ui.showWindow() }
        }.start()
    }
}

/** Только одна копия: две заняли бы две трансляции камеры и слали бы уведомления дважды. */
private fun singleInstance(): Boolean {
    val ch = RandomAccessFile(File(AppDir.root, "lock"), "rw").channel
    val lock = runCatching { ch.tryLock() }.getOrNull() ?: return false
    lockHolder = lock
    return true
}
private var lockHolder: Any? = null

/** Журнал: ~/Library/Logs/Babymon/babymon.log (до 5 МБ, плюс один прежний). Пароли в адресах камеры скрыты. */
private fun setupLog() {
    val file = File(AppDir.logs, "babymon.log")
    if (file.length() > 5_000_000) file.renameTo(File(AppDir.logs, "babymon.1.log"))
    val out = java.io.PrintWriter(java.io.FileWriter(file, true), true)
    val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    val secret = Regex("""(rtsp://)[^@\s/]+@""")
    Logger.sink = { l, tag, msg, t ->
        val line = "${fmt.format(Date())} $l/$tag: ${msg.replace(secret, "$1***@")}"
        synchronized(out) {
            out.println(line)
            t?.let { out.println(it.toString().replace(secret, "$1***@")); it.stackTrace.take(12).forEach { s -> out.println("    at $s") } }
        }
        System.err.println(line)
    }
    Thread.setDefaultUncaughtExceptionHandler { th, e -> Logger.e("Babymon", "сбой в потоке ${th.name}", e) }
}

/**
 * Не давать Mac засыпать, пока идёт наблюдение (caffeinate -i: экран может гаснуть, компьютер — нет).
 * Крышку ноутбука закрывать нельзя: тогда Mac уснёт всё равно (если не подключён внешний монитор).
 */
class KeepAwake {
    private var proc: Process? = null

    @Synchronized fun update(on: Boolean) {
        if (on && proc?.isAlive != true) {
            proc = runCatching { ProcessBuilder("caffeinate", "-i", "-w", ProcessHandle.current().pid().toString()).start() }
                .onFailure { Logger.w("Babymon", "caffeinate: ${it.message}") }.getOrNull()
        } else if (!on) stop()
    }

    @Synchronized fun stop() { proc?.destroy(); proc = null }
}
