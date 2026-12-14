package app.babymon.tv.android

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import app.babymon.tv.BuildConfig
import app.babymon.tv.core.Updates
import java.io.File

/**
 * Обновление приложения из выпусков GitHub: проверка при запуске и по кнопке в настройках.
 * Установка — системным установщиком: Android показывает «Обновить», без этого нельзя (тихой установки нет).
 * Нужное разрешение «Установка неизвестных приложений» спрашиваем один раз.
 */
object Updater {
    private const val TAG = "BabymonUpdate"
    private val ui = Handler(Looper.getMainLooper())
    private val kind get() = if (Platform.tv) "tv" else "phone"
    @Volatile private var checkedThisRun = false
    @Volatile private var busy = false
    /** Ждём разрешения на установку: человек вернётся из системных настроек — продолжим сами. */
    @Volatile private var pending: Updates.Update? = null

    /** Экран приложения снова виден: если ждали разрешения и его дали — продолжаем обновление. */
    fun resume(a: Activity) {
        val u = pending ?: return
        if (!a.packageManager.canRequestPackageInstalls()) return
        pending = null
        install(a, u)
    }

    /** При запуске приложения: тихо проверить; есть новее — предложить. Один раз за запуск процесса. */
    fun checkOnStart(a: Activity) {
        if (checkedThisRun) return
        checkedThisRun = true
        check(a, manual = false)
    }

    /** По кнопке «Проверить обновления»: сообщить и когда новых версий нет. */
    fun checkNow(a: Activity) = check(a, manual = true)

    private fun check(a: Activity, manual: Boolean) {
        if (busy) return
        busy = true
        if (manual) Toast.makeText(a, "Проверяю обновления…", Toast.LENGTH_SHORT).show()
        Thread({
            val r = runCatching { Updates.check(kind, "apk", BuildConfig.VERSION_NAME) }
            ui.post {
                busy = false
                if (a.isFinishing || a.isDestroyed) return@post
                r.onSuccess { u ->
                    if (u != null) offer(a, u)
                    else if (manual) Toast.makeText(a, "Установлена последняя версия ${BuildConfig.VERSION_NAME}", Toast.LENGTH_LONG).show()
                }.onFailure {
                    Log.w(TAG, "проверка: ${it.message}")
                    if (manual) Toast.makeText(a, "Не удалось проверить обновления: нет интернета или GitHub недоступен", Toast.LENGTH_LONG).show()
                }
            }
        }, "update-check").start()
    }

    private fun offer(a: Activity, u: Updates.Update) {
        val b = AlertDialog.Builder(a).setTitle("Доступна версия ${u.version}")
        val head = "Сейчас установлена ${BuildConfig.VERSION_NAME}. Скачать и установить новую версию (${u.size / 1_000_000} МБ)?\n" +
            "Настройки, комнаты и зоны сохранятся."
        if (u.notes.isEmpty()) b.setMessage("$head\n\nЧто нового: ${Updates.PAGE}")
        else b.setView(notesView(b.context, head, u.notes))
        b.setPositiveButton("Обновить") { _, _ -> install(a, u) }
            .setNegativeButton("Позже", null)
            .show()
    }

    /**
     * Текст и список изменений с прокруткой (не выше ~55% экрана). На ТВ список выбирается пультом:
     * стрелки листают, «вниз» в конце — к кнопкам. На телефоне листается пальцем.
     */
    private fun notesView(ctx: Context, head: String, notes: String): android.view.View {
        val pad = Ui.dp(ctx, 20)
        val maxH = (ctx.resources.displayMetrics.heightPixels * 0.55).toInt()
        val list = object : android.widget.ScrollView(ctx) {
            override fun onMeasure(w: Int, h: Int) =
                super.onMeasure(w, android.view.View.MeasureSpec.makeMeasureSpec(maxH, android.view.View.MeasureSpec.AT_MOST))
        }.apply {
            isFocusable = Platform.tv; isScrollbarFadingEnabled = false
            // рамка видна, когда список выбран пультом
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply {
                    setColor(0); cornerRadius = Ui.dp(ctx, 6).toFloat(); setStroke(Ui.dp(ctx, 2), Ui.ACCENT)
                })
            }
            setPadding(Ui.dp(ctx, 8), Ui.dp(ctx, 6), Ui.dp(ctx, 8), Ui.dp(ctx, 6))
            addView(android.widget.TextView(ctx).apply { text = notes; textSize = if (Platform.tv) 15f else 14f; setLineSpacing(0f, 1.15f) })
        }
        return android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, Ui.dp(ctx, 12), pad, 0)
            addView(android.widget.TextView(ctx).apply { text = head; textSize = if (Platform.tv) 16f else 15f })
            addView(android.widget.TextView(ctx).apply {
                text = if (Platform.tv) "Что нового (стрелками — листать):" else "Что нового:"
                textSize = 14f; setPadding(0, Ui.dp(ctx, 12), 0, Ui.dp(ctx, 4)); setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(list, android.widget.LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun install(a: Activity, u: Updates.Update) {
        // Android 8+: приложению нужно разрешение ставить приложения — один раз, в системных настройках
        if (!a.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(a).setTitle("Нужно разрешение")
                .setMessage("Чтобы видеоняня могла обновляться сама, разрешите ей установку приложений: " +
                    "в открывшемся окне включите «Разрешить из этого источника» и вернитесь — обновление продолжится.")
                .setPositiveButton("Открыть настройки") { _, _ ->
                    pending = u
                    runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.packageName))) }
                        .onFailure { runCatching { a.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) } }
                }
                .setNegativeButton("Отмена", null).show()
            return
        }
        val progress = AlertDialog.Builder(a).setTitle("Обновление до ${u.version}").setMessage("Скачиваю… 0%").setCancelable(false).show()
        Thread({
            val file = File(a.cacheDir, "update.apk")
            val r = runCatching {
                Updates.download(u, file) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    ui.post { progress.setMessage("Скачиваю… $pct%  (${done / 1_000_000} из ${total / 1_000_000} МБ)") }
                }
                ui.post { progress.setMessage("Передаю установщику Android…") }
                commit(a.applicationContext, file)
            }
            ui.post {
                progress.dismiss()
                r.onFailure {
                    Log.w(TAG, "обновление: ${it.message}")
                    file.delete()
                    Toast.makeText(a, "Не удалось обновить: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }, "update-download").start()
    }

    /** Передать APK системному установщику (сессия PackageInstaller); подтверждение покажет Android. */
    private fun commit(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { inp -> s.openWrite("app.apk", 0, apk.length()).use { out -> inp.copyTo(out); s.fsync(out) } }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val intent = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallResult::class.java), flags)
            s.commit(intent.intentSender)
        }
        apk.delete()
    }

    /** Ответ установщика: нужно подтверждение человека — показываем системное окно; ошибка — сообщаем. */
    class InstallResult : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (val st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "обновление установлено")
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "код $st"
                    Log.w(TAG, "установка не удалась: $msg")
                    Toast.makeText(ctx, "Обновление не установлено: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
