package app.wrap

import android.app.usage.NetworkStats
import android.app.usage.UsageEvents
import app.wrap.files.*
import app.wrap.monitor.*
import app.wrap.link.*
import app.wrap.measure.*
import app.wrap.net.*
import app.wrap.power.*
import app.wrap.safety.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogicTest {
    private val h = 3_600_000L
    @Test fun dataIsSplitAcrossBoundariesAndHotspotIsSeparate() {
        val r = report(listOf(Use(-h, h, 10, 1000, false), Use(h, 3 * h, 10, 400, true), Use(0, 2 * h, NetworkStats.Bucket.UID_TETHERING, 70, true), Use(23 * h, 25 * h, 11, 10, false)), Span.DAY, 0)
        assertEquals(505, r.wifi); assertEquals(400, r.mobile); assertEquals(70, r.hotspot)
        assertEquals(500, r.bars[0].wifi); assertEquals(200, r.bars[0].mobile); assertEquals(200, r.bars[1].mobile)
        assertEquals(listOf(10, 11), r.apps.map { it.uid }); assertEquals(900, r.apps[0].total)
    }
    @Test fun screenTimeCountsOneAppAtATime() {
        val R = UsageEvents.Event.ACTIVITY_RESUMED; val P = UsageEvents.Event.ACTIVITY_PAUSED; val OFF = UsageEvents.Event.SCREEN_NON_INTERACTIVE
        val s = tally(listOf(Triple("a/1", R, 0L), Triple("a/1", P, 5000L), Triple("a/2", R, 5000L), Triple("b/1", R, 9000L), Triple("b/1", OFF, 20000L)), 90000).associateBy { it.pkg }
        assertEquals(9000, s.getValue("a").ms); assertEquals(1, s.getValue("a").opens); assertEquals(11000, s.getValue("b").ms)
    }
    @Test fun readsRealReportFormats() {
        val p = parsePower("  UID u0a378: 634 fg: 402 (1h 42m) bg: 56.0\n  UID 1000: 163 bg: 163\n  UID -5: 27.5 bg: 27.5\n")
        assertEquals(634.0, p.getValue(10378), 0.0); assertEquals(163.0, p.getValue(1000), 0.0); assertEquals(27.5, p.getValue(-5), 0.0)
        val m = parseMemory("  1,002,902K: com.whatsapp (pid 5227 / activities)\n     10,000K: com.whatsapp:push (pid 9)\n    514,390K: system (pid 1544)\n")
        assertEquals(1_012_902L * 1024, m.getValue("com.whatsapp")); assertEquals(2, m.size)
    }
    @Test fun cleanerStaysInsideAndTrashRestores() {
        val root = Files.createTempDirectory("wrap").toFile().canonicalFile; val outside = Files.createTempDirectory("other").toFile().canonicalFile
        try {
            fun put(p: String, t: String, age: Long = 0) = File(root, p).apply { parentFile!!.mkdirs(); writeText(t); setLastModified(1_700_000_000_000 - age * DAY) }
            put("DCIM/a.jpg", "same", 9); put("Download/a copy.jpg", "same", 1); put("Download/b.jpg", "diff"); put("Download/old.pdf", "x1", 400); put("x.apk", "apk"); put("Android/data/app/c.jpg", "same"); put("$TRASH/1/d.jpg", "same"); File(root, "Empty").mkdirs(); File(root, "Music").mkdirs()
            val f = scan(root, 1_700_000_000_000)
            assertEquals(setOf("Download/a copy.jpg" to Junk.DUPLICATE, "Download/old.pdf" to Junk.OLD, "x.apk" to Junk.APK, "Empty" to Junk.EMPTY), f.map { it.file.relativeTo(root).path.replace('\\', '/') to it.kind }.toSet())
            val t = Trash(root); val x = File(root, "x.apk"); t.put(x, 5); assertFalse(x.exists())
            put("x.apk", "new"); val back = t.restore(t.list().first { it.at == 5L }); assertEquals("x (1).apk", back.name); assertEquals("apk", back.readText()); assertEquals("new", x.readText())
            assertThrows(java.io.IOException::class.java) { t.put(File(outside, "z").apply { writeText("z") }, 6) }; assertTrue(File(outside, "z").exists())
            assertThrows(java.io.IOException::class.java) { t.put(root, 7) }
        } finally { root.deleteRecursively(); outside.deleteRecursively() }
    }
    @Test fun distanceMaths() {
        assertEquals("45.0 cm", app.wrap.measure.metres(.45f)); assertEquals("1.25 m", app.wrap.measure.metres(1.25f))
        assertEquals(2f, app.wrap.measure.middle(listOf(9f, 1f, 2f))); assertNull(app.wrap.measure.middle(emptyList()))
        // Simple camera at the origin looking down -Z: w = -z.
        val m = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[11] = -1f }
        val p = app.wrap.measure.toScreen(m, floatArrayOf(1f, 1f, -2f), 100f, 200f)!!
        assertEquals(75f, p.x, .01f); assertEquals(50f, p.y, .01f); assertNull(app.wrap.measure.toScreen(m, floatArrayOf(0f, 0f, 1f), 100f, 200f))
    }
    @Test fun rowsStayWhenSwitched() {
        val rows = listOf("a", "b", "c", "d")
        assertEquals(rows, arrange(rows, listOf("a", "c"))); assertEquals(rows, arrange(rows, emptyList()))
        assertEquals("moving changes places with the chosen row above", listOf("c", "b", "a", "d"), arrange(rows, listOf("c", "a")))
    }
    @Test fun backupMovesOnlyWhatArrived() {
        val b = app.wrap.files.Backup; val n = app.wrap.files.Backup.Next::class.java.enumConstants!!; val (send, wait, done) = n
        assertEquals(send, b.next(10, 5_000, 90_000, null))
        for (s in listOf("queued", "active", "waiting", "paused", "failed", "cancelled")) assertEquals(s, wait, b.next(10, 5_000, 90_000, s, 10, 20))
        assertEquals(done, b.next(10, 5_000, 90_000, "done", 10, 20))
        assertEquals("edited after it was queued", send, b.next(10, 25_000, 90_000, "done", 10, 20))
        assertEquals("another size", send, b.next(11, 5_000, 90_000, "done", 10, 20))
        assertEquals("a wrong clock must not send it forever", done, b.next(10, 99_000, 90_000, "done", 10, 20))
    }
    @Test fun backupSkipsHiddenAndCopied() {
        val d = kotlin.io.path.createTempDirectory().toFile()
        try {
            for (f in listOf("a.jpg", "Trip/b.jpg", ".pending-1-c.jpg", ".trashed-1-d.jpg", "Copied/e.jpg", ".x/f.jpg")) java.io.File(d, f).apply { parentFile!!.mkdirs(); writeText("x") }
            assertEquals(setOf("a.jpg", "b.jpg"), app.wrap.files.Backup.inside(d, java.io.File(d, "Copied")).map { it.name }.toSet())
        } finally { d.deleteRecursively() }
    }
    @Test fun buttonsMatchTheEngine() {
        fun list(n: String) = Regex("$n: \\[&str; \\d+] = \\[(.*?)];").find(java.io.File("../../core/src/wrap.rs").readText())!!.groupValues[1].split(", ").map { it.trim('"') }
        val names = list("ACTIONS")
        assertEquals("the same for cards", list("CARDS"), CARDS.keys.toList()); assertEquals(list("CARDS"), app.wrap.theme.Look().cards)
        assertEquals("the engine refuses a design with a button it does not know", names.toSet(), ACTIONS.keys)
        assertTrue(app.wrap.theme.Look().actions.all { it in names })
    }
    @Test fun homeCardsStandInPairs() {
        val rows = app.wrap.monitor.homeRows(listOf("data", "link", "battery", "wifi", "memory"))
        assertEquals(listOf(listOf("data"), listOf("link"), listOf("battery", "wifi"), listOf("memory")), rows)
        assertEquals(emptyList<List<String>>(), app.wrap.monitor.homeRows(emptyList()))
    }
    @Test fun typesOnlyWhatChanged() {
        assertEquals(0 to "o", typing("hell", "hello")); assertEquals(2 to "he", typing("say teh", "say the")); assertEquals(5 to "", typing("hello", ""))
        assertEquals("an emoji is one backspace", 1 to "", typing("a😀", "a")); assertEquals("never half an emoji", 1 to "😁", typing("😀", "😁"))
    }
    @Test fun turnsAndPacksCameraPictures() {
        assertEquals(listOf(90, 180, 270, 0, 90), listOf(0, 90, 180, 270, 350).map { app.wrap.link.upright(90, it, false) })
        assertEquals(listOf(270, 180, 90, 0), listOf(0, 90, 180, 270).map { app.wrap.link.upright(270, it, true) })
        // 4 x 2 pixels, rows padded to 6, colours two apart and the last padding missing, as Android hands them out.
        val y = byteArrayOf(1, 2, 3, 4, 0, 0, 5, 6, 7, 8)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 30, 20, 31, 21), app.wrap.link.pack(4, 2, y, 6, byteArrayOf(20, 0, 21), byteArrayOf(30, 0, 31), 6, 2))
        val big = ByteArray(16) { (it / 4 * 10).toByte() } // four rows of 0, 10, 20, 30
        assertArrayEquals(byteArrayOf(5, 5, 25, 25, 9, 7), app.wrap.link.pack(4, 4, big, 4, byteArrayOf(7, 0, 0, 0), byteArrayOf(9, 0, 0, 0), 2, 1, true))
    }

    @Test fun cameraQualityFollowsTheNetwork() {
        val p = app.wrap.link.Pace(); val (low, medium, high) = app.wrap.link.Quality.entries
        fun run(windows: Int, missEvery: Int) = repeat(windows * 30) { p.next(missEvery == 0 || it % missEvery != 0) }
        run(2, 0); assertEquals(medium, p.now); run(1, 0); assertEquals(high, p.now)
        repeat(5) { run(1, 2); run(1, 0) }; assertEquals("single hiccups change nothing", high, p.now)
        run(2, 2); assertEquals(medium, p.now); run(2, 2); assertEquals(low, p.now); run(5, 2); assertEquals(low, p.now)
        run(5, 0); assertEquals("does not jump back at once", low, p.now); run(1, 0); assertEquals("but soon", medium, p.now)
        run(50, 5); assertEquals("a few missed pictures change nothing", medium, p.now)
    }

    @Test fun sortsBothWaysWithFoldersFirst() {
        class F(val n: String, val dir: Boolean, val t: Long, val s: Long, val m: Long)
        val all = listOf(F("b", false, 3, 10, 1), F("A", false, 1, 30, 3), F("c", false, 2, 10, 2), F("zip", true, 0, 0, 0), F("Art", true, 9, 0, 9))
        fun by(o: app.wrap.files.Order) = o.sort(all, F::dir, F::n, F::t, F::s, F::m).joinToString(" ") { it.n }
        assertEquals(listOf("Art zip A b c", "zip Art c b A", "Art zip b c A", "zip Art A c b", "Art zip A b c", "Art zip b c A", "Art zip A c b", "zip Art b c A"), app.wrap.files.Order.entries.map(::by))
    }
    @Test fun joinsWaitingMovesButKeepsTheirOrder() {
        val l = merge(listOf(Move("move", 1f, 2f), Move("move", 3f, -1f), Move("click", s = "l"), Move("move", 1f), Move("click", s = "l"), Move("click", s = "l")))
        assertEquals(listOf(Move("move", 4f, 1f), Move("click", s = "l"), Move("move", 1f), Move("click", s = "l"), Move("click", s = "l")), l)
    }
    @Test fun pointerIsCarefulWhenSlow() {
        assertEquals(1.5f, pace(0f), .001f); assertEquals(1.5f, pace(.1f), .001f); assertEquals(4f, pace(1f), .001f); assertEquals("never wild", 4f, pace(50f), .001f)
    }
    @Test fun laserReadsTheMiddleInMetres() {
        val seen = FloatArray(64) { if (it % 8 < 4) 2500f else 340f }; seen[27] = 717f; seen[35] = 755f // a real reading: the edge of something 34 cm away
        assertEquals(.34f, laserMetres(seen)!!, .001f); assertEquals(.058f, laserMetres(FloatArray(64) { 58f })!!, .001f); assertEquals("5.8 cm", metres(.058f))
        assertEquals(.15f, laserMetres(floatArrayOf(150f))!!, .001f); assertNull(laserMetres(FloatArray(0))); assertNull(laserMetres(FloatArray(64)))
    }
    @Test fun readsWifiNumbersAndPorts() {
        assertEquals(listOf("2.4 GHz", "5 GHz", "6 GHz"), listOf(2437, 5500, 5955).map(::bandOf)); assertEquals(listOf(6, 14, 100, 1), listOf(2437, 2484, 5500, 5955).map(::channelOf))
        assertEquals(3, crowd(2412, listOf(2412, 2412, 2432, 2437, 5180))); assertEquals(1, crowd(5180, listOf(5180, 5200)))
        val head = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid\n"
        assertEquals(listOf(Port(false, 8080, 10123, false), Port(true, 33287, 10400, false), Port(false, 5037, 2000, true)),
            parsePorts("== tcp\n$head 0: 0100007F:13AD 00000000:0000 0A 0:0 00:0 0 2000 0 1\n 1: 00000000:1F90 00000000:0000 0A 0:0 00:0 0 10123 0 1\n 2: 0A00000A:C000 08080808:01BB 01 0:0 00:0 0 10123 0 1\n== udp\n$head 3: 00000000:8207 00000000:0000 07 0:0 00:0 0 10400 0 1\n"))
        assertEquals(mapOf("192.168.1.1" to "aa:bb:cc:dd:ee:ff"), parseNeighbours("192.168.1.1 dev wlan0 lladdr aa:bb:cc:dd:ee:ff REACHABLE\n192.168.1.9 dev wlan0  FAILED\n"))
    }
    @Test fun onlySearchesHomeSizedNetworks() {
        val ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 77)
        val all = homeAddresses(ip, 24)!!.map { a -> a.joinToString(".") { (it.toInt() and 255).toString() } }
        assertEquals(254, all.size); assertEquals("192.168.1.1", all.first()); assertEquals("192.168.1.254", all.last()); assertNull(homeAddresses(ip, 19)); assertNull(homeAddresses(ip, 22))
    }
    @Test fun signalMapPointsToTheBestPlace() {
        val m = SignalMap(); m.add(floatArrayOf(0f, 0f, 0f), -70); m.add(floatArrayOf(.1f, 0f, .1f), -60); m.add(floatArrayOf(3f, 0f, 0f), -50)
        assertEquals(listOf(-65, -50), m.spots.map { it.dbm }); val b = m.best!!.at; val o = floatArrayOf(0f, 0f, 0f)
        assertEquals("to your right", way(o, floatArrayOf(0f, 0f, -1f), b)); assertEquals("behind you", way(o, floatArrayOf(-1f, 0f, 0f), b)); assertEquals("straight ahead", way(o, floatArrayOf(1f, 0f, 0f), b)); assertEquals("to your left", way(o, floatArrayOf(0f, 0f, 1f), b))
    }
    @Test fun indexSearchIsExactAndStaysInTheFolder() {
        val (w, a) = where("/s/Download", Find("50%  a_b", Kind.DOC, Age.DAY1, Least.M1), false, 2 * DAY)
        assertEquals("path>? AND path<? AND name LIKE ? ESCAPE '\\' AND name LIKE ? ESCAPE '\\' AND kind=? AND size>=1000000 AND MAX(time,added)>=$DAY AND hidden=0", w)
        assertEquals(listOf("/s/Download/", "/s/Download0", "%50\\%%", "%a\\_b%", "DOC"), a)
        assertEquals(listOf(Kind.PHOTO, Kind.DOC, Kind.OTHER, Kind.OTHER), listOf("A.JPG", "x.tar.pdf", "noext", "jpg").map(::kindOf))
    }
    @Test fun indexSkipsPrivateFoldersAndMarksHidden() {
        val root = Files.createTempDirectory("wrap").toFile()
        try {
            for (p in listOf("DCIM/a.jpg", ".x/b.txt", "Android/data/c", "Android/media/d", "$TRASH/1/e", "Download/Wrap/.wrap-part/f")) File(root, p).apply { parentFile!!.mkdirs(); writeText("12") }
            val seen = HashMap<String, Boolean>(); var bytes = 0L; walk(root) { p, _, d, s, _, h -> bytes += s; if (!d) seen[File(p).relativeTo(root).invariantSeparatorsPath] = h }
            assertEquals(mapOf("DCIM/a.jpg" to false, ".x/b.txt" to true, "Android/media/d" to false), seen); assertEquals(6, bytes)
        } finally { root.deleteRecursively() }
    }
    @Test fun resizeKeepsTheShapeAndNeverEnlarges() {
        assertEquals(1600 to 1200, fit(4000, 3000, 1600)); assertEquals(1200 to 1600, fit(3000, 4000, 1600)); assertNull(fit(1600, 900, 1600)); assertEquals(1080 to 1, fit(20000, 5, 1080))
    }
    @Test fun riskNeedsMoreThanOneSign() {
        val p = "android.permission."
        assertEquals(Risk.LOW, judge(setOf(p + "RECORD_AUDIO"), emptySet(), false, 35).first)
        assertEquals(Risk.MEDIUM, judge(setOf(p + "READ_SMS"), emptySet(), false, 35).first)
        assertEquals(Risk.HIGH, judge(setOf(p + "READ_SMS", p + "SYSTEM_ALERT_WINDOW"), emptySet(), false, 35).first)
        assertEquals(Risk.HIGH, judge(setOf(p + "SYSTEM_ALERT_WINDOW"), setOf(p + "BIND_ACCESSIBILITY_SERVICE"), false, 35).first)
    }
}
