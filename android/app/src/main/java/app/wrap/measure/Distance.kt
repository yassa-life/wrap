package app.wrap.measure

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.wrap.Header
import app.wrap.LocalNav
import app.wrap.theme.*
import com.google.ar.core.*
import com.google.ar.core.exceptions.CameraNotAvailableException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.sqrt

fun metres(m: Float) = if (m < 1) "%.1f cm".format(m * 100) else "%.2f m".format(m)
/** What the laser sees in the circle, in metres. Pixels report a square grid of millimetres; at an edge the middle spots split between two surfaces, and the nearer one is meant. */
fun laserMetres(raw: FloatArray): Float? {
    val n = sqrt(raw.size.toFloat()).toInt(); if (n == 0 || n * n != raw.size) return null
    val mid = ((n - 1) / 2..n / 2).flatMap { y -> ((n - 1) / 2..n / 2).map { x -> raw[y * n + x] } }.filter { it > 0 && it.isFinite() }.sorted()
    return mid.getOrNull((mid.size - 1) / 2)?.let { it / 1000 }
}
// Pixels can report what the laser beside the camera measures, but only in a camera session that asks for it.
private const val ENABLE = "com.google.pixel.experimental2023.rangingDistanceEnabled"
private const val RANGE = "com.google.pixel.experimental2023.rangingDistance"
private fun CaptureResult.laser(): FloatArray? = runCatching { get(CaptureResult.Key(RANGE, FloatArray::class.java)) }.getOrNull()
fun middle(v: Collection<Float>): Float? = v.sorted().getOrNull(v.size / 2)
/** World point to screen point with a column-major view-projection matrix; null when behind the camera. */
fun toScreen(m: FloatArray, p: FloatArray, w: Float, h: Float): Offset? {
    fun row(r: Int) = m[r] * p[0] + m[r + 4] * p[1] + m[r + 8] * p[2] + m[r + 12]
    val d = row(3)
    return if (d <= 0) null else Offset((row(0) / d + 1) / 2 * w, (1 - row(1) / d) / 2 * h)
}
internal fun apart(a: FloatArray, b: FloatArray) = sqrt((0..2).sumOf { ((a[it] - b[it]) * (a[it] - b[it])).toDouble() }).toFloat()

@Composable
fun DistanceScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    var tab by remember { mutableIntStateOf(0) }
    var ok by remember { mutableStateOf(c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    Column(Modifier.fillMaxSize().padding(look.gap), Arrangement.spacedBy(look.gap)) {
        Header("Distance", nav.back)
        if (!ok) NeedAccess("Measuring uses the camera while this page is open. Nothing is recorded or sent.", "Allow camera") { ask.launch(Manifest.permission.CAMERA) }
        else { Tabs(listOf("AR tape", "Laser (infrared)"), tab) { tab = it }; if (tab == 0) ArTape() else LaserPane() }
    }
}

private fun DrawScope.aim(c: Color) { drawCircle(Color.Black, 15.dp.toPx(), center, .5f, Stroke(5.dp.toPx())); drawCircle(c, 15.dp.toPx(), center, style = Stroke(2.5.dp.toPx())); drawCircle(c, 3.dp.toPx(), center) }

// ---------------------------------------------------------------- AR

internal data class ArNow(val hint: String? = "Starting the camera", val lost: Boolean = true, val away: Float? = null, val points: List<Offset?> = emptyList(), val count: Int = 0, val length: Float? = null)

@Composable
private fun ColumnScope.ArTape() {
    val c = LocalContext.current; val accent = look.accent
    var now by remember { mutableStateOf(ArNow()) }
    val eye = remember { ArEye(c) { now = it } }
    DisposableEffect(eye) { onDispose { eye.close() } }
    LifecycleResumeEffect(eye) { eye.start(); onPauseOrDispose { eye.stop() } }
    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
        AndroidView({ eye }, Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val a = now.points.getOrNull(0); val b = now.points.getOrNull(1) ?: center.takeIf { now.count == 1 && now.away != null }
            if (a != null && b != null) { drawLine(Color.Black, a, b, 7.dp.toPx(), StrokeCap.Round, alpha = .5f); drawLine(accent, a, b, 3.dp.toPx(), StrokeCap.Round) }
            now.points.filterNotNull().forEach { drawCircle(Color.Black, 9.dp.toPx(), it, .5f); drawCircle(accent, 7.dp.toPx(), it) }
            if (now.count < 2) aim(if (now.away != null) accent else Color.White)
        }
    }
    Panel {
        Big(now.length?.let(::metres) ?: now.away?.let(::metres) ?: "No reading")
        Note(now.hint ?: when (now.count) { 0 -> "From the phone to the circle. Mark a point to measure between two places."; 1 -> "Move the circle to the other end, then mark it."; else -> "Between your two points." }, Modifier.padding(bottom = 10.dp).heightIn(min = with(LocalDensity.current) { 36.sp.toDp() })) // always two lines: a panel that grows and shrinks makes the camera flash
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Act(when (now.count) { 0 -> "Mark start"; 1 -> "Mark end"; else -> "New measurement" }, strong = true, enabled = now.count == 2 || !now.lost && now.away != null) { eye.tap() }
            if (now.count == 1) Act("Clear") { eye.clear() }
        }
        Note("AR runs on Google Play Services for AR, provided by Google under the Google Privacy Policy.", Modifier.padding(top = 10.dp))
    }
}

