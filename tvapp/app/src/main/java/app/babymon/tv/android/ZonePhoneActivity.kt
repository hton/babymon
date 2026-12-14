package app.babymon.tv.android

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** «Зоны с телефона»: QR-код со ссылкой на страницу разметки. Страница работает, пока открыт этот экран (до 30 мин). */
class ZonePhoneActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var server: ZonePhoneServer? = null
    private lateinit var title: TextView
    private lateinit var text: TextView
    private lateinit var qr: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = Ui.title(this, "").apply { textSize = 26f }
        text = TextView(this).apply { textSize = 19f; setTextColor(Color.WHITE); setPadding(0, Ui.dp(context, 12), 0, 0) }
        qr = ImageView(this)
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 32), 0, 0, 0)
            addView(title); addView(text)
            addView(Ui.button(context, "Готово") { finish() }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = Ui.dp(context, 24) }
            })
        }
        setContentView(Ui.screen(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(qr, LinearLayout.LayoutParams(Ui.dp(context, 260), Ui.dp(context, 260)))
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        start()
    }

    private fun start() {
        val ip = PairingActivity.localIp()
        if (ip == null) { title.text = "Нет подключения к сети"; text.text = "Подключите приставку к домашней сети и откройте экран снова."; return }
        val srv = ZonePhoneServer(this, ZonePhoneServer.PORT) { room -> onSaved(room) }
        runCatching { srv.start() }.onFailure { title.text = "Не удалось открыть страницу"; text.text = it.message ?: ""; return }
        server = srv
        val url = "http://$ip:${ZonePhoneServer.PORT}/z/${srv.code}/"
        title.text = "Зоны с телефона:\nнаведите камеру на QR-код"
        qr.setImageBitmap(PairingActivity.qrBitmap(url))
        text.text = "Откроется кадр с камеры с сеткой. Закрашивайте пальцем, где бывает малыш, и нажмите «Сохранить на телевизор».\n" +
            "Телефон должен быть в той же Wi-Fi сети.\n\n$url"
        ui.postDelayed({ finish() }, 30 * 60_000L)
    }

    private fun onSaved(room: String) {
        title.text = "✅ Зоны сохранены"
        text.text = "Комната «$room»: зоны с телефона уже действуют.\nМожно поправить их на телефоне ещё раз или нажать «Готово»."
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        server?.stop(); server = null
        super.onDestroy()
    }
}
