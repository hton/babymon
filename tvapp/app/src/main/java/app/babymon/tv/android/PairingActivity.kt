package app.babymon.tv.android

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * «Подключить телефон»: шаг 1 — QR со ссылкой на одноразовую страницу приставки, на телефоне вставляют токен бота
 * (и при желании логин/пароль камеры). Шаг 2 — QR со ссылкой на бота: «Start» в Telegram — и телефон получает уведомления.
 */
class PairingActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var server: PairingServer? = null
    private lateinit var title: TextView
    private lateinit var qr: ImageView
    private lateinit var text: TextView
    private var botName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = Ui.title(this, "").apply { textSize = 26f }
        qr = ImageView(this)
        text = TextView(this).apply { textSize = 19f; setTextColor(Color.WHITE); setPadding(0, Ui.dp(context, 12), 0, 0) }
        text.gravity = Gravity.START
        title.gravity = Gravity.START
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 32), 0, 0, 0)
            addView(title)
            addView(text)
            addView(Ui.button(context, "Готово") { finish() }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = Ui.dp(context, 24) }
            })
        }
        val col = Ui.screen(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(qr, LinearLayout.LayoutParams(Ui.dp(context, 260), Ui.dp(context, 260)))
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        setContentView(col)
        startStep1()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        server?.stop(); server = null
        super.onDestroy()
    }

    private fun startStep1() {
        val ip = localIp()
        if (ip == null) {
            title.text = "Нет подключения к сети"
            text.text = "Приставка не в домашней сети — подключите Wi-Fi или кабель и откройте этот экран снова."
            return
        }
        val srv = PairingServer(PairingServer.PORT, ::apply)
        runCatching { srv.start() }.onFailure {
            title.text = "Не удалось открыть страницу"; text.text = it.message ?: ""; return
        }
        server = srv
        val url = "http://$ip:${PairingServer.PORT}/p/${srv.code}"
        title.text = "Шаг 1. Наведите камеру\nтелефона на QR-код"
        qr.setImageBitmap(qrBitmap(url))
        text.text = "Откроется страница — вставьте туда токен бота из @BotFather.\n" +
            "Телефон должен быть в той же Wi-Fi сети, что и приставка.\n\n$url"
        // страница одноразовая: закрываем через 15 минут
        ui.postDelayed({ if (botName == null) finish() }, 15 * 60_000L)
    }

    /** Вызывается из потока веб-сервера, когда телефон отправил форму. */
    private fun apply(p: Map<String, String>): PairingServer.Result {
        val app = BabymonApp.of(this)
        var cfg = app.config
        val what = mutableListOf<String>()
        var bot: String? = null
        val token = p["token"].orEmpty().replace(" ", "")
        if (token.isNotEmpty()) {
            bot = TelegramClient.botUsername(token)
                ?: return PairingServer.Result(false, "Telegram не принял этот токен. Проверьте, что скопирован целиком (вида 123456789:AA…), и что у приставки есть интернет.")
            cfg = cfg.copy(telegramToken = token); what += "бот @$bot"
        }
        p["camHost"]?.takeIf { it.isNotEmpty() }?.let { cfg = cfg.copy(cameraHost = it); what += "адрес камеры" }
        p["camUser"]?.takeIf { it.isNotEmpty() }?.let { cfg = cfg.copy(cameraUser = it); what += "логин камеры" }
        p["camPass"]?.takeIf { it.isNotEmpty() }?.let { cfg = cfg.copy(cameraPass = it); what += "пароль камеры" }
        if (what.isEmpty()) return PairingServer.Result(false, "Поля пустые — нечего сохранять.")
        ui.post {
            app.updateConfig(cfg)
            server?.let { s -> ui.postDelayed({ s.stop() }, 2000) }
            if (bot != null) startStep2(bot) else {
                title.text = "✅ Сохранено"; qr.setImageDrawable(null); text.text = "Получено: ${what.joinToString(", ")}."
            }
        }
        return PairingServer.Result(true, "Сохранено: ${what.joinToString(", ")}.")
    }

    /** Шаг 2: ссылка на бота. «Start» в Telegram — и первый написавший становится получателем. */
    private fun startStep2(bot: String) {
        botName = bot
        step2At = System.currentTimeMillis()
        title.text = "Шаг 2. Откройте бота\nи нажмите «Start»"
        qr.setImageBitmap(qrBitmap("https://t.me/$bot?start=babymon"))
        text.text = "Наведите камеру телефона на QR-код — откроется Telegram с ботом @$bot.\n" +
            "Нажмите «Start» (или «Запустить»), и уведомления будут приходить вам."
        ui.post(waitChat)
    }

    private var step2At = 0L

    private val waitChat = object : Runnable {
        override fun run() {
            val st = MonitorService.instance?.status
            if (st != null && st.lastStartAt > step2At) {
                title.text = "✅ Готово"
                qr.setImageDrawable(null)
                text.text = "Бот @$botName подключён — бот уже прислал вам сообщение в Telegram.\n" +
                    "Чтобы подключить ещё кого-то, откройте этот экран снова или передайте ему ссылку t.me/$botName."
                return
            }
            if (st != null && st.unknownChat != 0L && st.unknownAt > step2At)
                text.text = "Боту написал новый человек. Подтвердите его: Настройки → «Добавить chat_id»."
            ui.postDelayed(this, 1000)
        }
    }

    companion object {
        fun qrBitmap(content: String, size: Int = 512): Bitmap {
            val m = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
            val px = IntArray(size * size) { i -> if (m[i % size, i / size]) Color.BLACK else Color.WHITE }
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
        }

        /** IPv4 приставки в домашней сети. */
        fun localIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
        }.getOrNull()
    }
}
