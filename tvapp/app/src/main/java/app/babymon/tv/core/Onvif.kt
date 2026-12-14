package app.babymon.tv.core

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Поворот камеры по ONVIF (Tapo: порт 2020, те же логин и пароль, что для видео). Только то, что нужно:
 * где камера сейчас, повернуть в точку, остановить. Вызовы блокирующие — не из главного потока.
 */
class Onvif(private val host: String, private val user: String, private val pass: String, private val port: Int = 2020) {
    private val rnd = SecureRandom()
    private val profile = "profile_1"

    private fun header(): String {
        val nonce = ByteArray(16).also { rnd.nextBytes(it) }
        val created = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val digest = MessageDigest.getInstance("SHA-1").run { update(nonce); update(created.toByteArray()); update(pass.toByteArray()); digest() }
        val b64 = Base64.getEncoder()
        return """<s:Header><Security xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd"><UsernameToken>""" +
            "<Username>${esc(user)}</Username>" +
            """<Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">${b64.encodeToString(digest)}</Password>""" +
            """<Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">${b64.encodeToString(nonce)}</Nonce>""" +
            """<Created xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">$created</Created></UsernameToken></Security></s:Header>"""
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun call(body: String): String {
        val xml = """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tptz="http://www.onvif.org/ver20/ptz/wsdl" """ +
            """xmlns:tt="http://www.onvif.org/ver10/schema">${header()}<s:Body>$body</s:Body></s:Envelope>"""
        val c = URL("http://$host:$port/onvif/service").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 3000; c.readTimeout = 4000; c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8")
            c.outputStream.use { it.write(xml.toByteArray()) }
            val ok = c.responseCode in 200..299
            val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (!ok) throw java.io.IOException("ONVIF ${c.responseCode}")
            return text
        } finally { c.disconnect() }
    }

    /** Положение (поворот, наклон) в −1…1 или null. */
    fun position(): Pair<Float, Float>? {
        val r = call("<tptz:GetStatus><tptz:ProfileToken>$profile</tptz:ProfileToken></tptz:GetStatus>")
        val m = Regex("""PanTilt\s+x="([-\d.eE]+)"\s+y="([-\d.eE]+)"""").find(r) ?: return null
        return m.groupValues[1].toFloat() to m.groupValues[2].toFloat()
    }

    fun moveTo(x: Float, y: Float) {
        val px = x.coerceIn(-1f, 1f); val py = y.coerceIn(-1f, 1f)
        call("<tptz:AbsoluteMove><tptz:ProfileToken>$profile</tptz:ProfileToken><tptz:Position>" +
            """<tt:PanTilt x="${"%.5f".format(Locale.US, px)}" y="${"%.5f".format(Locale.US, py)}" """ +
            """space="http://www.onvif.org/ver10/tptz/PanTiltSpaces/PositionGenericSpace"/></tptz:Position></tptz:AbsoluteMove>""")
    }

    fun stop() = runCatching { call("<tptz:Stop><tptz:ProfileToken>$profile</tptz:ProfileToken><tptz:PanTilt>true</tptz:PanTilt></tptz:Stop>") }
}
