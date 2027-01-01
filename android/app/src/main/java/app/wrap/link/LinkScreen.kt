package app.wrap.link

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import app.wrap.Header
import app.wrap.files.BackupPanel
import app.wrap.files.Thumb
import java.io.File
import app.wrap.LocalNav
import app.wrap.live
import app.wrap.power.Shell
import app.wrap.theme.*
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

fun routeText(p: JSONObject) = when {
    !p.getBoolean("online") -> if (p.optBoolean("local_only")) "Not on the same Wi-Fi, hotspot or cable. Files wait." else "Offline. Files wait in the queue."
    p.getString("route") == "local" -> "Direct, no internet data"
    p.getString("route") == "internet" -> "Direct over the internet"
    else -> "Through an encrypted relay"
}

@Composable
fun LinkScreen(pairUri: MutableStateFlow<String?>) {
    val nav = LocalNav.current
    val c = LocalContext.current
    val status by live(1000, null as JSONObject?) { Core.ask("status") }
    val jobs by live(1000, emptyList<JSONObject>()) { Core.ask("jobs", "limit" to 100).getJSONArray("jobs").objects() }
    val free by live(3000, true) { c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName) }
    var typed by remember { mutableStateOf<String?>(null) }
    val join = { uri: String -> nav.act { Core.ask("pair_join", "uri" to uri) } }
    val asked by pairUri.collectAsState()
    asked?.let { uri ->
        AlertDialog({ pairUri.value = null }, { TextButton({ pairUri.value = null; join(uri) }) { Text("Continue") } }, dismissButton = { TextButton({ pairUri.value = null }) { Text("Cancel") } },
            title = { Text("Link with a laptop?") }, text = { Text("Only continue if this code is on your own laptop's screen right now.") })
    }
    typed?.let { t ->
        AlertDialog({ typed = null }, { TextButton({ typed = null; join(t) }) { Text("Link") } }, dismissButton = { TextButton({ typed = null }) { Text("Cancel") } },
            title = { Text("Paste the pairing code") }, text = { OutlinedTextField(t, { typed = it }, singleLine = true) })
    }
    val peers = status?.getJSONArray("peers")?.objects().orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(look.gap), verticalArrangement = Arrangement.spacedBy(look.gap)) {
        item { Header("Link") }
        status?.optJSONObject("pairing")?.takeIf { it.getString("role") == "guest" }?.let { p ->
            item { Panel { Title("Check your laptop"); Big(p.getString("code"), Modifier.padding(vertical = 8.dp)); Note("If the laptop shows the same number, choose \"Yes, link it\" there."); Spacer(Modifier.height(look.gap)); Act("Cancel") { nav.act { Core.ask("pair_answer", "yes" to false) } } } }
        }
        items(peers, key = { it.getString("id") }) { p -> Peer(p) }
        if (peers.isNotEmpty()) item { status?.let { s -> Panel {
            Title("Connection"); ModeSwitch(s.getString("mode"))
            Note(if (s.getString("mode") == "local") "Uses no internet data. Works on the same Wi-Fi, hotspot or cable." else "Works anywhere, and uses a little internet data all the time, also on mobile data. Files over mobile data still wait for your OK.")
        } } }
        if (peers.isNotEmpty() && !free) item { NeedAccess("Wrap links again by itself. To stop Android's battery saving from pausing it, choose \"All apps\" in the list, find Wrap and pick \"Don't optimise\".", "Keep the link on") { c.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
        item {
            Panel {
                if (peers.isEmpty()) { Title("Link your laptop"); Note("Open Wrap on the laptop, choose \"Link a device\", then scan the code it shows.", Modifier.padding(top = 4.dp, bottom = 12.dp)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Act(if (peers.isEmpty()) "Scan code" else "Link another", strong = peers.isEmpty()) {
                        val o = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                        GmsBarcodeScanning.getClient(c, o).startScan().addOnSuccessListener { it.rawValue?.let(join) }.addOnFailureListener { nav.say("The scanner could not open. Paste the code instead.") }
                    }
                    Act("Paste code") { typed = "" }
                }
            }
        }
        item { AutoClip() }
        if (peers.isNotEmpty()) item { BackupPanel() }
        item {
            val live = jobs.count { it.getString("state") in setOf("queued", "active", "waiting") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Title(if (live > 0) "Transfers, $live left" else "Transfers", Modifier.weight(1f))
                if (live > 0) TextButton({ nav.act { Core.ask("pause") } }) { Text("Pause all") } else if (jobs.any { it.getString("state") == "paused" }) TextButton({ nav.act { Core.ask("resume") } }) { Text("Resume all") }
                if (jobs.any { it.getString("state") in setOf("done", "failed", "cancelled") }) TextButton({ nav.act { Core.ask("clear") } }) { Text("Clear") }
            }
        }
        if (jobs.isEmpty()) item { Note("Nothing sent yet. Pick files in Files, or use Share in any app.") }
        items(jobs, key = { it.getLong("id") }) { JobRow(it) }
    }
}

/** The switch between staying on nearby networks and using the internet. */
@Composable
fun ModeSwitch(mode: String) {
    val nav = LocalNav.current
    var now by remember(mode) { mutableStateOf(mode) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((id, name) in listOf("local" to "Local only", "data" to "Data mode")) FilterChip(now == id, { if (now != id) { now = id; nav.act { Core.ask("mode", "to" to id) } } }, { Text(name) })
    }
}

@Composable
private fun Peer(p: JSONObject) {
    val nav = LocalNav.current
    val id = p.getString("id")
    val online = p.getBoolean("online")
    var drop by remember { mutableStateOf(false) }
    if (drop) AlertDialog({ drop = false }, { TextButton({ drop = false; nav.act("Unlinked") { Core.ask("unpair", "peer" to id) } }) { Text("Unlink") } }, dismissButton = { TextButton({ drop = false }) { Text("Keep") } },
        title = { Text("Unlink ${p.getString("name")}?") }, text = { Text("Waiting transfers are cancelled. Files already sent stay where they are.") })
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).padding(0.dp)) { Surface(Modifier.fillMaxSize(), androidx.compose.foundation.shape.CircleShape, color = if (online) androidx.compose.ui.graphics.Color(0xFF0AAC23) else look.dim) {} }
            Text(p.getString("name"), Modifier.padding(start = 10.dp).weight(1f), fontWeight = FontWeight.SemiBold)
        }
        Note(routeText(p), Modifier.padding(top = 2.dp, bottom = 10.dp))
        if (p.getBoolean("blocked")) {
            Text("Waiting: sending now would use mobile data.", color = look.accent)
            Act("Use mobile data", modifier = Modifier.padding(vertical = 8.dp)) { nav.act { Core.ask("allow_data", "peer" to id, "yes" to true) } }
        }
        val c = LocalContext.current
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Act("Send files", icon("send"), strong = true) { nav.go("files") }
            Act("Send clipboard", icon("clipboard"), enabled = online) { c.startActivity(Intent(c, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            Act("Ping", icon("ping"), enabled = online) { nav.act { nav.say("Answered in %.0f ms".format(Core.ask("ping", "peer" to id).getDouble("ms"))) } }
            var rings by remember { mutableStateOf(false) }
            LaunchedEffect(rings) { if (rings) { kotlinx.coroutines.delay(7000); rings = false } } // about as long as the laptop beeps
            Act(if (rings) "Stop ringing" else "Ring", enabled = online) { nav.act { val on = !rings; Core.ask("ring", "peer" to id, "on" to on); rings = on } }
            Act("Unlink") { drop = true }
        }
    }
}

