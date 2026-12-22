package app.babymon.desktop

import app.babymon.tv.core.CamView
import app.babymon.tv.core.Config
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import app.babymon.tv.core.SceneFingerprint
import app.babymon.tv.core.ViewAlign
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/** Папка приложения: ~/Library/Application Support/Babymon (настройки, кадры уведомлений, журнал). */
object AppDir {
    val root: File = File(System.getProperty("user.home"), "Library/Application Support/Babymon").apply { mkdirs() }
    val alerts: File get() = File(root, "alerts").apply { mkdirs() }
    val logs: File get() = File(System.getProperty("user.home"), "Library/Logs/Babymon").apply { mkdirs() }
}

/**
 * Простое хранилище «ключ → значение» в JSON-файле (аналог SharedPreferences). Запись — целиком во временный файл
 * и переименование: при сбое питания файл не окажется наполовину записанным. Доступ — только у владельца
 * (в настройках пароль камеры).
 */
class Prefs(private val file: File) {
    private val data: JSONObject = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    @Synchronized fun getString(k: String): String? = if (data.has(k)) data.getString(k) else null
    @Synchronized fun getInt(k: String, d: Int): Int = if (data.has(k)) data.getInt(k) else d
    @Synchronized fun getLong(k: String, d: Long): Long = if (data.has(k)) data.getLong(k) else d
    @Synchronized fun put(k: String, v: Any) { data.put(k, v); flush() }

    private fun flush() {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(data.toString())
        runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/**
 * Настройки и комнаты — тот же формат JSON, что у приложения для ТВ и телефона (ConfigStore):
 * синхронизация передаёт эти же части, поэтому форматы должны совпадать.
 */
class ConfigStore(private val prefs: Prefs) {
    @Volatile var onChange: (() -> Unit)? = null

    fun load(): Config = prefs.getString("config")?.let { runCatching { fromJson(JSONObject(it), Config()) }.getOrNull() } ?: Config()
    fun save(cfg: Config) { prefs.put("config", toJson(cfg).toString()); onChange?.invoke() }

    data class Room(val name: String, val zones: GridMask, val ignore: GridMask, val fingerprints: List<FloatArray> = emptyList(),
                    val danger: GridMask = GridMask(), val views: Map<String, CamView> = emptyMap())

    fun loadRooms(current: Config): MutableList<Room> {
        val list = prefs.getString("rooms")?.let { s ->
            runCatching {
                val a = JSONArray(s)
                (0 until a.length()).map { i -> roomFromJson(a.getJSONObject(i).getString("name"), a.getJSONObject(i)) }
            }.getOrNull()
        }?.toMutableList() ?: mutableListOf()
        if (list.none { it.name == current.roomName }) list.add(0, Room(current.roomName, current.zones, current.ignore, danger = current.danger))
        return list
    }

    fun saveRooms(rooms: List<Room>) {
        val a = JSONArray()
        rooms.forEach { r -> a.put(roomToJson(r).put("name", r.name)) }
        prefs.put("rooms", a.toString())
        onChange?.invoke()
    }

    companion object {
        const val VERSION = 3

        private fun mask(o: JSONObject, k: String) = GridMask.decode(o.optString(k))?.resample(GridMask.COLS, GridMask.ROWS) ?: GridMask()

        fun roomFromJson(name: String, o: JSONObject): Room {
            val fa = o.optJSONArray("fp")
            return Room(name, mask(o, "zones"), mask(o, "ignore"),
                if (fa == null) emptyList() else (0 until fa.length()).mapNotNull { SceneFingerprint.decode(fa.getString(it)) },
                mask(o, "danger"), viewsFromJson(o.optJSONObject("views")))
        }

        fun roomToJson(r: Room): JSONObject = JSONObject().put("zones", r.zones.encode()).put("ignore", r.ignore.encode())
            .put("danger", r.danger.encode()).put("views", viewsToJson(r.views))
            .put("fp", JSONArray(r.fingerprints.map { SceneFingerprint.encode(it) }))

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
            put("chimeVolume", c.chimeVolume); put("roomName", c.roomName); put("autoRoom", c.autoRoom); put("ptzAuto", c.ptzAuto)
            put("ptzReturnSec", c.ptzReturnSec); put("cryDetect", c.cryDetect); put("cryIgnoreIfAdult", c.cryIgnoreIfAdult); put("popupSound", c.popupSound)
            put("detectorEnabled", c.detectorEnabled); put("detectConf", c.detectConf.toDouble())
        }

        fun fromJson(j: JSONObject, base: Config): Config {
            fun s(k: String, d: String) = if (j.has(k)) j.getString(k) else d
            fun i(k: String, d: Int) = if (j.has(k)) j.getInt(k) else d
            fun f(k: String, d: Float) = if (j.has(k)) j.getDouble(k).toFloat() else d
            fun d(k: String, d: Double) = if (j.has(k)) j.getDouble(k) else d
            fun b(k: String, d: Boolean) = if (j.has(k)) j.getBoolean(k) else d
            fun m(k: String, d: GridMask) = GridMask.decode(j.optString(k))?.resample(GridMask.COLS, GridMask.ROWS) ?: d
            return base.copy(
                cameraHost = s("cameraHost", base.cameraHost), cameraPort = i("cameraPort", base.cameraPort),
                cameraUser = s("cameraUser", base.cameraUser), cameraPass = s("cameraPass", base.cameraPass),
                analysisStream = s("analysisStream", base.analysisStream), viewStream = s("viewStream", base.viewStream),
                zones = m("zones", base.zones), ignore = m("ignore", base.ignore), danger = m("danger", base.danger),
                monitorOn = b("monitorOn", base.monitorOn),
                mode = runCatching { Mode.valueOf(j.optString("mode")) }.getOrDefault(base.mode),
                safeActiveSec = d("safeActiveSec", base.safeActiveSec), safeCooldownSec = d("safeCooldownSec", base.safeCooldownSec),
                safeSuppressIfAdultSec = d("safeSuppressIfAdultSec", base.safeSuppressIfAdultSec),
                analysisFps = f("analysisFps", base.analysisFps), pixelRatio = f("pixelRatio", base.pixelRatio),
                varThreshold = f("varThreshold", base.varThreshold), maxBlobRatio = f("maxBlobRatio", base.maxBlobRatio),
                windowSec = d("windowSec", base.windowSec), activeSec = d("activeSec", base.activeSec),
                cooldownSec = d("cooldownSec", base.cooldownSec), suppressIfAdultSec = d("suppressIfAdultSec", base.suppressIfAdultSec),
                tvPopup = b("tvPopup", base.tvPopup), popupSec = i("popupSec", base.popupSec),
                chimeVolume = i("chimeVolume", base.chimeVolume), roomName = s("roomName", base.roomName),
                autoRoom = b("autoRoom", base.autoRoom), ptzAuto = b("ptzAuto", base.ptzAuto), ptzReturnSec = d("ptzReturnSec", base.ptzReturnSec),
                cryDetect = b("cryDetect", base.cryDetect), cryIgnoreIfAdult = b("cryIgnoreIfAdult", base.cryIgnoreIfAdult),
                popupSound = b("popupSound", base.popupSound),
                detectorEnabled = b("detectorEnabled", base.detectorEnabled), detectConf = f("detectConf", base.detectConf),
            )
        }
    }
}
