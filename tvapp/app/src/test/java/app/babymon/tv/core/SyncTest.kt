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

class UpdatesTest {
    private val json = """[{"tag_name":"b","assets":[
      {"name":"babymon-tv-0.8.4.apk","uploader":{"login":"x"},"size":100,"download_count":0,"browser_download_url":"https://github.com/hton/babymon/releases/download/b/babymon-tv-0.8.4.apk"},
      {"name":"babymon-macos-0.10.0.dmg","uploader":{"login":"x"},"size":300,"browser_download_url":"https://github.com/hton/babymon/releases/download/b/babymon-macos-0.10.0.dmg"}]},
      {"tag_name":"a","assets":[
      {"name":"babymon-tv-0.8.3.apk","uploader":{"login":"x"},"size":90,"browser_download_url":"https://github.com/hton/babymon/releases/download/a/babymon-tv-0.8.3.apk"},
      {"name":"babymon-phone-0.8.3.apk","uploader":{"login":"x"},"size":91,"browser_download_url":"https://github.com/hton/babymon/releases/download/a/babymon-phone-0.8.3.apk"},
      {"name":"babymon-macos-0.9.0.dmg","uploader":{"login":"x"},"size":200,"browser_download_url":"https://github.com/hton/babymon/releases/download/a/babymon-macos-0.9.0.dmg"}]}]"""

    @org.junit.Test fun picksNewestForDevice() {
        val tv = app.babymon.tv.core.Updates.pick(json, "tv", "apk", "0.8.3")
        org.junit.Assert.assertEquals("0.8.4", tv?.version); org.junit.Assert.assertEquals(100L, tv?.size)
        org.junit.Assert.assertNull(app.babymon.tv.core.Updates.pick(json, "phone", "apk", "0.8.3"))       // новее нет
        org.junit.Assert.assertNull(app.babymon.tv.core.Updates.pick(json, "tv", "apk", "0.8.4"))
        org.junit.Assert.assertEquals("0.10.0", app.babymon.tv.core.Updates.pick(json, "macos", "dmg", "0.9.1")?.version)  // 0.10 > 0.9
    }
}

class PtzLeaderTest {
    @org.junit.Test fun oneLeaderPerCamera() {
        val L = app.babymon.tv.core.PtzLeader
        L.reset(); L.myId = "m1"; L.myKind = "mac"
        org.junit.Assert.assertTrue(L.isLeader("cam", 0))                       // один — главный
        L.heard("p1", "phone", "cam", 0)
        org.junit.Assert.assertTrue(L.isLeader("cam", 1000))                    // Mac главнее телефона
        L.heard("t1", "tv", "other", 0)
        org.junit.Assert.assertTrue(L.isLeader("cam", 1000))                    // приставка с другой камерой не в счёт
        L.heard("t2", "tv", "cam", 1000)
        org.junit.Assert.assertFalse(L.isLeader("cam", 2000))                   // приставка главнее
        org.junit.Assert.assertTrue(L.isLeader("cam", 1000 + L.TIMEOUT_MS + 1)) // приставка пропала — снова Mac
        L.reset(); L.myId = "b"; L.myKind = "phone"; L.heard("a", "phone", "cam", 0)
        org.junit.Assert.assertFalse(L.isLeader("cam", 0))                      // два телефона — меньший id
        L.myId = "0"; org.junit.Assert.assertTrue(L.isLeader("cam", 0))
        L.reset()
    }
}

class DetectRegionTest {
    @org.junit.Test fun cropsAroundZones() {
        val z = app.babymon.tv.core.GridMask(64, 36)
        org.junit.Assert.assertNull(app.babymon.tv.core.DetectRegion.of(z, 640, 360))           // зон нет — весь кадр
        for (r in 10 until 20) for (c in 20 until 40) z[c, r] = true
        val rect = app.babymon.tv.core.DetectRegion.of(z, 640, 360)!!
        org.junit.Assert.assertArrayEquals(intArrayOf(136, 36, 328, 228), rect)              // зоны 200..400 × 100..200 + запас 64 с каждой стороны
        val rgba = ByteArray(640 * 360 * 4) { (it / 4 % 640).toByte() }
        val dets = app.babymon.tv.core.DetectRegion.detect(rgba, 640, 360, z) { px, w, h ->
            org.junit.Assert.assertEquals(328, w); org.junit.Assert.assertEquals(228, h)
            org.junit.Assert.assertEquals(136.toByte(), px[0])                                // вырезка с нужного места
            listOf(app.babymon.tv.core.Detection("person", 0.5f, 10f, 20f, 30f, 40f))
        }
        org.junit.Assert.assertEquals(146f, dets[0].x1); org.junit.Assert.assertEquals(56f, dets[0].y1)
        // широкая область (кровать) — две половины с перекрытием
        val t = app.babymon.tv.core.DetectRegion.tiles(intArrayOf(0, 60, 640, 300))
        org.junit.Assert.assertEquals(2, t.size)
        org.junit.Assert.assertArrayEquals(intArrayOf(0, 60, 365, 300), t[0])
        org.junit.Assert.assertArrayEquals(intArrayOf(275, 60, 365, 300), t[1])
    }
}
