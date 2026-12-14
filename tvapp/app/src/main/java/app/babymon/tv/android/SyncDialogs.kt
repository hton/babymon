package app.babymon.tv.android

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Связывание устройств для синхронизации настроек: «показать код» на одном, «ввести код» на другом. */
object SyncDialogs {
    private val ui = Handler(Looper.getMainLooper())

    fun status(a: Activity): String {
        val sm = BabymonApp.of(a).sync
        if (sm.peers.isEmpty()) return "Пока ни с чем не связано. Это устройство: «${sm.myName}»."
        val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
        return "Это устройство: «${sm.myName}». Связано с:\n" + sm.peers.joinToString("\n") { p ->
            "• ${p.name} — " + (if (p.online) "на связи" else "не в сети") +
                (if (p.lastSync > 0) ", обмен ${fmt.format(Date(p.lastSync))}" else "")
        } + (sm.undeliveredWarning()?.let { "\n\n$it" } ?: "")
    }

    fun link(a: Activity, onDone: () -> Unit) {
        AlertDialog.Builder(a).setTitle("Связать с другим устройством")
            .setItems(arrayOf(
                "Показать код — настройки уже есть на ЭТОМ устройстве",
                "Ввести код — взять настройки с ДРУГОГО устройства",
            )) { _, i -> if (i == 0) showCode(a, onDone) else pickDevice(a, onDone) }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showCode(a: Activity, onDone: () -> Unit) {
        val sm = BabymonApp.of(a).sync
        val code = sm.openPairing()
        lateinit var dlg: AlertDialog
        sm.onPaired = { name ->
            sm.onPaired = null
            runCatching { dlg.dismiss() }
            Toast.makeText(a, "Связано с «$name» — настройки синхронизируются", Toast.LENGTH_LONG).show()
            onDone()
        }
        dlg = AlertDialog.Builder(a).setTitle("Код: ${code.substring(0, 3)} ${code.substring(3)}")
            .setMessage("На другом устройстве: Настройки → «Связать с другим устройством» → «Ввести код» → " +
                "выберите «${sm.myName}» и введите этот код.\n\nКод одноразовый, действует 3 минуты. Устройства должны быть в одной Wi-Fi сети.")
            .setNegativeButton("Закрыть") { _, _ -> sm.closePairing(); sm.onPaired = null }
            .setOnCancelListener { sm.closePairing(); sm.onPaired = null }
            .show()
    }

    /** Список видеонянь в сети (обновляется, пока открыт) → ввод кода. */
    private fun pickDevice(a: Activity, onDone: () -> Unit) {
        val sm = BabymonApp.of(a).sync
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(a, 20), Ui.dp(a, 8), Ui.dp(a, 20), 0) }
        val hint = Ui.hint(a, "Ищу видеоняни в сети…")
        col.addView(hint)
        lateinit var dlg: AlertDialog
        var shown = emptySet<String>()
        val refresh = object : Runnable {
            override fun run() {
                if (!dlg.isShowing) return
                val list = sm.found.values.sortedBy { it.name }
                if (list.map { it.id }.toSet() != shown) {
                    shown = list.map { it.id }.toSet()
                    while (col.childCount > 1) col.removeViewAt(1)
                    hint.text = if (list.isEmpty()) "Ищу видеоняни в сети… Приложение на другом устройстве должно быть запущено, оба — в одной Wi-Fi."
                        else "Выберите устройство, на котором показан код:"
                    list.forEach { f ->
                        col.addView(Ui.button(a, f.name) { dlg.dismiss(); enterCode(a, f, onDone) },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(a, 6) })
                    }
                    if (list.isNotEmpty()) col.getChildAt(1).requestFocus()
                }
                ui.postDelayed(this, 1000)
            }
        }
        dlg = AlertDialog.Builder(a).setTitle("Взять настройки с устройства").setView(col).setNegativeButton("Отмена", null).show()
        ui.post(refresh)
    }

    private fun enterCode(a: Activity, f: SyncManager.Found, onDone: () -> Unit) {
        val edit = EditText(a).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; hint = "6 цифр"; textSize = 22f
        }
        val box = LinearLayout(a).apply { setPadding(Ui.dp(a, 20), 0, Ui.dp(a, 20), 0); addView(edit, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(a).setTitle("Код с «${f.name}»")
            .setMessage("Настройки этого устройства (камера, комнаты и зоны, режимы) заменятся настройками «${f.name}». " +
                "Дальше изменения на любом из них будут появляться на обоих.")
            .setView(box)
            .setPositiveButton("Связать") { _, _ ->
                val code = edit.text.toString()
                Toast.makeText(a, "Связываю…", Toast.LENGTH_SHORT).show()
                Thread {
                    val err = BabymonApp.of(a).sync.pairWith(f, code)
                    ui.post {
                        Toast.makeText(a, err ?: "Готово: настройки получены с «${f.name}»", Toast.LENGTH_LONG).show()
                        if (err == null) onDone()
                    }
                }.start()
            }
            .setNegativeButton("Отмена", null).show().also { edit.requestFocus() }
    }

    fun unlink(a: Activity, onDone: () -> Unit) {
        val sm = BabymonApp.of(a).sync
        val list = sm.peers.toList()
        if (list.isEmpty()) { Toast.makeText(a, "Связанных устройств нет", Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(a).setTitle("Отвязать устройство")
            .setItems(list.map { it.name }.toTypedArray()) { _, i ->
                sm.unlink(list[i].id)
                Toast.makeText(a, "«${list[i].name}» отвязано — настройки дальше не синхронизируются", Toast.LENGTH_LONG).show()
                onDone()
            }.setNegativeButton("Отмена", null).show()
    }
}
