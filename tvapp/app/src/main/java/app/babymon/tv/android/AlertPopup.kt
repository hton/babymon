package app.babymon.tv.android

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.babymon.tv.core.Config

/**
 * «Малыш проснулся» поверх любого приложения на ТВ: окно с живым видео в правом верхнем углу.
 * Окно не забирает фокус — пульт продолжает управлять фильмом. Закрывается само через popupSec.
 * Если разрешения на окна поверх других приложений нет — открываем приложение на весь экран.
 */
object AlertPopup {
    private var view: View? = null
    private var player: ExoPlayer? = null

    @OptIn(UnstableApi::class)
    fun show(ctx: Context, cfg: Config, title: String, subtitle: String) {
        if (Platform.phone) {
            // телефон: приложение открыто — плашка + сигнал; иначе — уведомление-тревога (звук будильника)
            val main = MainActivity.current
            if (main != null && MainActivity.visible) { SoftChime.play(cfg.chimeVolume); main.showAlert(title, subtitle, cfg.popupSec) }
            else PhoneAlerts.show(ctx, title, subtitle)
            return
        }
        SoftChime.play(cfg.chimeVolume)
        MainActivity.current?.let { if (MainActivity.visible) { it.showAlert(title, subtitle, cfg.popupSec); return } }
        if (!Settings.canDrawOverlays(ctx)) {
            Log.w(TAG, "нет разрешения SYSTEM_ALERT_WINDOW — открываю приложение")
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_ALERT_TITLE, title)
                .putExtra(MainActivity.EXTRA_ALERT_TEXT, subtitle))
            return
        }
        dismiss(ctx)
        val wm = ctx.getSystemService(WindowManager::class.java)
        val w = (ctx.resources.displayMetrics.widthPixels * 0.42).toInt()
        val h = w * 9 / 16
        // поверх YouTube/фильма — маленький поток и программный декодер, чтобы не отнимать у них аппаратный
        val p = ExoPlayer.Builder(ctx, softwareDecoderFirst(ctx)).setLoadControl(lowLatencyLoadControl()).build().apply {
            volume = if (cfg.popupSound) 1f else 0f         // слышно, что происходит в комнате
            setMediaSource(rtspMediaSource(cfg.rtspUrl(cfg.analysisStream)))
            playWhenReady = true
            prepare()
        }
        player = p
        val pv = PlayerView(ctx).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            this.player = p
            setBackgroundColor(Color.BLACK)
        }
        val caption = TextView(ctx).apply {
            text = "👶 $title\n$subtitle"
            setTextColor(Color.WHITE); textSize = 18f
            setPadding(24, 12, 24, 12)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFB00020.toInt()); setPadding(6, 6, 6, 6)
            addView(caption, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(FrameLayout(ctx).apply { addView(pv) }, LinearLayout.LayoutParams(w, h))
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 40; y = 40 }
        runCatching { wm.addView(root, lp); view = root }.onFailure { Log.e(TAG, "addView", it); p.release(); player = null }
        root.postDelayed({ dismiss(ctx) }, cfg.popupSec * 1000L)
    }

    fun dismiss(ctx: Context) {
        view?.let { v -> runCatching { ctx.getSystemService(WindowManager::class.java).removeView(v) } }
        view = null
        player?.release(); player = null
    }

    private const val TAG = "AlertPopup"
}
