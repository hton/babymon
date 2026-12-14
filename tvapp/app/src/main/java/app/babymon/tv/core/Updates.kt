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

    /** notes — что нового во всех выпусках новее установленной версии (от новых к старым); пусто — не известно. */
    data class Update(val version: String, val url: String, val size: Long, val notes: String = "")

    /** Есть ли версия новее current для устройства kind («tv», «phone», «macos»). null — нет. Блокирующий вызов. */
    fun check(kind: String, ext: String, current: String): Update? {
        val json = get("https://api.github.com/repos/$REPO/releases?per_page=20")
        return pick(json, kind, ext, current)
    }

    private class Release(val name: String, val body: String, val version: String?, val url: String, val size: Long)

    /** Ответ GitHub: самый новый файл своего устройства и изменения всех выпусков, где версия устройства новее current. */
    fun pick(json: String, kind: String, ext: String, current: String): Update? {
        val name = Regex("babymon-${Regex.escape(kind)}-(\\d+(?:\\.\\d+)*)\\.${Regex.escape(ext)}$")
        val releases = (MiniJson.parse(json) as? List<*>).orEmpty().mapNotNull { r ->
            val o = r as? Map<*, *> ?: return@mapNotNull null
            val asset = (o["assets"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.firstNotNullOfOrNull { a ->
                val url = a["browser_download_url"] as? String ?: return@firstNotNullOfOrNull null
                name.find(url.substringAfterLast('/'))?.groupValues?.get(1)?.let { v -> Triple(v, url, (a["size"] as? Double)?.toLong() ?: 0L) }
            }
            Release((o["name"] as? String).orEmpty().ifEmpty { (o["tag_name"] as? String).orEmpty() }, (o["body"] as? String).orEmpty(),
                asset?.first, asset?.second.orEmpty(), asset?.third ?: 0L)
        }
        val newer = releases.filter { it.version != null && newer(it.version, current) }
        val best = newer.maxWithOrNull { a, b -> compare(a.version!!, b.version!!) } ?: return null
        val notes = newer.sortedWith { a, b -> compare(b.version!!, a.version!!) }
            .mapNotNull { r -> notesOf(r.name, r.body).takeIf { it.isNotEmpty() } }.joinToString("\n\n")
        return Update(best.version!!, best.url, best.size, notes)
    }

    /** Текст выпуска для показа: заголовок, пункты «•», без повтора заголовка и пустых строк. */
    fun notesOf(title: String, body: String): String {
        val lines = body.replace("\r", "").lines().map { it.trim() }.filter { it.isNotEmpty() && it != title.trim() }
            .map { l -> if (l.startsWith("- ") || l.startsWith("* ")) "• " + l.substring(2).trim() else l.trimStart('#').trim() }
        if (lines.isEmpty()) return ""
        return (listOf(title.trim()).filter { it.isNotEmpty() } + lines).joinToString("\n")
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
