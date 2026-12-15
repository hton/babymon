package app.babymon.tv.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.babymon.tv.core.Config
import app.babymon.tv.core.Mode

/**
 * Все настройки — на экране ТВ, управление пультом. Вкладки:
 *  «Камера» — адрес и учётная запись, комнаты, поворот;
 *  «Уведомления» — окно на ТВ / тревога на телефоне, Telegram, плач;
 *  «Сон» и «Безопасная зона» — настройки каждого режима;
 *  «Система» — подключение телефона, синхронизация, нейросеть, нагрузка, версия.
 * Изменения во всех вкладках применяются одной кнопкой «Сохранить».
 */
class SettingsActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var draft: Config
    private lateinit var host: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var token: EditText
    private lateinit var chats: EditText
    private lateinit var camStatus: TextView
    private lateinit var chatHint: TextView
    private lateinit var addChat: View
    private lateinit var overlayBtn: TextView
    private lateinit var syncStatus: TextView
    private lateinit var scroll: ScrollView
    private val tabs = ArrayList<Pair<TextView, LinearLayout>>()
    private var currentTab = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        draft = BabymonApp.of(this).config

        val camera = page(); val alerts = page(); val sleep = page(); val safe = page(); val system = page()
        buildCamera(camera); buildAlerts(alerts); buildSleep(sleep); buildSafe(safe); buildSystem(system)

        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, Ui.dp(context, 12)) }
        val names = if (Platform.tv) listOf("📷 Камера", "🔔 Уведомления", "🌙 Сон", "🛡 Безопасная зона", "⚙ Система")
            else listOf("📷 Камера", "🔔 Уведомления", "🌙 Сон", "🛡 Безоп. зона", "⚙ Система")
        listOf(camera, alerts, sleep, safe, system).forEachIndexed { i, content ->
            val b = Ui.button(this, names[i]) { showTab(i) }
            if (i > 0) tabBar.addView(gap())
            if (Platform.phone) { b.textSize = 14f; b.setPadding(Ui.dp(this, 8), b.paddingTop, Ui.dp(this, 8), b.paddingBottom) }
            tabBar.addView(b)
            tabs.add(b to content)
        }
        // вкладок пять — на узком экране строку листаем вбок
        val tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(tabBar)
        }
        scroll = ScrollView(this).apply {
            isFocusable = false; descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(context, 12), 0, 0)
            addView(Ui.button(context, "Сохранить") { save() })
            addView(gap())
            addView(Ui.button(context, "Отмена") { finish() })
            if (Platform.tv) { addView(gap()); addView(Ui.hint(context, "Сохранение применяет изменения всех вкладок")) }
        }
        setContentView(Ui.screen(this).apply {
            addView(tabScroll); addView(scroll); addView(buttons)
        })
        // вкладка текущего режима — по запросу (из главного экрана), иначе «Камера»
        showTab(intent.getIntExtra(EXTRA_TAB, 0))
        tabs[currentTab].first.post { tabs[currentTab].first.requestFocus() }
    }

    private fun page() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(this@SettingsActivity, 12), 1) }

    private fun showTab(i: Int) {
        currentTab = i.coerceIn(0, tabs.size - 1)
        tabs.forEachIndexed { j, (b, _) -> b.alpha = if (j == currentTab) 1f else 0.6f; b.isSelected = j == currentTab }
        scroll.removeAllViews()
        scroll.addView(tabs[currentTab].second)
        scroll.scrollTo(0, 0)
    }

    // ---------------- «Камера» ----------------
    private fun buildCamera(col: LinearLayout) {
        col.addView(Ui.title(this, "Камера"))
        camStatus = Ui.hint(this, "")
        col.addView(camStatus)
        Ui.textField(this, "Адрес камеры (IP)", draft.cameraHost, number = true).let { (row, e) -> host = e; col.addView(row) }
        Ui.textField(this, "Логин учётной записи камеры", draft.cameraUser).let { (row, e) -> user = e; col.addView(row) }
        Ui.textField(this, "Пароль учётной записи камеры", draft.cameraPass, password = true).let { (row, e) -> pass = e; col.addView(row) }
        col.addView(Ui.hint(this, "Tapo: камера → ⚙ → Расширенные настройки → Учётная запись камеры." +
            Platform.pick(" Логин и пароль удобнее ввести с телефона: вкладка «Система» → «Подключить телефон по QR-коду».", "")))

        col.addView(Ui.title(this, "Комнаты"))
        col.addView(Ui.toggle(this, "Узнавать комнату по картинке с камеры", draft.autoRoom) { draft = draft.copy(autoRoom = it) })
        col.addView(Ui.hint(this, "Перенесли камеру — приложение само поймёт, в какой она комнате, и подставит её зоны (для обоих режимов). " +
            "В незнакомом месте спросит, где камера."))
        col.addView(Ui.toggle(this, "Поворачивать камеру в положение режима", draft.ptzAuto) { draft = draft.copy(ptzAuto = it) })
        col.addView(Ui.stepper(this, "Возвращать камеру через, с", draft.ptzReturnSec, 3.0, 120.0, 1.0, { "${it.toInt()}" }) {
            draft = draft.copy(ptzReturnSec = it)
        })
        col.addView(Ui.hint(this, "Для поворотных камер. Положение запоминается вместе с зонами — у каждого режима своё " +
            "(в редакторе зон: «Повернуть камеру»). Камера возвращается в него при смене режима, после перезагрузки камеры " +
            "и если её повернули (например, в приложении Tapo) — через заданное время после остановки. Если вид не совпал (камеру переставили) — " +
            "камера сама ищет его обзором по кругу (до 20 секунд). В Tapo выключите «Отслеживание движения»."))
        col.addView(Ui.button(this, "Повернуть в положение режима сейчас") {
            val ptz = MonitorService.instance?.ptz
            if (ptz == null) Toast.makeText(this, "Наблюдение не запущено", Toast.LENGTH_SHORT).show()
            else { Toast.makeText(this, "Поворачиваю…", Toast.LENGTH_SHORT).show()
                ptz.alignNow { Toast.makeText(this, it.replaceFirstChar { c -> c.uppercase() }, Toast.LENGTH_LONG).show() } }
        })
    }

    // ---------------- «Уведомления» ----------------
    private fun buildAlerts(col: LinearLayout) {
        if (Platform.tv) buildTvAlerts(col) else buildPhoneAlerts(col)

        buildTelegram(if (Platform.tv) col else LinearLayout(this))   // на телефоне Telegram не нужен — поля не показываем

        col.addView(Ui.title(this, "Звук и плач"))
        col.addView(Ui.toggle(this, "Уведомлять о плаче (по звуку с камеры)", draft.cryDetect) { draft = draft.copy(cryDetect = it) })
        col.addView(Ui.toggle(this, "Не уведомлять о плаче, пока рядом взрослый", draft.cryIgnoreIfAdult) { draft = draft.copy(cryIgnoreIfAdult = it) })
        col.addView(Ui.hint(this, "Работает в обоих режимах. Громкий высокий голос малыша дольше 3 секунд за 10 — уведомление, " +
            "даже если его не видно в темноте. Нужен включённый микрофон камеры (приложение Tapo → «Микрофон»)."))
    }

    // ---------------- «Система» ----------------
    private fun buildSystem(col: LinearLayout) {
        if (Platform.tv) {
            col.addView(Ui.title(this, "Телефон"))
            col.addView(Ui.button(this, "📱 Подключить телефон по QR-коду") { openPairing() })
            col.addView(Ui.hint(this, "Токен Telegram-бота и логин/пароль камеры вводятся на телефоне, без пульта."))
        }

        col.addView(Ui.title(this, "Синхронизация устройств"))
        col.addView(Ui.hint(this, "ТВ и телефоны в одной Wi-Fi держат одинаковые камеру, комнаты с зонами и настройки режимов: " +
            "поменяли на одном — появится на остальных. Выключенное устройство получит изменения при следующем запуске."))
        syncStatus = Ui.hint(this, "").apply { setTextColor(0xFFE0E4EC.toInt()) }
        col.addView(syncStatus)
        col.addView(Ui.button(this, "Связать с другим устройством") { SyncDialogs.link(this) { recreate() } }.withTopMargin())
        col.addView(Ui.button(this, "Отвязать устройство") { SyncDialogs.unlink(this) {} }.withTopMargin())

        col.addView(Ui.title(this, "Распознавание взрослых и кошек"))
        col.addView(Ui.toggle(this, "Нейросеть: не путать взрослых и кошек с малышом", draft.detectorEnabled) { draft = draft.copy(detectorEnabled = it) })

        col.addView(Ui.title(this, "Версия приложения"))
        col.addView(Ui.hint(this, "Установлена ${app.babymon.tv.BuildConfig.VERSION_NAME}. Новая версия проверяется при каждом запуске приложения."))
        col.addView(Ui.button(this, "Проверить обновления") { Updater.checkNow(this) })

        col.addView(Ui.title(this, Platform.pick("Нагрузка на приставку", "Нагрузка и батарея")))
        col.addView(Ui.stepper(this, "Анализ кадров в секунду", draft.analysisFps.toDouble(), 1.0, 10.0, 1.0, { "${it.toInt()}" }) {
            draft = draft.copy(analysisFps = it.toFloat())
        })
        col.addView(Ui.hint(this, Platform.pick("Меньше — легче для приставки (YouTube, фильмы). 2 достаточно для обоих режимов.",
            "Меньше — меньше расход батареи и нагрев. 2 достаточно для обоих режимов.")))
    }

    private fun buildTelegram(col: LinearLayout) {
        col.addView(Ui.title(this, "Telegram"))
        col.addView(Ui.toggle(this, "Отправлять уведомления в Telegram", draft.telegramAlerts) { draft = draft.copy(telegramAlerts = it) })
        col.addView(Ui.hint(this, "Выключено — тревоги, плач и сообщения о камере в Telegram не приходят. Бот при этом отвечает на команды (/snap, /status)."))
        Ui.textField(this, "Токен бота (от @BotFather)", draft.telegramToken).let { (row, e) -> token = e; col.addView(row) }
        Ui.textField(this, "chat_id получателей (через запятую)", draft.telegramChatIds.joinToString(", "), number = true).let { (row, e) -> chats = e; col.addView(row) }
        chatHint = Ui.hint(this, "Сохраните токен, напишите боту /start — здесь появится ваш chat_id")
        col.addView(chatHint)
        addChat = Ui.button(this, "Добавить chat_id") { addUnknownChat() }.apply { visibility = View.GONE }
        col.addView(addChat)
        col.addView(Ui.button(this, "Отправить проверочное сообщение") {
            val (t, ids) = token.text.toString().trim() to parseChats()
            if (t.isEmpty() || ids.isEmpty()) toast("Нужны токен и хотя бы один chat_id")
            else { MonitorService.instance?.testTelegram(t, ids); toast("Отправлено — проверьте Telegram") }
        }.withTopMargin())
    }

    private fun buildTvAlerts(col: LinearLayout) {
        col.addView(Ui.title(this, "Уведомления на экране ТВ"))
        col.addView(Ui.toggle(this, "Показывать окно с камерой поверх других приложений", draft.tvPopup) { draft = draft.copy(tvPopup = it) })
        col.addView(Ui.stepper(this, "Окно показывается", draft.popupSec.toDouble(), 10.0, 120.0, 5.0, { "${it.toInt()} с" }) { draft = draft.copy(popupSec = it.toInt()) })
        overlayBtn = Ui.button(this, "") { Dialogs.requestOverlay(this) }.withTopMargin()
        col.addView(overlayBtn)
        col.addView(Ui.toggle(this, "Звук комнаты в окне уведомления", draft.popupSound) { draft = draft.copy(popupSound = it) })
        col.addView(Ui.stepper(this, "Громкость сигнала на ТВ", draft.chimeVolume.toDouble(), 0.0, 10.0, 1.0,
            { if (it == 0.0) "без звука" else "${it.toInt()} из 10" }) { draft = draft.copy(chimeVolume = it.toInt()) })
        col.addView(Ui.button(this, "Проверить сигнал") { SoftChime.play(draft.chimeVolume) }.withTopMargin())
        col.addView(Ui.hint(this, "Тихий мягкий перезвон, если окно поверх приложений выключено. Громкость зависит и от громкости телевизора."))
    }

    private fun buildPhoneAlerts(col: LinearLayout) {
        col.addView(Ui.title(this, "Тревога на телефоне"))
        col.addView(Ui.toggle(this, "Громкая тревога (звук будильника, вибрация, видео на экране блокировки)", draft.tvPopup) {
            draft = draft.copy(tvPopup = it)
        })
        col.addView(Ui.hint(this, "Звук будильника слышен и в беззвучном режиме. Выключено — только обычное уведомление и тихий сигнал, когда приложение открыто."))
        col.addView(Ui.button(this, "Проверить тревогу (через 5 с)") {
            toast("Заблокируйте экран — через 5 секунд будет проверочная тревога")
            ui.postDelayed({ PhoneAlerts.show(applicationContext, "Проверка тревоги", "так выглядит уведомление видеоняни") }, 5000)
        }.withTopMargin())
        overlayBtn = Ui.button(this, "") { PhoneAlerts.requestBattery(this) }.withTopMargin()
        col.addView(overlayBtn)
        col.addView(Ui.hint(this, "Без этого Android может усыпить наблюдение, когда экран выключен. Телефон лучше держать на зарядке."))
        col.addView(Ui.stepper(this, "Плашка на экране приложения", draft.popupSec.toDouble(), 10.0, 120.0, 5.0, { "${it.toInt()} с" }) { draft = draft.copy(popupSec = it.toInt()) })
        col.addView(Ui.stepper(this, "Громкость сигнала в приложении", draft.chimeVolume.toDouble(), 0.0, 10.0, 1.0,
            { if (it == 0.0) "без звука" else "${it.toInt()} из 10" }) { draft = draft.copy(chimeVolume = it.toInt()) })
    }

    // ---------------- «Сон» ----------------
    private fun buildSleep(col: LinearLayout) {
        col.addView(Ui.hint(this, "Малыш спит — уведомление, когда он проснулся: двигается в зоне сна дольше заданного. " +
            "Короткие шевеления во сне не будят."))
        col.addView(Ui.title(this, "Когда присылать уведомление"))
        col.addView(Ui.stepper(this, "Малыш двигается не меньше", draft.activeSec, 3.0, 30.0, 1.0, { "${it.toInt()} с" }) { draft = draft.copy(activeSec = it) })
        col.addView(Ui.stepper(this, "…за последние", draft.windowSec, 10.0, 120.0, 5.0, { "${it.toInt()} с" }) { draft = draft.copy(windowSec = it) })
        col.addView(Ui.stepper(this, "Пауза после уведомления", draft.cooldownSec / 60, 1.0, 30.0, 1.0, { "${it.toInt()} мин" }) { draft = draft.copy(cooldownSec = it * 60) })
        col.addView(Ui.stepper(this, "Чувствительность к движению", sensitivityOf(draft.pixelRatio), 1.0, 10.0, 1.0, { "${it.toInt()} из 10" }) {
            draft = draft.copy(pixelRatio = pixelRatioOf(it))
        })
        col.addView(Ui.stepper(this, "Малыш занимает в кадре не больше", draft.maxBlobRatio * 100.0, 1.0, 20.0, 1.0, { "${it.toInt()} %" }) {
            draft = draft.copy(maxBlobRatio = (it / 100).toFloat())
        })
        col.addView(Ui.toggle(this, "Не уведомлять, если в комнате взрослый", draft.suppressIfAdultSec > 0) {
            draft = draft.copy(suppressIfAdultSec = if (it) Config.ADULT_SUPPRESS_SEC else 0.0)
        })
        col.addView(Ui.title(this, "Зона сна (жёлтая)"))
        col.addView(Ui.hint(this, "Где малыш спит: кроватка, люлька, коврик. Пустая зона — весь кадр."))
        zoneButtons(col, layer = 0)
        col.addView(Ui.button(this, "Включить режим «Сон»") { setMode(Mode.SLEEP) }.withTopMargin())
    }

    // ---------------- «Безопасная зона» ----------------
    private fun buildSafe(col: LinearLayout) {
        col.addView(Ui.hint(this, "Малыш бодрствует — уведомление сразу, как только он двигается в опасной зоне: окно, компьютер, розетки, лестница. " +
            "Взрослых и кошек нейросеть исключает (в этом режиме она проверяет кадр каждую секунду)."))
        col.addView(Ui.title(this, "Когда присылать уведомление"))
        col.addView(Ui.stepper(this, "Малыш в опасной зоне не меньше", draft.safeActiveSec, 0.5, 5.0, 0.5, { "${"%.1f".format(it)} с" }) {
            draft = draft.copy(safeActiveSec = it)
        })
        col.addView(Ui.hint(this, "Меньше — быстрее реакция, но больше ложных тревог (например, от взрослого, которого нейросеть ещё не заметила)."))
        col.addView(Ui.stepper(this, "Пауза после уведомления", draft.safeCooldownSec, 15.0, 600.0, 15.0,
            { if (it < 60) "${it.toInt()} с" else "${"%.1f".format(it / 60).removeSuffix(",0").removeSuffix(".0")} мин" }) {
            draft = draft.copy(safeCooldownSec = it)
        })
        col.addView(Ui.toggle(this, "Не уведомлять, пока рядом взрослый", draft.safeSuppressIfAdultSec > 0) {
            draft = draft.copy(safeSuppressIfAdultSec = if (it) 10.0 else 0.0)
        })
        col.addView(Ui.hint(this, "Взрослый в кадре (последние 10 секунд) — малыш под присмотром. Выключите, если нужно предупреждение даже при взрослых."))
        col.addView(Ui.title(this, "Опасные зоны (красные)"))
        col.addView(Ui.hint(this, "У каждой комнаты свои. Отмечайте с запасом: малыш тянется руками раньше, чем доползает."))
        zoneButtons(col, layer = 2)
        col.addView(Ui.button(this, "Включить режим «Безопасная зона»") { setMode(Mode.SAFE) }.withTopMargin())
    }

    private fun zoneButtons(col: LinearLayout, layer: Int) {
        col.addView(Ui.button(this, Platform.pick("Отметить зоны пультом", "Отметить зоны")) {
            startActivity(Intent(this, ZoneEditorActivity::class.java).putExtra(ZoneEditorActivity.EXTRA_LAYER, layer))
        })
        if (Platform.tv) col.addView(Ui.button(this, "📱 Отметить зоны с телефона (QR)") {
            startActivity(Intent(this, ZonePhoneActivity::class.java))
        }.withTopMargin())
    }

    private fun setMode(m: Mode) {
        draft = draft.copy(mode = m)
        toast("Режим «${m.title}» включится после «Сохранить»")
    }

    // ---------------- общее ----------------
    private var pairingOpened = false

    private fun openPairing() { pairingOpened = true; startActivity(Intent(this, PairingActivity::class.java)) }

    override fun onResume() {
        super.onResume()
        Updater.resume(this)
        if (pairingOpened) { pairingOpened = false; reloadFromConfig() }   // телефон мог прислать токен/пароль
        ui.post(tick)
    }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }

    private val tick = object : Runnable {
        override fun run() {
            val st = MonitorService.instance?.status
            camStatus.text = "Состояние: ${st?.stream ?: "служба не запущена"}"
            syncStatus.text = SyncDialogs.status(this@SettingsActivity)
            overlayBtn.text = if (Platform.tv) {
                if (Settings.canDrawOverlays(this@SettingsActivity)) "✓ Окно поверх других приложений разрешено" else "Разрешить окно поверх других приложений"
            } else if (PhoneAlerts.batteryOk(this@SettingsActivity)) "✓ Работа в фоне разрешена" else "Разрешить работу в фоне (без экономии батареи)"
            // получателя мог добавить бот (первый /start) — подтягиваем в поле
            val savedIds = BabymonApp.of(this@SettingsActivity).config.telegramChatIds
            if (savedIds.any { it !in parseChats() } && !chats.hasFocus()) chats.setText((parseChats() + savedIds).distinct().joinToString(", "))
            val unknown = st?.unknownChat ?: 0L
            if (unknown != 0L && unknown !in parseChats()) {
                chatHint.text = "Боту написал chat_id $unknown — добавить его в получатели?"
                (addChat as TextView).text = "Добавить chat_id $unknown"
                addChat.visibility = View.VISIBLE
            } else addChat.visibility = View.GONE
            ui.postDelayed(this, 1000)
        }
    }

    private fun addUnknownChat() {
        val id = MonitorService.instance?.status?.unknownChat ?: return
        val ids = (parseChats() + id).distinct()
        chats.setText(ids.joinToString(", "))
        toast("Добавлен $id — не забудьте «Сохранить»")
    }

    /** После подключения телефона — показать новые значения в полях. */
    private fun reloadFromConfig() {
        val c = BabymonApp.of(this).config
        draft = draft.copy(telegramToken = c.telegramToken, telegramChatIds = c.telegramChatIds,
            cameraHost = c.cameraHost, cameraUser = c.cameraUser, cameraPass = c.cameraPass)
        host.setText(c.cameraHost); user.setText(c.cameraUser); pass.setText(c.cameraPass)
        token.setText(c.telegramToken); chats.setText(c.telegramChatIds.joinToString(", "))
    }

    private fun parseChats() = chats.text.toString().split(",", " ").mapNotNull { it.trim().toLongOrNull() }

    private fun save() {
        // зоны и комнату могли поменять в редакторе, пока открыт этот экран — берём их из сохранённых настроек
        val saved = BabymonApp.of(this).config
        val cfg = draft.copy(
            cameraHost = host.text.toString().trim(), cameraUser = user.text.toString().trim(), cameraPass = pass.text.toString(),
            telegramToken = token.text.toString().trim(), telegramChatIds = parseChats(),
            zones = saved.zones, ignore = saved.ignore, danger = saved.danger, roomName = saved.roomName,
        )
        BabymonApp.of(this).updateConfig(cfg)
        toast("Сохранено, наблюдение перезапущено (режим «${cfg.mode.title}»)")
        finish()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun <T : View> T.withTopMargin(): T = apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = Ui.dp(this@SettingsActivity, 8) }
    }

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_SLEEP = 2
        const val TAB_SAFE = 3
        // «Чувствительность» 1..10 ↔ доля кадра с движением малыша (0.6% … 0.06%)
        fun pixelRatioOf(s: Double) = (0.0066 - 0.0006 * s).toFloat()
        fun sensitivityOf(r: Float) = ((0.0066 - r) / 0.0006).coerceIn(1.0, 10.0).let { Math.round(it).toDouble() }
    }
}
