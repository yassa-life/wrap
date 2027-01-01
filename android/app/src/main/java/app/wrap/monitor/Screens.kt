package app.wrap.monitor

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.wrap.*
import app.wrap.link.ClipActivity
import app.wrap.link.Core
import app.wrap.link.Unlock
import app.wrap.link.objects
import app.wrap.link.quick
import app.wrap.link.routeText
import app.wrap.power.*
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

// Checked for colour-blind separation on the default dark surface.
val WIFI = Color(0xFF338CED); val MOBILE = Color(0xFFE76624); val HOTSPOT = Color(0xFF00A888)

private suspend fun <T> io(f: () -> T) = withContext(Dispatchers.IO) { f() }
fun askUsage(c: Context) = c.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))

data class Battery(val level: Int, val charging: Boolean, val watts: Double, val temp: Double, val volts: Double, val health: String, val cycles: Int, val fullIn: Long, val plug: String)
fun battery(c: Context): Battery {
    val i = c.registerReceiver(null as BroadcastReceiver?, IntentFilter(Intent.ACTION_BATTERY_CHANGED))!!
    val m = c.getSystemService(BatteryManager::class.java)
    val v = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 1000.0
    val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
    return Battery(i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1),
        st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL, m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) / 1e6 * v,
        i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0, v,
        when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) { BatteryManager.BATTERY_HEALTH_GOOD -> "Good"; BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Too hot"; BatteryManager.BATTERY_HEALTH_COLD -> "Too cold"; BatteryManager.BATTERY_HEALTH_DEAD -> "Worn out"; else -> "Unknown" },
        if (Build.VERSION.SDK_INT >= 34) i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) else -1, m.computeChargeTimeRemaining(),
        when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) { BatteryManager.BATTERY_PLUGGED_USB -> "USB"; BatteryManager.BATTERY_PLUGGED_AC -> "Charger"; BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"; else -> "Not plugged in" })
}
data class Ram(val total: Long, val free: Long, val low: Boolean) { val used get() = total - free }
fun ram(c: Context) = ActivityManager.MemoryInfo().also { c.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.let { Ram(it.totalMem, it.availMem, it.lowMemory) }
fun storage() = StatFs(Environment.getDataDirectory().path).let { it.totalBytes to it.availableBytes }

@Composable
fun HomeScreen() {
    val act = androidx.activity.compose.LocalActivity.current
    val c = LocalContext.current; val nav = LocalNav.current; val l = look
    Page("Wrap") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            l.actions.forEachIndexed { n, a ->
                when (a) {
                    "send_files" -> Act("Send files", icon("send"), n == 0) { nav.go("files") }
                    "clipboard" -> Act("Send clipboard", icon("clipboard"), n == 0) { c.startActivity(Intent(c, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    "lock" -> Act("Lock laptop", icon("lock"), n == 0) { nav.act { nav.say(quick("lock")) } }
                    "unlock" -> Act("Unlock laptop", icon("unlock"), n == 0) { act?.let { Unlock.run(it, nav.say) } }
                    "touchpad" -> Act("Touchpad", icon("control"), n == 0) { nav.go("control") }
                    "screen" -> Act("Laptop screen", icon("screen"), n == 0) { nav.go("screen") }
                    "ring" -> Act("Ring laptop", icon("ring"), n == 0) { nav.act { nav.say(quick("ring")) } }
                    "network" -> Act("Network", icon("network"), n == 0) { nav.go("network") }
                    "distance" -> Act("Distance", icon("distance"), n == 0) { nav.go("distance") }
                    "ping" -> Act("Ping laptop", icon("ping"), n == 0) { nav.act { nav.say(quick("ping")) } }
                    "webcam" -> Act("Webcam", icon("webcam"), n == 0) { nav.act { if (usbMode(c, "uvc")) nav.say("Now choose this phone as the camera on the laptop") } }
                    "usb" -> Act("USB mode", icon("usb"), n == 0) { nav.go("access") }
                    "tether" -> Act("Hotspot", icon("tether"), n == 0) { c.startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                    "cleaner" -> Act("Clean up", icon("cleaner"), n == 0) { nav.go("cleaner") }
                    "safety" -> Act("Check apps", icon("safety"), n == 0) { nav.go("safety") }
                }
            }
        }
        l.cards.forEach { card ->
            when (card) {
                "link" -> {
                    val s by live(2000, null as org.json.JSONObject?) { Core.ask("status") }
                    val p = s?.getJSONArray("peers")?.objects().orEmpty()
                    Panel(onClick = { nav.go("link") }) {
                        if (p.isEmpty()) Line("No laptop linked", "", "Tap to link one") else p.forEach { Line(it.getString("name"), if (it.getBoolean("online")) "${it.getInt("rtt")} ms" else "", routeText(it)) }
                    }
                }
                "data" -> {
                    val ok = live(0, false) { canReadUsage(c) }.value
                    val r by live(60_000, null as DataReport?, ok) { if (ok) io { loadData(c, Span.DAY) } else null }
                    Panel(onClick = { if (ok) nav.go("usage") else askUsage(c) }) {
                        Title("Data today")
                        if (!ok) Note("Tap to allow usage access")
                        else { Big(size(r?.run { wifi + mobile + hotspot } ?: 0)); Note("Mobile ${size(r?.mobile ?: 0)}, hotspot ${size(r?.hotspot ?: 0)}") }
                    }
                }
                "battery" -> {
                    val b by live(2000, battery(c)) { battery(c) }
                    Panel(onClick = { nav.go("usage") }) {
                        Title("Battery"); Big("${b.level}%"); Meter(b.level / 100f, Modifier.padding(vertical = 8.dp))
                        Note("%s, %.1f W, %.1f °C".format(if (b.charging) "Charging" else "In use", abs(b.watts), b.temp))
                    }
                }
                "memory" -> { val m by live(3000, ram(c)) { ram(c) }; Panel(onClick = { nav.go("usage") }) { Title("Memory"); Big(size(m.used)); Meter(m.used.toFloat() / m.total, Modifier.padding(vertical = 8.dp)); Note("of ${size(m.total)}" + if (m.low) ". Running low." else "") } }
                "storage" -> { val (t, f) = remember { storage() }; Panel(onClick = { nav.go("cleaner") }) { Title("Storage"); Big(size(f) + " free"); Meter((t - f).toFloat() / t, Modifier.padding(vertical = 8.dp)); Note("${size(t - f)} used of ${size(t)}") } }
                "sensors" -> Panel(onClick = { nav.go("sensors") }) { val n = remember { c.getSystemService(android.hardware.SensorManager::class.java).getSensorList(android.hardware.Sensor.TYPE_ALL).size }; Line("Sensors", "$n", "Tap to view and test") }
            }
        }
    }
}

@Composable
fun UsageScreen() {
    val c = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    val ok = live(0, canReadUsage(c)) { canReadUsage(c) }.value
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap), Arrangement.spacedBy(look.gap)) {
        Header("Usage")
        Tabs(listOf("Data", "Screen", "Power", "Memory"), tab) { tab = it }
        if (!ok && tab != 3) NeedAccess("Android asks you to allow this once: find Wrap in the list and turn it on. What Wrap reads here stays on this phone.", "Open usage access") { askUsage(c) }
        else when (tab) { 0 -> DataTab(); 1 -> ScreenTab(); 2 -> PowerTab(); else -> MemoryTab() }
    }
}

@Composable
private fun AppIcon(a: AppInfo) {
    val bmp = remember(a) { a.icon?.toBitmap(96, 96)?.asImageBitmap() }
    if (bmp != null) Image(bmp, null, Modifier.size(36.dp)) else Icon(icon("tools"), null, Modifier.size(36.dp).padding(6.dp), look.dim)
}

@Composable
private fun DataTab() {
    val c = LocalContext.current
    var span by remember { mutableStateOf(Span.DAY) }
    val r by live(60_000, null as DataReport?, span) { io { loadData(c, span) } }
    val ready by live(3000, false) { Shell.state(c) == Shell.State.READY }
    val clients by live(10_000, emptyList<String>(), ready) { if (ready) hotspotClients(Shell.run(c, "dumpsys tethering | grep -A20 'Client Information'")) else emptyList() }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(look.gap), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Span.entries.forEach { s -> FilterChip(s == span, { span = s }, { Text(s.label) }) } } }
        val d = r ?: return@LazyColumn
        item {
            Panel {
                Big(size(d.wifi + d.mobile + d.hotspot)); Note("used, ${span.label.lowercase()}", Modifier.padding(bottom = 10.dp))
                DataChart(d.bars, span)
                Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(16.dp)) { Key(WIFI, "Wi-Fi", d.wifi); Key(MOBILE, "Mobile", d.mobile); Key(HOTSPOT, "Hotspot", d.hotspot) }
            }
        }
        if (d.hotspot > 0 || clients.isNotEmpty()) item {
            Panel {
                Title("Hotspot"); Note("Android counts hotspot data as one total. To see which programs used it, open Wrap on the laptop and pick your hotspot's name.", Modifier.padding(top = 4.dp))
                clients.forEach { Line(it, "Connected now") }
            }
        }
        items(d.apps.take(60), key = { it.uid }) { a ->
            val i = remember(a.uid) { appOf(c, a.uid) }
            Column { Line(i.name, size(a.total), "Wi-Fi ${size(a.wifi)}, mobile ${size(a.mobile)}", { AppIcon(i) }); HorizontalDivider(color = look.line) }
        }
    }
}
fun hotspotClients(text: String) = Regex("""hostname:? ?([^,\s\]]+)""", RegexOption.IGNORE_CASE).findAll(text).map { it.groupValues[1] }.filter { it != "null" }.distinct().toList()

