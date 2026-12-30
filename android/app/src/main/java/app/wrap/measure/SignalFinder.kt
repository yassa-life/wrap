package app.wrap.measure

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.wrap.Header
import app.wrap.LocalNav
import app.wrap.net.SignalMap
import app.wrap.net.strength
import app.wrap.net.way
import app.wrap.net.wifiNow
import app.wrap.theme.*
import kotlinx.coroutines.delay

private class View(val at: FloatArray, val ahead: FloatArray, val matrix: FloatArray)
private fun shade(dbm: Int) = Color(when { dbm >= -55 -> 0xFF1E9E5A; dbm >= -67 -> 0xFF8DB82B; dbm >= -75 -> 0xFFE8A200; else -> 0xFFD64545 })

/** Walk around with the camera on: AR remembers where each signal reading was taken, then points back to the best one. */
@Composable
fun SignalScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    var ok by remember { mutableStateOf(c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    Column(Modifier.fillMaxSize().padding(look.gap), Arrangement.spacedBy(look.gap)) {
        Header("Strongest spot", nav.back)
        if (!ok) { NeedAccess("The camera is how the phone knows where in the room it is. Nothing is recorded or sent.", "Allow camera") { ask.launch(Manifest.permission.CAMERA) }; return@Column }
        var map by remember { mutableStateOf(SignalMap()) }; var dbm by remember { mutableStateOf<Int?>(null) }; var hint by remember { mutableStateOf<String?>(null) }
        var view by remember { mutableStateOf<View?>(null) }; var tick by remember { mutableIntStateOf(0) }
        val eye = remember { ArEye(c, { p, m -> val v = View(p.translation, p.zAxis.map { -it }.toFloatArray(), m.copyOf()); view = v }) { hint = it.hint.takeIf { _ -> it.lost } } }
        DisposableEffect(eye) { onDispose { eye.close() } }
        LifecycleResumeEffect(eye) { eye.start(); onPauseOrDispose { eye.stop() } }
        LaunchedEffect(map) { while (true) { dbm = wifiNow(c)?.rssi; val v = view; if (hint == null) dbm?.let { d -> if (v != null) map.add(v.at, d) }; tick++; delay(1000) } }
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
            AndroidView({ eye }, Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()) {
                val v = view ?: return@Canvas; tick; val best = map.best
                map.spots.forEach { s ->
                    // Drawn at chest height below the camera, otherwise the dot you stand in fills the screen.
                    val o = toScreen(v.matrix, floatArrayOf(s.at[0], s.at[1] - .5f, s.at[2]), size.width, size.height) ?: return@forEach
                    drawCircle(Color.Black, 9.dp.toPx(), o, .4f); drawCircle(shade(s.dbm), 7.dp.toPx(), o); if (s === best) drawCircle(Color.White, 16.dp.toPx(), o, style = Stroke(3.dp.toPx()))
                }
            }
        }
        Panel {
            val best = remember(tick, map) { map.best }; val v = view
            Big(dbm?.let { "$it dBm" } ?: "No Wi-Fi"); Note(hint ?: dbm?.let { strength(it) + " here" } ?: "Connect to Wi-Fi first.")
            if (best != null && v != null) { val far = apart(floatArrayOf(v.at[0], 0f, v.at[2]), floatArrayOf(best.at[0], 0f, best.at[2]))
                Line("Strongest so far", "${best.dbm} dBm", if (far < .7f) "You are standing in it" else metres(far) + " " + way(v.at, v.ahead, best.at)) }
            Note("Walk slowly and stop for about 3 seconds in each place, because the phone updates its signal reading slowly.", Modifier.padding(vertical = 8.dp))
            Act("Start again") { map = SignalMap() }
        }
    }
}
