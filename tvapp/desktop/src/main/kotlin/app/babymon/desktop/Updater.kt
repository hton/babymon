package app.babymon.desktop

import app.babymon.tv.core.Logger
import app.babymon.tv.core.Updates
import java.awt.Component
import java.io.File
import javax.swing.JOptionPane
import javax.swing.JProgressBar
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Обновление из выпусков GitHub: проверка при запуске и по кнопке. Установка: скачать образ, дождаться выхода
 * приложения, заменить «Видеоняня.app» новой версией и открыть её (скрипт после выхода, сам себя не заменить).
 */
object Updater {
    @Volatile private var busy = false

    fun checkOnStart(parent: Component) = check(parent, manual = false)
    fun checkNow(parent: Component) = check(parent, manual = true)

    private fun check(parent: Component, manual: Boolean) {
        if (busy) return
        busy = true
        Thread({
            val r = runCatching { Updates.check("macos", "dmg", Version.name) }
            SwingUtilities.invokeLater {
                busy = false
                r.onSuccess { u ->
                    if (u != null) offer(parent, u)
                    else if (manual) JOptionPane.showMessageDialog(parent, "Установлена последняя версия ${Version.name}.", "Обновления", JOptionPane.INFORMATION_MESSAGE)
                }.onFailure {
                    Logger.w(TAG, "проверка обновлений: ${it.message}")
                    if (manual) JOptionPane.showMessageDialog(parent, "Не удалось проверить обновления: нет интернета или GitHub недоступен.", "Обновления", JOptionPane.WARNING_MESSAGE)
                }
            }
        }, "update-check").apply { isDaemon = true }.start()
    }

    private fun offer(parent: Component, u: Updates.Update) {
        val head = "Сейчас установлена ${Version.name}. Скачать и установить версию ${u.version} (${u.size / 1_000_000} МБ)?\n" +
            "Видеоняня перезапустится; настройки, комнаты и зоны сохранятся."
        // что нового — с прокруткой, если список длинный
        val message: Any = if (u.notes.isEmpty()) head else arrayOf<Any>(head, " ", "Что нового:",
            javax.swing.JScrollPane(javax.swing.JTextArea(u.notes).apply {
                isEditable = false; lineWrap = true; wrapStyleWord = true; caretPosition = 0
                font = javax.swing.UIManager.getFont("Label.font"); border = javax.swing.BorderFactory.createEmptyBorder(6, 8, 6, 8)
            }).apply { preferredSize = java.awt.Dimension(520, minOf(300, 40 + 18 * u.notes.lines().size)) })
        val r = JOptionPane.showOptionDialog(parent, message,
            "Доступна версия ${u.version}", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
            arrayOf("Обновить", "Позже"), "Обновить")
        if (r == 0) install(parent, u)
    }

    private fun install(parent: Component, u: Updates.Update) {
        val bar = JProgressBar(0, 100).apply { isStringPainted = true }
        val pane = JOptionPane(arrayOf("Скачиваю версию ${u.version}…", bar), JOptionPane.INFORMATION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, arrayOf<Any>())
        val dlg = pane.createDialog(parent, "Обновление").apply { isModal = false; defaultCloseOperation = javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE }
        dlg.isVisible = true
        Thread({
            val dmg = File(System.getProperty("java.io.tmpdir"), "babymon-${u.version}.dmg")
            val r = runCatching {
                Updates.download(u, dmg) { done, total -> SwingUtilities.invokeLater { bar.value = if (total > 0) (done * 100 / total).toInt() else 0 } }
            }
            SwingUtilities.invokeLater {
                dlg.dispose()
                r.onSuccess { replaceAndRestart(parent, dmg) }
                    .onFailure { dmg.delete(); JOptionPane.showMessageDialog(parent, "Не удалось скачать обновление: ${it.message}", "Обновление", JOptionPane.WARNING_MESSAGE) }
            }
        }, "update-download").apply { isDaemon = true }.start()
    }

    /** Текущее приложение: …/Видеоняня.app (null — запущено не из .app, например при разработке). */
    private fun currentApp(): File? = System.getProperty("jpackage.app-path")?.let { File(it) }
        ?.let { generateSequence(it) { f -> f.parentFile }.firstOrNull { f -> f.name.endsWith(".app") } }

    private fun replaceAndRestart(parent: Component, dmg: File) {
        val app = currentApp()
        if (app == null || !app.parentFile.canWrite()) {
            // заменить нельзя (не из .app или нет прав на папку) — откроем образ, человек перетащит сам
            ProcessBuilder("open", dmg.path).start()
            JOptionPane.showMessageDialog(parent, "Образ с новой версией открыт: закройте видеоняню и перетащите её в «Программы».")
            return
        }
        val script = File(System.getProperty("java.io.tmpdir"), "babymon-update.sh")
        script.writeText("""#!/bin/sh
# ждём выхода видеоняни, заменяем приложение новой версией из образа и запускаем её
PID="${'$'}1"; DMG="${'$'}2"; APP="${'$'}3"
while kill -0 "${'$'}PID" 2>/dev/null; do sleep 0.5; done
MNT=${'$'}(mktemp -d /tmp/babymon-dmg.XXXXXX)
if hdiutil attach -nobrowse -readonly -mountpoint "${'$'}MNT" "${'$'}DMG" >/dev/null; then
  SRC=${'$'}(find "${'$'}MNT" -maxdepth 1 -name "*.app" | head -1)
  if [ -n "${'$'}SRC" ]; then
    rm -rf "${'$'}APP.old"
    if mv "${'$'}APP" "${'$'}APP.old" && ditto "${'$'}SRC" "${'$'}APP"; then rm -rf "${'$'}APP.old"
    else rm -rf "${'$'}APP"; mv "${'$'}APP.old" "${'$'}APP"; fi
  fi
  hdiutil detach "${'$'}MNT" -quiet
fi
rmdir "${'$'}MNT" 2>/dev/null; rm -f "${'$'}DMG"
open "${'$'}APP"
""")
        script.setExecutable(true)
        Logger.i(TAG, "обновление: замена ${app.path} после выхода")
        ProcessBuilder("/bin/sh", "-c", "nohup \"$0\" \"$1\" \"$2\" \"$3\" >/dev/null 2>&1 &",
            script.path, ProcessHandle.current().pid().toString(), dmg.path, app.path).start().waitFor()
        exitProcess(0)
    }

    private const val TAG = "Babymon"
}
