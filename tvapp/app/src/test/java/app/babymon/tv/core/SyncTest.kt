package app.babymon.tv.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncTest {
    private fun doc(vararg p: Pair<String, SyncDoc.Section>) = SyncDoc(mapOf(*p))
    private fun s(v: Long, d: String?) = SyncDoc.Section(v, d)

    @Test fun laterChangeWinsPerSection() {
        // ТВ поменял «Детскую», телефон в это время — «Спальню»: сохраняются обе правки
        val tv = doc("room:Детская" to s(200, "tv"), "room:Спальня" to s(100, "old"), "camera" to s(50, "cam"))
        val phone = doc("room:Детская" to s(100, "old"), "room:Спальня" to s(300, "phone"), "camera" to s(50, "cam"))
        val a = tv.merge(phone); val b = phone.merge(tv)
        assertEquals(a.sections, b.sections)
        assertEquals("tv", a.sections["room:Детская"]!!.data)
        assertEquals("phone", a.sections["room:Спальня"]!!.data)
        assertEquals(setOf("room:Спальня"), tv.changedIn(a))
    }

    @Test fun deletionPropagatesAndOldEditDoesNotResurrect() {
        val tv = doc("room:Кухня" to s(500, null))
        val phone = doc("room:Кухня" to s(400, "zones"))
        assertNull(phone.merge(tv).sections["room:Кухня"]!!.data)
        // новое устройство «берёт настройки с другого»: его части с v=0 проигрывают любым
        val fresh = doc("room:Гостиная" to s(0, null))
        assertEquals("z", fresh.merge(doc("room:Гостиная" to s(1, "z"))).sections["room:Гостиная"]!!.data)
    }

    @Test fun equalTimeIsDeterministic() {
        val a = doc("k" to s(10, "a")); val b = doc("k" to s(10, "b"))
        assertEquals(a.merge(b).sections, b.merge(a).sections)
    }

    @Test fun encodeRoundTrip() {
        val d = doc("camera" to s(1, "{\"pass\":\"p@ss\\tx\"}\nline"), "room:Детская" to s(2, null))
        assertEquals(d.sections, SyncDoc.decode(d.encode()).sections)
    }

    @Test fun fingerprintReencodeIsStable() {
        // иначе устройства бесконечно пересылали бы друг другу «изменённые» отпечатки комнат
        val f = FloatArray(2 * SceneFingerprint.N) { i -> ((i * 37) % 200 - 100) / 25f }
        val e1 = SceneFingerprint.encode(f)
        val e2 = SceneFingerprint.encode(SceneFingerprint.decode(e1)!!)
        assertEquals(e1, e2)
        assertEquals(e2, SceneFingerprint.encode(SceneFingerprint.decode(e2)!!))
    }

    @Test fun cryptoRoundTripAndWrongKey() {
        val k = SyncCrypto.randomBytes(32)
        val box = SyncCrypto.encrypt(k, "секрет".toByteArray())
        assertArrayEquals("секрет".toByteArray(), SyncCrypto.decrypt(k, box))
        assertNull(SyncCrypto.decrypt(SyncCrypto.randomBytes(32), box))
        val salt = SyncCrypto.randomBytes(16)
        val c1 = SyncCrypto.keyFromCode("123456", salt)
        assertNull(SyncCrypto.decrypt(SyncCrypto.keyFromCode("123457", salt), SyncCrypto.encrypt(c1, byteArrayOf(1))))
    }
}
