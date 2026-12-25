package app.babymon.tv.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast

/** Диалоги и разрешения, общие для экранов. Всё управляется пультом. */
object Dialogs {

    // ---------- окно поверх других приложений ----------
    /**
     * Открыть системный экран «Поверх других приложений» для нашего приложения.
     * На части ТВ-прошивок такого экрана нет — тогда открываем карточку приложения и подсказываем путь.
     */
    fun requestOverlay(a: Activity) {
        val attempts = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${a.packageName}")),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")),
        )
        for ((i, intent) in attempts.withIndex()) {
            try {
                a.startActivity(intent)
                Toast.makeText(a, if (i == 0) "Включите переключатель для «Видеоняни» и нажмите «Назад»"
                    else "Найдите «Видеоняня» → «Поверх других приложений» → Разрешить", Toast.LENGTH_LONG).show()
                return
            } catch (e: ActivityNotFoundException) { } catch (e: SecurityException) { }
        }
        AlertDialog.Builder(a).setTitle("Не удалось открыть настройку")
            .setMessage("Откройте вручную: Настройки → Приложения → Специальный доступ → Поверх других приложений → Видеоняня.")
            .setPositiveButton("OK", null).show()
    }

    /** Один раз спросить про окно поверх других приложений, если разрешения нет. */
    fun offerOverlayOnce(a: Activity) {
        if (Settings.canDrawOverlays(a)) return
        val prefs = a.getSharedPreferences("ui", Activity.MODE_PRIVATE)
        if (prefs.getBoolean("overlayAsked", false)) return
        prefs.edit().putBoolean("overlayAsked", true).apply()
        AlertDialog.Builder(a)
            .setTitle("Показывать малыша поверх фильмов?")
            .setMessage("Когда малыш проснётся, в углу экрана появится окно с камерой — даже если смотрите другое приложение. " +
                "Для этого нужно одно разрешение Android.")
            .setPositiveButton("Разрешить") { _, _ -> requestOverlay(a) }
            .setNegativeButton("Не сейчас", null)
            .create().focusPositive().show()
    }

    /** На ТВ в диалоге сначала ничего не выделено — ставим фокус на главную кнопку. */
    fun AlertDialog.focusPositive() = apply {
        // работает и до показа диалога, и после (show() уже вызван — кнопки есть, ставим фокус сразу)
        if (isShowing) getButton(AlertDialog.BUTTON_POSITIVE)?.let { b -> b.post { b.requestFocus() } }
        else setOnShowListener { getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus() }
    }

    // ---------- выход ----------
    /** Выход: либо свернуть (наблюдение продолжается в фоне), либо полностью остановить наблюдение. */
    fun confirmExit(a: Activity) {
        AlertDialog.Builder(a)
            .setTitle("Выйти из видеоняни?")
            .setMessage("«Свернуть» — наблюдение и уведомления продолжатся в фоне.\n" +
                "«Остановить» — наблюдение выключится до следующего запуска приложения или перезагрузки приставки.")
            .setPositiveButton("Свернуть") { _, _ -> a.moveTaskToBack(true) }
            .setNegativeButton("Остановить наблюдение") { _, _ ->
                AlertPopup.dismiss(a)
                MonitorService.stop(a)
                a.finishAndRemoveTask()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 500)
            }
            .setNeutralButton("Отмена", null)
            .create().focusPositive().show()
    }

    // ---------- комнаты ----------
    /**
     * Выбор комнаты. onPick(name) — существующая или новая (новая создаётся вызывающим).
     */
    fun chooseRoom(a: Activity, title: String, onPick: (String) -> Unit, onDelete: ((String) -> Unit)? = null,
                   onReturn: (() -> Unit)? = null, onRemember: (() -> Unit)? = null) {
        val app = BabymonApp.of(a)
        val rooms = app.rooms().map { it.name }
        // камеру повернули: первым пунктом — найти сохранённое положение текущей комнаты
        val back = (if (onReturn != null) listOf("↩ Повернуть камеру обратно в «${app.config.roomName}»") else emptyList()) +
            (if (onRemember != null) listOf("📌 Камера стоит правильно — запомнить вид и снять карту") else emptyList())
        val items = back + rooms.map { if (it == app.config.roomName) "● $it" else "   $it" } + "＋ Новая комната…" +
            (if (onDelete != null && rooms.size > 1) listOf("✕ Удалить комнату…") else emptyList())
        AlertDialog.Builder(a).setTitle(title).setItems(items.toTypedArray()) { _, k ->
            if (k < back.size) { if (back[k].startsWith("📌")) onRemember?.invoke() else onReturn?.invoke(); return@setItems }
            val i = k - back.size
            when {
                i < rooms.size -> onPick(rooms[i])
                i == rooms.size -> newRoom(a, rooms, onPick)
                else -> AlertDialog.Builder(a).setTitle("Какую комнату удалить?")
                    .setItems(rooms.toTypedArray()) { _, j ->
                        // удаление необратимо — переспрашиваем; по умолчанию фокус на «Нет»
                        AlertDialog.Builder(a).setTitle("Удалить комнату «${rooms[j]}»?")
                            .setMessage("Её зоны и запомненный вид с камеры будут удалены.")
                            .setPositiveButton("Нет", null)
                            .setNegativeButton("Удалить") { _, _ -> onDelete?.invoke(rooms[j]) }
                            .show().focusPositive()
                    }.show()
            }
        }.show()
    }

    private fun newRoom(a: Activity, existing: List<String>, onPick: (String) -> Unit) {
        val free = BabymonApp.ROOM_NAMES.filter { it !in existing }
        val items = free + "Своё название…"
        AlertDialog.Builder(a).setTitle("Название комнаты").setItems(items.toTypedArray()) { _, i ->
            if (i < free.size) onPick(free[i])
            else {
                val e = EditText(a).apply { isSingleLine = true }
                AlertDialog.Builder(a).setTitle("Своё название").setView(e)
                    .setPositiveButton("OK") { _, _ ->
                        val n = e.text.toString().trim()
                        if (n.isNotEmpty() && n !in existing) onPick(n)
                    }.setNegativeButton("Отмена", null).show()
            }
        }.show()
    }
}
