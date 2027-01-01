package app.wrap.files

import android.app.Activity
import android.graphics.BitmapFactory
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.wrap.Header
import app.wrap.LocalNav
import app.wrap.link.Core
import app.wrap.link.objects
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Android's fingerprint or screen lock window, so a borrowed unlocked phone does not open the laptop's files. */
private fun confirm(a: Activity, say: (String) -> Unit, ok: () -> Unit) =
    BiometricPrompt.Builder(a).setTitle("See your laptop's files").setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL).build()
        .authenticate(CancellationSignal(), a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) = ok()
            override fun onAuthenticationError(code: Int, text: CharSequence) { if (code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED && code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) say(text.toString()) }
        })

/** The laptop's shared folders. Look and download only. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LaptopFiles() {
    val nav = LocalNav.current; val act = LocalActivity.current; val owner = LocalLifecycleOwner.current
    var open by remember { mutableStateOf(false) }
    val ask = { if (act != null) confirm(act, nav.say) { open = true } }
    LaunchedEffect(Unit) { ask() }
    DisposableEffect(owner) { val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) open = false }; owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) } }
    var at by remember { mutableStateOf(listOf<Pair<String, String>>()) } // the folders on the way here: name, path
    if (!open) return Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) { Header("Laptop files"); Panel { Text("Confirm it is you to see your laptop's files."); Spacer(Modifier.height(look.gap)); Act("Continue", strong = true) { ask() } } }

    var tick by remember { mutableIntStateOf(0) }; var picked by remember { mutableStateOf(setOf<String>()) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }; var busy by remember { mutableStateOf(true) }; var why by remember { mutableStateOf<String?>(null) }
    var peer by remember { mutableStateOf("") }; var want by remember { mutableStateOf<Pair<List<String>, JSONObject>?>(null) }
    LaunchedEffect(at, tick) {
        rows = emptyList(); busy = true; why = null
        runCatching {
            // shortcut: the first linked laptop that is on, let the owner choose when someone links two
            // A phone that changes network loses the laptop for a few seconds, so keep looking.
            while (true) {
                peer = Core.ask("status").getJSONArray("peers").objects().firstOrNull { it.getBoolean("online") }?.getString("id") ?: ""
                if (peer.isNotEmpty()) break
                busy = false; why = "Your laptop is offline. This page opens by itself once it is back."; kotlinx.coroutines.delay(2000)
            }
            busy = true; why = null
            var from = 0
            while (from >= 0) { val r = Core.ask("files_list", "peer" to peer, "path" to (at.lastOrNull()?.second ?: ""), "from" to from); rows = rows + r.getJSONArray("items").objects(); from = r.optInt("more", -1) }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; why = it.message ?: "That did not work" }
        busy = false
    }
    val get = { paths: List<String> -> nav.act { want = paths to Core.ask("files_get", "peer" to peer, "paths" to paths, "count" to true) } }
    want?.let { (paths, sum) ->
        val n = sum.getInt("files"); val bytes = sum.getLong("bytes"); val free = remember(want) { Environment.getExternalStorageDirectory().usableSpace }; val fits = bytes + 100_000_000 < free // some room must be left, or the phone slows down
        AlertDialog({ want = null }, { if (fits) TextButton({ want = null; picked = emptySet(); nav.act("Downloading. Progress is on the Link page.") { Core.ask("files_get", "peer" to peer, "paths" to paths) } }) { Text("Download") } }, dismissButton = { TextButton({ want = null }) { Text(if (fits) "Cancel" else "Close") } },
            title = { Text(if (!fits) "Not enough space" else if (n == 1) "Download ${paths[0].substringAfterLast('\\')}?" else "Download $n files?") }, text = { Text("${size(bytes)}. This phone has ${size(free)} free." + if (fits) " It goes to Download, Wrap." else "") })
    }
    BackHandler(picked.isNotEmpty() || at.isNotEmpty()) { if (picked.isNotEmpty()) picked = emptySet() else at = at.dropLast(1) }
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) {
        Header(if (picked.isNotEmpty()) "${picked.size} chosen" else at.lastOrNull()?.first ?: "Laptop files", if (picked.isNotEmpty() || at.isNotEmpty()) ({ if (picked.isNotEmpty()) picked = emptySet() else at = at.dropLast(1) }) else null) {
            if (picked.isNotEmpty()) TextButton({ picked = rows.map { it.getString("path") }.toSet() }) { Text("All") } else TextButton({ tick++ }, enabled = !busy) { Text("Refresh") }
        }
        if (picked.isNotEmpty()) Act("Download", icon("send"), strong = true, modifier = Modifier.padding(bottom = 8.dp)) { get(picked.toList()) }
        why?.let { Panel { Text(it); Spacer(Modifier.height(look.gap)); Act("Try again") { tick++ } } }
        LazyColumn(Modifier.weight(1f)) {
            if (rows.isEmpty() && why == null) item { Note(if (busy) "Asking the laptop" else "This folder is empty.", Modifier.padding(vertical = 20.dp)) }
            items(rows, key = { it.getString("path") }) { r ->
                val path = r.getString("path"); val dir = r.getBoolean("dir"); val on = path in picked; val flip = { picked = if (on) picked - path else picked + path }
                Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = flip) { if (picked.isNotEmpty()) flip() else if (dir) at = at + (r.getString("name") to path) else get(listOf(path)) }, verticalAlignment = Alignment.CenterVertically) {
                    Line(r.getString("name"), "", (if (dir) "Folder" else size(r.getLong("size"))) + ", " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(r.getLong("time"))) + if (r.getBoolean("online") && !dir) ", only in the cloud" else "", { LaptopThumb(peer, path, r.getLong("time"), dir) }, Modifier.weight(1f))
                    if (picked.isNotEmpty()) Checkbox(on, { flip() })
                }
            }
        }
    }
}

@Composable
private fun LaptopThumb(peer: String, path: String, time: Long, dir: Boolean) {
    val key = "$peer|$path|$time"
    val pic by produceState(made.get(key), key) { value = made.get(key) ?: if (dir) null else withContext(Dispatchers.IO) { slots.withPermit { runCatching {
        val r = Core.screen(JSONObject().put("thumb", path).put("px", 160).put("peer", peer).toString()); val cut = r.indexOf(0)
        BitmapFactory.decodeByteArray(r, cut + 1, r.size - cut - 1)?.asImageBitmap()
    }.getOrNull() } }?.also { made.put(key, it) } }
    val box = Modifier.size(44.dp).clip(RoundedCornerShape(look.radius.coerceAtMost(10f).dp))
    pic?.let { Image(it, null, box, contentScale = ContentScale.Crop) }
        ?: Box(box.background(look.line), Alignment.Center) { Icon(icon(if (dir) "folder" else "file"), null, Modifier.fillMaxSize(.5f), if (dir) look.accent else look.dim) }
}
