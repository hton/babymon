package app.babymon.desktop

import app.babymon.tv.core.Config
import app.babymon.tv.core.Mode
import app.babymon.tv.core.Onvif
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Настройки по вкладкам (как на ТВ). «Сохранить» применяет изменения всех вкладок. */
class SettingsDialog(private val owner: MainWindow, private val appUi: AppUi) : JDialog(owner, "Настройки", true) {
    private val app get() = appUi.app
    private var draft: Config = app.config
    private val host = JTextField(draft.cameraHost, 18)
    private val port = JTextField(draft.cameraPort.toString(), 6)
    private val user = JTextField(draft.cameraUser, 18)
    private val pass = JPasswordField(draft.cameraPass, 18)
    private val quality = JComboBox(arrayOf("Высокое (2K)", "Обычное (640×360)")).apply { selectedIndex = if (draft.viewStream == "stream2") 1 else 0 }
    private val camStatus = JLabel(" ")
    private val syncStatus = JLabel(" ")

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        val tabs = JTabbedPane()
        tabs.addTab("Камера", page { camera(it) })
        tabs.addTab("Общие", page { general(it) })
        tabs.addTab("Сон", page { sleep(it) })
        tabs.addTab("Безопасная зона", page { safe(it) })
        tabs.addTab("Уведомления", page { alerts(it) })
        tabs.addTab("Устройства", page { devices(it) })
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            add(JButton("Отмена").apply { addActionListener { dispose() } })
            add(JButton("Сохранить").apply { addActionListener { save() }; this@SettingsDialog.rootPane.defaultButton = this })
        }
        contentPane.add(tabs, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        size = Dimension(760, 640)
        setLocationRelativeTo(owner)
        val t = Timer(2000) { syncStatus.text = html(syncText()) }
        t.start()
        addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowClosed(e: java.awt.event.WindowEvent) = t.stop() })
    }

    // ---------------- вкладки ----------------
    private fun camera(p: Form) {
        p.hint("Камера Tapo в той же сети. Логин и пароль — учётная запись камеры: приложение Tapo → камера → ⚙ → " +
            "Расширенные настройки → Учётная запись камеры (не пароль от аккаунта Tapo).")
        p.row("Адрес камеры", host); p.row("Порт RTSP", port); p.row("Логин", user); p.row("Пароль", pass)
        p.row("Качество видео", quality)
        p.hint("Mac берёт у камеры одну трансляцию — и для просмотра, и для анализа. Камера отдаёт видео ограниченному числу " +
            "устройств одновременно: если на других устройствах видео пропадает, выберите «Обычное».")
        p.add(JButton("Проверить подключение").apply { addActionListener { testCamera() } })
        p.add(camStatus)
    }

    private fun general(p: Form) {
        p.check("Уведомлять о плаче (по звуку с камеры)", draft.cryDetect) { draft = draft.copy(cryDetect = it) }
        p.check("Не уведомлять о плаче, пока рядом взрослый", draft.cryIgnoreIfAdult) { draft = draft.copy(cryIgnoreIfAdult = it) }
        p.hint("Работает в обоих режимах. Громкий высокий голос малыша дольше 3 секунд за 10 — уведомление. Нужен включённый микрофон камеры.")
        p.check("Узнавать комнату по картинке с камеры", draft.autoRoom) { draft = draft.copy(autoRoom = it) }
        p.hint("Перенесли камеру — приложение само поймёт, в какой она комнате, и подставит её зоны.")
        p.check("Поворачивать камеру в положение режима", draft.ptzAuto) { draft = draft.copy(ptzAuto = it) }
        p.spin("Возвращать камеру через, с", draft.ptzReturnSec, 3.0, 120.0, 1.0) { draft = draft.copy(ptzReturnSec = it) }
        p.hint("Для поворотных камер. Положение запоминается вместе с зонами — у каждого режима своё. Камеру повернули и оставили — " +
            "через это время она вернётся; не нашлась по координатам — приложение поищет вид комнаты обзором по кругу.")
        p.add(JButton("Повернуть в положение режима сейчас").apply {
            addActionListener { appUi.engine.ptz.alignNow { msg -> SwingUtilities.invokeLater { appUi.window.showInfo(msg.replaceFirstChar { it.uppercase() }) } } }
        })
        p.hint("Версия ${Version.name}. Новая версия проверяется при каждом запуске приложения.")
        p.add(JButton("Проверить обновления").apply { addActionListener { Updater.checkNow(this@SettingsDialog) } })
        p.check("Нейросеть: не путать взрослых и кошек с малышом", draft.detectorEnabled) { draft = draft.copy(detectorEnabled = it) }
        p.spin("Анализ кадров в секунду", draft.analysisFps.toDouble(), 1.0, 10.0, 1.0) { draft = draft.copy(analysisFps = it.toFloat()) }
        p.hint("2 достаточно для обоих режимов. Больше — чуть быстрее реакция, но выше нагрузка на Mac.")
    }

    private fun sleep(p: Form) {
        p.hint("Малыш спит — уведомление, когда он проснулся: двигается в зоне сна дольше заданного. Короткие шевеления во сне не будят.")
        p.spin("Малыш двигается не меньше, с", draft.activeSec, 3.0, 30.0, 1.0) { draft = draft.copy(activeSec = it) }
        p.spin("…за последние, с", draft.windowSec, 10.0, 120.0, 5.0) { draft = draft.copy(windowSec = it) }
        p.spin("Пауза после уведомления, мин", draft.cooldownSec / 60, 1.0, 30.0, 1.0) { draft = draft.copy(cooldownSec = it * 60) }
        p.spin("Чувствительность к движению (из 10)", ((0.0066 - draft.pixelRatio) / 0.0006).coerceIn(1.0, 10.0).let { Math.round(it).toDouble() }, 1.0, 10.0, 1.0) {
            draft = draft.copy(pixelRatio = (0.0066 - 0.0006 * it).toFloat())
        }
        p.spin("Малыш занимает в кадре не больше, %", draft.maxBlobRatio * 100.0, 1.0, 20.0, 1.0) { draft = draft.copy(maxBlobRatio = (it / 100).toFloat()) }
        p.check("Не уведомлять, если в комнате взрослый", draft.suppressIfAdultSec > 0) { draft = draft.copy(suppressIfAdultSec = if (it) Config.ADULT_SUPPRESS_SEC else 0.0) }
        p.add(JButton("Отметить зону сна…").apply { addActionListener { dispose(); owner.openZonesFor(0) } })
        p.add(JButton("Включить режим «Сон»").apply { addActionListener { app.setMode(Mode.SLEEP); draft = draft.copy(mode = Mode.SLEEP); appUi.refresh() } })
    }

    private fun safe(p: Form) {
        p.hint("Малыш бодрствует — уведомление сразу, как только он двигается в опасной зоне: окно, компьютер, розетки, лестница. " +
            "Взрослых и кошек нейросеть исключает (в этом режиме она проверяет кадр каждую секунду).")
        p.spin("Малыш в опасной зоне не меньше, с", draft.safeActiveSec, 0.5, 5.0, 0.5) { draft = draft.copy(safeActiveSec = it) }
        p.spin("Пауза после уведомления, с", draft.safeCooldownSec, 15.0, 600.0, 15.0) { draft = draft.copy(safeCooldownSec = it) }
        p.check("Не уведомлять, пока рядом взрослый", draft.safeSuppressIfAdultSec > 0) { draft = draft.copy(safeSuppressIfAdultSec = if (it) 10.0 else 0.0) }
        p.hint("Опасные зоны у каждой комнаты свои. Отмечайте с запасом: малыш тянется руками раньше, чем доползает.")
        p.add(JButton("Отметить опасные зоны…").apply { addActionListener { dispose(); owner.openZonesFor(2) } })
        p.add(JButton("Включить режим «Безопасная зона»").apply { addActionListener { app.setMode(Mode.SAFE); draft = draft.copy(mode = Mode.SAFE); appUi.refresh() } })
    }

    private fun alerts(p: Form) {
        p.hint("Тревога: уведомление macOS (видно и в Центре уведомлений), красная плашка в окне видеоняни и тихий сигнал.")
        p.check("Показывать окно с камерой поверх всех окон", draft.tvPopup) { draft = draft.copy(tvPopup = it) }
        p.spin("Окно показывается, с", draft.popupSec.toDouble(), 10.0, 120.0, 5.0) { draft = draft.copy(popupSec = it.toInt()) }
        p.check("Звук комнаты в окне уведомления", draft.popupSound) { draft = draft.copy(popupSound = it) }
        p.spin("Громкость сигнала (0 — без звука)", draft.chimeVolume.toDouble(), 0.0, 10.0, 1.0) { draft = draft.copy(chimeVolume = it.toInt()) }
        p.add(JButton("Проверить сигнал").apply { addActionListener { Chime.play(draft.chimeVolume) } })
        p.add(JButton("Проверить уведомление").apply { addActionListener { appUi.testAlert() } })
        p.hint("Если уведомления macOS не появляются: Системные настройки → Уведомления → «Редактор скриптов» — разрешить.")
        p.hint("Mac не уснёт, пока включено наблюдение (экран гаснуть может). Ноутбук держите открытым и на зарядке: " +
            "с закрытой крышкой Mac засыпает и наблюдение останавливается.")
    }

    private fun devices(p: Form) {
        p.hint("ТВ, телефоны и этот Mac в одной Wi-Fi держат одинаковые камеру, комнаты с зонами и настройки режимов. " +
            "Связать нужно один раз; включение наблюдения у каждого устройства своё.")
        syncStatus.text = html(syncText())
        p.add(syncStatus)
        p.add(JButton("Показать код (настройки уже есть на этом Mac)").apply { addActionListener { showCode() } })
        p.add(JButton("Ввести код (взять настройки с другого устройства)").apply { addActionListener { enterCode() } })
        p.add(JButton("Отвязать устройство…").apply { addActionListener { unlink() } })
    }

    // ---------------- действия ----------------
    private fun save() {
        val saved = app.config
        val cfg = draft.copy(
            cameraHost = host.text.trim(), cameraPort = port.text.trim().toIntOrNull() ?: 554,
            cameraUser = user.text.trim(), cameraPass = String(pass.password),
            viewStream = if (quality.selectedIndex == 1) "stream2" else "stream1",
            zones = saved.zones, ignore = saved.ignore, danger = saved.danger, roomName = saved.roomName,
            mode = saved.mode, monitorOn = saved.monitorOn,
        )
        app.updateConfig(cfg)
        appUi.window.showInfo("Настройки сохранены (режим «${cfg.mode.title}»)")
        dispose()
    }

    private fun testCamera() {
        camStatus.text = "Проверяю…"
        val h = host.text.trim(); val pt = port.text.trim().toIntOrNull() ?: 554; val u = user.text.trim(); val pw = String(pass.password)
        Thread {
            val net = runCatching { Socket().use { it.connect(InetSocketAddress(h, pt), 3000) }; true }.getOrDefault(false)
            val pos = if (net && u.isNotEmpty()) runCatching { Onvif(h, u, pw).position() }.getOrNull() else null
            val msg = when {
                !net -> "Камера не отвечает по адресу $h:$pt — проверьте адрес и что Mac в той же сети."
                u.isEmpty() -> "Камера в сети. Введите логин и пароль учётной записи камеры."
                pos != null -> "Камера в сети, логин и пароль подходят, поворот работает."
                else -> "Камера в сети. Поворот не ответил — проверьте логин и пароль (или камера не поворотная)."
            }
            SwingUtilities.invokeLater { camStatus.text = html(msg) }
        }.start()
    }

    private fun syncText(): String {
        val sm = appUi.sync
        if (sm.peers.isEmpty()) return "Пока ни с чем не связано. Этот Mac: «${sm.myName}»."
        val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
        return "Этот Mac: «${sm.myName}». Связано с:\n" + sm.peers.joinToString("\n") { p ->
            "• ${p.name} — " + (if (p.online) "на связи" else "не в сети") + (if (p.lastSync > 0) ", обмен ${fmt.format(Date(p.lastSync))}" else "")
        } + (sm.undeliveredWarning()?.let { "\n\n$it" } ?: "")
    }

    private fun showCode() {
        val sm = appUi.sync
        val code = sm.openPairing()
        val pane = JOptionPane("<html><div style='font-size:28pt'><b>${code.substring(0, 3)} ${code.substring(3)}</b></div><br>" +
            "На другом устройстве: Настройки → «Связать с другим устройством» → «Ввести код» →<br>выберите «${MainWindow.esc(sm.myName)}» и введите этот код." +
            "<br><br>Код одноразовый, действует 3 минуты. Устройства должны быть в одной Wi-Fi сети.</html>",
            JOptionPane.INFORMATION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, arrayOf("Закрыть"))
        val dlg = pane.createDialog(this, "Код для связывания")
        sm.onPaired = { name -> dlg.dispose(); JOptionPane.showMessageDialog(this, "Связано с «$name» — настройки синхронизируются."); syncStatus.text = html(syncText()) }
        dlg.isVisible = true
        sm.closePairing(); sm.onPaired = null
    }

    private fun enterCode() {
        val sm = appUi.sync
        val list = javax.swing.DefaultListModel<SyncManager.Found>()
        val jl = javax.swing.JList(list).apply {
            visibleRowCount = 6
            cellRenderer = javax.swing.DefaultListCellRenderer().let { r ->
                javax.swing.ListCellRenderer<SyncManager.Found> { l, v, i, s, f -> r.getListCellRendererComponent(l, v.name, i, s, f) }
            }
        }
        val t = Timer(1000) {
            val now = sm.found.values.sortedBy { it.name }
            if (now.map { it.id } != (0 until list.size()).map { list[it].id }) { list.clear(); now.forEach { list.addElement(it) } }
        }.apply { start() }
        t.actionListeners.forEach { it.actionPerformed(null) }
        val panel = JPanel(BorderLayout(0, 8)).apply {
            add(JLabel("<html>Ищу видеоняни в сети… Выберите устройство, на котором показан код<br>(приложение там должно быть запущено, оба — в одной Wi-Fi).</html>"), BorderLayout.NORTH)
            add(javax.swing.JScrollPane(jl).apply { preferredSize = Dimension(420, 140) }, BorderLayout.CENTER)
        }
        val r = JOptionPane.showConfirmDialog(this, panel, "Взять настройки с устройства", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        t.stop()
        val f = jl.selectedValue ?: return
        if (r != JOptionPane.OK_OPTION) return
        val code = JOptionPane.showInputDialog(this, "Настройки этого Mac (камера, комнаты и зоны, режимы) заменятся настройками «${f.name}».\n" +
            "Дальше изменения на любом из них будут появляться на обоих.\n\nКод с «${f.name}» (6 цифр):", "Связать", JOptionPane.QUESTION_MESSAGE) ?: return
        syncStatus.text = "Связываю…"
        Thread {
            val err = sm.pairWith(f, code)
            SwingUtilities.invokeLater {
                JOptionPane.showMessageDialog(this, err ?: "Готово: настройки получены с «${f.name}»")
                syncStatus.text = html(syncText())
                if (err == null) dispose()     // настройки пришли — открытые поля устарели
            }
        }.start()
    }

    private fun unlink() {
        val sm = appUi.sync
        val list = sm.peers.toList()
        if (list.isEmpty()) { JOptionPane.showMessageDialog(this, "Связанных устройств нет"); return }
        val name = JOptionPane.showInputDialog(this, "Какое устройство отвязать?", "Отвязать", JOptionPane.QUESTION_MESSAGE, null,
            list.map { it.name }.toTypedArray(), null) as? String ?: return
        list.firstOrNull { it.name == name }?.let { sm.unlink(it.id) }
        syncStatus.text = html(syncText())
    }

    // ---------------- форма ----------------
    private fun html(s: String) = "<html>" + MainWindow.esc(s) + "</html>"

    private fun page(build: (Form) -> Unit): JComponent {
        val f = Form(); build(f)
        val wrap = JPanel(BorderLayout()).apply { add(f, BorderLayout.NORTH); border = BorderFactory.createEmptyBorder(12, 16, 12, 16) }
        return javax.swing.JScrollPane(wrap, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply { border = null; verticalScrollBar.unitIncrement = 16 }
    }

    /** Колонка: подпись — поле, флажки, подсказки мелким шрифтом, кнопки. */
    private class Form : JPanel(GridBagLayout()) {
        private var y = 0
        private fun c(x: Int, w: Int = 1, fill: Int = GridBagConstraints.NONE) = GridBagConstraints().apply {
            gridx = x; gridy = y; gridwidth = w; anchor = GridBagConstraints.WEST; this.fill = fill; insets = Insets(4, 0, 4, 8); weightx = if (x == 1) 1.0 else 0.0
        }
        fun row(label: String, field: Component) { add(JLabel(label), c(0)); add(field, c(1)); y++ }
        fun add(comp: JComponent) { add(comp, c(0, 2)); y++ }
        fun hint(text: String) {
            add(JLabel("<html><div style='width:520px'>${MainWindow.esc(text)}</div></html>").apply {
                font = font.deriveFont(Font.PLAIN, 11.5f); foreground = java.awt.Color(0x8A, 0x90, 0xA0)
            }, c(0, 2, GridBagConstraints.HORIZONTAL)); y++
        }
        fun check(label: String, v: Boolean, on: (Boolean) -> Unit) { add(JCheckBox(label, v).apply { addActionListener { on(isSelected) } }) }
        fun spin(label: String, v: Double, min: Double, max: Double, step: Double, on: (Double) -> Unit) {
            val s = JSpinner(SpinnerNumberModel(v.coerceIn(min, max), min, max, step))
            if (step >= 1.0) (s.editor as JSpinner.NumberEditor).format.applyPattern("0")
            s.addChangeListener { on((s.value as Number).toDouble()) }
            row(label, s)
        }
    }
}
