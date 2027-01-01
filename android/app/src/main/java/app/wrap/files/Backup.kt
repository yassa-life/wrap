package app.wrap.files

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.FileObserver
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.wrap.*
import app.wrap.link.Core
import app.wrap.link.WrapError
import app.wrap.link.objects
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Semaphore

/** Photos put in one folder go to the laptop by themselves. What has arrived moves to "Copied", so the folders show what is safe. */
object Backup {
    val dir get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Laptop backup")
    val copied get() = File(dir, "Copied")
    private val wake = Semaphore(0)
    /** Something may have changed: look at the folder again. */
    fun look() = wake.release()

    enum class Next { SEND, WAIT, DONE }
    /** What to do with a file. `state`, `sent` (bytes) and `since` (seconds) tell about the last time it was put in the queue. */
    fun next(size: Long, time: Long, now: Long, state: String?, sent: Long = 0, since: Long = 0): Next = when {
        state == null -> Next.SEND
        state != "done" -> Next.WAIT // a failed or cancelled one waits for its owner on the Link page
        size == sent && (time / 1000 <= since || time > now) -> Next.DONE // a date in the future says nothing about a change
        else -> Next.SEND // changed after it was queued, so the copy is an older version
    }
    /** Android's half-written and deleted photos have names that start with a dot. */
    fun inside(d: File, skip: File? = null) = d.walkTopDown().onEnter { it != skip && (it == d || !it.name.startsWith(".")) }.filter { it.isFile && !it.name.startsWith(".") }.toList()

    private fun setting(k: String) = Core.go("setting", "k" to k).optString("v") == "1"

    /** Runs until `alive` is false. Being told is not enough, a watcher can miss files, so every call to [look] checks the whole folder. */
    fun run(c: Context, alive: () -> Boolean) {
        var eyes: FileObserver? = null
        while (alive()) {
            wake.drainPermits(); eyes?.stopWatching(); eyes = null
            runCatching { if (setting("ui_backup") && allFiles()) {
                copied.mkdirs()
                eyes = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) { override fun onEvent(e: Int, name: String?) = look() }.apply { startWatching() }
                pass(c)
            } }.onFailure { android.util.Log.w("Wrap", "photo backup", it) }
            wake.acquire()
        }
        eyes?.stopWatching()
    }

    private fun pass(c: Context) {
        // shortcut: the first linked laptop gets the photos, let the owner choose when someone links two
        val peer = Core.go("status").getJSONArray("peers").objects().firstOrNull()?.getString("id") ?: return
        val jobs = Core.go("jobs", "limit" to 1_000_000).getJSONArray("jobs").objects().filter { it.getString("dir") == "out" }.associateBy { it.getLong("id").toString() }
        // Without this, another photo with the same name would count as already sent.
        val saved = c.getSharedPreferences("backup", Context.MODE_PRIVATE); val settled = saved.getStringSet("settled", null).orEmpty()
        val last = jobs.filterKeys { it !in settled }.entries.groupBy { it.value.getString("path") }.mapValues { (_, l) -> l.maxBy { it.key.toLong() } }
        val now = System.currentTimeMillis()
        val todo = inside(dir, copied).groupBy { f -> val j = last[f.path]?.value; next(f.length(), f.lastModified(), now, j?.getString("state"), j?.getLong("size") ?: 0, j?.getLong("created") ?: 0) }

        val delete = setting("ui_backup_delete"); val changed = arrayListOf<String>()
        val done = todo[Next.DONE].orEmpty().filter { f ->
            val to = freeName(copied, f.name)
            (if (delete) f.delete() else f.renameTo(to)).also { if (it) { changed += f.path; if (!delete) changed += to.path } }
        }.map { last.getValue(it.path).key }
        if (done.isNotEmpty()) saved.edit().putStringSet("settled", settled.filter { it in jobs }.toSet() + done).commit()
        if (changed.isNotEmpty()) MediaScannerConnection.scanFile(c, changed.toTypedArray(), null, null) // or the gallery keeps showing the old place

        val new = todo[Next.SEND].orEmpty().associateWith { it.length() to it.lastModified() }
        if (new.isEmpty()) return
        Thread.sleep(3000)
        val (ready, busy) = new.entries.partition { (f, was) -> f.length() to f.lastModified() == was }
        ready.map { it.key }.filter { it.exists() }.groupBy { SimpleDateFormat("yyyy-MM", Locale.US).format(Date(it.lastModified())) }
            .forEach { (month, l) -> Core.go("send", "peer" to peer, "paths" to l.map { it.path }, "into" to "Photo backup/$month") }
        if (busy.isNotEmpty()) look() // still being written
    }
}

@Composable
fun BackupPanel() {
    val c = LocalContext.current; val nav = LocalNav.current
    var on by remember { mutableStateOf(false) }; var delete by remember { mutableStateOf(false) }; var ask by remember { mutableStateOf<List<File>?>(null) }
    LaunchedEffect(Unit) { runCatching { on = Core.ask("setting", "k" to "ui_backup").optString("v") == "1"; delete = Core.ask("setting", "k" to "ui_backup_delete").optString("v") == "1" } }
    val now by live(3000, 0 to emptyList<File>(), on) { withContext(Dispatchers.IO) { if (on) Backup.inside(Backup.dir, Backup.copied).size to Backup.inside(Backup.copied) else 0 to emptyList() } }
    val (waiting, safe) = now
    ask?.let { l -> AlertDialog({ ask = null }, { TextButton({ ask = null; nav.act("Space freed") { withContext(Dispatchers.IO) {
            val left = l.filter { !it.delete() && it.exists() }; MediaScannerConnection.scanFile(c, l.map { it.path }.toTypedArray(), null, null)
            if (left.isNotEmpty()) throw WrapError("${left.size} could not be deleted")
        } } }) { Text("Delete") } }, dismissButton = { TextButton({ ask = null }) { Text("Keep") } },
        title = { Text("Delete ${l.size} copied items?") }, text = { Text("This frees ${size(l.sumOf { it.length() })} on the phone and cannot be undone. The copies are on your laptop, in Downloads, Wrap, Photo backup.") }) }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Back up a photo folder", Modifier.weight(1f))
            Switch(on, { v -> if (v && !allFiles()) askAllFiles(c) else { on = v; nav.act { Core.ask("setting", "k" to "ui_backup", "v" to if (v) "1" else "0"); if (v) withContext(Dispatchers.IO) { Backup.copied.mkdirs() }; Backup.look() } } })
        }
        Note(if (!on) "Anything you then move to Pictures, Laptop backup is copied to your laptop by itself." else "Move photos to Pictures, Laptop backup. $waiting waiting, ${safe.size} copied" + if (safe.isEmpty()) "." else ", ${size(safe.sumOf { it.length() })}.")
        if (on) {
            Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
                Act("Open folder", icon("folder")) { startIn = Backup.dir; nav.go("files") }
                if (safe.isNotEmpty()) Act("Free up space") { ask = safe }
            }
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Delete from the phone once copied", Modifier.weight(1f))
                Switch(delete, { v -> delete = v; nav.act { Core.ask("setting", "k" to "ui_backup_delete", "v" to if (v) "1" else "0") } })
            }
        }
    }
}
