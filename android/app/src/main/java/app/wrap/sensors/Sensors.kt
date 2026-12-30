package app.wrap.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.GnssStatus
import android.location.LocationListener
import android.location.LocationManager
import android.media.*
import android.nfc.NfcAdapter
import android.os.CancellationSignal
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.wrap.*
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.*

private val HARDWARE = listOf("Touch screen", "Speakers", "Microphone", "Vibration", "Cameras", "Location (GPS)", "NFC", "Fingerprint")

@Composable
fun SensorsScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    val all = remember { c.getSystemService(SensorManager::class.java).getSensorList(Sensor.TYPE_ALL).sortedWith(compareBy({ kind(it) == null }, { it.name })) }
    var open by remember { mutableStateOf<Any?>(null) }
    androidx.activity.compose.BackHandler(open != null) { open = null }
    when (val o = open) {
        is Sensor -> SensorPage(o) { open = null }
        is String -> HardwarePage(o) { open = null }
        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(look.gap), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { Header("Sensors", nav.back) }
            item { Title("Hardware tests", Modifier.padding(vertical = 6.dp)) }
            items(HARDWARE) { h -> Panel(onClick = { open = h }) { Text(h) } }
            item { Title("${all.size} sensors", Modifier.padding(top = 14.dp, bottom = 6.dp)) }
            items(all) { s -> Panel(onClick = { open = s }) { Line(kind(s) ?: s.stringType.substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.uppercase() }, "", s.name) } }
        }
    }
}

private fun kind(s: Sensor): String? = when (s.type) {
    Sensor.TYPE_ACCELEROMETER -> "Movement (accelerometer)"; Sensor.TYPE_GRAVITY -> "Gravity"; Sensor.TYPE_LINEAR_ACCELERATION -> "Movement without gravity"
    Sensor.TYPE_GYROSCOPE -> "Rotation speed (gyroscope)"; Sensor.TYPE_ROTATION_VECTOR -> "Orientation"; Sensor.TYPE_GAME_ROTATION_VECTOR -> "Orientation for games"; Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "Orientation by magnetism"
    Sensor.TYPE_MAGNETIC_FIELD -> "Magnetic field (compass)"; Sensor.TYPE_LIGHT -> "Light"; Sensor.TYPE_PROXIMITY -> "Proximity"; Sensor.TYPE_PRESSURE -> "Air pressure"
    Sensor.TYPE_STEP_COUNTER -> "Step counter"; Sensor.TYPE_STEP_DETECTOR -> "Step detector"; Sensor.TYPE_AMBIENT_TEMPERATURE -> "Air temperature"; Sensor.TYPE_RELATIVE_HUMIDITY -> "Humidity"
    Sensor.TYPE_SIGNIFICANT_MOTION -> "Significant motion"; else -> null
}
private fun unit(s: Sensor) = when (s.type) {
    Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION -> "m/s²"; Sensor.TYPE_GYROSCOPE -> "rad/s"; Sensor.TYPE_MAGNETIC_FIELD -> "µT"
    Sensor.TYPE_LIGHT -> "lux"; Sensor.TYPE_PROXIMITY -> "cm"; Sensor.TYPE_PRESSURE -> "hPa"; Sensor.TYPE_STEP_COUNTER -> "steps"; Sensor.TYPE_AMBIENT_TEMPERATURE -> "°C"; Sensor.TYPE_RELATIVE_HUMIDITY -> "%"; else -> ""
}
private fun hint(s: Sensor) = when (s.type) {
    Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GRAVITY -> "Tilt the phone. The ball should roll to the lowest side."
    Sensor.TYPE_LINEAR_ACCELERATION -> "Give the phone a gentle shake. The ball should jump and settle."
    Sensor.TYPE_GYROSCOPE -> "Turn the phone. The shape turns with it and stops when you stop."
    Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "Tilt and turn the phone. The outline should follow."
    Sensor.TYPE_MAGNETIC_FIELD -> "Lay the phone flat and turn it. The needle should keep pointing one way. Away from metal it reads about 25 to 65 µT."
    Sensor.TYPE_LIGHT -> "Cover the top of the screen, then point it at a light."; Sensor.TYPE_PROXIMITY -> "Move your hand over the top of the screen."
    Sensor.TYPE_PRESSURE -> "At sea level this reads about 1013 hPa and drops about 1 hPa for every 8 metres you climb."
    Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR -> "Walk about ten steps. The count can lag by a few seconds."
    else -> "The graph moves when the sensor reports a change. Some sensors stay silent until something happens."
}