@SuppressLint("ViewConstructor")
internal class ArEye(c: Context, private val seen: ((Pose, FloatArray) -> Unit)? = null, private val out: (ArNow) -> Unit) : GLSurfaceView(c), GLSurfaceView.Renderer {
    private var session: Session? = null
    @Volatile private var running = false
    private var asked = false
    private val ends = ArrayList<Anchor>() // GL thread only
    private var texture = 0; private var program = 0; private var w = 0; private var h = 0
    private fun floats(vararg v: Float): FloatBuffer = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); rewind() }
    private val corners = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f); private val uv = floats(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    @Volatile private var mark = false
    private var tracked = false // while starting, ARCore always says it is too dark
    private val recent = ArrayDeque<Float>(); private var held: Pair<Pose, Float>? = null; private var heldAt = 0L
    private var last: Float? = null // a finished measurement stays readable after the phone is put down

    init { preserveEGLContextOnPause = true; setEGLContextClientVersion(2); setRenderer(this); onPause() }
    // With a laser in the phone, Wrap opens the camera with the laser on and ARCore follows the movement in the same picture:
    // ARCore finds no distance on plain or shiny surfaces, the laser does.
    private var shared = false; private var wanted = false; @Volatile private var opening = false
    private var thread: HandlerThread? = null; private var camera: CameraDevice? = null; private var capture: CameraCaptureSession? = null
    private val beams = ArrayDeque<Float>(); @Volatile private var beam: Float? = null; @Volatile private var beamAt = 0L; private var renewed = 0L
    private val heard = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(c: CameraCaptureSession, q: CaptureRequest, t: TotalCaptureResult) {
            if (running && q.tag == null) withLaser(q)
            val v = t.laser()?.let(::laserMetres)
            if (v == null) return
            beams.addLast(v); if (beams.size > 5) beams.removeFirst()
            if (beam == null) Log.d("WrapAr", "laser $v")
            beam = middle(beams); beamAt = android.os.SystemClock.elapsedRealtime()
        }
    }
    /** ARCore replaces the camera request with its own, so this repeats that one with the laser on. A second request between its frames would halve the frame rate. */
    private fun withLaser(q: CaptureRequest) {
        val now = android.os.SystemClock.elapsedRealtime(); if (now - renewed < 500) return // some of its frames are still on their way
        renewed = now
        runCatching {
            capture?.setRepeatingRequest(camera!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                q.keys.forEach { k -> @Suppress("UNCHECKED_CAST") runCatching { set(k as CaptureRequest.Key<Any>, q.get(k)) } }
                session!!.sharedCamera.arCoreSurfaces.forEach(::addTarget); laserOn()
            }.build(), heard, null)
        }.onFailure { Log.w("WrapAr", it) }
    }
    private fun CaptureRequest.Builder.laserOn() { set(CaptureRequest.Key(ENABLE, ByteArray::class.java), byteArrayOf(1)); setTag("laser") }
    @SuppressLint("MissingPermission")
    private fun openShared(s: Session) {
        val h = Handler(HandlerThread("ar").also { it.start(); thread = it }.looper)
        fun bad() = post { if (wanted) fail("Another app is using the camera.") }
        runCatching {
            context.getSystemService(CameraManager::class.java).openCamera(s.cameraConfig.cameraId, s.sharedCamera.createARDeviceStateCallback(object : CameraDevice.StateCallback() {
                override fun onDisconnected(d: CameraDevice) { d.close(); bad() }
                override fun onError(d: CameraDevice, e: Int) { d.close(); bad() }
                override fun onOpened(d: CameraDevice) {
                    if (!wanted) return d.close()
                    camera = d
                    runCatching {
                        val to = s.sharedCamera.arCoreSurfaces
                        val q = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { to.forEach(::addTarget); laserOn() }.build()
                        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, to.map(::OutputConfiguration), { h.post(it) }, s.sharedCamera.createARSessionStateCallback(object : CameraCaptureSession.StateCallback() {
                            override fun onConfigureFailed(c: CameraCaptureSession) { bad() }
                            override fun onConfigured(c: CameraCaptureSession) { capture = c; runCatching { c.setRepeatingRequest(q, heard, h) }.onFailure { bad() } }
                            override fun onActive(c: CameraCaptureSession) { post {
                                if (!wanted || running) return@post
                                runCatching { s.resume(); running = true; s.sharedCamera.setCaptureCallback(heard, h) }.onFailure { Log.w("WrapAr", it); bad() }
                            } }
                        }, h)).apply { sessionParameters = q })
                    }.onFailure { Log.w("WrapAr", it); bad() }
                }
            }, h), h)
        }.onFailure { Log.w("WrapAr", it); bad() }
    }
    private fun tell(n: ArNow) { post { if (running) out(n) } }
    private fun fail(t: String) { running = false; post { out(ArNow(t)) } }

    fun start() {
        try {
            if (session == null) {
                if (ArCoreApk.getInstance().requestInstall(context as Activity, !asked) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) { asked = true; return }
                // Finding a signal spot needs no distance, so only the tape shares the camera.
                shared = seen == null && context.getSystemService(CameraManager::class.java).let { m -> m.cameraIdList.any { id -> m.getCameraCharacteristics(id).availableCaptureRequestKeys.any { it.name == ENABLE } } }
                session = (if (shared) Session(context, java.util.EnumSet.of(Session.Feature.SHARED_CAMERA)) else Session(context)).also { s -> s.configure(Config(s).apply { depthMode = if (s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED; focusMode = Config.FocusMode.AUTO; lightEstimationMode = Config.LightEstimationMode.DISABLED }) }
            }
            wanted = true; opening = false
            if (!shared) { session!!.resume(); running = true }
            onResume()
        } catch (e: CameraNotAvailableException) { session?.close(); session = null; fail("Another app is using the camera.") } catch (e: Exception) { fail("AR is not available on this phone. Try the laser.") }
    }
    /** The view stops first: ARCore must not be paused while a frame is being drawn. */
    fun stop() {
        if (wanted) { wanted = false; onPause(); if (running) { running = false; session?.pause() } }
        capture?.close(); capture = null; camera?.close(); camera = null; thread?.quitSafely(); thread = null
    }
    fun close() { stop(); session?.close(); session = null }
    fun tap() { mark = true }
    fun clear() = queueEvent { drop() }
    private fun drop() { ends.forEach { it.detach() }; ends.clear(); recent.clear() }
    /** The middle of the last few values: single frames jump by centimetres. */
    private fun steady(v: Float?): Float? { if (v == null) recent.clear() else { recent.addLast(v); if (recent.size > 9) recent.removeFirst() }; return middle(recent) }

    override fun onSurfaceCreated(g: GL10?, e: EGLConfig?) {
        texture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for (k in listOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, GLES20.GL_LINEAR)
        for (k in listOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, GLES20.GL_CLAMP_TO_EDGE)
        program = GLES20.glCreateProgram()
        for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to "attribute vec4 p; attribute vec2 t; varying vec2 v; void main() { gl_Position = p; v = t; }",
            GLES20.GL_FRAGMENT_SHADER to "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v; uniform samplerExternalOES s; void main() { gl_FragColor = texture2D(s, v); }")) {
            val sh = GLES20.glCreateShader(type); GLES20.glShaderSource(sh, code); GLES20.glCompileShader(sh); GLES20.glAttachShader(program, sh)
        }
        GLES20.glLinkProgram(program)
    }
    override fun onSurfaceChanged(g: GL10?, width: Int, height: Int) { w = width; h = height; GLES20.glViewport(0, 0, w, h) }
    override fun onDrawFrame(g: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val s = session ?: return
        s.setCameraTextureName(texture)
        if (shared && wanted && !opening) { opening = true; openShared(s) } // ARCore needs its texture before the camera opens
        if (!running) return
        s.setDisplayGeometry(display?.rotation ?: Surface.ROTATION_0, w, h)
        val f = try { s.update() } catch (e: Exception) { return }
        if (f.timestamp == 0L) return
        f.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, corners, Coordinates2d.TEXTURE_NORMALIZED, uv)
        GLES20.glUseProgram(program); GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture) // ARCore leaves its own texture bound
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE); GLES20.glDisable(GLES20.GL_BLEND); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        for ((name, b) in listOf("p" to corners, "t" to uv)) { b.rewind(); val at = GLES20.glGetAttribLocation(program, name); GLES20.glEnableVertexAttribArray(at); GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, b) }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        val cam = f.camera
        if (mark && ends.size == 2) { mark = false; drop() }
        if (ends.size == 1 && ends[0].trackingState == TrackingState.STOPPED) drop() // ARCore lost its place, the first point is no longer true
        if (cam.trackingState != TrackingState.TRACKING) mark = false // or it would mark wherever the phone points later
        val ray = beam.takeIf { android.os.SystemClock.elapsedRealtime() - beamAt < 300 }
        // The laser alone is enough for the distance from the phone.
        if (cam.trackingState != TrackingState.TRACKING) return tell(ArNow(away = if (ends.isEmpty()) steady(ray) else null, hint = if (ends.size == 2) null else when (cam.trackingFailureReason) {
            TrackingFailureReason.INSUFFICIENT_LIGHT if tracked -> "It is too dark. Turn on a light."; TrackingFailureReason.EXCESSIVE_MOTION -> "Move more slowly."
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "This surface is too plain. Point at something with more detail."; else -> "Move the phone slowly from side to side."
        }, count = ends.size, length = last.takeIf { ends.size == 2 }))
        tracked = true
        val fresh = f.hitTest(w / 2f, h / 2f).firstOrNull { r -> when (val t = r.trackable) { is Plane -> t.isPoseInPolygon(r.hitPose); is DepthPoint -> true; is Point -> t.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL; else -> false } }
        val spot = if (ray != null) cam.pose.compose(Pose.makeTranslation(0f, 0f, -ray)) to ray else fresh?.let { it.hitPose to it.distance }
        if (spot != null) { held = spot; heldAt = f.timestamp }
        val hit = held?.takeIf { f.timestamp - heldAt < 500_000_000 } // one missed frame must not blank the reading
        if (mark) { mark = false; if (hit != null) runCatching { s.createAnchor(hit.first) }.onSuccess { ends += it; recent.clear() } }
        val view = FloatArray(16); val proj = FloatArray(16); val both = FloatArray(16)
        cam.getViewMatrix(view, 0); cam.getProjectionMatrix(proj, 0, .05f, 100f); Matrix.multiplyMM(both, 0, proj, 0, view, 0)
        seen?.let { go -> val p = cam.pose; post { if (running) go(p, both) } }
        val at = ends.map { it.pose.translation }
        val other = at.getOrNull(1) ?: hit?.first?.translation
        val away = if (at.isEmpty()) steady(hit?.second) else hit?.second
        last = if (at.isEmpty() || other == null) null else if (at.size == 2) apart(at[0], other) else steady(apart(at[0], other))
        tell(ArNow(if (hit == null && ends.size < 2) "Aim at a surface and move the phone slowly." else null, false, away, at.map { toScreen(both, it, w.toFloat(), h.toFloat()) }, at.size, last))
    }
}

