package app.babymon.tv.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.babymon.tv.core.GridMask
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Разметка зон с телефона: страница на приставке, открывается по QR-коду, пока открыт экран «Зоны с телефона».
 * Доступ — только по секретной ссылке и только в домашней сети. Отдаёт кадр камеры и зоны комнат, принимает новые зоны.
 */
class ZonePhoneServer(private val ctx: Context, port: Int, private val onSaved: (String) -> Unit) : NanoHTTPD(port) {
    val code: String = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val app get() = BabymonApp.of(ctx)
    private val main = Handler(Looper.getMainLooper())

    override fun serve(session: IHTTPSession): Response {
        val prefix = "/z/$code/"
        if (!session.uri.startsWith(prefix)) return text(Response.Status.NOT_FOUND, "404")
        return try {
            when (session.uri.removePrefix(prefix)) {
                "" -> asset("web/zones.html")
                "frame.jpg" -> {
                    val jpeg = MonitorService.instance?.snapshotJpeg(annotate = false)
                        ?: return text(Response.Status.SERVICE_UNAVAILABLE, "нет кадра")
                    newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(jpeg), jpeg.size.toLong()).noCache()
                }
                "state" -> json(state())
                "save" -> if (session.method == Method.POST) json(save(session)) else text(Response.Status.METHOD_NOT_ALLOWED, "POST")
                else -> text(Response.Status.NOT_FOUND, "404")
            }
        } catch (e: Exception) {
            json(JSONObject().put("ok", false).put("message", "Ошибка: ${e.message}"))
        }
    }

    private fun state(): JSONObject {
        val cfg = app.config
        val rooms = app.rooms()
        val rz = JSONObject()
        rooms.forEach { r -> rz.put(r.name, JSONObject().put("zones", bits(r.zones)).put("ignore", bits(r.ignore)).put("danger", bits(r.danger))) }
        return JSONObject()
            .put("cols", GridMask.COLS).put("rows", GridMask.ROWS)
            .put("room", cfg.roomName)
            .put("rooms", org.json.JSONArray(rooms.map { it.name }))
            .put("zones", bits(cfg.zones)).put("ignore", bits(cfg.ignore)).put("danger", bits(cfg.danger))
            .put("mode", cfg.mode.name)
            .put("roomZones", rz)
    }

    private fun save(session: IHTTPSession): JSONObject {
        // тело читаем сами в UTF-8 (NanoHTTPD без charset в заголовке декодирует как Latin-1 — портит русские названия)
        val len = session.headers["content-length"]?.toIntOrNull()?.coerceIn(0, 64 * 1024) ?: 0
        val body = ByteArray(len)
        var off = 0
        while (off < len) { val n = session.inputStream.read(body, off, len - off); if (n < 0) break; off += n }
        val j = JSONObject(String(body, 0, off, Charsets.UTF_8))
        val room = j.optString("room").trim().take(40)
        if (room.isEmpty()) return JSONObject().put("ok", false).put("message", "Нет названия комнаты")
        val zones = parse(j.optString("zones")) ?: return JSONObject().put("ok", false).put("message", "Неверные зоны")
        val ignore = parse(j.optString("ignore")) ?: return JSONObject().put("ok", false).put("message", "Неверные зоны игнора")
        val danger = if (j.has("danger")) parse(j.optString("danger")) ?: return JSONObject().put("ok", false).put("message", "Неверные опасные зоны") else null
        // сохраняем в главном потоке (там живёт остальное приложение) и ждём результата
        val done = CountDownLatch(1)
        main.post { try { app.saveRoom(room, zones, ignore, danger); onSaved(room) } finally { done.countDown() } }
        done.await(5, TimeUnit.SECONDS)
        return JSONObject().put("ok", true)
            .put("message", "✅ Сохранено: комната «$room», зона сна ${zones.count()} клеток, опасные зоны ${danger?.count() ?: 0}, игнор ${ignore.count()}. Наблюдение уже работает с новыми зонами.")
    }

    private fun bits(g: GridMask) = g.cells.joinToString("") { if (it) "1" else "0" }
    private fun parse(s: String): GridMask? =
        if (s.length == GridMask.COLS * GridMask.ROWS && s.all { it == '0' || it == '1' })
            GridMask(GridMask.COLS, GridMask.ROWS, BooleanArray(s.length) { s[it] == '1' }) else null

    private fun json(o: JSONObject) = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString()).noCache()
    private fun text(st: Response.Status, s: String) = newFixedLengthResponse(st, "text/plain; charset=utf-8", s)
    private fun asset(path: String): Response {
        val b = ctx.assets.open(path).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", ByteArrayInputStream(b), b.size.toLong()).noCache()
    }
    private fun Response.noCache() = apply { addHeader("Cache-Control", "no-store") }

    companion object { const val PORT = 8766 }
}
