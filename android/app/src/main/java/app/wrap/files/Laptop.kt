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
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private val SEEN = PHOTOS + VIDEOS + setOf("gif", "bmp")
private fun ending(r: JSONObject) = r.getString("name").substringAfterLast('.').lowercase()
/** A picture that the laptop makes of its file, so the file itself is not sent. */
private suspend fun picture(peer: String, path: String, px: Int, asked: Boolean) = withContext(Dispatchers.IO) { runCatching {
    val r = Core.screen(JSONObject().put("thumb", path).put("px", px).put("asked", asked).put("peer", peer).toString()); val cut = r.indexOf(0)
    BitmapFactory.decodeByteArray(r, cut + 1, r.size - cut - 1)?.asImageBitmap()
}.getOrNull() }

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

    val pics = remember { Pictures() } // gone with this page, nothing of the laptop stays on the phone
    var view by remember { mutableStateOf<JSONObject?>(null) }; var held by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }; var picked by remember { mutableStateOf(setOf<String>()) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }; var busy by remember { mutableStateOf(true) }; var why by remember { mutableStateOf<String?>(null) }
    var peer by remember { mutableStateOf("") }; var want by remember { mutableStateOf<Pair<List<String>, JSONObject>?>(null) }
    LaunchedEffect(at, tick) {
        rows = emptyList(); busy = true; why = null
        runCatching {
            // shortcut: the first linked laptop that is on, let the owner choose when someone links two
            // A phone that changes network loses the laptop for a few seconds, so keep looking.
            while (true) {
                val p = Core.ask("status").getJSONArray("peers").objects().firstOrNull { it.getBoolean("online") }
                peer = p?.getString("id") ?: ""; held = p?.getBoolean("blocked") == true
                if (peer.isNotEmpty()) break
                busy = false; why = "Your laptop is offline. This page opens by itself once it is back."; kotlinx.coroutines.delay(2000)
            }
            busy = true; why = null
            var from = 0
            while (from >= 0) { val r = Core.ask("files_list", "peer" to peer, "path" to (at.lastOrNull()?.second ?: ""), "from" to from); rows = rows + r.getJSONArray("items").objects(); from = r.optInt("more", -1) }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; why = it.message ?: "That did not work" }
        busy = false
    }
    val shown = viewSetting(); val grid by shown; var order by remember { mutableStateOf(Order.NAME) }; var find by remember(at) { mutableStateOf("") }
    val list = remember(rows, order, find) { order.sort(rows.filter { it.getString("name").contains(find.trim(), true) }, { it.getBoolean("dir") }, { it.getString("name") }, { it.getLong("time") }, { it.getLong("size") }, { it.optLong("made") }) }
    val get = { paths: List<String> -> nav.act { want = paths to Core.ask("files_get", "peer" to peer, "paths" to paths, "count" to true) } }
    want?.let { (paths, sum) ->
        val n = sum.getInt("files"); val bytes = sum.getLong("bytes"); val free = remember(want) { Environment.getExternalStorageDirectory().usableSpace }; val fits = bytes + 100_000_000 < free // some room must be left, or the phone slows down
        AlertDialog({ want = null }, { if (fits) TextButton({ want = null; picked = emptySet(); nav.act("Downloading. Progress is on the Link page.") { Core.ask("files_get", "peer" to peer, "paths" to paths) } }) { Text("Download") } }, dismissButton = { TextButton({ want = null }) { Text(if (fits) "Cancel" else "Close") } },
            title = { Text(if (!fits) "Not enough space" else if (n == 1) "Download ${paths[0].substringAfterLast('\\')}?" else "Download $n files?") }, text = { Text("${size(bytes)}. This phone has ${size(free)} free." + if (fits) " It goes to Download, Wrap." else "") })
    }
    view?.let { r ->
        val path = r.getString("path"); var wait by remember(path) { mutableStateOf("Opening") }
        val pic by produceState<ImageBitmap?>(null, path) { value = picture(peer, path, 1280, true); if (value == null) wait = "No preview for this file" }
        LargeView(pic, wait, r.getString("name"), size(r.getLong("size")) + if (ending(r) in VIDEOS) ", one picture from the video" else ", preview", { view = null }) { Act("Download", icon("send"), strong = true) { view = null; get(listOf(path)) } }
    }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current; LaunchedEffect(at) { focus.clearFocus() } // the keyboard would cover the folder that was just opened
    BackHandler(picked.isNotEmpty() || at.isNotEmpty()) { if (picked.isNotEmpty()) picked = emptySet() else at = at.dropLast(1) }
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) {
        Header(if (picked.isNotEmpty()) "${picked.size} chosen" else at.lastOrNull()?.first ?: "Laptop files", if (picked.isNotEmpty() || at.isNotEmpty()) ({ if (picked.isNotEmpty()) picked = emptySet() else at = at.dropLast(1) }) else null) {
            if (picked.isNotEmpty()) TextButton({ picked = list.map { it.getString("path") }.toSet() }) { Text("All") } else TextButton({ tick++ }, enabled = !busy) { Text("Refresh") }
        }
        if (picked.isNotEmpty()) Act("Download", icon("send"), strong = true, modifier = Modifier.padding(bottom = 8.dp)) { get(picked.toList()) }
        why?.let { Panel { Text(it); Spacer(Modifier.height(look.gap)); Act("Try again") { tick++ } } }
        if (held) Note("Small pictures are paused to save mobile data. Tap a photo or video to see it.", Modifier.padding(bottom = 8.dp))
        OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth(), placeholder = { Text("Search in this folder", maxLines = 1) }, trailingIcon = if (find.isNotEmpty()) ({ TextButton({ find = "" }) { Text("Clear") } }) else null, singleLine = true, shape = look.shape)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { ViewChip(shown); Choice(Order.entries, order, { it.label }) { order = it } }
        LazyVerticalGrid(cells(grid), Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(if (grid == 0) 0.dp else 8.dp)) {
            if (list.isEmpty() && why == null) item(span = { GridItemSpan(maxLineSpan) }) { Note(if (busy) "Asking the laptop" else if (find.isNotBlank()) "Nothing found in this folder." else "This folder is empty.", Modifier.padding(vertical = 20.dp)) }
            items(list, key = { it.getString("path") }) { r ->
                val path = r.getString("path"); val dir = r.getBoolean("dir"); val on = path in picked; val flip = { picked = if (on) picked - path else picked + path }
                val touch = Modifier.fillMaxWidth().combinedClickable(onLongClick = flip) { if (picked.isNotEmpty()) flip() else if (dir) at = at + (r.getString("name") to path) else if (!r.getBoolean("online") && ending(r) in SEEN) view = r else get(listOf(path)) }
                if (grid == 0) Row(touch, verticalAlignment = Alignment.CenterVertically) {
                    Line(r.getString("name"), "", (if (dir) "Folder" else size(r.getLong("size"))) + ", " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(r.getLong("time"))) + if (r.getBoolean("online") && !dir) ", only in the cloud" else "", { LaptopThumb(pics, peer, path, r.getLong("time"), dir, Modifier.size(44.dp), 160) }, Modifier.weight(1f))
                    if (picked.isNotEmpty()) Checkbox(on, { flip() })
                } else Column(touch) {
                    Box { LaptopThumb(pics, peer, path, r.getLong("time"), dir, Modifier.fillMaxWidth().aspectRatio(1f), if (grid == 1) 300 else 500); if (picked.isNotEmpty()) Checkbox(on, { flip() }, Modifier.align(Alignment.TopEnd)) }
                    Text(r.getString("name"), maxLines = 1, overflow = TextOverflow.MiddleEllipsis, fontSize = 13.sp); if (!dir) Note(size(r.getLong("size")))
                }
            }
        }
    }
}

@Composable
private fun LaptopThumb(pics: Pictures, peer: String, path: String, time: Long, dir: Boolean, modifier: Modifier, px: Int) {
    val key = "$path|$time|$px"
    val pic by produceState(pics.get(key), key) { value = pics.get(key) ?: if (dir) null else slots.withPermit { picture(peer, path, px, false) }?.also { pics.put(key, it) } }
    val box = modifier.clip(RoundedCornerShape(look.radius.coerceAtMost(10f).dp))
    pic?.let { Image(it, null, box, contentScale = ContentScale.Crop) }
        ?: Box(box.background(look.line), Alignment.Center) { Icon(icon(if (dir) "folder" else "file"), null, Modifier.fillMaxSize(.5f), if (dir) look.accent else look.dim) }
}
