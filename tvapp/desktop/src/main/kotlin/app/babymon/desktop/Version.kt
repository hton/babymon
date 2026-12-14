package app.babymon.desktop

import java.util.Properties

/** Версия приложения (из сборки). */
object Version {
    private val p = Properties().apply { Version::class.java.getResourceAsStream("/version.properties")?.use { load(it) } }
    val name: String = p.getProperty("version", "dev")
    val build: Int = p.getProperty("build", "0").toInt()
}
