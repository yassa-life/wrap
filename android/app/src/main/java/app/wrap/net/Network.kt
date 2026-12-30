package app.wrap.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.wrap.LocalNav
import app.wrap.Page
import app.wrap.link.Core
import app.wrap.link.LinkService
import app.wrap.link.WrapError
import app.wrap.link.objects
import app.wrap.live
import app.wrap.monitor.Span
import app.wrap.monitor.appOf
import app.wrap.monitor.loadData
import app.wrap.power.Shell
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress

private fun wifi(c: Context) = c.applicationContext.getSystemService(WifiManager::class.java)
/** Null when not on Wi-Fi. */
@Suppress("DEPRECATION") // the replacement needs a callback kept open, and shows nothing more without location access
fun wifiNow(c: Context): WifiInfo? = wifi(c).connectionInfo?.takeIf { it.networkId != -1 || it.rssi > -120 && it.frequency > 0 }
private fun net(c: Context): Pair<NetworkCapabilities?, LinkProperties?> { val m = c.getSystemService(ConnectivityManager::class.java); val n = m.activeNetwork; return m.getNetworkCapabilities(n) to m.getLinkProperties(n) }
private fun metered(c: Context) = net(c).first?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
private fun has(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
private fun mbps(v: Double) = if (v < 10) "%.1f Mbps".format(v) else "%.0f Mbps".format(v)

@Composable
fun NetworkScreen() {
    var tab by remember { mutableIntStateOf(0) }
    Page("Network", true) {
        Tabs(listOf("Wi-Fi", "Speed", "Devices", "Hotspot", "Ports"), tab) { tab = it }
        when (tab) { 0 -> WifiTab(); 1 -> SpeedTab(); 2 -> DevicesTab(); 3 -> HotspotTab(); else -> PortsTab() }
    }
}

@Composable
private fun WifiTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    val w by live(1000, wifiNow(c)) { wifiNow(c) }; val i = w
    if (i == null) return Panel { Text("This phone is not on Wi-Fi.") }
    Panel {
        Big("${i.rssi} dBm"); Note(strength(i.rssi) + " signal. Closer to 0 is stronger.", Modifier.padding(bottom = 8.dp))
        Meter(((i.rssi + 90) / 50f).coerceIn(0f, 1f))
        Line("Band", bandOf(i.frequency)); Line("Channel", "${channelOf(i.frequency)}"); Line("Type", standardOf(i.wifiStandard))
        Line("Link speed", "${i.rxLinkSpeedMbps} down, ${i.txLinkSpeedMbps} up", "In Mbps, between the phone and the router")
        Act("Find the strongest spot", icon("network"), strong = true, modifier = Modifier.padding(top = 8.dp)) { nav.go("signal") }
    }
    var ok by remember { mutableStateOf(has(c, Manifest.permission.ACCESS_FINE_LOCATION)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { ok = has(c, Manifest.permission.ACCESS_FINE_LOCATION) }
    if (!ok) NeedAccess("The band test lists the networks around you. Android counts that as location, so it asks for precise location. The list stays on this phone.", "Allow location") { ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
    else BandTest(i.frequency)
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
@Composable
private fun BandTest(mine: Int) {
    val c = LocalContext.current; var again by remember { mutableIntStateOf(0) }; var busy by remember { mutableStateOf(false) }
    val near by produceState(null as List<ScanResult>?, again) { busy = true; if (again > 0 || value == null) { wifi(c).startScan(); delay(3500) }; value = runCatching { wifi(c).scanResults }.getOrNull().orEmpty(); busy = false }
    val name = remember(again) { wifi(c).connectionInfo?.ssid?.trim('"') }
    val all = near
    Panel {
        Title("Band test")
        if (all == null) Note("Looking at the networks around you", Modifier.padding(vertical = 8.dp))
        else if (all.isEmpty()) Note("Nothing was found. Check that Location is on in Android's settings.", Modifier.padding(vertical = 8.dp))
        else {
            val same = all.filter { @Suppress("DEPRECATION") it.SSID == name }.groupBy { bandOf(it.frequency) }.mapValues { (_, l) -> l.maxBy { it.level } }
            val freqs = all.map { it.frequency }
            listOf("2.4 GHz", "5 GHz", "6 GHz").forEach { b ->
                val s = same[b]; val others = all.count { bandOf(it.frequency) == b }
                Line(b + if (b == bandOf(mine)) ", in use" else "", s?.let { "${it.level} dBm" } ?: "Not offered", (if (s != null) "${strength(s.level)}, channel ${channelOf(s.frequency)}, shared with ${(crowd(s.frequency, freqs) - 1).coerceAtLeast(0)} others. " else "") + "$others networks on this band")
            }
            // 5 and 6 GHz carry far more, so they win unless the signal is poor there.
            val best = listOf("6 GHz", "5 GHz", "2.4 GHz").firstOrNull { (same[it]?.level ?: -200) >= -70 } ?: same.maxByOrNull { it.value.level }?.key
            Text(when (best) { null -> "Your network was not in the list, so there is nothing to compare."; bandOf(mine) -> "You are on the best band here."; else -> "$best should be faster here. Android picks the band by itself; turning Wi-Fi off and on makes it choose again." }, Modifier.padding(vertical = 8.dp))
        }
        Act(if (busy) "Testing" else "Test again", enabled = !busy) { again++ }
        Note("Android allows about four tests every two minutes.", Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun SpeedTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    var step by remember { mutableStateOf<String?>(null) }; var ping by remember { mutableStateOf<Double?>(null) }; var down by remember { mutableStateOf<Double?>(null) }; var up by remember { mutableStateOf<Double?>(null) }; var warn by remember { mutableStateOf(false) }
    fun run(cap: Long) = nav.act {
        ping = null; down = null; up = null
        try {
            step = "Measuring delay"; ping = delayMs()
            step = "Measuring download"; down = flow(false, 7000, cap) { down = it }
            step = "Measuring upload"; up = flow(true, 6000, cap / 2) { up = it }
        } catch (e: java.io.IOException) { throw WrapError("The speed server could not be reached on this network.") } finally { step = null }
    }
    if (warn) AlertDialog({ warn = false }, { TextButton({ warn = false; run(20_000_000) }) { Text("Use up to 30 MB") } }, dismissButton = { TextButton({ warn = false }) { Text("Cancel") } }, title = { Text("Use mobile data?") }, text = { Text("You are on a connection that may cost data. The test stops at about 30 MB, so a very fast connection may read low.") })
    Panel {
        Title("Internet")
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), Arrangement.SpaceBetween) { listOf("Download" to down?.let(::mbps), "Upload" to up?.let(::mbps), "Delay" to ping?.let { "%.0f ms".format(it) }).forEach { (t, v) -> Column { Note(t); Text(v ?: "–", style = MaterialTheme.typography.titleMedium) } } }
        Act(step ?: "Test internet speed", strong = true, enabled = step == null) { if (metered(c)) warn = true else run(1_000_000_000) }
        Note("Uses Cloudflare's speed server, which sees your internet address as any website does. On Wi-Fi a fast connection can use several hundred MB.", Modifier.padding(top = 8.dp))
    }
    val on by live(3000, false) { Core.ask("status").getJSONArray("peers").objects().any { it.getBoolean("online") } }
    var link by remember { mutableStateOf<Pair<Double, Double>?>(null) }; var busy by remember { mutableStateOf(false) }
    Panel {
        Title("Phone and laptop")
        link?.let { (u, d) -> Line("To laptop", mbps(u), "${size((u * 125_000).toLong())} per second"); Line("To phone", mbps(d), "${size((d * 125_000).toLong())} per second") }
        Act(if (busy) "Testing" else "Test link speed", enabled = on && !busy, modifier = Modifier.padding(top = 8.dp)) { nav.act { busy = true; try { link = Core.ask("speed").let { it.getDouble("up") to it.getDouble("down") } } finally { busy = false } } }
        Note(if (on) "Runs for 6 seconds over the route your files take. Never uses mobile data without asking." else "The laptop is offline.", Modifier.padding(top = 8.dp))
    }
}

private data class Near(val ip: String, val name: String, val what: String, val mac: String?)
private suspend fun search(c: Context): List<Near>? = coroutineScope {
    val p = net(c).second ?: return@coroutineScope null; val me = p.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return@coroutineScope null
    val all = homeAddresses(me.address.address, me.prefixLength) ?: return@coroutineScope null
    val gate = p.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway; val slots = Semaphore(48)
    val up = all.map { a -> async(Dispatchers.IO) { slots.withPermit { InetAddress.getByAddress(a).takeIf { it == me.address || runCatching { it.isReachable(500) }.getOrDefault(false) } } } }.awaitAll().filterNotNull().toMutableSet()
    // Asking everyone also filled the phone's own list of neighbours, which has devices that do not answer.
    val macs = if (Shell.state(c) == Shell.State.READY) runCatching { parseNeighbours(Shell.run(c, "ip neigh show")) }.getOrDefault(emptyMap()) else emptyMap()
    val mine = all.map { InetAddress.getByAddress(it) }.toSet(); macs.keys.map { InetAddress.getByName(it) }.filterTo(up) { it in mine }
    up.map { a -> async(Dispatchers.IO) { val ip = a.hostAddress!!; val n = a.canonicalHostName.takeIf { it != ip }?.substringBefore('.')
        Near(ip, n ?: when (a) { me.address -> "This phone"; gate -> "Router"; else -> "Unnamed device" }, when (a) { me.address -> "This phone"; gate -> "Router"; else -> "" }, macs[ip]) } }.awaitAll().sortedBy { InetAddress.getByName(it.ip).address.fold(0L) { x, b -> x * 256 + (b.toInt() and 255) } }
}

@Composable
private fun DevicesTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    var found by remember { mutableStateOf<List<Near>?>(null) }; var busy by remember { mutableStateOf(false) }; var big by remember { mutableStateOf(false) }
    val on = net(c).first?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    Panel {
        Title("Who is on this Wi-Fi"); Note("Asks every address on your home network to answer. Use it only on a network that is yours.", Modifier.padding(vertical = 8.dp))
        Act(if (busy) "Looking" else "Look for devices", strong = true, enabled = on && !busy) { nav.act { busy = true; try { found = withContext(Dispatchers.IO) { search(c) }; big = found == null } finally { busy = false } } }
        if (!on) Note("Connect to Wi-Fi first.", Modifier.padding(top = 8.dp))
        if (big) Text("This is a large shared network, such as a university or office. Wrap does not search it: asking thousands of addresses can look like an attack and get you blocked.", Modifier.padding(top = 10.dp))
    }
    found?.let { l -> Panel { Title("${l.size} devices"); l.forEach { Line(it.name, it.ip, listOfNotNull(it.what.takeIf { w -> w.isNotEmpty() && w != it.name }, it.mac).joinToString(", ").ifEmpty { null }) }; Note("Some devices stay silent and are missed." + if (Shell.state(c) != Shell.State.READY) " Advanced access finds more of them." else "", Modifier.padding(top = 8.dp)) } }
}

@Composable
private fun HotspotTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    val used by live(30_000, 0L) { withContext(Dispatchers.IO) { loadData(c, Span.DAY).hotspot } }
    var cap by remember { mutableStateOf("") }; var saved by remember { mutableLongStateOf(0) }
    LaunchedEffect(Unit) { runCatching { saved = Core.ask("setting", "k" to "ui_hot_cap").optString("v").toLongOrNull() ?: 0; if (saved > 0) cap = "$saved" } }
    val ready by live(3000, Shell.state(c) == Shell.State.READY) { Shell.state(c) == Shell.State.READY }
    Panel {
        Title("Hotspot today"); Big(size(used)); if (saved > 0) { Meter((used / (saved * 1e6f)).coerceIn(0f, 1f), Modifier.padding(vertical = 6.dp)); Note("of ${size(saved * 1_000_000)}") }
        Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            OutlinedTextField(cap, { cap = it.filter(Char::isDigit).take(7) }, Modifier.weight(1f), label = { Text("Daily limit in MB") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Act("Save", strong = true) { val v = cap.toLongOrNull() ?: 0; nav.act(if (v > 0) "Limit saved" else "Limit removed") { Core.ask("setting", "k" to "ui_hot_cap", "v" to "$v"); saved = v; LinkService.capSaved.release() } }
        }
        Note((if (ready) "At the limit, Wrap turns the hotspot off and tells you." else "At the limit, Wrap tells you. With advanced access it can also turn the hotspot off.") + " Checked once a minute. Counts all devices together, because Android keeps no total for each one.", Modifier.padding(top = 8.dp))
        Act("Hotspot settings", modifier = Modifier.padding(top = 8.dp)) { runCatching { c.startActivity(Intent("android.settings.TETHER_SETTINGS")) }.onFailure { c.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } }
    }
    if (!ready) return Panel { Title("Connected devices"); Note("Seeing and blocking devices needs advanced access.", Modifier.padding(vertical = 8.dp)); Act("Set up advanced access") { nav.go("access") } }
    var tick by remember { mutableIntStateOf(0) }
    val here by live(5000, emptyList<Client>(), tick) { parseClients(Shell.run(c, "dumpsys tethering | grep -A20 'Client Information'")) }
    val out by live(0, emptyList<String>(), tick) { withContext(Dispatchers.IO) { Shell.service(c).hotspot("list", "").lines().filter { it.isNotBlank() } } }
    fun set(op: String, mac: String) = nav.act(if (op == "block") "Blocked" else "Allowed again") { withContext(Dispatchers.IO) { Shell.service(c).hotspot(op, mac) }; tick++ }
    Panel {
        Title("Connected devices"); if (here.isEmpty()) Note("Nobody is connected.", Modifier.padding(top = 8.dp))
        here.filter { it.mac !in out }.forEach { d -> Row(verticalAlignment = Alignment.CenterVertically) { Line(d.name, "", d.mac, null, Modifier.weight(1f)); TextButton({ set("block", d.mac) }) { Text("Block") } } }
        if (out.isNotEmpty()) Title("Blocked", Modifier.padding(top = 10.dp))
        out.forEach { m -> Row(verticalAlignment = Alignment.CenterVertically) { Line(m, "", null, null, Modifier.weight(1f)); TextButton({ set("allow", m) }) { Text("Allow") } } }
        Note("A blocked phone can come back if it changes its Wi-Fi address. Changing the hotspot password keeps everyone out.", Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun PortsTab() {
    val c = LocalContext.current; val nav = LocalNav.current
    val port by live(0, 0) { Core.ask("status").optInt("port") }
    Panel {
        Title("Used by Wrap")
        Line("UDP $port", "This phone", "Files, clipboard and ping. Everything is encrypted, and only linked devices are answered."); Line("TCP 47820", "The laptop", "The Wrap page. Only the laptop itself can open it.")
    }
    val ready by live(3000, Shell.state(c) == Shell.State.READY) { Shell.state(c) == Shell.State.READY }
    if (!ready) return Panel { Title("Used by other apps"); Note("Android hides other apps' ports. Advanced access shows them.", Modifier.padding(vertical = 8.dp)); Act("Set up advanced access") { nav.go("access") } }
    val all by live(5000, emptyList<Port>()) { parsePorts(Shell.run(c, "for f in tcp tcp6 udp udp6; do echo \"== \$f\"; cat /proc/net/\$f; done")) }
    Panel { Title("Open on this phone"); all.forEach { p -> Line((if (p.udp) "UDP " else "TCP ") + p.number, remember(p.uid) { appOf(c, p.uid).name }, if (p.onlyHere) "Only this phone can reach it" else "Devices on the same network may reach it") } }
}
