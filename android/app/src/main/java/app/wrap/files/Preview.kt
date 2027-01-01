package app.wrap.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.media.ThumbnailUtils
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import app.wrap.LocalNav
import app.wrap.link.Core
import app.wrap.link.WrapError
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

internal val PHOTOS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif")
internal val VIDEOS = setOf("mp4", "mkv", "webm", "3gp", "mov", "m4v")
internal val SOUNDS = setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac")
fun isPhoto(f: File) = f.extension.lowercase() in PHOTOS

/** Pictures in memory only, never on the phone's storage. */
internal class Pictures : LruCache<String, ImageBitmap>(32_000) { override fun sizeOf(k: String, v: ImageBitmap) = v.width * v.height / 256 } // KB
private val made = Pictures()
internal val slots = Semaphore(3) // enough to keep up with scrolling without filling memory

private suspend fun makeThumb(c: Context, f: File, px: Int): ImageBitmap? = withContext(Dispatchers.IO) { slots.withPermit { runCatching {
    val s = Size(px, px); val e = f.extension.lowercase()
    when (e) {
        in PHOTOS, "gif" -> ThumbnailUtils.createImageThumbnail(f, s, null)
        in VIDEOS -> ThumbnailUtils.createVideoThumbnail(f, s, null)
        in SOUNDS -> ThumbnailUtils.createAudioThumbnail(f, s, null)
        "apk" -> c.packageManager.getPackageArchiveInfo(f.path, 0)?.applicationInfo?.apply { sourceDir = f.path; publicSourceDir = f.path }?.loadIcon(c.packageManager)?.toBitmap(px, px)
        "pdf" -> PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)).use { r -> r.openPage(0).use { p ->
            Bitmap.createBitmap(px, (px * p.height / p.width).coerceIn(1, px * 2), Bitmap.Config.ARGB_8888).also { it.eraseColor(android.graphics.Color.WHITE); p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) } } }
        else -> null
    }?.asImageBitmap()
}.getOrNull() } }

/** A picture of what is inside the file, or its icon when there is none. */
@Composable
fun Thumb(f: File, time: Long, dir: Boolean, modifier: Modifier, px: Int = 160) {
    val c = LocalContext.current; val key = "${f.path}|$time|$px"
    val pic by produceState(made.get(key), key) { value = made.get(key) ?: if (dir) null else makeThumb(c, f, px)?.also { made.put(key, it) } }
    val box = modifier.clip(RoundedCornerShape(look.radius.coerceAtMost(10f).dp))
    pic?.let { Image(it, null, box, contentScale = ContentScale.Crop) }
        ?: Box(box.background(look.line), Alignment.Center) { Icon(icon(if (dir) "folder" else "file"), null, Modifier.fillMaxSize(.5f), if (dir) look.accent else look.dim) }
}

/** One photo, large. Pinch to zoom. */
@Composable
fun PhotoView(f: File, close: () -> Unit, send: () -> Unit, open: () -> Unit) {
    val pic by produceState(null as Pair<ImageBitmap, String>?, f) {
        value = withContext(Dispatchers.IO) { runCatching {
            var full = ""
            val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, i, _ -> full = "${i.size.width} × ${i.size.height}"; fit(i.size.width, i.size.height, 2400)?.let { (w, h) -> d.setTargetSize(w, h) } }
            b.asImageBitmap() to full
        }.getOrNull() }
    }
    LargeView(pic?.first, "Opening", f.name, listOfNotNull(size(f.length()), pic?.second).joinToString(", "), close) { Act("Send to laptop", icon("send"), strong = true, onClick = send); Act("Open with", onClick = open) }
}

/** A picture over the whole screen with its name and buttons. `wait` is shown until there is a picture. */
@Composable
internal fun LargeView(pic: ImageBitmap?, wait: String, name: String, about: String, close: () -> Unit, buttons: @Composable () -> Unit) {
    var zoom by remember { mutableFloatStateOf(1f) }; var at by remember { mutableStateOf(Offset.Zero) }
    val move = rememberTransformableState { z, pan, _ -> zoom = (zoom * z).coerceIn(1f, 6f); at = if (zoom == 1f) Offset.Zero else at + pan * zoom }
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = look.background) {
            Column(Modifier.safeDrawingPadding().padding(12.dp)) {
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().transformable(move), Alignment.Center) {
                    pic?.let { Image(it, name, Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = at.x; translationY = at.y }, contentScale = ContentScale.Fit) } ?: Note(wait)
                }
                Text(name, Modifier.padding(top = 10.dp), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Note(about, Modifier.padding(bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons(); Act("Close", onClick = close) }
            }
        }
    }
}

