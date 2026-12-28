package app.babymon.tv.android

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.babymon.tv.core.GridMask

/**
 * Редактор зон пультом: кадр с камеры + сетка 64×36.
 * Стрелки — курсор (удержание — быстрый ход). OK — отметить/снять клетку.
 * Двойное быстрое нажатие OK — кисть «рисовать» вкл/выкл, тройное — «стирать» вкл/выкл. Кнопка «Кисть»: выкл → рисовать → стирать.
 * Обведённый замкнутый контур закрашивается автоматически.
 * Слои: «Зона малыша» (жёлтый) — где искать движение малыша; «Игнор» (серый) — где движение не учитывать.
 * Комнаты: у каждой свои зоны — камеру можно переносить и не размечать заново.
 */
class ZoneEditorActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var grid: GridEditorView
    private lateinit var roomBtn: TextView
    private lateinit var layerBtn: TextView
    private lateinit var brushBtn: TextView
    private lateinit var info: TextView
    private lateinit var help: TextView
    private lateinit var roomName: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = BabymonApp.of(this).config
        roomName = cfg.roomName
        grid = GridEditorView(this, cfg.zones.copy(), cfg.ignore.copy(), cfg.danger.copy()).apply {
            // сразу нужный слой: из настроек режима — его, иначе слой текущего режима
            layer = intent.getIntExtra(EXTRA_LAYER, if (cfg.mode == app.babymon.tv.core.Mode.SAFE) 2 else 0)
            onChange = { updateInfo() }
            onFilled = { n -> Toast.makeText(context, "Контур замкнут — закрашено $n клеток", Toast.LENGTH_SHORT).show() }
        }

        info = Ui.hint(this, "")
        help = Ui.hint(this, "").apply { textSize = 16f; setTextColor(0xFFE0E4EC.toInt()) }
        roomBtn = Ui.button(this, "") { pickRoom() }
        // слои по кругу: сон → опасно → игнор
        layerBtn = Ui.button(this, "") { grid.layer = when (grid.layer) { 0 -> 2; 2 -> 1; else -> 0 }; grid.invalidate(); updateInfo() }
        brushBtn = Ui.button(this, "") { if (Platform.tv) grid.cycleBrush() else grid.togglePhoneTool() }
        if (Platform.phone) grid.setPhoneTool(1)
        fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 12), 1) }
        if (Platform.phone) { setContentView(phoneLayout()); updateInfo(); return }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false     // иначе кнопки сдвигаются по строке текста
            setPadding(0, Ui.dp(context, 8), 0, 0)
            addView(roomBtn); addView(gap()); addView(layerBtn); addView(gap()); addView(brushBtn); addView(gap())
            addView(Ui.button(context, "Очистить") { grid.current().clear(); grid.invalidate(); updateInfo() }); addView(gap())
            addView(Ui.button(context, "Сохранить") { save() }); addView(gap())
            // значки вместо надписей — чтобы весь ряд влез в ширину экрана
            camBtn = iconButton(DpadIcon(), "Повернуть камеру") { turnCamera() }
            addView(camBtn); addView(gap())
            addView(iconButton(QrIcon(), "Отметить зоны с телефона") {
                phoneOpened = BabymonApp.of(context).config    // что было сохранено до телефона
                startActivity(android.content.Intent(context, ZonePhoneActivity::class.java))
            })
            // надпись не переносится: длинная обрезается «…», а ряд не растёт в высоту и не отнимает место у кадра
            // комната забирает остаток ширины (её название бывает длинным), остальные — по своему размеру
            for (i in 0 until childCount) (getChildAt(i) as? android.widget.Button)?.let { b ->
                b.maxLines = 1; b.ellipsize = android.text.TextUtils.TruncateAt.END
                b.layoutParams = if (b === roomBtn) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-2, -2)
            }
        }
        val col = Ui.screen(this).apply {
            setPadding(Ui.dp(context, 24), Ui.dp(context, 12), Ui.dp(context, 24), Ui.dp(context, 12))
            addView(gridFrame(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(info)
            addView(help)
            addView(buttons)
            ptzBar = buildPtzBar(vertical = false)
            addView(ptzBar)
        }
        normalViews = listOf(help, buttons)
        grid.onBrush = { updateInfo() }
        setContentView(col)
        updateInfo()
        // сначала — поворот камеры (обычно зоны начинают с того, что направляют камеру); к сетке — стрелкой вверх
        camBtn?.requestFocus() ?: grid.requestFocus()
    }

    private var phoneOpened: app.babymon.tv.core.Config? = null
    private var camBtn: View? = null

    /** Кнопка-значок: фокус и нажатие как у обычной, значок рисуется поверх. */
    private fun iconButton(icon: android.graphics.drawable.Drawable, what: String, onClick: () -> Unit) =
        Ui.button(this, "", onClick).apply { foreground = icon; contentDescription = what; minWidth = Ui.dp(context, 72) }

    /** Телефон (горизонтально): кадр с сеткой слева на всю высоту, кнопки — столбцом справа. */
    private fun phoneLayout(): View {
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 8), 0, 0, 0)
            fun add(v: View) = addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(context, 6) })
            listOf(roomBtn, layerBtn, brushBtn).forEach { add(it) }
            add(Ui.button(context, "Очистить слой") { grid.current().clear(); grid.invalidate(); updateInfo() })
            add(Ui.button(context, "Сохранить") { save() })
            add(Ui.button(context, "↻ Повернуть камеру") { turnCamera() })
            add(info.apply { textSize = 12f }); add(help.apply { textSize = 12f })
            for (i in 0 until childCount) (getChildAt(i) as? android.widget.Button)?.apply {
                textSize = 14f; setPadding(Ui.dp(context, 8), Ui.dp(context, 6), Ui.dp(context, 8), Ui.dp(context, 6)); minHeight = Ui.dp(context, 42)
            }
            normalViews = (0 until childCount).map { getChildAt(it) }.filter { it !== info }
            ptzBar = buildPtzBar(vertical = true)
            add(ptzBar)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Ui.BG)
            setPadding(Ui.dp(context, 8), Ui.dp(context, 8), Ui.dp(context, 8), Ui.dp(context, 8))
            addView(gridFrame(), LinearLayout.LayoutParams(0, -1, 1f))
            addView(android.widget.ScrollView(context).apply { addView(side) }, LinearLayout.LayoutParams(Ui.dp(context, 210), -1))
        }
    }

    companion object { const val EXTRA_LAYER = "layer" }

    override fun onResume() {
        MonitorService.instance?.ptz?.hold(true)     // камеру настраивают здесь — не возвращать её
        super.onResume()
        val before = phoneOpened
        if (before != null) {
            phoneOpened = null
            val c = BabymonApp.of(this).config
            // зоны сохранили с телефона — показываем их; если нет — оставляем несохранённые правки с пульта
            val changed = c.roomName != before.roomName || c.zones.encode() != before.zones.encode() ||
                c.ignore.encode() != before.ignore.encode() || c.danger.encode() != before.danger.encode()
            if (changed) { roomName = c.roomName; grid.load(c.zones, c.ignore, c.danger); updateInfo() }
        }
        ui.post(refresh)
    }
    override fun onPause() { ui.removeCallbacks(refresh); MonitorService.instance?.ptz?.hold(false); super.onPause() }

    /** Кадр обновляется раз в секунду — видно, где сейчас малыш и мебель. */
    private val refresh = object : Runnable {
        override fun run() {
            MonitorService.instance?.snapshotBitmap(annotate = false)?.let { grid.setFrame(it) }
            ui.postDelayed(this, 1000)
        }
    }

    private fun updateInfo() {
        roomBtn.text = "Комната: $roomName"
        layerBtn.text = "Слой: " + when (grid.layer) { 0 -> "сон"; 2 -> "опасно"; else -> "игнор" }
        brushBtn.text = if (Platform.phone) (if (grid.brush == 2) "Палец: стирает" else "Палец: рисует")
            else when (grid.brush) { 1 -> "Кисть: рисовать"; 2 -> "Кисть: стирать"; else -> "Кисть: выкл" }
        info.text = "Зона сна (жёлтая): ${grid.zones.count()} клеток (пусто = весь кадр) · Опасные зоны (красные): ${grid.danger.count()} · " +
            "Игнор (серый): ${grid.ignore.count()}"
        if (Platform.phone) {
            info.text = "Сон: ${grid.zones.count()} · Опасно: ${grid.danger.count()} · Игнор: ${grid.ignore.count()} клеток"
            help.text = "Ведите пальцем по кадру. Обведённый контур закрасится сам. Два пальца — увеличить."
            return
        }
        val mode = when (grid.brush) {
            1 -> "Сейчас: РИСУЮ — ведите стрелками, обведённое закрасится само. OK×2 — выключить рисование"
            2 -> "Сейчас: СТИРАЮ — ведите стрелками по клеткам. OK×3 — выключить стирание"
            else -> "Сейчас: по одной клетке — OK отмечает/снимает клетку под курсором"
        }
        help.text = "$mode\nOK×2 — рисовать  ·  OK×3 — стирать  ·  держите стрелку — быстрее  ·  ↓ внизу — к кнопкам  ·  «Назад» — выход"
    }

    /** Другая комната: подгружаем её зоны в редактор (новая — с пустыми зонами). Применится по «Сохранить». */
    private fun pickRoom() = Dialogs.chooseRoom(this, "Комната", onPick = { name ->
        val room = BabymonApp.of(this).rooms().firstOrNull { it.name == name }
        roomName = name
        grid.load(room?.zones ?: GridMask(), room?.ignore ?: GridMask(), room?.danger ?: GridMask())
        updateInfo()
        Toast.makeText(this, if (room == null) "Новая комната «$name»: отметьте зоны и сохраните"
            else "Зоны комнаты «$name» — «Сохранить», чтобы перейти в неё", Toast.LENGTH_LONG).show()
    }, onDelete = { name ->
        BabymonApp.of(this).deleteRoom(name)
        Toast.makeText(this, "Комната «$name» удалена", Toast.LENGTH_SHORT).show()
        if (name == roomName) finish()
    })

    /** Полоса поворота камеры: вместо кнопок редактора, видео не закрывает. */
    private lateinit var ptzBar: LinearLayout
    private var normalViews: List<View> = emptyList()
    private lateinit var ptzState: TextView
    private var ptzMoving = false

    private fun buildPtzBar(vertical: Boolean): LinearLayout {
        ptzState = Ui.hint(this, "").apply { if (vertical) textSize = 12f }
        val done = Ui.button(this, "Готово") { showPtzBar(false) }
        fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 10), Ui.dp(context, 6)) }
        return LinearLayout(this).apply {
            visibility = View.GONE
            if (!vertical) {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, Ui.dp(context, 8), 0, 0)
                addView(done); addView(gap())
                addView(ptzState, LinearLayout.LayoutParams(0, -2, 1f))
            } else {
                orientation = LinearLayout.VERTICAL
                addView(done, LinearLayout.LayoutParams(-1, -2)); addView(ptzState)
            }
        }
    }

    /** Стрелки поверх видео по краям кадра: полупрозрачные, с белой обводкой — центр кадра свободен. */
    private val arrows = ArrayList<View>()

    private fun overlayArrows(frame: FrameLayout) {
        fun bg(fill: Int, stroke: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill); cornerRadius = Ui.dp(this@ZoneEditorActivity, 12).toFloat()
            setStroke(Ui.dp(this@ZoneEditorActivity, 2), stroke)
        }
        fun arrow(t: String, dx: Float, dy: Float, g: Int) {
            val b = android.widget.Button(this).apply {
                text = t; textSize = 26f; setTextColor(Color.WHITE); isAllCaps = false
                setShadowLayer(4f, 0f, 0f, Color.BLACK)
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), bg(0xB03D7EFF.toInt(), Color.WHITE))
                    addState(intArrayOf(android.R.attr.state_pressed), bg(0xB03D7EFF.toInt(), Color.WHITE))
                    addState(intArrayOf(), bg(0x55000000, 0xB0FFFFFF.toInt()))
                }
                isFocusable = Platform.phone; visibility = View.GONE
                setOnClickListener { ptzStep(dx, dy) }
                // короткое нажатие — минимальный шаг (точная настройка), долгое — крупный
                setOnLongClickListener { ptzStep(dx * COARSE, dy * COARSE); true }
            }
            val size = Ui.dp(this, if (Platform.tv) 64 else 56)
            val m = Ui.dp(this, 10)
            frame.addView(b, FrameLayout.LayoutParams(size, size, g).apply { setMargins(m, m, m, m) })
            arrows.add(b)
        }
        arrow("◀", -STEP_X, 0f, Gravity.START or Gravity.CENTER_VERTICAL)
        arrow("▶", STEP_X, 0f, Gravity.END or Gravity.CENTER_VERTICAL)
        arrow("▲", 0f, STEP_Y, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        arrow("▼", 0f, -STEP_Y, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
    }

    /** Кадр с сеткой и стрелками поверх. */
    private fun gridFrame(): FrameLayout = FrameLayout(this).apply {
        addView(grid, FrameLayout.LayoutParams(-1, -1))
        overlayArrows(this)
    }

    private fun showPtzBar(show: Boolean) {
        val ptz = MonitorService.instance?.ptz
        if (show && ptz == null) { Toast.makeText(this, "Наблюдение не запущено", Toast.LENGTH_SHORT).show(); return }
        normalViews.forEach { it.visibility = if (show) View.GONE else View.VISIBLE }
        ptzBar.visibility = if (show) View.VISIBLE else View.GONE
        arrows.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
        grid.isFocusable = !show
        if (show) { ptz?.tick(); updatePtzState(); ptzBar.postDelayed({ updatePtzState() }, 800); if (Platform.tv) ptzBar.requestFocus() }
        else camBtn?.requestFocus() ?: grid.requestFocus()
    }

    private fun updatePtzState() {
        val ptz = MonitorService.instance?.ptz ?: return
        val mode = BabymonApp.of(this).config.mode
        ptzState.text = when (ptz.available) {
            false -> "Камера не отвечает на команды поворота (ONVIF). Поворотная ли она?"
            else -> Platform.pick("Стрелки пульта — поворот, удерживать — крупно; OK — готово.", "Короткое нажатие — чуть-чуть, долгое — крупный шаг.") +
                " Положение запомнится для режима «${mode.title}» при «Сохранить»." +
                (ptz.pos?.let { "  Сейчас: ${"%.3f".format(it.first)} / ${"%.3f".format(it.second)}" } ?: "")
        }
    }

    /** Нажатия, пока камера едет, не теряются: складываются и уходят одним поворотом. */
    private var pendX = 0f
    private var pendY = 0f
    private fun ptzStep(dx: Float, dy: Float) {
        val ptz = MonitorService.instance?.ptz ?: return
        if (ptzMoving) { pendX += dx; pendY += dy; return }
        ptzMoving = true
        ptz.nudge(dx, dy) {
            ptzMoving = false; updatePtzState()
            if (pendX != 0f || pendY != 0f) { val x = pendX; val y = pendY; pendX = 0f; pendY = 0f; ptzStep(x, y) }
        }
    }

    private fun turnCamera() = showPtzBar(true)

    /** ТВ: в режиме поворота стрелки пульта сразу поворачивают камеру (удержание — крупный шаг), OK — готово. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Platform.tv && ::ptzBar.isInitialized && ptzBar.visibility == View.VISIBLE) {
            val i = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> 0; KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                KeyEvent.KEYCODE_DPAD_UP -> 2; KeyEvent.KEYCODE_DPAD_DOWN -> 3
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.action == KeyEvent.ACTION_UP) showPtzBar(false); return true }
                else -> -1
            }
            if (i >= 0) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val (dx, dy) = listOf(-STEP_X to 0f, STEP_X to 0f, 0f to STEP_Y, 0f to -STEP_Y)[i]
                    val k = if (event.repeatCount > 0) COARSE else 1f
                    arrows[i].isPressed = true
                    arrows[i].postDelayed({ arrows[i].isPressed = false }, 250)
                    ptzStep(dx * k, dy * k)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if (::ptzBar.isInitialized && ptzBar.visibility == View.VISIBLE) showPtzBar(false) else super.onBackPressed()
    }

    private fun save() {
        BabymonApp.of(this).saveRoom(roomName, grid.zones, grid.ignore, grid.danger)
        Toast.makeText(this, "Зоны комнаты «$roomName» сохранены", Toast.LENGTH_SHORT).show()
        finish()
    }
}

private const val STEP_X = 0.012f    // ≈ 2°, 3 % ширины кадра
private const val STEP_Y = 0.035f    // ≈ 3 % высоты кадра
private const val COARSE = 6f        // долгое нажатие: ≈ 13° / 17 % кадра

class GridEditorView(ctx: Context, zones0: GridMask, ignore0: GridMask, danger0: GridMask) : View(ctx) {
    var zones = zones0; private set
    var ignore = ignore0; private set
    var danger = danger0; private set
    var layer = 0          // 0 — зона сна, 1 — игнор, 2 — опасная зона
    var brush = 0          // 0 — выкл, 1 — рисовать, 2 — стирать
        private set
    var onChange: () -> Unit = {}
    var onBrush: () -> Unit = {}
    var onFilled: (Int) -> Unit = {}
    private var cx = zones.cols / 2
    private var cy = zones.rows / 2
    private var frame: Bitmap? = null
    private var lastOkAt = 0L
    private var okCount = 0
    private var beforeOk: GridMask? = null
    private var brushBeforeOk = 0
    private val pZone = Paint().apply { color = 0x66FFD000 }
    private val pIgnore = Paint().apply { color = 0x88707070.toInt() }
    private val pDanger = Paint().apply { color = 0x77FF3030 }
    private val pZoneFaint = Paint().apply { color = 0x26FFD000 }
    private val pDangerFaint = Paint().apply { color = 0x30FF3030 }
    private val pGrid = Paint().apply { color = 0x38FFFFFF; strokeWidth = 1f }
    private val pCursor = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 32f }
    private val pBadge = Paint().apply { color = 0xC0000000.toInt() }

    init { isFocusable = true; isFocusableInTouchMode = true; setBackgroundColor(Color.BLACK) }

    fun current() = when (layer) { 0 -> zones; 2 -> danger; else -> ignore }

    fun load(z: GridMask, i: GridMask, d: GridMask) { zones = z.copy(); ignore = i.copy(); danger = d.copy(); invalidate(); onChange() }

    fun setFrame(b: Bitmap) { frame?.recycle(); frame = b; invalidate() }

    /** Режим кисти: 0 — выкл, 1 — рисовать, 2 — стирать; клетка под курсором сразу закрашивается/стирается. */
    fun setBrush(b: Int) {
        brush = b
        if (brush == 1) paint(true) else if (brush == 2) paint(false)
        invalidate(); onBrush(); onChange()
    }

    // ---------- телефон: рисование пальцем, два пальца — увеличение и сдвиг ----------
    fun setPhoneTool(t: Int) { brush = t; invalidate(); onBrush() }
    fun togglePhoneTool() = setPhoneTool(if (brush == 2) 1 else 2)

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var painting = false
    private var strokeBefore: GridMask? = null
    private var lastCol = -1
    private var lastRow = -1
    private var prevFx = 0f
    private var prevFy = 0f
    private val scaler = android.view.ScaleGestureDetector(ctx, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: android.view.ScaleGestureDetector): Boolean { prevFx = d.focusX; prevFy = d.focusY; return true }
        override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
            val a = area()
            val nz = (zoom * d.scaleFactor).coerceIn(1f, 5f)
            // точка под пальцами остаётся на месте + сдвиг двумя пальцами
            val u = (prevFx - a.left) / a.width(); val v = (prevFy - a.top) / a.height()
            val b = baseArea()
            panX = d.focusX - u * b.width() * nz - b.left
            panY = d.focusY - v * b.height() * nz - b.top
            zoom = nz; prevFx = d.focusX; prevFy = d.focusY
            invalidate(); return true
        }
    })

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (Platform.tv) return super.onTouchEvent(e)
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                strokeBefore = current().copy(); painting = true; lastCol = -1; lastRow = -1
                touchCell(e.x, e.y)
            }
            android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                // второй палец — это масштаб, а не рисование: отменяем начатый штрих
                if (painting) { strokeBefore?.cells?.copyInto(current().cells); painting = false; invalidate(); onChange() }
            }
            android.view.MotionEvent.ACTION_MOVE -> if (painting && e.pointerCount == 1) {
                for (h in 0 until e.historySize) touchCell(e.getHistoricalX(h), e.getHistoricalY(h))
                touchCell(e.x, e.y)
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (painting && brush != 2) { val n = current().fillEnclosed(); if (n > 0) onFilled(n) }
                painting = false; invalidate(); onChange()
            }
        }
        return true
    }

    /** Клетка под пальцем; между соседними событиями — все клетки по прямой, чтобы линия была без дыр. */
    private fun touchCell(x: Float, y: Float) {
        val a = area()
        val col = ((x - a.left) / a.width() * zones.cols).toInt()
        val row = ((y - a.top) / a.height() * zones.rows).toInt()
        if (col !in 0 until zones.cols || row !in 0 until zones.rows) { lastCol = -1; return }
        val on = brush != 2
        if (lastCol < 0) current()[col, row] = on
        else {
            val n = maxOf(kotlin.math.abs(col - lastCol), kotlin.math.abs(row - lastRow), 1)
            for (i in 1..n) current()[lastCol + (col - lastCol) * i / n, lastRow + (row - lastRow) * i / n] = on
        }
        lastCol = col; lastRow = row
        cx = col; cy = row
        invalidate()
    }

    fun cycleBrush() {
        brush = (brush + 1) % 3
        if (brush == 1) paint(true) else if (brush == 2) paint(false)
        invalidate(); onBrush(); onChange()
    }

    /** Закрасить/стереть клетку под курсором; после закрашивания — залить обведённое. */
    private fun paint(on: Boolean) {
        current()[cx, cy] = on
        if (on) { val n = current().fillEnclosed(); if (n > 0) onFilled(n) }
    }

    /** Прямоугольник кадра внутри View с сохранением 16:9. */
    private fun baseArea(): RectF {
        val w = width.toFloat(); val h = height.toFloat()
        val aw = minOf(w, h * 16 / 9); val ah = aw * 9 / 16
        return RectF((w - aw) / 2, (h - ah) / 2, (w + aw) / 2, (h + ah) / 2)
    }

    /** Кадр с учётом увеличения (телефон): не уезжает за края. */
    private fun area(): RectF {
        val b = baseArea()
        if (zoom <= 1f) { panX = 0f; panY = 0f; return b }
        val w = b.width() * zoom; val h = b.height() * zoom
        panX = panX.coerceIn(b.right - w - b.left, 0f); panY = panY.coerceIn(b.bottom - h - b.top, 0f)
        return RectF(b.left + panX, b.top + panY, b.left + panX + w, b.top + panY + h)
    }

    override fun onDraw(c: Canvas) {
        val a = area()
        c.save(); c.clipRect(baseArea())
        frame?.let { c.drawBitmap(it, null, a, null) } ?: c.drawText("Ожидание кадра с камеры…", a.left + 40, a.centerY(), pText)
        val cw = a.width() / zones.cols; val ch = a.height() / zones.rows
        for (r in 0 until zones.rows) for (col in 0 until zones.cols) {
            val x = a.left + col * cw; val y = a.top + r * ch
            if (ignore[col, r]) c.drawRect(x, y, x + cw, y + ch, pIgnore)
            // слой, который правим, — ярко; другой режим — бледно, чтобы видеть и его
            if (zones[col, r]) c.drawRect(x, y, x + cw, y + ch, if (layer == 2) pZoneFaint else pZone)
            if (danger[col, r]) c.drawRect(x, y, x + cw, y + ch, if (layer == 0) pDangerFaint else pDanger)
        }
        for (col in 0..zones.cols) c.drawLine(a.left + col * cw, a.top, a.left + col * cw, a.bottom, pGrid)
        for (r in 0..zones.rows) c.drawLine(a.left, a.top + r * ch, a.right, a.top + r * ch, pGrid)
        c.restore()
        if (Platform.tv && hasFocus()) {
            pCursor.color = when (brush) { 1 -> 0xFF40FF60.toInt(); 2 -> 0xFFFF4040.toInt(); else -> when (layer) { 0 -> 0xFFFFD000.toInt(); 2 -> 0xFFFF5050.toInt(); else -> Color.WHITE } }
            c.drawRect(a.left + cx * cw, a.top + cy * ch, a.left + (cx + 1) * cw, a.top + (cy + 1) * ch, pCursor)
        }
        // плашка режима в углу кадра — видно, не глядя на кнопки
        val label = layerName(layer) + " · " + if (Platform.phone) (if (brush == 2) "стираю" else "рисую") else
            when (brush) { 1 -> "кисть: рисовать"; 2 -> "кисть: стирать"; else -> "кисть выкл" }
        val tw = pText.measureText(label)
        val bb = baseArea()
        c.drawRect(bb.right - tw - 28, bb.top + 8, bb.right - 8, bb.top + 52, pBadge)
        pText.color = when (brush) { 1 -> 0xFF40FF60.toInt(); 2 -> 0xFFFF6060.toInt(); else -> Color.WHITE }
        c.drawText(label, bb.right - tw - 18, bb.top + 42, pText)
        pText.color = Color.WHITE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (cx > 0) cx-- else return true
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (cx < zones.cols - 1) cx++ else return true
            KeyEvent.KEYCODE_DPAD_UP -> if (cy > 0) cy-- else return true
            KeyEvent.KEYCODE_DPAD_DOWN -> if (cy < zones.rows - 1) cy++ else return super.onKeyDown(keyCode, event) // к кнопкам
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount > 0) return true                 // удержание OK не «строчит»
                val now = SystemClock.uptimeMillis()
                // серия быстрых нажатий: 1 — клетка, 2 — рисование вкл/выкл, 3 — стирание вкл/выкл
                okCount = if (now - lastOkAt < MULTI_OK_MS) okCount + 1 else 1
                lastOkAt = now
                when (okCount) {
                    1 -> {
                        beforeOk = current().copy(); brushBeforeOk = brush
                        val on = !current()[cx, cy]
                        if (brush == 0) paint(on) else paint(brush == 1)
                    }
                    2, 3 -> {
                        // отменяем то, что сделали предыдущие нажатия серии, и включаем нужный режим
                        beforeOk?.cells?.copyInto(current().cells)
                        brush = brushBeforeOk
                        if (okCount == 2) setBrush(if (brush == 0) 1 else 0)
                        else setBrush(if (brush == 2) 0 else 2)
                    }
                    else -> return true
                }
                invalidate(); onChange(); onBrush(); return true
            }
            else -> return super.onKeyDown(keyCode, event)
        }
        if (brush == 1) paint(true)
        if (brush == 2) paint(false)
        invalidate(); if (brush != 0) onChange()
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect); invalidate()
    }

    companion object { const val MULTI_OK_MS = 450L }
}

/** Название слоя для плашки и подсказок. */
fun layerName(layer: Int) = when (layer) { 0 -> "Зона сна"; 2 -> "Опасная зона"; else -> "Игнор" }