@Composable
private fun Key(c: Color, t: String, n: Long) = Row(verticalAlignment = Alignment.CenterVertically) {
    Canvas(Modifier.size(10.dp)) { drawRoundRect(c, cornerRadius = CornerRadius(3.dp.toPx())) }
    Column(Modifier.padding(start = 6.dp)) { Text(t); Note(size(n)) }
}

/** Stacked columns. Touch or drag to read one column. */
@Composable
private fun DataChart(bars: List<Bar>, span: Span) {
    val l = look
    var pick by remember(bars) { mutableStateOf<Int?>(null) }
    val fmt = remember(span) { SimpleDateFormat(if (span == Span.DAY) "HH:mm" else "EEE d MMM", Locale.getDefault()) }
    val max = bars.maxOf { it.total }.coerceAtLeast(1)
    val b = pick?.let(bars::getOrNull)
    Note(if (b == null) "Highest: ${size(max)}. Touch the graph for details." else "${fmt.format(Date(b.at))}: Wi-Fi ${size(b.wifi)}, mobile ${size(b.mobile)}, hotspot ${size(b.hotspot)}", Modifier.heightIn(min = 36.dp))
    Canvas(Modifier.fillMaxWidth().height(150.dp).semantics { contentDescription = "Data use graph, highest ${size(max)}" }.pointerInput(bars) {
        awaitEachGesture {
            fun at(x: Float) = (x / size.width * bars.size).toInt().coerceIn(0, bars.size - 1)
            pick = at(awaitFirstDown().position.x)
            do { val e = awaitPointerEvent(); e.changes.firstOrNull()?.let { pick = at(it.position.x) } } while (e.changes.any { it.pressed })
        }
    }) {
        val slot = this.size.width / bars.size; val w = minOf(slot * .7f, 24.dp.toPx()); val h = this.size.height; val gap = 2.dp.toPx(); val r = 4.dp.toPx()
        for (g in 0..2) drawLine(l.line, Offset(0f, h * g / 2), Offset(this.size.width, h * g / 2), 1f)
        bars.forEachIndexed { n, x ->
            var y = h
            val parts = listOf(WIFI to x.wifi, MOBILE to x.mobile, HOTSPOT to x.hotspot).filter { it.second > 0 }
            parts.forEachIndexed { k, (col, v) ->
                val top = k == parts.lastIndex
                val ph = (h * v / max).coerceAtLeast(1.5f); val box = Rect(slot * n + (slot - w) / 2, y - ph + if (top) 0f else minOf(gap, ph / 2), slot * n + (slot + w) / 2, y)
                val cr = if (top) CornerRadius(minOf(r, ph / 2)) else CornerRadius.Zero
                drawPath(Path().apply { addRoundRect(RoundRect(box, cr, cr)) }, col, alpha = if (pick == null || pick == n) 1f else .45f)
                y -= ph
            }
        }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Note(fmt.format(Date(bars.first().at))); Note(if (span == Span.DAY) "24:00" else fmt.format(Date(bars.last().at))) }
}

