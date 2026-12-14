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

    /** Части, которые в merged отличаются от этого документа (их надо применить локально). */
    fun changedIn(merged: SyncDoc): Set<String> = merged.sections.filter { (k, s) -> sections[k] != s }.keys

    fun encode(): String = sections.entries.sortedBy { it.key }.joinToString("\n") { (k, s) ->
        b64(k) + "\t" + s.v + "\t" + (s.data?.let { b64(it) } ?: "-")
    }

    companion object {
        private fun wins(a: Section, b: Section): Boolean =
            a.v > b.v || (a.v == b.v && (a.data ?: "") > (b.data ?: ""))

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
