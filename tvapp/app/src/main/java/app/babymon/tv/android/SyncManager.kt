package app.babymon.tv.android

import app.babymon.tv.core.MapSync
import app.babymon.tv.core.PtzLeader
import android.content.Context
import app.babymon.tv.BuildConfig
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.babymon.tv.core.Config
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import app.babymon.tv.core.SceneFingerprint
import app.babymon.tv.core.SyncCrypto
import app.babymon.tv.core.RoomParts
import app.babymon.tv.core.SyncDoc
import app.babymon.tv.core.SyncStatus
import fi.iki.elonen.NanoHTTPD
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet6Address
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Синхронизация настроек между устройствами (ТВ, телефоны) по домашней Wi-Fi.
 *
 * У каждого устройства — своя полная копия; обмен только изменениями. Связывание — один раз, по 6-значному коду.
 * Обмен: при запуске, через пару секунд после любой правки и раз в минуту. Выключенное устройство заберёт
 * изменения при следующем запуске. Конфликты — по частям (камера, режимы, каждая комната), побеждает более позднее.
 * Всё, что уходит в сеть, зашифровано общим ключом пары (пароль камеры в сети не виден).
 *
 * Не синхронизируется то, что у каждого устройства своё: Telegram, окно/тревога, громкость, нагрузка.
 */
class SyncManager(private val app: BabymonApp) {
    data class Peer(val id: String, val name: String, val secret: ByteArray,
                    @Volatile var host: String? = null, @Volatile var port: Int = 0,
                    @Volatile var lastSync: Long = 0, @Volatile var online: Boolean = false)
    data class Found(val id: String, val name: String, val host: String, val port: Int)

    private val prefs = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    val myId: String = prefs.getString("id", null) ?: SyncCrypto.randomBytes(5).joinToString("") { "%02x".format(it) }
        .also { prefs.edit().putString("id", it).apply() }
    val myName: String = Platform.pick("ТВ ", "Телефон ") + Build.MODEL

    val peers = CopyOnWriteArrayList<Peer>()

    /** Когда настройки последний раз менялись здесь или пришли с другого устройства (для предупреждения о недоставке). */
    @Volatile var changedAt: Long = prefs.getLong("changedAt", 0L); private set
    private fun markChanged() { val t = System.currentTimeMillis(); changedAt = t; prefs.edit().putLong("changedAt", t).apply() }

    /** Предупреждение, если последние изменения не дошли до какого-то из связанных устройств. */
    fun undeliveredWarning(): String? =
        SyncStatus.warning(changedAt, peers.map { SyncStatus.PeerState(it.name, it.lastSync) }, System.currentTimeMillis())
    val found = ConcurrentHashMap<String, Found>()
    @Volatile private var doc = SyncDoc.decode(prefs.getString("doc", "") ?: "")

