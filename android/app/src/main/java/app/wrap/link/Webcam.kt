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

/** The brightness of a picture, then red and blue in turns at half size, which is what Android's JPEG writer reads. */
internal fun pack(w: Int, h: Int, y: ByteArray, yRow: Int, u: ByteArray, v: ByteArray, row: Int, step: Int): ByteArray {
    val out = ByteArray(w * h * 3 / 2)
    for (r in 0 until h) System.arraycopy(y, r * yRow, out, r * w, w)
    var at = w * h
    for (r in 0 until h / 2) { var p = r * row; for (c in 0 until w / 2) { out[at++] = v[p]; out[at++] = u[p]; p += step } }
    return out
}

@Composable
fun WebcamScreen() {
    val c = LocalContext.current; val nav = LocalNav.current; val view = LocalView.current; val act = LocalActivity.current
    var ok by remember { mutableStateOf(c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    var state by remember { mutableStateOf<String?>(null) }; var on by remember { mutableStateOf(false) }; var front by remember { mutableStateOf(false) }
    val eye = remember { Eye(c) { live, why -> on = live; state = why } }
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
private class Eye(private val c: Context, private val tell: (Boolean, String?) -> Unit) : TextureView.SurfaceTextureListener {
    val view = TextureView(c).also { it.surfaceTextureListener = this }
    private val cameras = c.getSystemService(CameraManager::class.java)
    private val work = CoroutineScope(Dispatchers.IO.limitedParallelism(1)) // start and stop reach the laptop in order
    @Volatile private var sharing = false
    @Volatile private var held = 0
    @Volatile private var asked = 0L
    private var want: Boolean? = null // front, or null while closed
    private var round = 0
    private var thread: HandlerThread? = null; private var camera: CameraDevice? = null; private var reader: ImageReader? = null; private var preview: Surface? = null
    private val turning = object : OrientationEventListener(c) { override fun onOrientationChanged(d: Int) { if (d != ORIENTATION_UNKNOWN) held = d } }

    private fun say(live: Boolean, why: String? = null) { view.post { tell(live, why) } }

    fun share() {
        say(false, "Starting on the laptop")
        work.launch {
            runCatching { Core.go("cam", "on" to true) }.onSuccess { asked = System.nanoTime(); sharing = true; say(true) }.onFailure { say(false, it.message) }
        }
    }
    fun stop(why: String? = null) { work.launch { if (sharing) { sharing = false; runCatching { Core.go("cam", "on" to false) } }; say(false, why) } }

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
        if (!Core.wanted()) { if (System.nanoTime() - asked > 15_000_000_000) stop("The laptop stopped asking for pictures."); return }
        asked = System.nanoTime()
        val (y, u, v) = p.planes.map { a -> ByteArray(a.buffer.remaining()).also { a.buffer.get(it) } }
        val all = pack(p.width, p.height, y, p.planes[0].rowStride, u, v, p.planes[1].rowStride, p.planes[1].pixelStride)
        val jpeg = ByteArrayOutputStream(200_000).also { YuvImage(all, ImageFormat.NV21, p.width, p.height, null).compressToJpeg(Rect(0, 0, p.width, p.height), 75, it) }
        Core.show(turn, jpeg.toByteArray())
    }
}
