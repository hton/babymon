package app.babymon.tv.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Автозапуск наблюдения после включения приставки и после обновления приложения. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        MonitorService.start(context)
    }
}