@Composable
private fun AutoClip() {
    val c = LocalContext.current; val nav = LocalNav.current
    var on by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { runCatching { on = Core.ask("setting", "k" to "ui_clip_auto").optString("v") != "0" } }
    val full by live(3000, false) { Shell.state(c) == Shell.State.READY }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Send copied text by itself", Modifier.weight(1f))
            Switch(on, { v -> on = v; nav.act { Core.ask("setting", "k" to "ui_clip_auto", "v" to if (v) "1" else "0") } })
        }
        Note(when { !on -> "Off. Use \"Send clipboard\" when you want to."; full -> "Anything you copy here appears on the laptop. Text marked secret, such as passwords, is never sent."
            else -> "For now a new copy is sent when you open Wrap, because Android hides the clipboard from apps in the background. Advanced access removes that limit." })
        if (on && !full) Act("Set up advanced access", modifier = Modifier.padding(top = 10.dp)) { nav.go("access") }
    }
}

@Composable
private fun JobRow(j: JSONObject) {
    val nav = LocalNav.current
    val st = j.getString("state"); val total = j.getLong("size"); val done = j.getLong("done"); val id = j.getLong("id")
    // Speed over roughly the last second, measured from the progress itself.
    var last by remember(id) { mutableStateOf(System.nanoTime() to done) }
    var speed by remember(id) { mutableLongStateOf(0) }
    LaunchedEffect(done, st) { val n = System.nanoTime(); val dt = (n - last.first) / 1e9; if (dt > .5) { speed = ((done - last.second) / dt).toLong().coerceAtLeast(0); last = n to done } }
    val word = when (st) { "active" -> if (speed > 0) size(speed) + "/s" else "Starting"; "queued" -> "Waiting"; "waiting" -> "Waiting for sender"; else -> st.replaceFirstChar { it.uppercase() } }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (j.getString("dir") == "in") "↓" else "↑", color = look.accent, fontSize = 18.sp)
            Thumb(File(j.getString("path")), if (st == "done") 1 else 0, false, Modifier.padding(start = 10.dp).size(40.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(j.getString("rel"), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Note(size(total) + "  ·  " + word + if (j.getBoolean("mv")) "  ·  move" else "")
                if (j.getString("error").isNotEmpty()) Note(j.getString("error"))
            }
            if (st in setOf("active", "queued")) TextButton({ nav.act { Core.ask("pause", "id" to id) } }) { Text("Pause") }
            if (st == "paused" || st == "failed" && j.getString("dir") == "out") TextButton({ nav.act { Core.ask("resume", "id" to id) } }) { Text(if (st == "failed") "Retry" else "Resume") }
            if (st !in setOf("done", "cancelled")) TextButton({ nav.act { Core.ask("cancel", "id" to id) } }) { Text("Cancel") }
        }
        if (st in setOf("active", "paused", "waiting") && total > 0) Meter(done.toFloat() / total, Modifier.padding(top = 8.dp))
    }
}
