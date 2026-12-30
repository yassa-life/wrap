package app.wrap

import android.app.usage.NetworkStats
import android.app.usage.UsageEvents
import app.wrap.files.*
import app.wrap.monitor.*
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
    @Test fun riskNeedsMoreThanOneSign() {
        val p = "android.permission."
        assertEquals(Risk.LOW, judge(setOf(p + "RECORD_AUDIO"), emptySet(), false, 35).first)
        assertEquals(Risk.MEDIUM, judge(setOf(p + "READ_SMS"), emptySet(), false, 35).first)
        assertEquals(Risk.HIGH, judge(setOf(p + "READ_SMS", p + "SYSTEM_ALERT_WINDOW"), emptySet(), false, 35).first)
        assertEquals(Risk.HIGH, judge(setOf(p + "SYSTEM_ALERT_WINDOW"), setOf(p + "BIND_ACCESSIBILITY_SERVICE"), false, 35).first)
    }
}