    private val exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "sync") }   // состояние — только здесь
    private val io = Executors.newCachedThreadPool { Thread(it, "sync-io") }               // сеть — отдельно (без взаимных блокировок)
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build()
    private var server: Server? = null
    private var pending: ScheduledFuture<*>? = null

    // окно связывания на этом устройстве (показан код)
    @Volatile private var pairCode: String? = null
    @Volatile private var pairUntil = 0L
    @Volatile private var pendingPeer: Peer? = null
    @Volatile var onPaired: ((String) -> Unit)? = null
    /** После запуска уже был обмен с другим устройством (или связанных нет) — можно самим решать, где камера. */
    @Volatile var startupSynced = false; private set

    fun start() {
        PtzLeader.myId = myId; PtzLeader.myKind = Platform.pick("tv", "phone"); PtzLeader.started()
        loadPeers()
        // карту сняли здесь — новая метка в документе, соседи заберут саму карту запросом /map
        app.maps.onLocalChange = { colorful, id -> exec.execute { saveDoc(MapSync.stamp(doc, colorful, id, System.currentTimeMillis())); markChanged(); syncAll() } }
        if (peers.isEmpty()) startupSynced = true
        exec.execute {
            runCatching { snapshot() }.onFailure { Log.e(TAG, "snapshot", it) }
            startServer()
            startNsd()
            startBeacon()
        }
        exec.scheduleWithFixedDelay({ syncAll() }, 4, 60, TimeUnit.SECONDS)   // при запуске и раз в минуту
    }

    /** Настройки поменялись на этом устройстве — разослать через 1.5 с (несколько правок подряд — одним обменом). */
    fun localChanged() {
        pending?.cancel(false)
        pending = exec.schedule({ if (snapshot()) syncAll() }, 1500, TimeUnit.MILLISECONDS)
    }

    // ---------------- части настроек ----------------
    private fun localSections(): Map<String, String> {
        val c = app.config
        val m = LinkedHashMap<String, String>()
        m["camera"] = JSONObject().put("host", c.cameraHost).put("port", c.cameraPort).put("user", c.cameraUser)
            .put("pass", c.cameraPass).put("as", c.analysisStream).put("vs", c.viewStream).toString()
        m["sleep"] = JSONObject().put("activeSec", c.activeSec).put("windowSec", c.windowSec).put("cooldownSec", c.cooldownSec)
            .put("pixelRatio", c.pixelRatio.toDouble()).put("maxBlob", c.maxBlobRatio.toDouble())
            .put("varThr", c.varThreshold.toDouble()).put("suppress", c.suppressIfAdultSec).toString()
        m["safe"] = JSONObject().put("activeSec", c.safeActiveSec).put("cooldownSec", c.safeCooldownSec)
            .put("adult", c.safeSuppressIfAdultSec).toString()
        m["general"] = JSONObject().put("cry", c.cryDetect).put("cryAdult", c.cryIgnoreIfAdult).put("autoRoom", c.autoRoom).put("ptz", c.ptzAuto).put("ptzReturn", c.ptzReturnSec)
            .put("detector", c.detectorEnabled).put("conf", c.detectConf.toDouble()).toString()
        m["current"] = JSONObject().put("room", c.roomName).put("mode", c.mode.name).toString()
        for (r in app.rooms()) {
            // у текущей комнаты самые свежие зоны — в настройках
            val z = if (r.name == c.roomName) Triple(c.zones, c.ignore, c.danger) else Triple(r.zones, r.ignore, r.danger)
            val views = ConfigStore.viewsToJson(r.views)
            val fp = JSONArray(r.fingerprints.map { SceneFingerprint.encode(it) })
            // общая запись — для старых версий; новые берут данные из частей (у каждой своя метка времени)
            m[RoomParts.ROOM + r.name] = JSONObject().put("zones", z.first.encode()).put("ignore", z.second.encode())
                .put("danger", z.third.encode()).put("views", views).put("fp", fp).toString()
            m[RoomParts.ZONES + r.name] = JSONObject().put("zones", z.first.encode()).put("ignore", z.second.encode())
                .put("danger", z.third.encode()).toString()
            m[RoomParts.VIEWS + r.name] = JSONObject().put("views", views).toString()
            m[RoomParts.FP + r.name] = JSONObject().put("fp", fp).toString()
        }
        return m
    }

    /** Сравнить с документом: изменённые части получают новое время. true — что-то поменялось. */
    private fun snapshot(): Boolean {
        val local = localSections()
        val now = System.currentTimeMillis()
        val s = HashMap(doc.sections)
        var changed = false
        // новая версия приложения: в разделах могли появиться новые поля — это не правка человека.
        // Данные обновляем, а время оставляем прежним, иначе старые настройки этого устройства
        // «перебьют» более свежие правки на другом (так и было при обновлении до 0.8).
        val upgraded = prefs.getInt("fmt", 0) != BuildConfig.VERSION_CODE
        for ((k, d) in local) {
            val cur = s[k]
            if (!SyncDoc.same(cur?.data, d)) {
                val v = SyncDoc.nextVersion(cur, upgraded, now) { RoomParts.firstVersion(k, doc.sections, now) }
                s[k] = SyncDoc.Section(v, d); changed = true
            }
        }
        if (upgraded) { prefs.edit().putInt("fmt", BuildConfig.VERSION_CODE).apply(); Log.i(TAG, "новая версия: разделы обновлены без новой метки времени") }
        for ((k, cur) in s.entries.toList()) if (RoomParts.isRoomKey(k) && k !in local && cur.data != null) {
            s[k] = SyncDoc.Section(maxOf(now, cur.v + 1), null); changed = true      // комнату удалили
        }
        if (changed) { saveDoc(SyncDoc(s)); markChanged() }
        return changed
    }

    private fun saveDoc(d: SyncDoc) { doc = d; prefs.edit().putString("doc", d.encode()).apply() }

    /** Слить пришедшее и применить у себя то, что победило. Только в потоке exec. */
    private fun mergeIn(remote: SyncDoc) {
        snapshot()
        startupSynced = true
        val merged = doc.merge(remote)
        val changed = doc.changedIn(merged)
        if (changed.isEmpty()) return
        Log.i(TAG, "получены изменения: ${changed.joinToString()}")
        apply(merged, changed)
        markChanged()
        // локальная запись тех же данных может отличаться в мелочах (округление) — запоминаем её, не меняя время,
        // иначе устройства бесконечно пересылали бы друг другу «новые» версии
        val local = localSections()
        val s = HashMap(merged.sections)
        for ((k, sec) in merged.sections) if (sec.data != null && local[k] != null && local[k] != sec.data) s[k] = sec.copy(data = local[k])
        saveDoc(SyncDoc(s))
    }

    private fun apply(merged: SyncDoc, changed: Set<String>) {
        var c: Config = app.config
        fun obj(k: String) = merged.sections[k]?.data?.let { runCatching { JSONObject(it) }.getOrNull() }
        if ("camera" in changed) obj("camera")?.let { j ->
            c = c.copy(cameraHost = j.optString("host", c.cameraHost), cameraPort = j.optInt("port", c.cameraPort),
                cameraUser = j.optString("user", c.cameraUser), cameraPass = j.optString("pass", c.cameraPass),
                analysisStream = j.optString("as", c.analysisStream), viewStream = j.optString("vs", c.viewStream))
        }
        if ("sleep" in changed) obj("sleep")?.let { j ->
            c = c.copy(activeSec = j.optDouble("activeSec", c.activeSec), windowSec = j.optDouble("windowSec", c.windowSec),
                cooldownSec = j.optDouble("cooldownSec", c.cooldownSec),
                pixelRatio = j.optDouble("pixelRatio", c.pixelRatio.toDouble()).toFloat(),
                maxBlobRatio = j.optDouble("maxBlob", c.maxBlobRatio.toDouble()).toFloat(),
                varThreshold = j.optDouble("varThr", c.varThreshold.toDouble()).toFloat(),
                suppressIfAdultSec = j.optDouble("suppress", c.suppressIfAdultSec))
        }
        if ("safe" in changed) obj("safe")?.let { j ->
            c = c.copy(safeActiveSec = j.optDouble("activeSec", c.safeActiveSec), safeCooldownSec = j.optDouble("cooldownSec", c.safeCooldownSec),
                safeSuppressIfAdultSec = j.optDouble("adult", c.safeSuppressIfAdultSec))
        }
        if ("general" in changed) obj("general")?.let { j ->
            c = c.copy(cryDetect = j.optBoolean("cry", c.cryDetect), cryIgnoreIfAdult = j.optBoolean("cryAdult", c.cryIgnoreIfAdult), autoRoom = j.optBoolean("autoRoom", c.autoRoom), ptzAuto = j.optBoolean("ptz", c.ptzAuto), ptzReturnSec = j.optDouble("ptzReturn", c.ptzReturnSec),
                detectorEnabled = j.optBoolean("detector", c.detectorEnabled), detectConf = j.optDouble("conf", c.detectConf.toDouble()).toFloat())
        }
        if ("current" in changed) obj("current")?.let { j ->
            c = c.copy(roomName = j.optString("room", c.roomName),
                mode = runCatching { Mode.valueOf(j.optString("mode")) }.getOrDefault(c.mode))
        }
        val rooms = merged.sections.filter { it.key.startsWith(RoomParts.ROOM) && it.value.data != null }.mapNotNull { (k, sec) ->
            val j = runCatching { JSONObject(sec.data!!) }.getOrNull() ?: return@mapNotNull null
            val name = k.removePrefix(RoomParts.ROOM)
            // часть со своей меткой времени, если есть; нет (комната со старой версии) — из общей записи
            fun part(prefix: String) = merged.sections[prefix + name]?.data?.let { runCatching { JSONObject(it) }.getOrNull() } ?: j
            val zj = part(RoomParts.ZONES)
            fun g(n: String) = GridMask.decode(zj.optString(n))?.resample(GridMask.COLS, GridMask.ROWS) ?: GridMask()
            val fa = part(RoomParts.FP).optJSONArray("fp")
            ConfigStore.Room(name, g("zones"), g("ignore"),
                if (fa == null) emptyList() else (0 until fa.length()).mapNotNull { SceneFingerprint.decode(fa.getString(it)) }, g("danger"),
                ConfigStore.viewsFromJson(part(RoomParts.VIEWS).optJSONObject("views")))
        }
        if (rooms.isEmpty()) return                                  // хотя бы одна комната должна остаться
        val cur = rooms.firstOrNull { it.name == c.roomName } ?: rooms.first()
        c = c.copy(roomName = cur.name, zones = cur.zones, ignore = cur.ignore, danger = cur.danger)
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { runCatching { app.applySynced(c, rooms) }.onFailure { Log.e(TAG, "apply", it) }; latch.countDown() }
        latch.await(5, TimeUnit.SECONDS)
    }

    // ---------------- обмен ----------------
    private fun syncAll() { for (p in peers) if (p.host != null) io.execute { syncWith(p) } }

    /** Один обмен: отправляем свой документ, в ответ — документ другого устройства (уже слитый с нашим). */
    private fun syncWith(p: Peer): Boolean = runCatching {
        val mine = exec.submit<String> { snapshot(); doc.encode() }.get()
        val body = Base64.getEncoder().encodeToString(SyncCrypto.encrypt(p.secret, mine.toByteArray()))
        val req = Request.Builder().url(url(p.host!!, p.port, "/sync")).header("X-Peer", myId)
            .post(body.toRequestBody("text/plain".toMediaType())).build()
        val text = http.newCall(req).execute().use { r -> check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string() }
        val plain = SyncCrypto.decrypt(p.secret, Base64.getDecoder().decode(text.trim())) ?: error("не расшифровано")
        exec.submit { mergeIn(SyncDoc.decode(String(plain))) }.get()
        fetchMaps(p)
        p.lastSync = System.currentTimeMillis(); p.online = true; savePeers()
        true
    }.getOrElse { Log.w(TAG, "обмен с «${p.name}» не удался: ${it.message}"); p.online = false; false }

    /** Забрать у соседа карты, метки которых в документе новее наших (у старых версий /map нет — просто не заберём). */
    private fun fetchMaps(p: Peer) {
        val host = p.host ?: return
        for ((colorful, id) in MapSync.missing(doc, app.maps)) runCatching {
            val body = Base64.getEncoder().encodeToString(SyncCrypto.encrypt(p.secret, id.toByteArray()))
            val req = Request.Builder().url(url(host, p.port, "/map")).header("X-Peer", myId)
                .post(body.toRequestBody("text/plain".toMediaType())).build()
            val text = mapHttp.newCall(req).execute().use { r -> if (r.code == 404) return@runCatching; check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string() }
            val blob = SyncCrypto.decrypt(p.secret, Base64.getDecoder().decode(text.trim())) ?: error("не расшифровано")
            if (app.maps.putSynced(colorful, id, blob)) Log.i(TAG, "получена карта для ${if (colorful) "дня" else "ночи"} от «${p.name}»")
        }.onFailure { Log.w(TAG, "карта от «${p.name}»: ${it.message}") }
    }
    private val mapHttp by lazy { http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }

    private fun url(host: String, port: Int, path: String): String {
        val h = if (host.contains(':')) "[" + host.substringBefore('%') + "]" else host
        return "http://$h:$port$path"
    }

    // ---------------- связывание ----------------
    /** Показать код на этом устройстве: другое устройство введёт его и заберёт наши настройки. */
    fun openPairing(): String {
        val code = (100000 + java.security.SecureRandom().nextInt(900000)).toString()
        pairCode = code; pairUntil = System.currentTimeMillis() + 3 * 60_000; pendingPeer = null
        return code
    }
    fun closePairing() { pairCode = null; pendingPeer = null }

    /**
     * Ввести код с другого устройства. Настройки ЭТОГО устройства заменяются настройками того (камера, комнаты, режимы).
     * Вызывать не из главного потока. Возвращает текст ошибки или null.
     */
    fun pairWith(f: Found, code: String): String? = runCatching {
        val salt = SyncCrypto.randomBytes(16)
        val req = Request.Builder().url(url(f.host, f.port, "/pair"))
            .post(JSONObject().put("id", myId).put("name", myName).put("salt", Base64.getEncoder().encodeToString(salt))
                .toString().toRequestBody("application/json".toMediaType())).build()
        val text = http.newCall(req).execute().use { r ->
            if (r.code == 403) return "На «${f.name}» сейчас не показан код. Нажмите там «Показать код» и попробуйте снова."
            check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string()
        }
        val plain = SyncCrypto.decrypt(SyncCrypto.keyFromCode(code.filter { it.isDigit() }, salt), Base64.getDecoder().decode(text.trim()))
            ?: return "Неверный код. На «${f.name}» нажмите «Показать код» ещё раз — код одноразовый."
        val j = JSONObject(String(plain))
        val p = Peer(j.getString("id"), j.getString("name"), Base64.getDecoder().decode(j.getString("secret")), f.host, f.port)
        exec.submit {
            peers.removeAll { it.id == p.id }; peers.add(p); savePeers()
            // всё своё — «старее» любого чужого: при первом обмене победят настройки того устройства
            val local = localSections()
            saveDoc(SyncDoc(local.mapValues { (k, d) -> SyncDoc.Section(0, if (RoomParts.isRoomKey(k)) null else d) }))
        }.get()
        if (!syncWith(p)) "Связь установлена, но обмен не удался — повторю автоматически" else null
    }.getOrElse { "Не удалось связаться с «${f.name}»: ${it.message}" }

    fun unlink(id: String) {
        val p = peers.firstOrNull { it.id == id } ?: return
        peers.remove(p); savePeers()
        io.execute {
            runCatching {   // сообщить второму устройству, чтобы и оно забыло пару
                val body = Base64.getEncoder().encodeToString(SyncCrypto.encrypt(p.secret, "unlink".toByteArray()))
                http.newCall(Request.Builder().url(url(p.host ?: return@runCatching, p.port, "/unlink")).header("X-Peer", myId)
                    .post(body.toRequestBody("text/plain".toMediaType())).build()).execute().close()
            }
        }
    }

    // ---------------- сервер ----------------
    private inner class Server(port: Int) : NanoHTTPD(port) {
        override fun serve(s: IHTTPSession): Response = runCatching {
            if (s.method != Method.POST) return notFound()
            // обмен и отвязка — только от связанных устройств: чужие запросы отклоняем, не читая тело
            val known = peers.any { it.id == (s.headers["x-peer"] ?: "") } || pendingPeer?.id == s.headers["x-peer"]
            if (s.uri != "/pair" && !known) return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "unknown")
            val body = readBody(s, if (s.uri == "/sync") MAX_SYNC_BODY else 16 * 1024)
                ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "too large")
            when (s.uri) {
                "/pair" -> pair(body)
                "/sync" -> sync(s.headers["x-peer"] ?: "", body)
                "/map" -> {
                    // карта по метке (только связанным устройствам, запрос и ответ зашифрованы)
                    val p = peers.firstOrNull { it.id == s.headers["x-peer"] } ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "unknown")
                    val id = SyncCrypto.decrypt(p.secret, Base64.getDecoder().decode(body.trim()))?.let { String(it) }
                        ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "key")
                    val blob = app.maps.blob(id) ?: return notFound()
                    text(Base64.getEncoder().encodeToString(SyncCrypto.encrypt(p.secret, blob)))
                }
                "/unlink" -> {
                    val id = s.headers["x-peer"] ?: ""
                    val p = peers.firstOrNull { it.id == id }
                    if (p != null && SyncCrypto.decrypt(p.secret, Base64.getDecoder().decode(body.trim())) != null) { peers.remove(p); savePeers() }
                    text("ok")
                }
                else -> notFound()
            }
        }.getOrElse { Log.w(TAG, "запрос ${s.uri}: ${it.message}"); newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "bad") }

        /**
         * Тело запроса — сами и с ограничением размера. (NanoHTTPD.parseBody пишет тело любого размера во временный
         * файл и читает его в память целиком: огромный запрос из сети переполнил бы память или диск.)
         */
        private fun readBody(s: IHTTPSession, max: Int): String? {
            val len = s.headers["content-length"]?.toLongOrNull() ?: return ""
            if (len < 0 || len > max) return null
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) { val n = s.inputStream.read(buf, off, buf.size - off); if (n < 0) break; off += n }
            return String(buf, 0, off, Charsets.UTF_8)
        }

        private fun pair(body: String): Response {
            val code = pairCode
            if (code == null || System.currentTimeMillis() > pairUntil) return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "closed")
            pairCode = null                                  // код одноразовый: одна попытка
            val j = JSONObject(body)
            val secret = SyncCrypto.randomBytes(32)
            pendingPeer = Peer(j.getString("id"), j.optString("name", "устройство"), secret)
            val answer = JSONObject().put("id", myId).put("name", myName).put("secret", Base64.getEncoder().encodeToString(secret))
            val key = SyncCrypto.keyFromCode(code, Base64.getDecoder().decode(j.getString("salt")))
            return text(Base64.getEncoder().encodeToString(SyncCrypto.encrypt(key, answer.toString().toByteArray())))
        }

        private fun sync(id: String, body: String): Response {
            val box = Base64.getDecoder().decode(body.trim())
            var p = peers.firstOrNull { it.id == id }
            var plain = p?.let { SyncCrypto.decrypt(it.secret, box) }
            if (plain == null) {
                // первый обмен после связывания — второе устройство угадало код и знает общий ключ
                val pp = pendingPeer?.takeIf { it.id == id } ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "unknown")
                plain = SyncCrypto.decrypt(pp.secret, box) ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "key")
                pendingPeer = null
                peers.removeAll { it.id == id }; peers.add(pp); p = pp
                found[id]?.let { pp.host = it.host; pp.port = it.port }
                savePeers()
                Log.i(TAG, "связано с «${pp.name}»")
                main.post { onPaired?.invoke(pp.name) }
            }
            val remote = SyncDoc.decode(String(plain))
            val out = exec.submit<String> { mergeIn(remote); doc.encode() }.get()
            p!!.let { pp -> io.execute { fetchMaps(pp) } }
            p!!.lastSync = System.currentTimeMillis(); p.online = true
            return text(Base64.getEncoder().encodeToString(SyncCrypto.encrypt(p.secret, out.toByteArray())))
        }

        private fun text(t: String) = newFixedLengthResponse(Response.Status.OK, "text/plain", t)
        private fun notFound() = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
    }

    private var port = 0

    private fun startServer() {
        for (p in listOf(PORT, 0)) {
            val s = Server(p)
            if (runCatching { s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }.isSuccess) { server = s; port = s.listeningPort; break }
        }
        Log.i(TAG, "синхронизация: «$myName» ($myId), порт $port")
    }

    // ---------------- поиск устройств в сети (mDNS) ----------------
    private val nsd by lazy { app.getSystemService(NsdManager::class.java) }
    private val resolveQueue = java.util.ArrayDeque<NsdServiceInfo>()
    @Volatile private var resolving = false

    private fun startNsd() {
        if (port == 0) return
        val info = NsdServiceInfo().apply {
            serviceName = "babymon-$myId"; serviceType = TYPE; port = this@SyncManager.port
            setAttribute("id", myId); setAttribute("name", myName)
        }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener) }.onFailure { Log.w(TAG, "mDNS", it) }
        runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, discListener) }.onFailure { Log.w(TAG, "mDNS", it) }
    }

    private val regListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(i: NsdServiceInfo) {}
        override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Log.w(TAG, "mDNS регистрация: $e") }
        override fun onServiceUnregistered(i: NsdServiceInfo) {}
        override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
    }

    private val discListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t: String) {}
        override fun onDiscoveryStopped(t: String) {}
        override fun onStartDiscoveryFailed(t: String, e: Int) { Log.w(TAG, "mDNS поиск: $e") }
        override fun onStopDiscoveryFailed(t: String, e: Int) {}
        override fun onServiceFound(i: NsdServiceInfo) {
            if (!i.serviceName.startsWith("babymon-") || i.serviceName == "babymon-$myId") return
            synchronized(resolveQueue) { resolveQueue.add(i) }; resolveNext()
        }
        override fun onServiceLost(i: NsdServiceInfo) {
            val id = i.serviceName.removePrefix("babymon-")
            found.remove(id)
        }
    }

    /** Разрешать адреса по одному (старые Android не умеют несколько сразу). */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val next = synchronized(resolveQueue) { if (resolving) null else resolveQueue.poll()?.also { resolving = true } } ?: return
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) { resolving = false; resolveNext() }
            override fun onServiceResolved(i: NsdServiceInfo) {
                resolving = false
                val id = i.attributes["id"]?.let { String(it) } ?: i.serviceName.removePrefix("babymon-")
                val name = i.attributes["name"]?.let { String(it, Charsets.UTF_8) } ?: id
                val host = i.host?.let { if (it is Inet6Address) it.hostAddress else it.hostAddress }
                if (host != null && id != myId) onFound(Found(id, name, host, i.port))
                resolveNext()
            }
        })
    }

    // ---------------- поиск устройств: UDP-маяк (если роутер режет mDNS) ----------------
    private var beaconSock: java.net.DatagramSocket? = null

    private fun startBeacon() {
        if (port == 0) return
        @Suppress("DEPRECATION")
        runCatching {   // Wi-Fi телефона без этого может отбрасывать широковещательные пакеты при выключенном экране
            app.getSystemService(android.net.wifi.WifiManager::class.java).createMulticastLock("babymon:sync")
                .apply { setReferenceCounted(false); acquire() }
        }
        val sock = runCatching {
            java.net.DatagramSocket(null).apply {
                reuseAddress = true; broadcast = true; bind(java.net.InetSocketAddress(BEACON_PORT))
            }
        }.onFailure { Log.w(TAG, "маяк: ${it.message}") }.getOrNull() ?: return
        beaconSock = sock
        Thread({
            val buf = ByteArray(512)
            while (true) {
                val pkt = java.net.DatagramPacket(buf, buf.size)
                if (runCatching { sock.receive(pkt) }.isFailure) { Thread.sleep(1000); continue }
                val parts = String(pkt.data, 0, pkt.length).split(" ")
                if (parts.size < 4 || parts[0] != "BABYMON1" || parts[1] == myId) continue
                val id = parts[1]; val port = parts[2].toIntOrNull() ?: continue
                val name = runCatching { String(Base64.getDecoder().decode(parts[3]), Charsets.UTF_8) }.getOrDefault(id)
                val host = pkt.address.hostAddress ?: continue
                if (parts.size >= 6) PtzLeader.heard(id, parts[4], parts[5])
                onFound(Found(id, name, host, port))
            }
        }, "sync-beacon").apply { isDaemon = true }.start()
        exec.scheduleWithFixedDelay({ sendBeacon() }, 0, 5, TimeUnit.SECONDS)
    }

    private fun sendBeacon() {
        val sock = beaconSock ?: return
        // + вид устройства и адрес камеры: по ним выбирают, кто поворачивает камеру (PtzLeader)
        val msg = ("BABYMON1 $myId $port ${Base64.getEncoder().encodeToString(myName.toByteArray())} " +
            "${PtzLeader.myKind} ${app.config.cameraHost.ifEmpty { "-" }}").toByteArray()
        val targets = mutableSetOf<java.net.InetAddress>(java.net.InetAddress.getByName("255.255.255.255"))
        runCatching {   // и широковещательный адрес каждой сети (некоторые точки доступа не пропускают 255.255.255.255)
            java.net.NetworkInterface.getNetworkInterfaces()?.toList()?.filter { it.isUp && !it.isLoopback }
                ?.forEach { ni -> ni.interfaceAddresses.mapNotNull { it.broadcast }.forEach { targets.add(it) } }
        }
        for (t in targets) runCatching { sock.send(java.net.DatagramPacket(msg, msg.size, t, BEACON_PORT)) }
    }

    /** Нашли устройство (mDNS или маяк): запомнить адрес; связанное — сразу обменяться. */
    private fun onFound(f: Found) {
        if (f.id == myId) return
        found[f.id] = f
        peers.firstOrNull { it.id == f.id }?.let { p ->
            val moved = p.host != f.host || p.port != f.port
            if (moved) { p.host = f.host; p.port = f.port; savePeers() }
            if (moved || (!p.online && System.currentTimeMillis() - lastTry.getOrDefault(p.id, 0L) > 15_000)) {
                lastTry[p.id] = System.currentTimeMillis()
                io.execute { syncWith(p) }
            }
        }
    }
    private val lastTry = ConcurrentHashMap<String, Long>()

    // ---------------- хранение пар ----------------
    private fun loadPeers() {
        val a = runCatching { JSONArray(prefs.getString("peers", "[]")) }.getOrNull() ?: return
        peers.clear()
        for (i in 0 until a.length()) a.getJSONObject(i).let { o ->
            peers.add(Peer(o.getString("id"), o.getString("name"), Base64.getDecoder().decode(o.getString("secret")),
                o.optString("host").ifEmpty { null }, o.optInt("port"), o.optLong("last")))
        }
    }

    @Synchronized private fun savePeers() {
        val a = JSONArray()
        peers.forEach { p ->
            a.put(JSONObject().put("id", p.id).put("name", p.name).put("secret", Base64.getEncoder().encodeToString(p.secret))
                .put("host", p.host ?: "").put("port", p.port).put("last", p.lastSync))
        }
        prefs.edit().putString("peers", a.toString()).apply()
    }

    companion object {
        /** Предел тела обмена: весь документ настроек с видами камеры — сотни КБ; 8 МБ с большим запасом. */
        const val MAX_SYNC_BODY = 8 * 1024 * 1024
        const val PORT = 8767
        const val BEACON_PORT = 8768
        const val TYPE = "_babymon._tcp."
        private const val TAG = "BabymonSync"
    }
}