private class Feed { val history = ArrayDeque<FloatArray>(); var values by mutableStateOf<FloatArray?>(null); var count by mutableIntStateOf(0); var firstNs = 0L; var lastNs = 0L; var accuracy by mutableIntStateOf(-1) }

@Composable
private fun feed(s: Sensor): Feed {
    val c = LocalContext.current; val f = remember(s) { Feed() }
    DisposableEffect(s) {
        val m = c.getSystemService(SensorManager::class.java)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val v = e.values.copyOf(min(e.values.size, 4))
                f.history.addLast(v); if (f.history.size > 150) f.history.removeFirst()
                if (f.firstNs == 0L) f.firstNs = e.timestamp; f.lastNs = e.timestamp; f.values = v; f.count++
            }
            override fun onAccuracyChanged(x: Sensor, a: Int) { f.accuracy = a }
        }
        m.registerListener(l, s, SensorManager.SENSOR_DELAY_GAME)
        onDispose { m.unregisterListener(l) }
    }
    return f
}

@Composable
private fun SensorPage(s: Sensor, back: () -> Unit) {
    val c = LocalContext.current
    var allowed by remember { mutableStateOf(s.type !in listOf(Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR) || c.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) {
        Header(kind(s) ?: "Sensor", back)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(look.gap), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (!allowed) item { NeedAccess("Android asks for permission before an app may count steps.", "Allow step counting") { ask.launch(Manifest.permission.ACTIVITY_RECOGNITION) } }
            else item {
                val f = feed(s)
                Panel {
                    Text(hint(s)); Spacer(Modifier.height(12.dp))
                    if (kind(s) != null) Scene(s, f)
                    val v = f.values
                    Text(if (v == null) "Waiting for the first reading" else v.joinToString("   ") { "%.2f".format(it) } + "  " + unit(s), Modifier.padding(vertical = 8.dp), style = numbers)
                    Graph(f)
                    val hz = if (f.count > 1 && f.lastNs > f.firstNs) (f.count - 1) * 1e9 / (f.lastNs - f.firstNs) else 0.0
                    Note("${f.count} readings" + (if (hz > 0) ", %.0f per second".format(hz) else "") + when (f.accuracy) { 0 -> ". Unreliable, move the phone in a figure of eight."; 1 -> ". Low accuracy"; 2 -> ". Medium accuracy"; 3 -> ". High accuracy"; else -> "" })
                    if (v != null) Text("This sensor is working.", Modifier.padding(top = 6.dp), color = look.accent)
                }
            }
            item {
                Panel {
                    Title("Details")
                    Line("Name", "", s.name); Line("Maker", s.vendor); Line("Version", "${s.version}"); Line("Range", "%.4g %s".format(s.maximumRange, unit(s))); Line("Smallest step", "%.4g %s".format(s.resolution, unit(s)))
                    Line("Power use", "%.3f mA".format(s.power)); if (s.minDelay > 0) Line("Fastest rate", "%.0f per second".format(1e6 / s.minDelay)); Line("Wakes the phone", if (s.isWakeUpSensor) "Yes" else "No")
                    Line("Reports", when (s.reportingMode) { Sensor.REPORTING_MODE_CONTINUOUS -> "Constantly"; Sensor.REPORTING_MODE_ON_CHANGE -> "When it changes"; Sensor.REPORTING_MODE_ONE_SHOT -> "Once"; else -> "On special events" })
                }
            }
        }
    }
}

/** Order X, Y, Z. Validated set, always labelled. */
private val AXES = listOf(Color(0xFF338CED), Color(0xFFE76624), Color(0xFF00A888), Color(0xFFD28E05))

