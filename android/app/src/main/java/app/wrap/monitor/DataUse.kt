package app.wrap.monitor

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.os.Process
import java.util.Calendar

enum class Span(val label: String, val bars: Int, val hours: Int) { DAY("Today", 12, 2), WEEK("7 days", 7, 24), MONTH("30 days", 30, 24) }
data class Use(val start: Long, val end: Long, val uid: Int, val bytes: Long, val mobile: Boolean)
data class Bar(val at: Long, var wifi: Long = 0, var mobile: Long = 0, var hotspot: Long = 0) { val total get() = wifi + mobile + hotspot }
data class AppUse(val uid: Int, val wifi: Long, val mobile: Long) { val total get() = wifi + mobile }
data class DataReport(val bars: List<Bar>, val apps: List<AppUse>, val wifi: Long, val mobile: Long, val hotspot: Long)

fun spanStart(s: Span, now: Long): Long = Calendar.getInstance().apply {
    timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    add(Calendar.DAY_OF_MONTH, -(s.bars.takeIf { s != Span.DAY } ?: 1) + 1)
}.timeInMillis

/**
 * Android records use in blocks of about two hours. A block that crosses a boundary is split by time,
 * which is also how Android's own data screen counts it.
 */
fun report(uses: List<Use>, s: Span, start: Long): DataReport {
    val step = s.hours * 3_600_000L
    val end = start + step * s.bars
    val bars = List(s.bars) { Bar(start + it * step) }
    val wifi = HashMap<Int, Long>(); val mobile = HashMap<Int, Long>()
    for (u in uses) {
        val len = (u.end - u.start).coerceAtLeast(1)
        var at = maxOf(u.start, start)
        while (at < minOf(u.end, end)) {
            val n = ((at - start) / step).toInt()
            val to = minOf(u.end, start + (n + 1) * step)
            val part = (u.bytes.toDouble() * (to - at) / len).toLong()
            val b = bars[n]
            when {
                u.uid == NetworkStats.Bucket.UID_TETHERING -> b.hotspot += part
                u.mobile -> { b.mobile += part; mobile.merge(u.uid, part, Long::plus) }
                else -> { b.wifi += part; wifi.merge(u.uid, part, Long::plus) }
            }
            at = to
        }
    }
    val apps = (wifi.keys + mobile.keys).map { AppUse(it, wifi[it] ?: 0, mobile[it] ?: 0) }.filter { it.total > 0 }.sortedByDescending { it.total }
    return DataReport(bars, apps, bars.sumOf { it.wifi }, bars.sumOf { it.mobile }, bars.sumOf { it.hotspot })
}

fun canReadUsage(c: Context): Boolean = c.getSystemService(AppOpsManager::class.java)
    .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED

fun loadData(c: Context, s: Span, now: Long = System.currentTimeMillis()): DataReport {
    val m = c.getSystemService(NetworkStatsManager::class.java)
    val start = spanStart(s, now)
    val out = ArrayList<Use>()
    @Suppress("DEPRECATION")
    for (type in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
        m.queryDetails(type, null, start - 2 * 3_600_000L, now).use { q ->
            val b = NetworkStats.Bucket()
            while (q.hasNextBucket()) { q.getNextBucket(b); out += Use(b.startTimeStamp, b.endTimeStamp, b.uid, b.rxBytes + b.txBytes, type == ConnectivityManager.TYPE_MOBILE) }
        }
    }
    return report(out, s, start)
}

data class AppInfo(val name: String, val icon: Drawable?, val pkg: String?)
private val names = HashMap<Int, AppInfo>()
fun appOf(c: Context, uid: Int): AppInfo = synchronized(names) {
    names.getOrPut(uid) {
        val pm = c.packageManager
        val pkgs = runCatching { pm.getPackagesForUid(uid) }.getOrNull()
        when {
            uid == NetworkStats.Bucket.UID_REMOVED -> AppInfo("Uninstalled apps", null, null)
            uid == NetworkStats.Bucket.UID_TETHERING -> AppInfo("Hotspot and tethering", null, null)
            uid == 0 || uid == 1000 || pkgs.isNullOrEmpty() -> AppInfo(if (uid == 1000 || uid == 0) "Android system" else pm.getNameForUid(uid)?.substringBefore(':') ?: "System ($uid)", null, pkgs?.firstOrNull())
            else -> pkgs.first().let { p -> runCatching { pm.getApplicationInfo(p, 0) }.getOrNull()?.let { AppInfo(it.loadLabel(pm).toString() + if (pkgs.size > 3) " and shared" else "", it.loadIcon(pm), p) } ?: AppInfo(p, null, p) }
        }
    }
}

data class Screen(val pkg: String, val ms: Long, val opens: Int)
/** Time in front and number of opens, from Android's own event log. */
fun screenTime(c: Context, start: Long, end: Long): List<Screen> {
    val q = c.getSystemService(UsageStatsManager::class.java).queryEvents(start, end)
    val e = UsageEvents.Event()
    val list = ArrayList<Triple<String, Int, Long>>()
    while (q.hasNextEvent()) { q.getNextEvent(e); list += Triple(e.packageName + "/" + e.className, e.eventType, e.timeStamp) }
    return tally(list, end)
}
fun tally(events: List<Triple<String, Int, Long>>, end: Long): List<Screen> {
    val open = HashMap<String, Long>(); val ms = HashMap<String, Long>(); val opens = HashMap<String, Int>()
    var front: String? = null
    fun close(k: String, t: Long) { open.remove(k)?.let { ms.merge(k.substringBefore('/'), t - it, Long::plus) } }
    for ((key, type, t) in events) when (type) {
        UsageEvents.Event.ACTIVITY_RESUMED -> { val p = key.substringBefore('/'); if (p != front) opens.merge(p, 1, Int::plus); front = p; open.keys.toList().filter { it != key }.forEach { close(it, t) }; open.putIfAbsent(key, t) }
        UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> close(key, t)
        UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> { open.keys.toList().forEach { close(it, t) }; front = null }
    }
    open.keys.toList().forEach { close(it, end) }
    return ms.map { (p, v) -> Screen(p, v, opens[p] ?: 0) }.filter { it.ms > 1000 }.sortedByDescending { it.ms }
}
fun duration(ms: Long): String { val m = ms / 60000; return if (m >= 60) "${m / 60} h ${m % 60} min" else if (m > 0) "$m min" else "${ms / 1000} s" }
