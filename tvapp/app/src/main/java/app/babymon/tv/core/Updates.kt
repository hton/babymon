package app.babymon.tv.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновления из выпусков GitHub (открытый репозиторий, без входа). Файлы выпуска называются
 * babymon-tv-0.8.4.apk, babymon-phone-0.8.4.apk, babymon-macos-0.9.1.dmg — по имени понятны устройство и версия.
 * Берём самую новую версию своего устройства по всем последним выпускам (в выпуске может не быть файла для всех).
 */
object Updates {
    const val REPO = "hton/babymon"
    const val PAGE = "https://github.com/$REPO/releases"

    data class Update(val version: String, val url: String, val size: Long)

    /** Есть ли версия новее current для устройства kind («tv», «phone», «macos»). null — нет. Блокирующий вызов. */
    fun check(kind: String, ext: String, current: String): Update? {
        val json = get("https://api.github.com/repos/$REPO/releases?per_page=20")
        return pick(json, kind, ext, current)
    }

    /** Разбор ответа GitHub без JSON-библиотеки (её нет в общих проверках): адреса файлов и их размеры. */
    fun pick(json: String, kind: String, ext: String, current: String): Update? {
        val re = Regex("\"size\"\\s*:\\s*(\\d+)[^{}]*?\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"")
        val name = Regex("babymon-${Regex.escape(kind)}-(\\d+(?:\\.\\d+)*)\\.${Regex.escape(ext)}$")
        return re.findAll(json).mapNotNull { m ->
            val url = m.groupValues[2]
            val v = name.find(url.substringAfterLast('/'))?.groupValues?.get(1) ?: return@mapNotNull null
            Update(v, url, m.groupValues[1].toLong())
        }.filter { newer(it.version, current) }.maxWithOrNull { a, b -> compare(a.version, b.version) }
    }

    fun newer(v: String, current: String) = compare(v, current) > 0

    /** 0.10.0 > 0.9.3: по числам, а не по строке. */
    fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** Скачать файл обновления (с переходами GitHub на хранилище). progress(скачано, всего). */
    fun download(u: Update, to: File, progress: (Long, Long) -> Unit) {
        val c = open(u.url)
        val total = c.contentLengthLong.takeIf { it > 0 } ?: u.size
        val tmp = File(to.path + ".part")
        c.inputStream.use { inp ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (done - last > 512 * 1024) { last = done; progress(done, total) }
                }
                progress(done, total)
                check(total <= 0 || done == total) { "файл скачан не полностью ($done из $total)" }
            }
        }
        if (!tmp.renameTo(to)) { to.delete(); check(tmp.renameTo(to)) { "не удалось сохранить файл" } }
    }

    private fun get(url: String): String = open(url).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(5) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 30_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "babymon-updater")
            c.setRequestProperty("Accept", if (u.contains("api.github.com")) "application/vnd.github+json" else "application/octet-stream")
            val code = c.responseCode
            if (code in 300..399) { u = c.getHeaderField("Location") ?: error("переход без адреса"); c.disconnect(); return@repeat }
            check(code == 200) { "сервер ответил $code" }
            return c
        }
        error("слишком много переходов")
    }
}