@Composable
private fun ScreenTab() {
    val c = LocalContext.current
    var span by remember { mutableStateOf(Span.DAY) }
    val list by live(60_000, emptyList<Screen>(), span) { io { val n = System.currentTimeMillis(); screenTime(c, spanStart(span, n), n) } }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(Span.DAY, Span.WEEK).forEach { s -> FilterChip(s == span, { span = s }, { Text(s.label) }) } } }
        item { Panel(Modifier.padding(vertical = look.gap)) { Big(duration(list.sumOf { it.ms })); Note("with an app open") } }
        val max = list.firstOrNull()?.ms ?: 1
        items(list.take(50), key = { it.pkg }) { s ->
            val i = remember(s.pkg) { runCatching { appOf(c, c.packageManager.getApplicationInfo(s.pkg, 0).uid) }.getOrDefault(AppInfo(s.pkg, null, s.pkg)) }
            Column(Modifier.padding(bottom = 6.dp)) { Line(i.name, duration(s.ms), "Opened ${s.opens} time" + if (s.opens == 1) "" else "s", { AppIcon(i) }); Meter(s.ms.toFloat() / max) }
        }
    }
}

@Composable
private fun PowerTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    val b by live(1500, battery(c)) { battery(c) }
    val ready by live(3000, Shell.state(c) == Shell.State.READY) { Shell.state(c) == Shell.State.READY }
    // Real figures with advanced access; otherwise an estimate that is labelled as one.
    val rows by live(60_000, emptyList<Pair<Int, Double>>(), ready) {
        if (ready) parsePower(Shell.run(c, "dumpsys batterystats --charged | grep -E '^ +UID '")).toList().sortedByDescending { it.second }
        else io { val n = System.currentTimeMillis(); val s = spanStart(Span.DAY, n); estimate(c, screenTime(c, s, n), loadData(c, Span.DAY).apps) }
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Panel {
                Row { Column(Modifier.weight(1f)) { Big("${b.level}%"); Note(if (b.charging) "Charging, ${b.plug}" else b.plug) }; Column { Big("%.1f W".format(abs(b.watts))); Note(if (b.watts >= 0) "going in" else "being used") } }
                Meter(b.level / 100f, Modifier.padding(vertical = 10.dp))
                Line("Temperature", "%.1f °C".format(b.temp)); Line("Voltage", "%.2f V".format(b.volts)); Line("Health", b.health)
                if (b.cycles > 0) Line("Charge cycles", "${b.cycles}")
                if (b.charging && b.fullIn > 0) Line("Full in", duration(b.fullIn))
            }
        }
        item {
            Column(Modifier.padding(vertical = look.gap)) {
                Title(if (ready) "Battery used since last full charge" else "Estimated share of battery today")
                Note(if (ready) "Measured by Android." else "Worked out from screen time and data. Android keeps the real figures for itself.")
                if (!ready) TextButton({ nav.go("access") }) { Text("Get real figures") }
            }
        }
        val max = rows.firstOrNull()?.second ?: 1.0
        items(rows.filter { it.second > max / 200 }.take(40), key = { it.first }) { (uid, v) ->
            val i = remember(uid) { appOf(c, uid) }
            Column(Modifier.padding(bottom = 6.dp)) { Line(i.name, if (ready) "%.0f mAh".format(v) else "about %.0f%%".format(v), null, { AppIcon(i) }); Meter((v / max).toFloat()) }
        }
    }
}
/** shortcut: weights of 1 per screen hour and 0.3 per GB are rules of thumb; Shizuku mode replaces this with measured values. */
private fun estimate(c: Context, screen: List<Screen>, data: List<AppUse>): List<Pair<Int, Double>> {
    val score = HashMap<Int, Double>()
    screen.forEach { s -> runCatching { c.packageManager.getApplicationInfo(s.pkg, 0).uid }.getOrNull()?.let { score.merge(it, s.ms / 3.6e6, Double::plus) } }
    data.forEach { score.merge(it.uid, (it.wifi + it.mobile * 2) / 1e9 * .3, Double::plus) }
    val sum = score.values.sum().coerceAtLeast(1e-9)
    return score.map { it.key to it.value / sum * 100 }.filter { it.second >= .5 }.sortedByDescending { it.second }
}

