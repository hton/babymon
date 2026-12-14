package app.babymon.tv.android

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat

/**
 * Телефон: тревога — уведомление с громким звуком будильника и вибрацией. На заблокированном экране
 * открывается само приложение с живым видео (как будильник). Звук будильника слышен и в беззвучном режиме.
 */
object PhoneAlerts {
    private const val CHANNEL = "alarm"
    private const val ID = 7

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Тревога: малыш", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Малыш проснулся, плачет или в опасной зоне"
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            enableVibration(true); vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        })
    }

    fun show(ctx: Context, title: String, text: String) {
        channel(ctx)
        val open = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_ALERT_TITLE, title)
            .putExtra(MainActivity.EXTRA_ALERT_TEXT, text)
        val pi = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("👶 $title")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)      // экран заблокирован — сразу открыть видео
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(ID, n) }
    }

    /** Обычное уведомление: камера вернулась, комната сменилась, микрофон выключен и т.п. */
    fun info(ctx: Context, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(INFO) == null)
            nm.createNotificationChannel(NotificationChannel(INFO, "Сообщения видеоняни", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, INFO)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Видеоняня")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(INFO_ID, n) }
    }
    private const val INFO = "info"
    private const val INFO_ID = 8

    fun cancel(ctx: Context) = runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(ID) }

    /** Первый запуск на телефоне: разрешить уведомления и работу в фоне (иначе Android усыпит наблюдение). */
    fun askPermissions(a: Activity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return   // про батарею спросим при следующем открытии — не два окна сразу
        }
        val pm = a.getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(a.packageName)) return
        val prefs = a.getSharedPreferences("ui", Context.MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        android.app.AlertDialog.Builder(a)
            .setTitle("Работа в фоне")
            .setMessage("Чтобы видеоняня следила за малышом и с выключенным экраном, разрешите ей работать без ограничений " +
                "экономии батареи. Телефон лучше держать на зарядке.")
            .setPositiveButton("Разрешить") { _, _ -> requestBattery(a) }
            .setNegativeButton("Позже", null)
            .show()
    }

    @android.annotation.SuppressLint("BatteryLife")
    fun requestBattery(a: Activity) {
        runCatching {
            a.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${a.packageName}")))
        }.onFailure { runCatching { a.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }

    fun batteryOk(ctx: Context) = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
}
