package app.wrap.link

import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.wrap.Header
import app.wrap.LocalNav
import app.wrap.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/** One mouse or keyboard action. `k` is what the laptop's hand.rs understands. */
data class Move(val k: String, val x: Float = 0f, val y: Float = 0f, val s: String = "") {
    fun json(): JSONObject = JSONObject().put("k", k).apply { when (k) { "move", "wheel" -> put("x", x.toInt()).put("y", y.toInt()); "text", "key" -> put("s", s); else -> put("b", s) } }
}
/** Adds up movements that waited for the network, so the pointer never lags behind the finger. Order is kept. */
fun merge(l: List<Move>): List<Move> = l.fold(ArrayList()) { out, m ->
    val p = out.lastOrNull()
    if (p != null && p.k == m.k && m.k in setOf("move", "wheel")) out[out.lastIndex] = p.copy(x = p.x + m.x, y = p.y + m.y)
    else out += m
    out
}
/** How to turn the old text into the new one by typing: how many times to press backspace, then what to type. Keyboards correct earlier words, so the end is not enough. */
fun typing(old: String, new: String): Pair<Int, String> {
    var n = old.commonPrefixWith(new).length
    if (n > 0 && old.getOrNull(n - 1)?.isHighSurrogate() == true) n--
    return old.codePointCount(n, old.length) to new.substring(n)
}

/** Laptop pixels for each dp of finger: careful when slow, far when fast. `speed` is in dp per millisecond. */
fun pace(speed: Float) = 1.5f + 2.5f * ((speed - .1f) / .9f).coerceIn(0f, 1f)

private class Hand(scope: CoroutineScope, private val say: (String) -> Unit) {
    /** The owner's own factor on the pointer's speed. */
    var speed by mutableFloatStateOf(1f)
    /** Where the laptop's pointer is, from 0 to 1. */
    var at by mutableStateOf<Offset?>(null)
    private var moved = 0L
    /** From a picture. An answer to a movement is newer, so it wins for a moment. */
    fun seen(o: JSONObject) { if (System.currentTimeMillis() - moved > 300) place(o) }
    private fun place(o: JSONObject) { o.optJSONArray("at")?.let { at = Offset(it.getDouble(0).toFloat(), it.getDouble(1).toFloat()) } }
    private val waiting = Channel<Move>(Channel.UNLIMITED)
    private var rest = Offset.Zero
    init { scope.launch(Dispatchers.IO) { var told = 0L
        for (first in waiting) {
            val l = arrayListOf(first); while (true) l += waiting.tryReceive().getOrNull() ?: break
            runCatching { val o = Core.go("input", "ev" to JSONArray(merge(l).map { it.json() })); withContext(Dispatchers.Main) { moved = System.currentTimeMillis(); place(o) } }.onFailure { val t = System.currentTimeMillis(); if (t - told > 4000) { told = t; withContext(Dispatchers.Main) { say(it.message ?: "The laptop did not answer") } } }
        } } }
    fun send(m: Move) { waiting.trySend(m) }
    fun click(b: String) = send(Move("click", s = b))
    fun key(s: String) = send(Move("key", s = s))
    /** Keeps the part of a pixel that is left over, otherwise slow movements would vanish. */
    fun glide(k: String, d: Offset) { val v = rest + d; val w = Offset(v.x.toInt().toFloat(), v.y.toInt().toFloat()); rest = v - w; if (w != Offset.Zero) send(Move(k, w.x, w.y)) }
}
@Composable private fun hand(): Hand {
    val nav = LocalNav.current; val scope = rememberCoroutineScope(); val c = LocalContext.current
    // Otherwise the Wi-Fi sleeps between movements, and the pointer stutters by a tenth of a second.
    DisposableEffect(c) {
        val awake = c.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wrap:control").apply { setReferenceCounted(false); acquire() }
        onDispose { awake.release() }
    }
    val h = remember { Hand(scope, nav.say) }
    LaunchedEffect(h) { runCatching { Core.ask("setting", "k" to "ui_pointer").optString("v").toFloatOrNull()?.let { h.speed = it.coerceIn(.3f, 3f) } } }
    return h
}
@Composable private fun Speed(h: Hand, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Note("Cursor speed")
        Slider(h.speed, { h.speed = it }, Modifier.weight(1f).semantics { contentDescription = "Cursor speed" }, valueRange = .3f..3f, onValueChangeFinished = { scope.launch { runCatching { Core.ask("setting", "k" to "ui_pointer", "v" to h.speed.toString()) } } })
        Text("%.1f×".format(h.speed), Modifier.widthIn(min = 40.dp))
    }
}

