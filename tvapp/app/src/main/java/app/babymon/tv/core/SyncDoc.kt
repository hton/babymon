package app.babymon.tv.core

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Общие настройки устройств по частям: «камера», «сон», «безопасная зона», каждая комната отдельно…
 * У каждой части — время последнего изменения (v). При обмене по каждой части побеждает более позднее
 * изменение, поэтому правки разных комнат на разных устройствах не теряются. data == null — часть удалена
 * (например, комнату удалили — это тоже должно дойти до остальных).
 */
class SyncDoc(val sections: Map<String, Section> = emptyMap()) {
    data class Section(val v: Long, val data: String?)

    /** Слияние: по каждой части — более позднее изменение; при равном времени — одинаковый выбор на обоих устройствах. */
    fun merge(other: SyncDoc): SyncDoc {
        val out = HashMap(sections)
        for ((k, theirs) in other.sections) {
            val mine = out[k]
            if (mine == null || wins(theirs, mine)) out[k] = theirs
        }
        return SyncDoc(out)
    }

    /** Части, данные которых в merged отличаются от этого документа (их надо применить локально). */
    fun changedIn(merged: SyncDoc): Set<String> = merged.sections.filter { (k, s) -> !same(sections[k]?.data, s.data) || (k !in sections) }.keys

    fun encode(): String = sections.entries.sortedBy { it.key }.joinToString("\n") { (k, s) ->
        b64(k) + "\t" + s.v + "\t" + (s.data?.let { b64(it) } ?: "-")
    }

    companion object {
        // при равном времени одинаковые по смыслу данные не «побеждают» друг друга (иначе устройства с разным
        // порядком полей в JSON бесконечно пересылали бы одно и то же); разные — выбор по каноничной записи
        private fun wins(a: Section, b: Section): Boolean =
            a.v > b.v || (a.v == b.v && !same(a.data, b.data) && canon(a.data) > canon(b.data))

        /**
         * Время для части, данные которой поменялись на этом устройстве.
         * upgraded — новая версия приложения (новые поля — не правка человека): время прежнее.
         * v == 0 — только что связали: до первого обмена своё остаётся «старее» любого чужого,
         * иначе комнаты этого устройства перебили бы данные того, к которому подключились.
         * Новая часть — first() (метка записи её комнаты), иначе — сейчас.
         */
        fun nextVersion(cur: Section?, upgraded: Boolean, now: Long, first: () -> Long): Long = when {
            cur == null -> first()
            upgraded || cur.v == 0L -> cur.v
            else -> maxOf(now, cur.v + 1)
        }

        /** Одинаковые данные части: JSON сравнивается по смыслу — порядок полей и запись чисел не важны. */
        fun same(a: String?, b: String?): Boolean = a == b || (a != null && b != null && canon(a) == canon(b))

        /** Каноничная запись JSON: поля по алфавиту, числа одинаково. Не JSON — как есть. */
        fun canon(s: String?): String {
            if (s == null) return ""
            val v = runCatching { MiniJson.parse(s) }.getOrElse { return s }
            return StringBuilder().also { write(it, v) }.toString()
        }

        private fun write(sb: StringBuilder, v: Any?) {
            when (v) {
                null -> sb.append("null")
                is Map<*, *> -> { sb.append('{'); v.entries.sortedBy { it.key.toString() }.forEachIndexed { i, e ->
                    if (i > 0) sb.append(','); str(sb, e.key.toString()); sb.append(':'); write(sb, e.value) }; sb.append('}') }
                is List<*> -> { sb.append('['); v.forEachIndexed { i, x -> if (i > 0) sb.append(','); write(sb, x) }; sb.append(']') }
                is String -> str(sb, v)
                is Double -> sb.append(if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString())
                else -> sb.append(v.toString())
            }
        }

        private fun str(sb: StringBuilder, s: String) {
            sb.append('"')
            for (c in s) when (c) { '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); else -> sb.append(c) }
            sb.append('"')
        }

        private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
        private fun unb64(s: String) = String(Base64.getDecoder().decode(s), Charsets.UTF_8)

        fun decode(s: String): SyncDoc = SyncDoc(s.lines().filter { it.isNotBlank() }.associate { line ->
            val p = line.split("\t")
            unb64(p[0]) to Section(p[1].toLong(), if (p[2] == "-") null else unb64(p[2]))
        })
    }
}

/** Шифрование обмена: AES-GCM (подделка или чужой ключ — расшифровка не удаётся). Пароль камеры в сети не виден. */
object SyncCrypto {
    private val rnd = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    fun encrypt(key: ByteArray, plain: ByteArray): ByteArray {
        val iv = randomBytes(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return iv + c.doFinal(plain)
    }

    /** null — ключ не тот или данные испорчены. */
    fun decrypt(key: ByteArray, box: ByteArray): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, box, 0, 12))
        c.doFinal(box, 12, box.size - 12)
    }.getOrNull()

    /** Ключ из кода связывания (6 цифр, которые человек вводит на втором устройстве). */
    fun keyFromCode(code: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(code.toCharArray(), salt, 20_000, 256)).encoded
}
