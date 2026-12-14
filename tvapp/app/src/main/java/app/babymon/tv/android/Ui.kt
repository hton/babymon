package app.babymon.tv.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Элементы интерфейса для пульта: крупные, с хорошо заметным фокусом. */
object Ui {
    const val ACCENT = 0xFF5C8DFF.toInt()
    const val BG = 0xFF14161C.toInt()
    const val ROW = 0xFF22252E.toInt()

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    /** Фон с заметной рамкой в фокусе. */
    fun focusBg(ctx: Context, normal: Int = ROW): StateListDrawable {
        fun d(fill: Int, stroke: Int) = GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(ctx, 8).toFloat(); setStroke(dp(ctx, 3), stroke)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), d(0xFF2E3A5C.toInt(), ACCENT))
            addState(intArrayOf(android.R.attr.state_pressed), d(0xFF3A4560.toInt(), 0xFF3A4560.toInt()))
            addState(intArrayOf(android.R.attr.state_selected), d(0xFF2E3A5C.toInt(), 0xFF2E3A5C.toInt()))
            addState(intArrayOf(), d(normal, normal))
        }
    }

    fun title(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text; textSize = 22f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(ctx, 18), 0, dp(ctx, 6))
    }

    fun hint(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text; textSize = 14f; setTextColor(0xFFA8B0C0.toInt()); setPadding(dp(ctx, 4), dp(ctx, 2), 0, dp(ctx, 6))
    }

    fun button(ctx: Context, text: String, onClick: () -> Unit) = Button(ctx).apply {
        this.text = text; textSize = 16f; isAllCaps = false; setTextColor(Color.WHITE)
        background = focusBg(ctx, 0xFF2A3040.toInt())
        setPadding(dp(ctx, 20), dp(ctx, 10), dp(ctx, 20), dp(ctx, 10))
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun rowLayout(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(ctx, 6) }
    }

    private fun label(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text; textSize = 17f; setTextColor(Color.WHITE)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    /** Текстовое поле: OK на пульте открывает экранную клавиатуру ТВ. */
    fun textField(ctx: Context, name: String, value: String, password: Boolean = false, number: Boolean = false): Pair<View, EditText> {
        val row = rowLayout(ctx).apply { if (Platform.phone) { orientation = LinearLayout.VERTICAL; gravity = Gravity.START } }
        val edit = EditText(ctx).apply {
            setText(value); textSize = 17f; setTextColor(Color.WHITE); setHintTextColor(0xFF7A8090.toInt())
            background = focusBg(ctx, 0xFF2A3040.toInt())
            setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
            isSingleLine = true
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            layoutParams = if (Platform.phone) LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(ctx, 6) }
            else LinearLayout.LayoutParams(dp(ctx, 420), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(label(ctx, name).apply { if (Platform.phone) layoutParams = LinearLayout.LayoutParams(-1, -2) }); row.addView(edit)
        return row to edit
    }

    /** Переключатель: OK меняет значение. */
    fun toggle(ctx: Context, name: String, initial: Boolean, onChange: (Boolean) -> Unit): View {
        var value = initial
        val row = rowLayout(ctx).apply { isFocusable = true; background = focusBg(ctx) }
        val v = TextView(ctx).apply { textSize = 17f; setTextColor(ACCENT) }
        fun render() { v.text = if (value) "● Вкл" else "○ Выкл" }
        render()
        row.addView(label(ctx, name)); row.addView(v)
        row.setOnClickListener { value = !value; render(); onChange(value) }
        return row
    }

    /** Число: ◀ ▶ на пульте меняют значение. */
    fun stepper(ctx: Context, name: String, initial: Double, min: Double, max: Double, step: Double,
                format: (Double) -> String, onChange: (Double) -> Unit): View {
        var value = initial.coerceIn(min, max)
        val row = rowLayout(ctx).apply { isFocusable = true; background = focusBg(ctx) }
        val v = TextView(ctx).apply { textSize = 17f; setTextColor(ACCENT); gravity = Gravity.CENTER
            if (Platform.phone) minWidth = dp(ctx, 72) }
        fun render() { v.text = if (Platform.tv) "◀  ${format(value)}  ▶" else format(value) }
        fun change(d: Double) {
            value = (Math.round((value + d) / step) * step).coerceIn(min, max)
            render(); onChange(value)
        }
        render()
        row.addView(label(ctx, name))
        if (Platform.phone) {
            // на телефоне — крупные кнопки «−» и «+» по бокам значения
            fun arrow(t: String, d: Double) = TextView(ctx).apply {
                text = t; textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                background = focusBg(ctx, 0xFF2A3040.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))
                setOnClickListener { change(d) }
            }
            row.addView(arrow("−", -step)); row.addView(v); row.addView(arrow("+", step))
        } else row.addView(v)
        row.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val d = when (code) { KeyEvent.KEYCODE_DPAD_LEFT -> -step; KeyEvent.KEYCODE_DPAD_RIGHT -> step; else -> return@setOnKeyListener false }
            change(d); true
        }
        return row
    }

    fun screen(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        if (Platform.tv) setPadding(dp(ctx, 48), dp(ctx, 24), dp(ctx, 48), dp(ctx, 24))
        else setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
    }
}
