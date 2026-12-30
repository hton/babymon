package app.babymon.tv.android

import app.babymon.tv.android.StatusIcons.icon
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import app.babymon.tv.core.PtzController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Главный экран: живое видео 2K (аппаратное декодирование), строка состояния, кнопки.
 * Любая кнопка пульта показывает панель; «Разметка» — кадр анализа с зонами и найденными объектами.
 */
@OptIn(UnstableApi::class)
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var analysisView: ImageView
    private lateinit var statusText: TextView
    private lateinit var centerText: TextView
    private lateinit var alertText: TextView
    private lateinit var panel: LinearLayout
    private lateinit var btnAnalysis: View
    private lateinit var btnRoom: TextView
    private var showAnalysis = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        current = this
        MonitorService.start(this)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = false; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            isFocusable = false
        }
        analysisView = ImageView(this).apply { visibility = View.GONE; scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        statusText = TextView(this).apply {
            textSize = 16f; setTextColor(Color.WHITE); setBackgroundColor(0xB0000000.toInt())
            setPadding(Ui.dp(context, 20), Ui.dp(context, 10), Ui.dp(context, 20), Ui.dp(context, 10))
        }
        centerText = TextView(this).apply {
            textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; visibility = View.GONE
            setBackgroundColor(0xC0000000.toInt()); setPadding(Ui.dp(context, 32), Ui.dp(context, 24), Ui.dp(context, 32), Ui.dp(context, 24))
        }
        alertText = TextView(this).apply {
            textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; visibility = View.GONE
            setBackgroundColor(0xE0B00020.toInt()); setPadding(Ui.dp(context, 32), Ui.dp(context, 16), Ui.dp(context, 32), Ui.dp(context, 16))
        }
        btnAnalysis = Ui.button(this, "Разметка") { toggleAnalysis() }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, 0, 0, Ui.dp(context, 8))
            fun gap() = View(context).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 10), 1) }
            btnRoom = Ui.button(context, "") { chooseRoom() }
            btnMode = Ui.button(context, "") { chooseMode() }
            btnPower = Ui.button(context, "") { togglePower() }.apply { foreground = powerIcon; minWidth = Ui.dp(context, 104) }
            addView(btnPower); addView(gap())
            addView(btnMode); addView(gap())
            addView(btnAnalysis); addView(gap())
            btnListen = Ui.button(context, "🔊 Слушать") { toggleListen() }
            addView(btnListen); addView(gap())
            addView(btnRoom); addView(gap())
            addView(Ui.button(context, "Зоны") { startActivity(Intent(context, ZoneEditorActivity::class.java)) }); addView(gap())
            addView(Ui.button(context, "Настройки") { startActivity(Intent(context, SettingsActivity::class.java)) }); addView(gap())
            addView(Ui.button(context, "Выход") { Dialogs.confirmExit(this@MainActivity) })
            // 7 кнопок в ширину экрана: чуть компактнее
            for (i in 0 until childCount) (getChildAt(i) as? TextView)?.apply {
                textSize = 15f; setPadding(Ui.dp(context, 14), paddingTop, Ui.dp(context, 14), paddingBottom)
            }
            // выбор ходит по кругу: с «Выход» вправо — на ВКЛ/ВЫКЛ, с ВКЛ/ВЫКЛ влево — на «Выход»
            val first = getChildAt(0); val last = getChildAt(childCount - 1)
            for (v in listOf(first, last)) if (v.id == View.NO_ID) v.id = View.generateViewId()
            first.nextFocusLeftId = last.id; last.nextFocusRightId = first.id
            // запоминаем кнопку с фокусом: панель снова откроется на ней (в первый раз — ВКЛ/ВЫКЛ)
            viewTreeObserver.addOnGlobalFocusChangeListener { _, now -> if (now != null && now.parent === this) lastPanelFocus = now }
        }
        if (Platform.tv) {
            val bottom = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(panel); addView(statusText)
            }
            root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
            root.addView(analysisView, FrameLayout.LayoutParams(-1, -1))
            root.addView(centerText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            root.addView(alertText.apply { setOnClickListener { ui.removeCallbacks(hideAlert); visibility = View.GONE } },
                FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            setContentView(root)
        } else setContentView(phoneLayout(root))
        handleAlertIntent(intent)
        if (Platform.tv) Dialogs.offerOverlayOnce(this) else PhoneAlerts.askPermissions(this)
    }

    /**
     * Телефон (вертикально): сверху видео 16:9, под ним состояние, ниже — кнопки в два столбца.
     * Касание видео — на весь экран (горизонтально), ещё касание — обратно.
     */
    private fun phoneLayout(video: FrameLayout): View {
        video.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        video.addView(analysisView, FrameLayout.LayoutParams(-1, -1))
        video.addView(centerText.apply { textSize = 15f }, FrameLayout.LayoutParams(-1, -1))
        video.addView(alertText.apply {
            textSize = 20f
            setOnClickListener { ui.removeCallbacks(hideAlert); visibility = View.GONE }    // касание — скрыть
        }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        video.setOnClickListener { toggleFullscreen() }
        videoBox = video
        statusText.apply { textSize = 15f; setBackgroundColor(Ui.BG); setTextColor(0xFFE0E4EC.toInt()) }
        val buttons = ArrayList<View>()
        for (i in 0 until panel.childCount) panel.getChildAt(i).takeIf { it is TextView }?.let { buttons.add(it) }
        panel.removeAllViews()
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(context, 10), 0, Ui.dp(context, 10), Ui.dp(context, 10)) }
        buttons.chunked(2).forEach { pair ->
            grid.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                pair.forEachIndexed { i, b ->
                    (b as TextView).apply { textSize = 16f; minHeight = Ui.dp(context, 52) }
                    addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        topMargin = Ui.dp(context, 8); if (i == 1) leftMargin = Ui.dp(context, 8)
                    })
                }
                if (pair.size == 1) addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = Ui.dp(context, 8) })
            })
        }
        val below = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusText, LinearLayout.LayoutParams(-1, -2))
            addView(grid, LinearLayout.LayoutParams(-1, -2))
        }
        phoneBelow = android.widget.ScrollView(this).apply { addView(below); setBackgroundColor(Ui.BG) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG)
            val w = resources.displayMetrics.widthPixels
            addView(video, LinearLayout.LayoutParams(-1, w * 9 / 16))
            addView(phoneBelow, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }

    private var videoBox: FrameLayout? = null
    private var phoneBelow: View? = null
    private var fullscreen = false

    private fun toggleFullscreen() {
        val box = videoBox ?: return
        fullscreen = !fullscreen
        requestedOrientation = if (fullscreen) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        phoneBelow?.visibility = if (fullscreen) View.GONE else View.VISIBLE
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (fullscreen) View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY else 0
        box.post { relayoutVideo() }
    }

    private fun relayoutVideo() {
        val box = videoBox ?: return
        val w = resources.displayMetrics.widthPixels
        box.layoutParams = (box.layoutParams as LinearLayout.LayoutParams).apply {
            if (fullscreen) { height = 0; weight = 1f } else { height = w * 9 / 16; weight = 0f }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        relayoutVideo()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreen) toggleFullscreen() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Переход в другую комнату — сразу, с её зонами. Новая комната — сразу в редактор зон. */
    private var shownNewPlace = 0
    private lateinit var btnMode: TextView
    private lateinit var btnPower: TextView
    private val powerIcon = PowerIcon()

    /** ⏸ — пауза наблюдения: только видео и поворот камеры, без уведомлений. */
    private fun togglePower() {
        val app = BabymonApp.of(this)
        val on = !app.config.monitorOn
        app.setMonitoring(on)
        updatePower()
        Toast.makeText(this, if (on) "Наблюдение продолжается" else "Пауза: уведомлений не будет, видео показывается", Toast.LENGTH_SHORT).show()
    }

    private fun updatePower() {
        val on = BabymonApp.of(this).config.monitorOn
        powerIcon.on = on
        btnPower.contentDescription = if (on) "Слежение включено — нажмите для паузы" else "Слежение на паузе — нажмите, чтобы включить"
    }

    /** Режим наблюдения: «Сон» (проснулся ли) или «Безопасная зона» (не полез ли в опасное место). */
    private fun chooseMode() {
        val app = BabymonApp.of(this)
        val pad = Ui.dp(this, 20)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, pad / 2) }
        lateinit var dlg: android.app.AlertDialog
        var first: View? = null
        for (m in Mode.values()) {
            val current = m == app.config.mode
            // большой пункт: название + что делает и когда уведомляет
            val b = Ui.button(this, "") { dlg.dismiss(); pickMode(m) }.apply {
                text = android.text.SpannableStringBuilder().apply {
                    val t = (if (current) "✓ " else "") + "${m.icon} ${m.title}"
                    append(t, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0)
                    setSpan(android.text.style.RelativeSizeSpan(1.2f), 0, t.length, 0)
                    append("\n").append(m.description)
                }
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(Ui.dp(context, 24), Ui.dp(context, 14), Ui.dp(context, 24), Ui.dp(context, 14))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(context, 10) }
            }
            col.addView(b)
            if (current) first = b
        }
        col.addView(Ui.button(this, "⚙ Настройки режимов") {
            dlg.dismiss()
            startActivity(Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_TAB, if (app.config.mode == Mode.SAFE) SettingsActivity.TAB_SAFE else SettingsActivity.TAB_SLEEP))
        })
        dlg = android.app.AlertDialog.Builder(this).setTitle("Режим наблюдения").setView(col).create()
        dlg.setOnShowListener { (first ?: col.getChildAt(0)).requestFocus() }
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * if (Platform.tv) 0.62 else 0.94).toInt(), -2)
    }

    private fun pickMode(m: Mode) {
        val app = BabymonApp.of(this)
        app.setMode(m)
        val noDanger = m == Mode.SAFE && app.config.danger.count() == 0
        if (noDanger) {
            android.app.AlertDialog.Builder(this).setTitle("Отметьте опасные зоны")
                .setMessage("В комнате «${app.config.roomName}» ещё нет опасных зон (окно, компьютер, розетки). " +
                    "Без них режим не сможет предупредить. Отметить сейчас?")
                .setPositiveButton("Отметить") { _, _ -> startActivity(Intent(this, ZoneEditorActivity::class.java)) }
                .setNegativeButton("Позже", null).show().let { with(Dialogs) { it.focusPositive() } }
        } else android.widget.Toast.makeText(this, "Режим: ${m.title}", android.widget.Toast.LENGTH_SHORT).show()
    }
    private lateinit var btnListen: TextView

    /** Звук комнаты через динамики ТВ. Идёт из потока анализа — поэтому слышно и после выхода с этого экрана (поверх YouTube). */
    private fun toggleListen() {
        val svc = MonitorService.instance ?: return
        svc.listening = !svc.listening
        updateListenButton()
        android.widget.Toast.makeText(this, if (svc.listening) Platform.pick("Звук комнаты включён — слышно и в других приложениях. Выключить — эта же кнопка",
            "Звук комнаты включён, пока приложение на экране. В фоне и с погасшим экраном — тишина, плач по-прежнему отслеживается")
            else "Звук комнаты выключен", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun updateListenButton() {
        btnListen.text = if (MonitorService.instance?.listening == true) "🔇 Не слушать" else "🔊 Слушать"
    }

    private fun chooseRoom(title: String = "Где сейчас камера?") = Dialogs.chooseRoom(this, title, onPick = { name ->
        val app = BabymonApp.of(this)
        val room = app.rooms().firstOrNull { it.name == name }
        val ptz = MonitorService.instance?.ptz
        if (room != null && ptz != null && app.config.ptzAuto && room.views[app.config.mode.name] != null) {
            // у комнаты есть сохранённое положение камеры: сначала повернуть туда (с обзором, если вид не совпал);
            // вид запоминаем только когда камера на месте — иначе повёрнутый вид испортил бы узнавание комнаты
            app.switchRoom(name, manual = false)
            app.clearRoomNotice()
            android.widget.Toast.makeText(this, "Комната «$name»: поворачиваю камеру в сохранённое положение…", android.widget.Toast.LENGTH_LONG).show()
            ptz.alignNow { r ->
                if (r.startsWith("камера в положении") || r.startsWith("камера на месте") || r.startsWith("нашёл") || r == PtzController.LIGHT_CHANGED) app.switchRoom(name)
                android.widget.Toast.makeText(this, r.replaceFirstChar { it.uppercase() }, android.widget.Toast.LENGTH_LONG).show()
            }
        } else if (room != null) {
            app.switchRoom(name)
            android.widget.Toast.makeText(this, "Комната «$name»: зоны загружены", android.widget.Toast.LENGTH_SHORT).show()
        } else {
            app.saveRoom(name, GridMask(), GridMask())
            startActivity(Intent(this, ZoneEditorActivity::class.java))
        }
    }, onDelete = { BabymonApp.of(this).deleteRoom(it) }, onReturn = returnCamera(), onRemember = rememberView())

    /**
     * «Камера стоит правильно»: эталоны вида положения текущего режима заменяются нынешним видом, и камера снимает
     * карту места (круг по комнате) — по ней потом находит это положение, даже если её координаты сместились.
     */
    private fun rememberView(): (() -> Unit)? {
        val app = BabymonApp.of(this)
        val svc = MonitorService.instance ?: return null
        if (svc.ptz?.available != true || app.rooms().firstOrNull { it.name == app.config.roomName }?.views?.get(app.config.mode.name) == null) return null
        return {
            android.app.AlertDialog.Builder(this).setTitle("Камера стоит правильно?")
                .setMessage("Запомню нынешний вид для комнаты «${app.config.roomName}» и сниму карту комнаты: камера сделает круг " +
                    "(около 2 минут, анализ на это время на паузе) и вернётся сюда. Лучше, чтобы в кадре никого не было. " +
                    "Карта нужна отдельно для дня и для ночи — снимите её и при свете, и в темноте.")
                .setPositiveButton("Снять карту") { _, _ ->
                    android.widget.Toast.makeText(this, "Запоминаю вид и снимаю карту — камера сделает круг…", android.widget.Toast.LENGTH_LONG).show()
                    svc.ptz.buildMap { r -> android.widget.Toast.makeText(applicationContext, r, android.widget.Toast.LENGTH_LONG).show() }
                }
                .setNegativeButton("Отмена", null).show()
        }
    }

    /** «Повернуть камеру обратно»: есть поворотная камера и сохранённое положение текущей комнаты. */
    private fun returnCamera(): (() -> Unit)? {
        val app = BabymonApp.of(this)
        val ptz = MonitorService.instance?.ptz ?: return null
        if (ptz.available != true || app.rooms().firstOrNull { it.name == app.config.roomName }?.views?.get(app.config.mode.name) == null) return null
        return {
            android.widget.Toast.makeText(this, "Ищу положение комнаты «${app.config.roomName}»…", android.widget.Toast.LENGTH_LONG).show()
            ptz.alignNow { r -> android.widget.Toast.makeText(this, r.replaceFirstChar { it.uppercase() }, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleAlertIntent(intent) }

    private fun handleAlertIntent(i: Intent?) {
        val title = i?.getStringExtra(EXTRA_ALERT_TITLE) ?: return
        showAlert(title, i.getStringExtra(EXTRA_ALERT_TEXT) ?: "", BabymonApp.of(this).config.popupSec)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        MonitorService.start(this)      // окно на экране — теперь Android разрешает запуск службы
        Updater.resume(this)
        Updater.checkOnStart(this)
        startPlayer()
        showPanel()
        ui.post(tick)
        ui.postDelayed(viewWatch, 2000)
    }

    override fun onStop() {
        visible = false
        ui.removeCallbacks(tick); ui.removeCallbacks(viewWatch); ui.removeCallbacks(restartView)
        player?.release(); player = null
        super.onStop()
    }

    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }

    private fun startPlayer() {
        player?.release()
        val cfg = BabymonApp.of(this).config
        if (cfg.cameraUser.isEmpty()) { player = null; return }
        player = ExoPlayer.Builder(this).setLoadControl(lowLatencyLoadControl()).build().apply {
            volume = 0f      // звук комнаты — кнопкой «Слушать» (из потока анализа, чтобы не было эха из двух плееров)
            setMediaSource(rtspMediaSource(cfg.rtspUrl(cfg.viewStream)))
            playWhenReady = true
            addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    android.util.Log.w("Babymon", "живое видео: ${error.errorCodeName} — переподключаюсь")
                    viewNotice = "Нет видео: камера показывает видео ограниченному числу устройств одновременно.\nЗакройте приложение или Tapo на другом устройстве — видео появится само."
                    ui.removeCallbacks(restartView); ui.postDelayed(restartView, 3000)
                }
            })
            prepare()
        }
        player?.setVideoFrameMetadataListener { _, _, _, _ -> viewFrameAt = android.os.SystemClock.elapsedRealtime() }
        playerView.player = player
        viewStartedAt = android.os.SystemClock.elapsedRealtime()
    }

    // ---- самовосстановление живого видео: ошибка или видео не идёт 8 с — переподключаемся ----
    @Volatile private var viewNotice: String? = null
    private val restartView = Runnable { if (visible) startPlayer() }

    /** Когда пришёл последний кадр живого видео (плеер сообщает о каждом кадре перед показом). */
    @Volatile private var viewFrameAt = 0L
    private var viewStartedAt = 0L

    private val viewWatch = object : Runnable {
        override fun run() {
            if (player != null) {
                val now = android.os.SystemClock.elapsedRealtime()
                val since = maxOf(viewFrameAt, viewStartedAt)
                if (now - viewFrameAt < 3000) viewNotice = null
                // позиция плеера идёт и без кадров (живой поток), поэтому смотрим на сами кадры
                if (now - since > 8000) {
                    android.util.Log.w("Babymon", "живое видео: кадров нет 8 с — переподключаюсь")
                    viewNotice = "Нет видео: камера показывает видео ограниченному числу устройств одновременно.\nЗакройте приложение или Tapo на другом устройстве — видео появится само."
                    startPlayer()
                }
            }
            ui.postDelayed(this, 2000)
        }
    }

    private fun toggleAnalysis() {
        showAnalysis = !showAnalysis
        analysisView.visibility = if (showAnalysis) View.VISIBLE else View.GONE
        (btnAnalysis as TextView).text = if (showAnalysis) "Живое видео" else "Разметка"
    }

    private var analysisBmp: android.graphics.Bitmap? = null

    private val tick = object : Runnable {
        override fun run() {
            val svc = MonitorService.instance
            val cfg = BabymonApp.of(this@MainActivity).config
            val st = svc?.status
            val m = svc?.monitor
            val active = m?.tracker?.activeSeconds ?: 0.0
            val eff = m?.cfg ?: cfg.effective()
            val bars = (active / eff.activeSec * 10).toInt().coerceIn(0, 10)
            val last = st?.lastAlertAt?.takeIf { it > 0 }?.let { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) }
            val sep = if (Platform.tv) "   |   " else " · "     // телефон: одна строка (раньше — каждая часть с новой)
            val px = statusText.textSize
            statusText.text = android.text.SpannableStringBuilder().apply {
                // камера: значок — зелёный, если есть связь; иначе серый и причина
                icon(StatusIcons.camera(st?.connected == true), px)
                if (st?.connected != true) append(" ").append(st?.stream ?: "запуск…")
                val sep0 = if (st?.connected == true) "  " else sep        // за одним значком — в той же строке
                // карта комнаты: ☀ — виды для цветной картинки, ☾ — для ИК (серые — нет); где камера по картинке
                val ptz = svc?.ptz?.takeIf { it.available == true }
                if (ptz != null) {
                    val l = ptz.lights
                    append("  ")
                    if (l == null) append("карты нет")
                    else {
                        fun mark(ch: String, on: Boolean) { val i = length; append(ch); setSpan(android.text.style.ForegroundColorSpan(if (on) 0xFFFFCC00.toInt() else StatusIcons.GRAY), i, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                        mark("☀", l.first); mark("☾", l.second)
                    }
                    ptz.place.takeIf { it.isNotEmpty() }?.let { append(" ").append(it) }
                }
                if (!cfg.monitorOn) append(sep0).append("⏸ Пауза")
                else if (cfg.mode == Mode.SAFE) {
                    if (cfg.danger.count() == 0) append(sep0).append("⚠ опасные зоны не отмечены — кнопка «Зоны»")
                    else append(sep0).append("У опасных зон: ").append("●".repeat(bars)).append("○".repeat(10 - bars))
                } else {
                    append(sep0).append("Малыш: ").append("●".repeat(bars)).append("○".repeat(10 - bars))
                    append("  ${"%.0f".format(active)}/${eff.activeSec.toInt()} с")
                }
                st?.sound?.takeIf { it.isNotEmpty() }?.let { append(sep).append("Звук: $it") }
                if (svc?.listening == true) append(" 🔊")
                append(sep); icon(StatusIcons.bell(m?.alerts ?: 0), px)
                if (last != null) append(" последнее $last")
                st?.cameraNotice?.takeIf { it.isNotEmpty() }?.let { append("\n").append(it) }
                st?.privacyNotice?.takeIf { it.isNotEmpty() && st.cameraNotice.isEmpty() }?.let { append("\n").append(it) }
                st?.roomNotice?.takeIf { it.isNotEmpty() }?.let { append("\n").append(it) }
            }
            // камера в незнакомом месте — один раз спрашиваем, где она (если экран открыт и диалогов нет)
            if (st != null && st.newPlaceId != shownNewPlace && st.roomNotice.isNotEmpty() && hasWindowFocus()) {
                shownNewPlace = st.newPlaceId
                chooseRoom("Камера в незнакомом месте. Где она сейчас?")
            }
            btnRoom.text = "Комната: ${cfg.roomName}"
            btnMode.text = "${cfg.mode.icon} Режим"
            updatePower()
            updateListenButton()
            val vn = viewNotice
            if (cfg.cameraUser.isNotEmpty() && vn != null) { centerText.text = vn; centerText.visibility = View.VISIBLE }
            else if (cfg.cameraUser.isEmpty()) {
                centerText.text = if (Platform.tv) "Камера не настроена\n\nОткройте «Настройки» и введите адрес камеры,\nлогин и пароль учётной записи камеры (Tapo → Расширенные → Учётная запись камеры)"
                    else "Камера не настроена\n\n«Настройки» → адрес камеры, логин и пароль\n(Tapo → Расширенные → Учётная запись камеры)"
                centerText.visibility = View.VISIBLE
            } else centerText.visibility = View.GONE
            // разметка: новый кадр раз в 0,4 с — прежний (≈ 1 МБ) освобождаем сразу, не дожидаясь сборщика мусора
            if (showAnalysis) svc?.snapshotBitmap(annotate = true)?.let { b ->
                val old = analysisBmp
                analysisView.setImageBitmap(b); analysisBmp = b
                old?.recycle()
            }
            ui.postDelayed(this, if (showAnalysis) 400 else 1000)
        }
    }

    fun showAlert(title: String, text: String, sec: Int) {
        alertText.text = "👶 $title   $text" + Platform.pick("   (любая кнопка — скрыть)", "   ✕")
        alertText.visibility = View.VISIBLE
        ui.removeCallbacks(hideAlert)
        ui.postDelayed(hideAlert, sec * 1000L)
    }

    private val hideAlert = Runnable { alertText.visibility = View.GONE }
    /** Последняя кнопка панели с фокусом. */
    private var lastPanelFocus: View? = null
    private val hidePanel = Runnable { if (!panel.hasFocus()) return@Runnable; panel.visibility = View.GONE; statusText.requestFocus() }

    private fun showPanel() {
        val target = lastPanelFocus?.takeIf { it.visibility == View.VISIBLE && it.isEnabled } ?: btnPower
        if (panel.visibility != View.VISIBLE) { panel.visibility = View.VISIBLE; target.requestFocus() }
        if (!panel.hasFocus()) target.requestFocus()
        ui.removeCallbacks(hidePanel)
        ui.postDelayed(hidePanel, 10_000)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // баннер уведомления: первое нажатие любой кнопки пульта его скрывает
        if (alertText.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_UP) { ui.removeCallbacks(hideAlert); alertText.visibility = View.GONE }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_BACK) {
            val wasHidden = panel.visibility != View.VISIBLE
            showPanel()
            if (wasHidden) return true   // первое нажатие только показывает панель
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        const val EXTRA_ALERT_TITLE = "alert_title"
        const val EXTRA_ALERT_TEXT = "alert_text"
        @Volatile var visible = false
        @Volatile var current: MainActivity? = null
    }
}