@Composable
private fun Graph(f: Feed) {
    val line = look.line; f.count
    val n = f.values?.size ?: 0
    Canvas(Modifier.fillMaxWidth().height(110.dp).padding(vertical = 6.dp)) {
        drawLine(line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1f)
        val h = f.history; if (h.size < 2) return@Canvas
        val lo = h.minOf { it.min() }; val hi = h.maxOf { it.max() }; val range = (hi - lo).coerceAtLeast(1e-3f)
        for (a in 0 until n) drawPath(Path().apply { h.forEachIndexed { i, v -> if (a < v.size) { val x = size.width * i / 149f; val y = size.height * (1 - (v[a] - lo) / range); if (i == 0) moveTo(x, y) else lineTo(x, y) } } }, AXES[a], style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    if (n > 1) Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) { listOf("X", "Y", "Z", "W").take(n).forEachIndexed { i, t -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) { Canvas(Modifier.size(10.dp)) { drawCircle(AXES[i]) }; Note(t, Modifier.padding(start = 5.dp)) } } }
}

@Composable
private fun Scene(s: Sensor, f: Feed) {
    val l = look; val v = f.values
    val spin = remember(s) { mutableStateOf(Triple(0f, 0f, 0f)) }; var last by remember(s) { mutableLongStateOf(0L) }
    if (s.type == Sensor.TYPE_GYROSCOPE) LaunchedEffect(f.count) {
        if (v != null && last != 0L) { val dt = (f.lastNs - last) / 1e9f; val a = spin.value; spin.value = Triple(a.first + v[0] * dt * 57.3f, a.second + v[1] * dt * 57.3f, a.third + v[2] * dt * 57.3f) }; last = f.lastNs
    }
    fun t(i: Int) = v?.getOrNull(i) ?: 0f
    val near by animateFloatAsState(when (s.type) {
        Sensor.TYPE_LIGHT -> (ln(1 + t(0)) / ln(10001f)).coerceIn(0f, 1f); Sensor.TYPE_PROXIMITY -> if (v == null || t(0) >= min(s.maximumRange, 5f)) 0f else 1f
        Sensor.TYPE_PRESSURE -> ((t(0) - 950) / 100).coerceIn(0f, 1f); Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.TYPE_RELATIVE_HUMIDITY -> (t(0) / 100).coerceIn(0f, 1f); else -> 0f
    }, spring(stiffness = Spring.StiffnessMediumLow), label = "level")
    val bx by animateFloatAsState((-t(0) / 9.8f).coerceIn(-1f, 1f), label = "x"); val by by animateFloatAsState((t(1) / 9.8f).coerceIn(-1f, 1f), label = "y")
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(if (s.type in listOf(Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_SIGNIFICANT_MOTION)) f.count else 0) { if (f.count > 0) { pulse.snapTo(1f); pulse.animateTo(0f, tween(600)) } }
    val solid = Path()
    Canvas(Modifier.fillMaxWidth().height(190.dp).clip(l.shape).background(l.background)) {
        val mid = center; val r = size.minDimension * .36f; val stroke = Stroke(3.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round)
        fun phone(m: FloatArray) { // m: 3x3 rotation, row major. Draws a phone outline seen from above.
            val w = r * .55f; val h = r; solid.reset()
            listOf(-w to -h, w to -h, w to h, -w to h).forEachIndexed { i, (x, y) ->
                val px = m[0] * x + m[1] * y; val py = m[3] * x + m[4] * y; val pz = m[6] * x + m[7] * y; val k = 1 / (1 - pz / (r * 5))
                val o = Offset(mid.x + px * k, mid.y - py * k); if (i == 0) solid.moveTo(o.x, o.y) else solid.lineTo(o.x, o.y)
            }
            solid.close(); drawPath(solid, l.accent, alpha = .18f); drawPath(solid, l.accent, style = stroke)
            val tip = Offset(mid.x + m[1] * h, mid.y - m[4] * h); drawCircle(l.accent, 6.dp.toPx(), tip)
        }
        when (s.type) {
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION -> {
                drawCircle(l.line, r * 1.25f, style = stroke); drawCircle(l.line, r * .3f, style = Stroke(1.dp.toPx()))
                val d = Offset(bx, by); val len = d.getDistance(); val u = if (len > 1) d / len else d
                drawCircle(l.accent, 14.dp.toPx(), mid + u * (r * 1.25f - 16.dp.toPx()))
            }
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> { val m = FloatArray(9); if (v != null) SensorManager.getRotationMatrixFromVector(m, v) else { m[0] = 1f; m[4] = 1f }; phone(m) }
            Sensor.TYPE_GYROSCOPE -> { val (x, y, z) = spin.value.let { Triple(Math.toRadians(it.first.toDouble()), Math.toRadians(it.second.toDouble()), Math.toRadians(it.third.toDouble())) }
                val cx = cos(x).toFloat(); val sx = sin(x).toFloat(); val cy = cos(y).toFloat(); val sy = sin(y).toFloat(); val cz = cos(z).toFloat(); val sz = sin(z).toFloat()
                phone(floatArrayOf(cz * cy, cz * sy * sx - sz * cx, 0f, sz * cy, sz * sy * sx + cz * cx, 0f, -sy, cy * sx, 0f)) }
            Sensor.TYPE_MAGNETIC_FIELD -> { drawCircle(l.line, r * 1.15f, style = stroke)
                for (k in 0 until 12) rotate(k * 30f) { drawLine(l.dim, Offset(mid.x, mid.y - r * 1.15f), Offset(mid.x, mid.y - r * 1.02f), 2f) }
                rotate(Math.toDegrees(atan2(-t(0).toDouble(), t(1).toDouble())).toFloat()) {
                    drawPath(Path().apply { moveTo(mid.x, mid.y - r); lineTo(mid.x + 10.dp.toPx(), mid.y); lineTo(mid.x - 10.dp.toPx(), mid.y); close() }, l.accent)
                    drawPath(Path().apply { moveTo(mid.x, mid.y + r); lineTo(mid.x + 10.dp.toPx(), mid.y); lineTo(mid.x - 10.dp.toPx(), mid.y); close() }, l.dim)
                } }
            Sensor.TYPE_LIGHT -> { for (k in 0 until 12) rotate(k * 30f) { drawLine(l.accent, Offset(mid.x, mid.y - r * .6f), Offset(mid.x, mid.y - r * (.6f + .6f * near)), 4.dp.toPx(), StrokeCap.Round, alpha = .25f + .75f * near) }; drawCircle(l.accent, r * .45f, alpha = .15f + .85f * near) }
            Sensor.TYPE_PROXIMITY -> { val y = mid.y - r * 1.1f + (1 - near) * 0f; drawRoundRect(l.dim, Offset(mid.x - r * 1.2f, mid.y + r), Size(r * 2.4f, 8.dp.toPx()), androidx.compose.ui.geometry.CornerRadius(4.dp.toPx())); drawCircle(l.accent, r * .4f, Offset(mid.x, y + near * r * 1.6f)) }
            Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_SIGNIFICANT_MOTION -> { drawCircle(l.accent, r * (.5f + .7f * (1 - pulse.value)), alpha = pulse.value * .6f, style = stroke); drawCircle(l.accent, r * (.4f + .15f * pulse.value)) }
            else -> { drawArc(l.line, 150f, 240f, false, mid - Offset(r, r), Size(2 * r, 2 * r), style = Stroke(12.dp.toPx(), cap = StrokeCap.Round)); drawArc(l.accent, 150f, 240f * near, false, mid - Offset(r, r), Size(2 * r, 2 * r), style = Stroke(12.dp.toPx(), cap = StrokeCap.Round)) }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun HardwarePage(name: String, back: () -> Unit) {
    val c = LocalContext.current; val nav = LocalNav.current
    var ok by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    @Composable fun gate(p: String, why: String, body: @Composable () -> Unit) { if (ok || c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) body() else NeedAccess(why, "Allow") { ask.launch(p) } }
    Column(Modifier.fillMaxSize().padding(look.gap), Arrangement.spacedBy(look.gap)) {
        Header(name, back)
        when (name) {
            "Touch screen" -> TouchTest()
            "Speakers" -> Panel {
                Text("Hold the phone upright. Each button plays a short tone from one side."); Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Act("Left") { nav.act { tone(1f, 0f) } }; Act("Right") { nav.act { tone(0f, 1f) } }; Act("Both", strong = true) { nav.act { tone(1f, 1f) } } }
            }
            "Microphone" -> gate(Manifest.permission.RECORD_AUDIO, "The meter needs the microphone while this page is open. Nothing is recorded or saved.") { MicTest() }
            "Vibration" -> Panel {
                val v = remember { c.getSystemService(VibratorManager::class.java).defaultVibrator }
                Line("Vibrator", if (v.hasVibrator()) "Present" else "None"); Line("Strength control", if (v.hasAmplitudeControl()) "Yes" else "No"); Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Act("Short") { v.vibrate(VibrationEffect.createOneShot(60, 255)) }; Act("Long") { v.vibrate(VibrationEffect.createOneShot(800, 255)) }
                    Act("Rising", strong = true) { v.vibrate(VibrationEffect.createWaveform(LongArray(8) { 120 }, IntArray(8) { 30 * (it + 1) }, -1)) }
                }
            }
            "Cameras" -> LazyColumn(verticalArrangement = Arrangement.spacedBy(look.gap)) {
                val m = c.getSystemService(CameraManager::class.java)
                item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Act("Open camera", strong = true) { runCatching { c.startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) } }
                    var lit by remember { mutableStateOf(false) }; DisposableEffect(Unit) { onDispose { if (lit) runCatching { m.setTorchMode("0", false) } } }
                    Act(if (lit) "Light off" else "Light on") { runCatching { m.setTorchMode("0", !lit); lit = !lit }.onFailure { nav.say("The light is in use") } } } }
                items(m.cameraIdList.toList()) { id ->
                    val k = remember(id) { m.getCameraCharacteristics(id) }; val px = k.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    Panel { Title(if (k.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) "Front camera" else "Back camera")
                        if (px != null) Line("Sensor", "%.1f MP".format(px.width * px.height / 1e6)); k.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let { Line("Focal length", it.joinToString { f -> "%.1f mm".format(f) }) }
                        k.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.let { Line("Aperture", it.joinToString { f -> "f/%.1f".format(f) }) }; k.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { Line("ISO", "${it.lower} to ${it.upper}") } }
                }
            }
            "Location (GPS)" -> gate(Manifest.permission.ACCESS_FINE_LOCATION, "The test shows which satellites the phone hears. Your position stays on this page.") { GpsTest() }
            "NFC" -> Panel {
                val a = remember { NfcAdapter.getDefaultAdapter(c) }; var tag by remember { mutableStateOf<String?>(null) }
                DisposableEffect(Unit) { a?.enableReaderMode(c as Activity, { t -> tag = t.techList.joinToString { it.substringAfterLast('.') } }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null); onDispose { runCatching { a?.disableReaderMode(c as Activity) } } }
                Text(when { a == null -> "This phone has no NFC."; !a.isEnabled -> "NFC is turned off in Settings."; tag == null -> "Hold a bank card, bus card or tag against the back."; else -> "NFC is working. Card type: $tag" })
                if (a != null && !a.isEnabled) { Spacer(Modifier.height(10.dp)); Act("Open NFC settings") { c.startActivity(Intent("android.settings.NFC_SETTINGS")) } }
            }
            "Fingerprint" -> Panel {
                var res by remember { mutableStateOf("Use the button, then touch the sensor.") }; Text(res); Spacer(Modifier.height(10.dp))
                Act("Test fingerprint", strong = true) {
                    if (c.getSystemService(BiometricManager::class.java).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) != BiometricManager.BIOMETRIC_SUCCESS) res = "No fingerprint or face is set up in Settings."
                    else BiometricPrompt.Builder(c).setTitle("Sensor test").setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK).setNegativeButton("Cancel", c.mainExecutor) { _, _ -> res = "Test cancelled." }.build()
                        .authenticate(CancellationSignal(), c.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { res = "The sensor is working and recognised you." }
                            override fun onAuthenticationFailed() { res = "The sensor is working but did not recognise that finger." }
                            override fun onAuthenticationError(code: Int, why: CharSequence) { res = why.toString() }
                        })
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.TouchTest() {
    val l = look; val hit = remember { mutableStateListOf<Int>() }; var fingers by remember { mutableStateOf(emptyList<Offset>()) }; val cols = 8; val rows = 12
    Note("Fill every square. ${hit.size} of ${cols * rows} done. ${fingers.size} fingers down.")
    if (hit.size == cols * rows) Text("The whole area responds to touch.", color = l.accent)
    Canvas(Modifier.fillMaxWidth().weight(1f).pointerInput(Unit) {
        awaitEachGesture { do { val e = awaitPointerEvent(); fingers = e.changes.filter { it.pressed }.map { it.position }
            e.changes.forEach { p -> (p.historical.map { it.position } + p.position).forEach { o -> val x = (o.x / size.width * cols).toInt(); val y = (o.y / size.height * rows).toInt(); if (x in 0 until cols && y in 0 until rows && y * cols + x !in hit) hit += y * cols + x }; p.consume() } } while (e.changes.any { it.pressed }) }
    }) {
        val w = size.width / cols; val h = size.height / rows
        for (i in 0 until cols * rows) drawRect(if (i in hit) l.accent else l.surface, Offset(i % cols * w + 1, i / cols * h + 1), Size(w - 2, h - 2), alpha = if (i in hit) .55f else 1f)
        fingers.forEach { drawCircle(l.text, 34.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
    }
}

private suspend fun tone(left: Float, right: Float) = withContext(Dispatchers.Default) {
    val rate = 44100; val n = rate * 7 / 10; val pcm = ShortArray(n * 2)
    for (i in 0 until n) { val fade = min(1.0, min(i, n - i) / 2000.0); val s = sin(2 * PI * 660 * i / rate) * 12000 * fade; pcm[2 * i] = (s * left).toInt().toShort(); pcm[2 * i + 1] = (s * right).toInt().toShort() }
    val t = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()).setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
    try { t.write(pcm, 0, pcm.size); t.play(); delay(800) } finally { t.release() }
}

@SuppressLint("MissingPermission")
@Composable
private fun MicTest() {
    var level by remember { mutableFloatStateOf(0f) }; var peak by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) {
        val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val r = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        try { r.startRecording(); val b = ShortArray(800); while (isActive) { val n = r.read(b, 0, b.size); if (n <= 0) break; val rms = sqrt(b.take(n).sumOf { it.toDouble() * it } / n); level = ((20 * log10(rms.coerceAtLeast(1.0) / 32768) + 70) / 70).toFloat().coerceIn(0f, 1f); peak = max(peak, level) } } finally { r.release() }
    } }
    val shown by animateFloatAsState(level, label = "mic")
    Panel { Text("Speak or tap near the bottom of the phone. The bar should jump."); Meter(shown, Modifier.padding(vertical = 14.dp)); if (peak > .45f) Text("The microphone is working.", color = look.accent) }
}

