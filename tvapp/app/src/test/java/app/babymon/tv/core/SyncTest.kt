package app.babymon.tv.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun sameDataInOtherFieldOrderIsNotAChange() {
        // Mac и Android пишут поля JSON в разном порядке — это не изменение, обмен не должен идти по кругу
        val tv = doc("sleep" to s(10, "{\"activeSec\":4,\"suppress\":10.0,\"x\":[1,\"a\"]}"))
        val mac = doc("sleep" to s(10, "{\"x\":[1.0,\"a\"],\"suppress\":10,\"activeSec\":4.0}"))
        assertTrue(SyncDoc.same(tv.sections["sleep"]!!.data, mac.sections["sleep"]!!.data))
        assertEquals(emptySet<String>(), tv.changedIn(tv.merge(mac)))
        assertEquals(emptySet<String>(), mac.changedIn(mac.merge(tv)))
        assertFalse(SyncDoc.same("{\"a\":1}", "{\"a\":2}"))
        // разные данные при равном времени — одинаковый выбор на обоих устройствах
        val a = doc("k" to s(5, "{\"b\":1,\"a\":2}")); val b = doc("k" to s(5, "{\"a\":1}"))
        assertTrue(SyncDoc.same(a.merge(b).sections["k"]!!.data, b.merge(a).sections["k"]!!.data))
    }

    @Test fun freshlyLinkedDeviceDoesNotOverrideRooms() {
        // после «Связать» части с v=0: даже если свои данные отличаются, время не ставится до первого обмена
        val placeholder = s(0, null)
        assertEquals(0L, SyncDoc.nextVersion(placeholder, upgraded = false, now = 1000) { 1000 })
        val mine = doc("views:Спальня" to s(0, "old"))
        val other = doc("views:Спальня" to s(500, "new"))
        assertEquals("new", mine.merge(other).sections["views:Спальня"]!!.data)
        // обычная правка — новое время; новая версия приложения — прежнее; новая часть — от first()
        assertEquals(1000L, SyncDoc.nextVersion(s(10, "a"), false, 1000) { 0 })
        assertEquals(10L, SyncDoc.nextVersion(s(10, "a"), true, 1000) { 0 })
        assertEquals(77L, SyncDoc.nextVersion(null, false, 1000) { 77 })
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

    @org.junit.Test fun collectsNotesOfAllSkippedReleases() {
        // как в ответе GitHub: перевод строки, кавычки и \\ в тексте экранированы
        fun esc(t: String) = t.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n")
        fun rel(tag: String, tv: String, body: String) = """{"tag_name":"$tag","name":"ТВ $tv","body":"${esc(body)}","assets":[
          {"name":"x","size":5,"browser_download_url":"https://github.com/hton/babymon/releases/download/$tag/babymon-tv-$tv.apk"}]}"""
        val j = "[" + listOf(
            rel("c", "0.8.15", "ТВ 0.8.15\r\n- пауза 10 с\n- \"кавычки\" и «»"),
            rel("b", "0.8.14", "- экран зон"),
            rel("a", "0.8.13", "- старое")).joinToString(",") + "]"
        val u = app.babymon.tv.core.Updates.pick(j, "tv", "apk", "0.8.13")!!
        org.junit.Assert.assertEquals("0.8.15", u.version)
        // от новых к старым, заголовок не повторяется, пункты — «•», установленная 0.8.13 не входит
        org.junit.Assert.assertEquals("ТВ 0.8.15\n• пауза 10 с\n• \"кавычки\" и «»\n\nТВ 0.8.14\n• экран зон", u.notes)
    }

    @org.junit.Test fun miniJsonParses() {
        val v = app.babymon.tv.core.MiniJson.parse("""{"a":[1,2.5,-3e2],"b":true,"c":null,"d":"x\ty","e":{}}""") as Map<*, *>
        org.junit.Assert.assertEquals(listOf(1.0, 2.5, -300.0), v["a"])
        org.junit.Assert.assertEquals(true, v["b"]); org.junit.Assert.assertNull(v["c"])
        org.junit.Assert.assertEquals("x\ty", v["d"]); org.junit.Assert.assertEquals(emptyMap<String, Any>(), v["e"])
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

class PtzLeaderStartupTest {
    @Test fun notLeaderUntilBeaconsHeard() {
        val L = PtzLeader
        L.reset(); L.myId = "mac1"; L.myKind = "mac"
        L.started(now = 1_000)
        assertFalse(L.isLeader("cam", now = 5_000))                 // 4 с после запуска — ещё слушаем
        assertEquals(12_000L, L.startupLeftMs(now = 4_000))
        L.heard("tv1", "tv", "cam", now = 6_000)                    // приставка объявилась
        assertFalse(L.isLeader("cam", now = 17_000))                // главная — приставка
        L.reset(); L.myId = "mac1"; L.myKind = "mac"; L.started(now = 1_000)
        assertTrue(L.isLeader("cam", now = 16_000))                 // одна в сети — главная после 15 с
        L.reset()
    }
}

class RoomPartsTest {
    private fun sec(v: Long, d: String?) = SyncDoc.Section(v, d)

    @Test fun newerPartWinsSeparately() {
        // как со спальней: приставка нашла положение поворота в 20:00, Mac запомнил вид комнаты в 20:08
        val tv = SyncDoc(mapOf("room:Спальня" to sec(2000, "tv-all"), "views:Спальня" to sec(2000, "tv-views"), "fp:Спальня" to sec(1000, "old-fp")))
        val mac = SyncDoc(mapOf("room:Спальня" to sec(2008, "mac-all"), "views:Спальня" to sec(1000, "old-views"), "fp:Спальня" to sec(2008, "mac-fp")))
        for (m in listOf(tv.merge(mac), mac.merge(tv))) {
            assertEquals("tv-views", m.sections["views:Спальня"]!!.data)     // положение — свежее с приставки
            assertEquals("mac-fp", m.sections["fp:Спальня"]!!.data)          // вид для узнавания — свежий с Mac
        }
    }

    @Test fun keys() {
        assertTrue(RoomParts.isRoomKey("room:A")); assertTrue(RoomParts.isRoomKey("views:A")); assertFalse(RoomParts.isRoomKey("camera"))
        assertEquals("room:Спальня", RoomParts.roomKeyOf("fp:Спальня"))
        assertNull(RoomParts.roomKeyOf("room:Спальня"))
    }

    @Test fun firstVersionOfPartComesFromRoomRecord() {
        val before = mapOf("room:A" to sec(1234, "x"))
        assertEquals(1234L, RoomParts.firstVersion("views:A", before, now = 9999))   // после обновления — метка записи комнаты
        assertEquals(9999L, RoomParts.firstVersion("views:B", before, now = 9999))   // новая комната — сейчас
        assertEquals(9999L, RoomParts.firstVersion("camera", before, now = 9999))
    }
}

class SyncStatusTest {
    private val min = 60_000L
    private val now = 1_800_000_000_000L

    @Test fun warnsOnlyAboutDevicesWithoutExchangeAfterChange() {
        val changed = now - 10 * min
        val peers = listOf(SyncStatus.PeerState("ТВ", now - min), SyncStatus.PeerState("Телефон", now - 60 * min))
        assertEquals(listOf("Телефон"), SyncStatus.undelivered(changed, peers, now).map { it.name })
        val w = SyncStatus.warning(changed, peers, now)!!
        assertTrue(w, "«Телефон» — нет связи с" in w)
        assertFalse(w, "«ТВ»" in w)
    }

    @Test fun noWarningWhileChangeIsInFlightOrDelivered() {
        val peers = listOf(SyncStatus.PeerState("Телефон", now - 60 * min))
        assertEquals(null, SyncStatus.warning(now - 30_000, peers, now))          // меньше 1,5 мин — ещё в пути
        assertEquals(null, SyncStatus.warning(0, peers, now))                     // изменений не было
        assertEquals(null, SyncStatus.warning(now - 10 * min, listOf(SyncStatus.PeerState("ТВ", now - min)), now))
        assertTrue(SyncStatus.warning(now - 10 * min, listOf(SyncStatus.PeerState("Новый", 0)), now)!!.contains("ещё не было обмена"))
    }
}