// ---------------------------------------------------------------- Laser

/** `range` is the phone's own laser ranging value; `focus` is worked out from where the lens is focused. */
private data class Reading(val range: Float? = null, val focus: Float? = null, val error: String? = null)

@Composable
private fun ColumnScope.LaserPane() {
    val c = LocalContext.current; val accent = look.accent
    var now by remember { mutableStateOf(Reading()) }
    val laser = remember { Laser(c) { now = it } }
    LifecycleResumeEffect(laser) { laser.start(); onPauseOrDispose { laser.stop() } }
    Box(Modifier.fillMaxWidth().weight(1f), Alignment.Center) {
        Box(Modifier.aspectRatio(3f / 4f)) { AndroidView({ laser.view }, Modifier.fillMaxSize()); Canvas(Modifier.fillMaxSize()) { aim(accent) } }
    }
    Panel {
        val v = now.range ?: now.focus
        Big(v?.let { (if (now.range == null) "about " else "") + metres(it) } ?: "No reading")
        Note(now.error ?: if (now.range != null) "Measured with the infrared laser beside the camera, from the phone to the circle." else if (now.focus != null) "Worked out from the camera's focus, because the phone gives no laser reading here. Expect it to be rough beyond 1 m." else "Aim the circle at something nearby.")
    }
}