@SuppressLint("MissingPermission")
@Composable
private fun GpsTest() {
    val c = LocalContext.current; var used by remember { mutableIntStateOf(0) }; var seen by remember { mutableStateOf(emptyList<Pair<String, Float>>()) }; var fix by remember { mutableStateOf<Float?>(null) }
    val m = remember { c.getSystemService(LocationManager::class.java) }
    DisposableEffect(Unit) {
        val g = object : GnssStatus.Callback() { override fun onSatelliteStatusChanged(s: GnssStatus) { used = (0 until s.satelliteCount).count { s.usedInFix(it) }
            seen = (0 until s.satelliteCount).map { i -> (when (s.getConstellationType(i)) { 1 -> "GPS"; 3 -> "GLONASS"; 5 -> "BeiDou"; 6 -> "Galileo"; 4 -> "QZSS"; else -> "Other" } + " ${s.getSvid(i)}") to s.getCn0DbHz(i) }.filter { it.second > 0 }.sortedByDescending { it.second } } }
        val l = LocationListener { fix = it.accuracy }
        runCatching { m.registerGnssStatusCallback(c.mainExecutor, g); m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0f, l) }
        onDispose { m.unregisterGnssStatusCallback(g); m.removeUpdates(l) }
    }
    Panel {
        Text(if (!m.isLocationEnabled) "Location is turned off in Settings." else fix?.let { "Position found, accurate to about %.0f metres.".format(it) } ?: "Searching. Go near a window or outside, it can take a minute.")
        Line("Satellites heard", "${seen.size}"); Line("Used for position", "$used"); seen.take(12).forEach { (n, s) -> Line(n, "%.0f dB".format(s)); Meter(s / 50) }
    }
}
