package app.babymon.tv.android

import android.content.Context
import app.babymon.tv.core.CamView
import app.babymon.tv.core.ViewAlign
import app.babymon.tv.core.Config
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.SceneFingerprint
import org.json.JSONArray
import org.json.JSONObject

/** Хранение настроек на приставке (SharedPreferences, JSON). */
class ConfigStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("babymon", Context.MODE_PRIVATE)
    /** Сохранили настройки или комнаты — для синхронизации с другими устройствами. */
    @Volatile var onChange: (() -> Unit)? = null

    fun load(): Config = prefs.getString("config", null)
        ?.let { runCatching { fromJson(JSONObject(it), Config()) }.getOrNull() } ?: Config()

    fun save(cfg: Config) { prefs.edit().putString("config", toJson(cfg).toString()).apply(); onChange?.invoke() }

    /** Комната = название + свои зоны. Камеру переносят между комнатами — зоны каждой запоминаются. */
    /** fingerprints — как комната выглядит с камеры (день, вечер, ИК): по ним приложение узнаёт комнату. */
    data class Room(val name: String, val zones: GridMask, val ignore: GridMask, val fingerprints: List<FloatArray> = emptyList(),
                    val danger: GridMask = GridMask(),
                    /** Положение поворотной камеры и вид из него — для каждого режима (ключ — Mode.name). */
                    val views: Map<String, CamView> = emptyMap())

    fun loadRooms(current: Config): MutableList<Room> {
        val list = prefs.getString("rooms", null)?.let { s ->
            runCatching {
                val a = JSONArray(s)
                (0 until a.length()).map { i ->
                    val o = a.getJSONObject(i)
                    val fa = o.optJSONArray("fp")
                    Room(o.getString("name"),
                        GridMask.decode(o.optString("zones"))?.resample(GridMask.COLS, GridMask.ROWS) ?: GridMask(),
                        GridMask.decode(o.optString("ignore"))?.resample(GridMask.COLS, GridMask.ROWS) ?: GridMask(),
                        if (fa == null) emptyList() else (0 until fa.length()).mapNotNull { SceneFingerprint.decode(fa.getString(it)) },
                        GridMask.decode(o.optString("danger"))?.resample(GridMask.COLS, GridMask.ROWS) ?: GridMask(),
                        viewsFromJson(o.optJSONObject("views")))
                }
            }.getOrNull()
        }?.toMutableList() ?: mutableListOf()
        if (list.none { it.name == current.roomName }) list.add(0, Room(current.roomName, current.zones, current.ignore, danger = current.danger))
        return list
    }

    fun saveRooms(rooms: List<Room>) {
        val a = JSONArray()
        rooms.forEach { r ->
            a.put(JSONObject().put("name", r.name).put("zones", r.zones.encode()).put("ignore", r.ignore.encode()).put("danger", r.danger.encode())
                .put("views", viewsToJson(r.views)).put("fp", JSONArray(r.fingerprints.map { SceneFingerprint.encode(it) })))
        }
        prefs.edit().putString("rooms", a.toString()).apply()
        onChange?.invoke()
    }

    companion object {
        const val VERSION = 3

        fun viewsToJson(v: Map<String, CamView>) = JSONObject().apply {
            for ((k, cv) in v) put(k, JSONObject().put("x", cv.x.toDouble()).put("y", cv.y.toDouble())
                .put("t", ViewAlign.encodeMain(cv.thumb)).put("n", ViewAlign.encodeMain(cv.night))
                .apply {
                    // варианты эталона под другой свет — отдельно (поля нет — как в прежних версиях)
                    ViewAlign.encodeExtra(cv.thumb).takeIf { it.isNotEmpty() }?.let { put("t2", it) }
                    ViewAlign.encodeExtra(cv.night).takeIf { it.isNotEmpty() }?.let { put("n2", it) }
                })
        }

        fun viewsFromJson(o: JSONObject?): Map<String, CamView> {
            if (o == null) return emptyMap()
            return o.keys().asSequence().mapNotNull { k ->
                val j = o.optJSONObject(k) ?: return@mapNotNull null
                k to CamView(j.optDouble("x").toFloat(), j.optDouble("y").toFloat(), ViewAlign.decodeRefs(j.optString("t"), j.optString("t2")), ViewAlign.decodeRefs(j.optString("n"), j.optString("n2")))
            }.filter { !it.second.x.isNaN() && !it.second.y.isNaN() }.toMap()
        }

        fun toJson(c: Config): JSONObject = JSONObject().apply {
            put("v", VERSION)
            put("cameraHost", c.cameraHost); put("cameraPort", c.cameraPort)
            put("cameraUser", c.cameraUser); put("cameraPass", c.cameraPass)
            put("analysisStream", c.analysisStream); put("viewStream", c.viewStream)
            put("zones", c.zones.encode()); put("ignore", c.ignore.encode()); put("danger", c.danger.encode())
            put("mode", c.mode.name); put("monitorOn", c.monitorOn); put("safeActiveSec", c.safeActiveSec); put("safeCooldownSec", c.safeCooldownSec)
            put("safeSuppressIfAdultSec", c.safeSuppressIfAdultSec)
            put("analysisFps", c.analysisFps.toDouble()); put("pixelRatio", c.pixelRatio.toDouble())
            put("varThreshold", c.varThreshold.toDouble()); put("maxBlobRatio", c.maxBlobRatio.toDouble())
            put("windowSec", c.windowSec); put("activeSec", c.activeSec)
            put("cooldownSec", c.cooldownSec); put("suppressIfAdultSec", c.suppressIfAdultSec)
            put("tvPopup", c.tvPopup); put("popupSec", c.popupSec)
            put("chimeVolume", c.chimeVolume); put("roomName", c.roomName); put("autoRoom", c.autoRoom); put("ptzAuto", c.ptzAuto); put("ptzReturnSec", c.ptzReturnSec); put("cryDetect", c.cryDetect); put("cryIgnoreIfAdult", c.cryIgnoreIfAdult); put("popupSound", c.popupSound)
            put("detectorEnabled", c.detectorEnabled); put("detectConf", c.detectConf.toDouble())
            put("telegramToken", c.telegramToken); put("telegramChatIds", JSONArray(c.telegramChatIds)); put("telegramAlerts", c.telegramAlerts)
        }

        fun fromJson(j: JSONObject, base: Config): Config {
            fun s(k: String, d: String) = if (j.has(k)) j.getString(k) else d
            fun i(k: String, d: Int) = if (j.has(k)) j.getInt(k) else d
            fun f(k: String, d: Float) = if (j.has(k)) j.getDouble(k).toFloat() else d
            fun d(k: String, d: Double) = if (j.has(k)) j.getDouble(k) else d
            fun b(k: String, d: Boolean) = if (j.has(k)) j.getBoolean(k) else d
            return base.copy(
                cameraHost = s("cameraHost", base.cameraHost), cameraPort = i("cameraPort", base.cameraPort),
                cameraUser = s("cameraUser", base.cameraUser), cameraPass = s("cameraPass", base.cameraPass),
                analysisStream = s("analysisStream", base.analysisStream), viewStream = s("viewStream", base.viewStream),
                zones = GridMask.decode(j.optString("zones"))?.resample(GridMask.COLS, GridMask.ROWS) ?: base.zones,
                ignore = GridMask.decode(j.optString("ignore"))?.resample(GridMask.COLS, GridMask.ROWS) ?: base.ignore,
                danger = GridMask.decode(j.optString("danger"))?.resample(GridMask.COLS, GridMask.ROWS) ?: base.danger,
                monitorOn = b("monitorOn", base.monitorOn),
                mode = runCatching { app.babymon.tv.core.Mode.valueOf(j.optString("mode")) }.getOrDefault(base.mode),
                safeActiveSec = j.optDouble("safeActiveSec", base.safeActiveSec),
                safeCooldownSec = j.optDouble("safeCooldownSec", base.safeCooldownSec),
                safeSuppressIfAdultSec = j.optDouble("safeSuppressIfAdultSec", base.safeSuppressIfAdultSec),
                analysisFps = if (j.optInt("v", 1) >= 3) f("analysisFps", base.analysisFps) else base.analysisFps, pixelRatio = f("pixelRatio", base.pixelRatio),
                varThreshold = f("varThreshold", base.varThreshold), maxBlobRatio = f("maxBlobRatio", base.maxBlobRatio),
                windowSec = d("windowSec", base.windowSec), activeSec = d("activeSec", base.activeSec),
                cooldownSec = d("cooldownSec", base.cooldownSec), suppressIfAdultSec = d("suppressIfAdultSec", base.suppressIfAdultSec),
                tvPopup = b("tvPopup", base.tvPopup), popupSec = i("popupSec", base.popupSec),
                chimeVolume = i("chimeVolume", base.chimeVolume), roomName = s("roomName", base.roomName),
                autoRoom = b("autoRoom", base.autoRoom), ptzAuto = b("ptzAuto", base.ptzAuto), ptzReturnSec = d("ptzReturnSec", base.ptzReturnSec), cryDetect = b("cryDetect", base.cryDetect), cryIgnoreIfAdult = b("cryIgnoreIfAdult", base.cryIgnoreIfAdult), popupSound = b("popupSound", base.popupSound),
                detectorEnabled = b("detectorEnabled", base.detectorEnabled), detectConf = f("detectConf", base.detectConf),
                telegramToken = s("telegramToken", base.telegramToken),
                telegramChatIds = j.optJSONArray("telegramChatIds")?.let { a -> (0 until a.length()).map { a.getLong(it) } }
                    ?: base.telegramChatIds,
                telegramAlerts = b("telegramAlerts", base.telegramAlerts),
            )
        }
    }
}