@Composable
fun ControlScreen() {
    val nav = LocalNav.current; val h = hand()
    Column(Modifier.fillMaxSize().padding(look.gap).imePadding(), Arrangement.spacedBy(look.gap)) {
        Header("Laptop control", nav.back) { TextButton({ nav.go("screen") }) { Text("Show screen") } }
        Box(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(look.radius.dp)).background(look.surface).touchpad(h).semantics { contentDescription = "Touchpad" }, Alignment.Center) {
            Note("Slide to move. Tap to click.\nTwo fingers: slide to scroll, tap to right-click.\nTap, then hold and slide to drag.")
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { Act("Left click", modifier = Modifier.weight(1f)) { h.click("l") }; Act("Right click", modifier = Modifier.weight(1f)) { h.click("r") } }
        Speed(h)
        Typing(h)
    }
}

@Composable
private fun Typing(h: Hand) {
    var t by remember { mutableStateOf("") }; val act = LocalActivity.current; val say = LocalNav.current.say
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        Act("Lock") { h.send(Move("lock")) }
        if (act != null) Act("Unlock") { Unlock.run(act, say) }
        listOf("Esc" to "esc", "Tab" to "tab", "Win" to "win", "←" to "left", "↑" to "up", "↓" to "down", "→" to "right", "⌫" to "back", "Copy" to "ctrl+c", "Paste" to "ctrl+v", "Undo" to "ctrl+z", "Switch app" to "alt+tab", "Close" to "alt+f4", "Vol −" to "quieter", "Vol +" to "louder", "Play" to "play").forEach { (n, k) -> Act(n) { h.key(k) } }
    }
    OutlinedTextField(t, { new -> val (gone, more) = typing(t, new); repeat(gone) { h.key("back") }; if (more.isNotEmpty()) h.send(Move("text", s = more)); t = new }, Modifier.fillMaxWidth(), label = { Text("Type on the laptop") }, singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions { h.key("enter"); t = "" })
}

private fun Modifier.touchpad(h: Hand) = pointerInput(h) {
    var lastTap = 0L; val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val first = awaitFirstDown(); val drag = first.uptimeMillis - lastTap < 250
        if (drag) h.send(Move("down", s = "l")) // a second quick tap without sliding becomes the second click of a double click
        var most = 1; var way = 0f; var end = first.uptimeMillis
        try {
            do {
                val e = awaitPointerEvent(); val on = e.changes.filter { it.pressed && it.previousPressed }; most = max(most, e.changes.count { it.pressed })
                val d = if (on.isEmpty()) Offset.Zero else on.fold(Offset.Zero) { a, c -> a + c.positionChange() } / on.size.toFloat()
                way += d.getDistance()
                if (way > slop) if (most > 1) h.glide("wheel", Offset(-d.x, d.y) * 2f) else h.glide("move", d / density * h.speed * pace(d.getDistance() / density / max(1L, e.changes.first().run { uptimeMillis - previousUptimeMillis })))
                end = e.changes.first().uptimeMillis; e.changes.forEach { it.consume() }
            } while (e.changes.any { it.pressed })
        } finally { if (drag) h.send(Move("up", s = "l")) }
        lastTap = 0
        if (!drag && way <= slop && end - first.uptimeMillis < 300) { h.click(listOf("l", "r", "m")[min(most, 3) - 1]); if (most == 1) lastTap = end }
    }
}

