package app.babymon.tv.android

import fi.iki.elonen.NanoHTTPD
import java.security.SecureRandom

/**
 * Одноразовая страница для телефона: открывается по QR-коду с экрана ТВ, работает только пока
 * открыт экран «Подключить телефон» и только по секретной ссылке. Принимает токен бота и, по желанию,
 * логин/пароль камеры. Пустое поле — «не менять». Ничего не отдаёт наружу (секреты не показываются).
 */
class PairingServer(port: Int, private val onSubmit: (Map<String, String>) -> Result) : NanoHTTPD(port) {

    data class Result(val ok: Boolean, val message: String)

    val code: String = ByteArray(12).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    @Volatile var used = false; private set

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != "/p/$code") return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
        if (used) return page("Ссылка уже использована", "<p>Откройте на телевизоре «Подключить телефон» ещё раз, чтобы получить новый QR-код.</p>")
        if (session.method == Method.POST) {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val p = session.parms.mapValues { it.value.trim() }
            val r = onSubmit(p)
            if (r.ok) used = true
            return page(if (r.ok) "✅ Готово" else "⚠️ Не получилось", "<p>${esc(r.message)}</p>" +
                if (r.ok) "<p>Теперь посмотрите на экран телевизора.</p>" else "<p><a href=\"/p/$code\">Попробовать ещё раз</a></p>")
        }
        return page("Видеоняня: подключение", FORM.replace("{CODE}", code))
    }

    private fun page(title: String, body: String) = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", """
        <!doctype html><html lang="ru"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>${esc(title)}</title>
        <style>
          body{font-family:-apple-system,Roboto,sans-serif;margin:0;padding:20px;background:#14161c;color:#eee;max-width:560px}
          h1{font-size:22px} label{display:block;margin:18px 0 6px;color:#aab}
          input{width:100%;box-sizing:border-box;font-size:17px;padding:12px;border-radius:10px;border:1px solid #445;background:#22252e;color:#fff}
          button{margin-top:22px;width:100%;font-size:18px;padding:14px;border:0;border-radius:12px;background:#5c8dff;color:#fff}
          details{margin-top:22px;color:#aab} small{color:#889} a{color:#8ab4ff}
        </style></head><body><h1>${esc(title)}</h1>$body</body></html>
    """.trimIndent()).apply { addHeader("Cache-Control", "no-store") }

    companion object {
        const val PORT = 8765
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        private val FORM = """
            <form method="post" action="/p/{CODE}" autocomplete="off">
              <label for="t">Токен Telegram-бота</label>
              <input id="t" name="token" placeholder="123456789:AA…" inputmode="text" autocapitalize="off" spellcheck="false">
              <small>Скопируйте его из сообщения @BotFather (там, где «Use this token to access the HTTP API») и вставьте сюда.</small>
              <details><summary>Камера (необязательно)</summary>
                <label for="u">Логин учётной записи камеры</label>
                <input id="u" name="camUser" autocapitalize="off" spellcheck="false">
                <label for="p">Пароль учётной записи камеры</label>
                <input id="p" name="camPass" type="password">
                <label for="h">IP-адрес камеры</label>
                <input id="h" name="camHost" placeholder="192.168.2.132" inputmode="decimal">
              </details>
              <button type="submit">Отправить на телевизор</button>
              <p><small>Пустые поля не меняют текущие настройки. Страница работает только в домашней сети и только один раз.</small></p>
            </form>
        """.trimIndent()
    }
}