@Composable
private fun MemoryTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    val m by live(2000, ram(c)) { ram(c) }
    val ready by live(3000, Shell.state(c) == Shell.State.READY) { Shell.state(c) == Shell.State.READY }
    val apps by live(20_000, null as List<Pair<String, Long>>?, ready) { if (ready) parseMemory(Shell.run(c, "dumpsys meminfo | sed -n '/Total PSS by process/,/Total PSS by OOM/p'")).toList().sortedByDescending { it.second } else null }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Panel { Big(size(m.used)); Note("in use of ${size(m.total)}"); Meter(m.used.toFloat() / m.total, Modifier.padding(vertical = 10.dp)); Line("Available", size(m.free)); Note("Android fills spare memory on purpose to open apps faster. A high number is normal unless the phone feels slow.") } }
        item { Spacer(Modifier.height(look.gap)) }
        if (!ready) item { NeedAccess("Android hides how much memory each app uses. Advanced access shows it.", "Set up advanced access") { nav.go("access") } }
        else if (apps == null) item { Note("Measuring every app. This takes a few seconds.") }
        val max = apps?.firstOrNull()?.second ?: 1
        items(apps.orEmpty().take(50), key = { it.first }) { (p, v) ->
            val i = remember(p) { runCatching { c.packageManager.getApplicationInfo(p, 0) }.getOrNull()?.let { AppInfo(it.loadLabel(c.packageManager).toString(), it.loadIcon(c.packageManager), p) } ?: AppInfo(p, null, p) }
            Column(Modifier.padding(bottom = 6.dp)) { Line(i.name, size(v), null, { AppIcon(i) }); Meter(v.toFloat() / max) }
        }
    }
}
