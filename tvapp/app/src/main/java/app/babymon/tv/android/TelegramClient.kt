package app.babymon.tv.android

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Telegram Bot API: уведомления (в фоне, с повторами) и команды (long polling). */
class TelegramClient(private val token: String, private val chatIds: List<Long>) {
    private val http = OkHttpClient.Builder().readTimeout(40, TimeUnit.SECONDS).build()
    private val sender = Executors.newSingleThreadExecutor()
    @Volatile private var polling = false
    val configured get() = token.isNotBlank() && chatIds.isNotEmpty()

    fun sendMessage(text: String, chatId: Long? = null) = send(chatId) { cid ->
        Request.Builder().url(url("sendMessage"))
            .post(MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", cid.toString()).addFormDataPart("text", text).build()).build()
    }

    fun sendPhoto(jpeg: ByteArray, caption: String, chatId: Long? = null) = send(chatId) { cid ->
        Request.Builder().url(url("sendPhoto"))
            .post(MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", cid.toString()).addFormDataPart("caption", caption)
                .addFormDataPart("photo", "snap.jpg", jpeg.toRequestBody("image/jpeg".toMediaType())).build()).build()
    }

    private fun send(chatId: Long?, build: (Long) -> Request) {
        if (token.isBlank()) return
        val targets = chatId?.let { listOf(it) } ?: chatIds
        sender.execute {
            for (cid in targets) {
                for (attempt in 1..3) {
                    try {
                        http.newCall(build(cid)).execute().use { r ->
                            if (r.isSuccessful) return@use
                            Log.w(TAG, "Telegram ${r.code}: ${r.body?.string()?.take(200)}")
                        }
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "сеть: ${e.message}, попытка $attempt")
                        Thread.sleep(2000L * attempt)
                    }
                }
            }
        }
    }

    /** handler(chatId, text). Сообщения от неизвестных chat_id игнорируются (их id пишется в unknown). */
    fun startPolling(handler: (Long, String) -> Unit, unknown: (Long, String) -> Unit) {
        if (token.isBlank() || polling) return
        polling = true
        Thread({
            var offset = 0L
            while (polling) {
                try {
                    val req = Request.Builder().url(url("getUpdates") + "?timeout=30&offset=$offset").build()
                    http.newCall(req).execute().use { r ->
                        val res = JSONObject(r.body?.string() ?: "{}").optJSONArray("result") ?: return@use
                        for (i in 0 until res.length()) {
                            val u = res.getJSONObject(i)
                            offset = u.getLong("update_id") + 1
                            val msg = u.optJSONObject("message") ?: continue
                            val text = msg.optString("text").trim()
                            val cid = msg.optJSONObject("chat")?.optLong("id") ?: continue
                            if (text.isEmpty()) continue
                            if (cid in chatIds) handler(cid, text) else unknown(cid, text)
                        }
                    }
                } catch (e: Exception) {
                    if (polling) { Log.w(TAG, "getUpdates: ${e.message}"); Thread.sleep(5000) }
                }
            }
        }, "tg-poll").apply { isDaemon = true }.start()
    }

    fun stop() { polling = false; sender.shutdown() }

    companion object {
        private const val TAG = "Telegram"

        /** Проверить токен: имя бота (@username) или null, если токен неверный/нет сети. Вызывать не в UI-потоке. */
        fun botUsername(token: String): String? = runCatching {
            OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url("https://api.telegram.org/bot$token/getMe").build()).execute().use { r ->
                    val j = JSONObject(r.body?.string() ?: "{}")
                    if (j.optBoolean("ok")) j.getJSONObject("result").optString("username").takeIf { it.isNotEmpty() } else null
                }
        }.getOrNull()
    }

    private fun url(method: String) = "https://api.telegram.org/bot$token/$method"

}