private val ARROW = listOf(0f to 0f, 0f to 15f, 3.5f to 11.8f, 6f to 17f, 8.4f to 16f, 6f to 10.8f, 10.8f to 10.6f)

/** The laptop's screen. Fingers work as on the touchpad: they move the laptop's own pointer, which is drawn here. */
@Composable
fun ScreenScreen() {
    val nav = LocalNav.current; val h = hand(); val owner = LocalLifecycleOwner.current; val view = LocalView.current; val act = LocalActivity.current
    var pic by remember { mutableStateOf<ImageBitmap?>(null) }; var why by remember { mutableStateOf<String?>("Asking the laptop for its screen") }
    var keys by remember { mutableStateOf(false) }; var pace by remember { mutableStateOf(false) }
    var full by rememberSaveable { mutableStateOf(false) }
    BackHandler(full) { full = false }
    DisposableEffect(full) {
        val bars = if (full) act?.window?.let { WindowCompat.getInsetsController(it, view) } else null
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    DisposableEffect(view) {
        view.keepScreenOn = true; act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE // sideways even when auto-rotate is off, or the picture is tiny
        onDispose { view.keepScreenOn = false; act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    LaunchedEffect(Unit) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        fun ask(seen: String) = async(Dispatchers.IO) { Core.screen(JSONObject().put("w", 1920).put("seen", seen).toString()) }
        var next = ask("")
        while (isActive) {
            val r = next.await(); val cut = r.indexOf(0); val o = JSONObject(String(r, 0, cut))
            why = o.optString("err").ifEmpty { null }
            if (why != null) { pic = null; delay(2000); next = ask(""); continue }
            next = ask(o.optString("hash")) // the laptop works on the next picture while this one is unpacked
            h.seen(o)
            if (cut + 1 < r.size) withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(r, cut + 1, r.size - cut - 1)?.asImageBitmap() }?.let { pic = it }
        }
    } }
    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        Box(Modifier.fillMaxWidth().weight(1f).touchpad(h), Alignment.Center) {
            why?.let { Text(it, Modifier.padding(24.dp), Color.White) }
            pic?.let { p ->
                Image(p, "Laptop screen", Modifier.fillMaxSize())
                Canvas(Modifier.fillMaxSize()) {
                    val at = h.at ?: return@Canvas; val s = min(size.width / p.width, size.height / p.height)
                    val arrow = Path().apply { for ((i, q) in ARROW.withIndex()) if (i == 0) moveTo(0f, 0f) else lineTo(q.first.dp.toPx(), q.second.dp.toPx()); close() }
                    translate((size.width - p.width * s) / 2 + at.x * p.width * s, (size.height - p.height * s) / 2 + at.y * p.height * s) { drawPath(arrow, Color.White); drawPath(arrow, Color.Black, style = Stroke(1.dp.toPx())) }
                }
            }
            if (full) IconButton({ full = false }, Modifier.align(Alignment.TopEnd).padding(12.dp).background(Color.Black.copy(alpha = .5f), CircleShape)) { Icon(icon("shrink"), "Leave full screen", tint = Color.White) }
        }
        if (!full) Column(Modifier.fillMaxWidth().background(look.surface).padding(horizontal = 8.dp, vertical = 4.dp), Arrangement.spacedBy(4.dp)) {
            if (keys) Typing(h)
            if (pace) Speed(h)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Act("Back") { nav.back() }; Act("Full screen", icon("full")) { full = true }; Act(if (keys) "Hide keyboard" else "Keyboard") { keys = !keys }; Act("Speed") { pace = !pace }
                if (!keys) Note("Slide to move, tap to click. Two fingers: slide to scroll, tap to right-click.")
            }
        }
    }
}