/** Size that keeps the shape and makes the long side `max`; null when it is already small enough. */
fun fit(w: Int, h: Int, max: Int): Pair<Int, Int>? {
    val long = maxOf(w, h)
    return if (long <= max) null else (w.toDouble() * max / long).roundToInt().coerceAtLeast(1) to (h.toDouble() * max / long).roundToInt().coerceAtLeast(1)
}

/** Writes a smaller copy into `box`. Null means the original is the better thing to send: small already, animated, or unreadable. */
private fun shrink(f: File, max: Int, box: File): File? {
    val b = runCatching { ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, i, _ ->
        val (w, h) = fit(i.size.width, i.size.height, max).takeIf { !i.isAnimated } ?: error("send as it is")
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE; d.setTargetSize(w, h)
    } }.getOrNull() ?: return null
    val png = b.hasAlpha()
    val out = File(box.apply { mkdirs() }, f.nameWithoutExtension + if (png) ".png" else ".jpg")
    val ok = out.outputStream().use { b.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 88, it) }
    b.recycle()
    if (!ok) throw WrapError("Could not resize ${f.name}. The phone may be out of space.")
    if (out.length() >= f.length()) { out.delete(); return null }
    out.setLastModified(f.lastModified())
    return out
}

private val SIZES = listOf("Original" to 0, "Large" to 2560, "Medium" to 1600, "Small" to 1080)

/** Shows what is about to be sent, and offers smaller copies of photos. */
@Composable
fun SendAsk(files: List<File>, move: Boolean, close: () -> Unit, sent: () -> Unit) {
    val c = LocalContext.current; val nav = LocalNav.current
    var pick by remember { mutableIntStateOf(0) }; var busy by remember { mutableStateOf<String?>(null) }
    val info by produceState(null as Pair<Int, Long>?, files) { value = withContext(Dispatchers.IO) { files.asSequence().flatMap { it.walkTopDown() }.filter { it.isFile }.fold(0 to 0L) { (n, s), f -> n + 1 to s + f.length() } } }
    val photos = remember(files) { if (move) emptyList() else files.filter(::isPhoto) }
    fun go() = nav.act {
        val max = SIZES[pick].second; val box = File(c.filesDir, "outbox/${UUID.randomUUID()}")
        busy = "Sending"
        File(c.filesDir, "outbox").walkBottomUp().forEach { if (it.isDirectory) it.delete() } // left by finished sends; a folder still in use is not empty, so it stays
        try {
            val small = HashMap<File, File>()
            if (max > 0) photos.forEachIndexed { n, f -> busy = "Resizing ${n + 1} of ${photos.size}"; withContext(Dispatchers.IO) { shrink(f, max, File(box, "$n")) }?.let { small[f] = it } }
            val rest = files.filter { it !in small }
            var n = 0
            if (rest.isNotEmpty()) n += Core.ask("send", "paths" to rest.map { it.path }, "move" to move).getInt("queued")
            // The smaller copies are ours, so they are removed once they have arrived.
            if (small.isNotEmpty()) n += Core.ask("send", "paths" to small.values.map { it.path }, "move" to true).getInt("queued")
            val saved = small.entries.sumOf { it.key.length() - it.value.length() }
            sent(); close(); nav.say("$n ${if (n == 1) "file" else "files"} queued" + if (saved > 0) ", ${size(saved)} smaller" else "")
        } catch (e: Exception) { busy = null; throw e }
    }
    AlertDialog({ if (busy == null) close() }, { TextButton({ go() }, enabled = busy == null && info != null) { Text(if (move) "Move" else "Send") } }, dismissButton = { TextButton(close, enabled = busy == null) { Text("Cancel") } },
        title = { Text(if (move) "Move to laptop?" else "Send to laptop") }, text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(files.take(40)) { f -> Thumb(f, 0, f.isDirectory, Modifier.size(72.dp), 200) } }
            Text(info?.let { "${it.first} ${if (it.first == 1) "file" else "files"}, ${size(it.second)}" } ?: "Counting")
            if (photos.isNotEmpty()) {
                Tabs(SIZES.map { it.first }, pick) { if (busy == null) pick = it }
                Note(if (pick == 0) "Photos are sent exactly as they are." else "Photos longer than ${SIZES[pick].second} pixels are sent as smaller copies, without details such as place and camera. Your originals stay as they are." + if (files.any { it.isDirectory }) " Photos inside folders keep their size." else "")
            }
            if (move) Note("Each file is deleted from this phone after the laptop confirms it arrived intact.")
            busy?.let { Text(it, color = look.accent) }
        } })
}
