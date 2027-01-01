package app.wrap.link

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.wrap.*
import app.wrap.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

private const val W = 1280
private const val H = 720

/** How far a camera picture has to be turned clockwise to stand upright, while the phone itself is turned clockwise by [held]. */
internal fun upright(sensor: Int, held: Int, front: Boolean): Int { val near = (held + 45) / 90 * 90; return ((sensor + if (front) -near else near) % 360 + 360) % 360 }

/** The brightness of a picture, then red and blue in turns at half size, which is what Android's JPEG writer reads. With [half] both sides are halved. */
internal fun pack(w: Int, h: Int, y: ByteArray, yRow: Int, u: ByteArray, v: ByteArray, row: Int, step: Int, half: Boolean = false): ByteArray {
    val k = if (half) 2 else 1; val ow = w / k; val oh = h / k
    val out = ByteArray(ow * oh * 3 / 2); var at = 0
    if (!half) for (r in 0 until h) System.arraycopy(y, r * yRow, out, r * w, w)
    else for (r in 0 until oh) { var p = r * 2 * yRow; for (c in 0 until ow) { out[at++] = (((y[p].toInt() and 255) + (y[p + 1].toInt() and 255) + (y[p + yRow].toInt() and 255) + (y[p + yRow + 1].toInt() and 255)) / 4).toByte(); p += 2 } }
    at = ow * oh
    for (r in 0 until oh / 2) { var p = r * k * row; for (c in 0 until ow / 2) { out[at++] = v[p]; out[at++] = u[p]; p += step * k } }
    return out
}

internal enum class Quality(val label: String, val half: Boolean, val jpeg: Int) { LOW("Low", true, 65), MEDIUM("Medium", false, 50), HIGH("High", false, 80) }

/** Picks the quality by itself. A camera picture that nobody was waiting for means the network or the laptop is still busy with earlier ones. */
internal class Pace {
    var now = Quality.MEDIUM; private set
    private var seen = 0; private var missed = 0; private var calm = 0; private var patience = 3
    private var bad = 0; private var since = 99 // windows of about a second: bad ones in a row, and all since the last change
    fun next(taken: Boolean) {
        seen++; if (!taken) missed++
        if (seen < 30) return
        since++; if (missed > 9) { bad++; calm = 0 } else bad = 0
        if (bad >= 2 && now != Quality.LOW) { // one bad second is a hiccup that a smaller picture would not prevent
            if (since < 10) patience = minOf(patience * 2, 24) else if (since > 60) patience = 3 // waits longer after a try that failed, or it would jump up and down
            now = Quality.entries[now.ordinal - 1]; bad = 0; since = 0
        } else if (missed < 4 && ++calm >= patience && now != Quality.HIGH) { now = Quality.entries[now.ordinal + 1]; calm = 0; since = 0 }
        seen = 0; missed = 0
    }
}

@Composable
fun WebcamScreen() {
    val c = LocalContext.current; val nav = LocalNav.current; val view = LocalView.current; val act = LocalActivity.current
    var ok by remember { mutableStateOf(c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    var state by remember { mutableStateOf<String?>(null) }; var on by remember { mutableStateOf(false) }; var front by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<Quality?>(null) }; var auto by remember { mutableStateOf(Quality.MEDIUM) }
    val eye = remember { Eye(c, { auto = it }) { live, why -> on = live; state = why } }
    LaunchedEffect(Unit) { pick = Quality.entries.find { it.name == Core.ask("setting", "k" to "ui_cam").optString("v") }; eye.pick = pick }
    // shortcut: only runs while this page is open, because Android stops the camera of an app in the background unless it is a camera service. Add one if sharing has to go on behind other apps.
    DisposableEffect(Unit) {
        view.keepScreenOn = true; act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT // the picture turns with the phone, the page need not
        onDispose { view.keepScreenOn = false; act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; eye.close() }
    }
    LifecycleResumeEffect(ok) { if (ok) eye.open(front); onPauseOrDispose { eye.close() } }
    Column(Modifier.fillMaxSize().padding(look.gap), Arrangement.spacedBy(look.gap)) {
        Header("Webcam", nav.back)
        if (!ok) NeedAccess("Your laptop sees this phone's camera only while this page is open and sharing is on. Nothing is recorded.", "Allow camera") { ask.launch(Manifest.permission.CAMERA) }
        else {
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), Alignment.Center) { AndroidView({ eye.view }, Modifier.aspectRatio(H.toFloat() / W)) }
            Panel {
                Note(state ?: if (on) "Your laptop can see this. Choose \"Wrap camera\" in Zoom, Teams or the browser." else "Nothing is shared yet.", Modifier.padding(bottom = 10.dp))
                app.wrap.files.Choice(listOf(null) + Quality.entries, pick, { if (it == null) "Quality: auto" + (if (on) ", ${auto.label.lowercase()} now" else "") else "Quality: ${it.label.lowercase()}" }) { q -> pick = q; eye.pick = q; nav.act { Core.ask("setting", "k" to "ui_cam", "v" to (q?.name ?: "AUTO")) } }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Act(if (on) "Stop" else "Start", strong = true) { if (on) eye.stop() else eye.share() }
                    Act(if (front) "Back camera" else "Front camera") { front = !front; eye.open(front) }
                    Act("Use the cable") { nav.go("access") }
                }
            }
        }
    }
}