private class Laser(private val c: Context, private val out: (Reading) -> Unit) : TextureView.SurfaceTextureListener {
    val view = TextureView(c).also { it.surfaceTextureListener = this }
    private var thread: HandlerThread? = null
    private var camera: CameraDevice? = null
    private var on = false
    private val ranges = ArrayDeque<Float>(); private val focus = ArrayDeque<Float>(); private var n = 0

    fun start() { on = true; if (view.isAvailable) open() }
    fun stop() { on = false; camera?.close(); camera = null; thread?.quitSafely(); thread = null }
    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { if (on) open() }
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { stop(); return true }
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
    private fun tell(r: Reading) { view.post { if (on) out(r) } }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (thread != null) return
        val h = Handler(HandlerThread("laser").also { it.start(); thread = it }.looper)
        val m = c.getSystemService(CameraManager::class.java)
        runCatching {
            val id = m.cameraIdList.first { m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            val ch = m.getCameraCharacteristics(id)
            view.surfaceTexture!!.setDefaultBufferSize(1440, 1080)
            val surface = Surface(view.surfaceTexture)
            m.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onDisconnected(d: CameraDevice) { d.close(); tell(Reading(error = "Another app is using the camera.")) }
                override fun onError(d: CameraDevice, e: Int) { d.close(); tell(Reading(error = "The camera could not start.")) }
                override fun onOpened(d: CameraDevice) {
                    if (!on) return d.close()
                    camera = d
                    val q = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }
                    if (ch.availableCaptureRequestKeys.any { it.name == ENABLE }) runCatching { q.set(CaptureRequest.Key(ENABLE, ByteArray::class.java), byteArrayOf(1)) }
                    val hasRange = ch.availableCaptureResultKeys.any { it.name == RANGE }
                    val run = java.util.concurrent.Executor { h.post(it) }
                    val s = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), run, object : CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) = tell(Reading(error = "The camera could not start."))
                        override fun onConfigured(s: CameraCaptureSession) { runCatching { s.setRepeatingRequest(q.build(), object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) = take(t, hasRange)
                        }, h) } }
                    })
                    s.sessionParameters = q.build()
                    runCatching { d.createCaptureSession(s) }.onFailure { tell(Reading(error = "The camera could not start.")) }
                }
            }, h)
        }.onFailure { tell(Reading(error = "The camera could not start.")) }
    }

    private fun take(t: TotalCaptureResult, hasRange: Boolean) {
        val raw = if (hasRange) t.laser() else null
        fun ArrayDeque<Float>.keep(v: Float?) { if (v != null && v > 0 && v.isFinite()) addLast(v) else removeFirstOrNull(); if (size > 9) removeFirst() }
        ranges.keep(raw?.let(::laserMetres)); focus.keep(t.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it > 0 }?.let { 1 / it })
        if (++n % 6 == 0) {
            if (n % 30 == 0) Log.d("WrapRange", "listed=$hasRange raw=${raw?.joinToString()} focus=${middle(focus)}")
            tell(Reading(middle(ranges), middle(focus)))
        }
    }
}