/** Shows the camera, and hands pictures to the laptop when it asks for them. */
private class Eye(private val c: Context, private val paced: (Quality) -> Unit, private val tell: (Boolean, String?) -> Unit) : TextureView.SurfaceTextureListener {
    val view = TextureView(c).also { it.surfaceTextureListener = this }
    private val cameras = c.getSystemService(CameraManager::class.java)
    private val work = CoroutineScope(Dispatchers.IO.limitedParallelism(1)) // start and stop reach the laptop in order
    @Volatile private var sharing = false
    @Volatile private var held = 0
    @Volatile private var asked = 0L
    /** The quality the owner chose, or null to follow the network. */
    @Volatile var pick: Quality? = null
    private var pace = Pace(); private var watched = 0L // camera thread only
    private val awake = c.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wrap:webcam").apply { setReferenceCounted(false) } // otherwise the phone answers in bursts to save power
    private var want: Boolean? = null // front, or null while closed
    private var round = 0
    private var thread: HandlerThread? = null; private var camera: CameraDevice? = null; private var reader: ImageReader? = null; private var preview: Surface? = null
    private val turning = object : OrientationEventListener(c) { override fun onOrientationChanged(d: Int) { if (d != ORIENTATION_UNKNOWN) held = d } }

    private fun say(live: Boolean, why: String? = null) { view.post { tell(live, why) } }

    fun share() {
        say(false, "Starting on the laptop")
        work.launch {
            runCatching { Core.go("cam", "on" to true) }.onSuccess { asked = System.nanoTime(); pace = Pace(); sharing = true; awake.acquire(); say(true) }.onFailure { say(false, it.message) }
        }
    }
    fun stop(why: String? = null) { work.launch { if (sharing) { sharing = false; awake.release(); runCatching { Core.go("cam", "on" to false) } }; say(false, why) } }

    fun open(front: Boolean) { shut(); want = front; turning.enable(); if (view.isAvailable) begin(front) }
    fun close() { want = null; turning.disable(); stop(); shut() }
    private fun shut() {
        round++
        camera?.close(); camera = null; reader?.close(); reader = null; preview?.release(); preview = null
        thread?.quitSafely(); thread = null
    }

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { want?.let(::begin) }
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { shut(); return true }
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}

    @SuppressLint("MissingPermission")
    private fun begin(front: Boolean) {
        val mine = round; val h = Handler(HandlerThread("webcam").also { it.start(); thread = it }.looper)
        fun failed(why: String = "The camera could not start.") = view.post { if (mine == round) { shut(); stop(why) } }
        runCatching {
            val face = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = cameras.cameraIdList.first { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == face }
            val sensor = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val show = Surface(view.surfaceTexture!!.also { it.setDefaultBufferSize(W, H) }).also { preview = it }
            val r = ImageReader.newInstance(W, H, ImageFormat.YUV_420_888, 2).also { reader = it }
            r.setOnImageAvailableListener({ runCatching { it.acquireLatestImage()?.use { p -> give(p, upright(sensor, held, front)) } } }, h)
            cameras.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onDisconnected(d: CameraDevice) { d.close(); failed("Another app is using the camera.") }
                override fun onError(d: CameraDevice, e: Int) { d.close(); failed() }
                override fun onOpened(d: CameraDevice) { view.post {
                    if (mine != round) return@post d.close()
                    camera = d
                    runCatching {
                        val q = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(show); addTarget(r.surface) }.build()
                        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(show), OutputConfiguration(r.surface)), { h.post(it) }, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigureFailed(s: CameraCaptureSession) { failed() }
                            override fun onConfigured(s: CameraCaptureSession) { runCatching { s.setRepeatingRequest(q, null, h) }.onFailure { failed() } }
                        }))
                    }.onFailure { failed() }
                } }
            }, h)
        }.onFailure { failed() }
    }

    private fun give(p: Image, turn: Int) {
        if (!sharing) return
        // The laptop asks at least once a second, also when no program is watching.
        val now = System.nanoTime(); val want = Core.wanted()
        if (want == 2) watched = now
        if (now - watched < 1_000_000_000) { val was = pace.now; pace.next(want > 0); if (pace.now != was) pace.now.let { view.post { paced(it) } } }
        if (want == 0) { if (now - asked > 15_000_000_000) stop("The laptop stopped asking for pictures."); return }
        asked = now; val q = pick ?: pace.now; val k = if (q.half) 2 else 1
        val (y, u, v) = p.planes.map { a -> ByteArray(a.buffer.remaining()).also { a.buffer.get(it) } }
        val all = pack(p.width, p.height, y, p.planes[0].rowStride, u, v, p.planes[1].rowStride, p.planes[1].pixelStride, q.half)
        val jpeg = ByteArrayOutputStream(200_000).also { YuvImage(all, ImageFormat.NV21, p.width / k, p.height / k, null).compressToJpeg(Rect(0, 0, p.width / k, p.height / k), q.jpeg, it) }
        Core.show(turn, jpeg.toByteArray())
    }
}
