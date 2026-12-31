package app.wrap.link

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.service.quicksettings.TileService
import android.widget.Toast
import app.wrap.power.Shell
import app.wrap.power.shareable
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

private fun Activity.finishWith(text: String) = runOnUiThread { Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show(); finish() }

/** Android only lets the app in front read the clipboard, so this opens for a moment, reads it once and closes. */
class ClipActivity : Activity() {
    private var sent = false
    override fun onWindowFocusChanged(focus: Boolean) {
        if (!focus || sent) return
        sent = true
        val text = getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        thread {
            finishWith(runCatching { Core.begin(this); Core.go("clip", "text" to text) }.fold({ "Clipboard sent" }, { it.message ?: "Could not send" }))
        }
    }
}

/** The one-tap jobs of the home page and the widget. Returns what to tell the user. */
suspend fun quick(job: String): String = when (job) {
    "lock" -> { Core.ask("input", "ev" to listOf(org.json.JSONObject().put("k", "lock"))); "The laptop is locked" }
    "ring" -> { Core.ask("ring", "on" to true); "Your laptop is beeping" }
    else -> "Answered in %.0f ms".format(Core.ask("ping").getDouble("ms"))
}

fun clipAuto() = Core.go("setting", "k" to "ui_clip_auto").optString("v") != "0"

/** Without Shizuku the clipboard can only be read while Wrap is in front, so a new copy is sent when it opens. */
fun sendNewCopy(a: Activity) {
    val board = a.getSystemService(ClipboardManager::class.java)
    val at = board.primaryClipDescription?.timestamp ?: return // reading the description shows no "pasted" message
    thread { runCatching {
        if (Shell.state(a) == Shell.State.READY || !clipAuto() || Core.go("setting", "k" to "ui_clip_at").optString("v") == "$at") return@thread
        if (Core.go("status").getJSONArray("peers").objects().none { it.getBoolean("online") }) return@thread
        a.runOnUiThread { shareable(board.primaryClip)?.let { t -> thread { runCatching { Core.go("clip", "text" to t); Core.go("setting", "k" to "ui_clip_at", "v" to "$at") } } } }
    } }
}

class ClipTile : TileService() {
    override fun onClick() {
        val i = Intent(this, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 9, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(i)
    }
}

/** "Share" from any app. Shared items have no file path, so they are copied to a private outbox that empties as files arrive. */
class ShareActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        @Suppress("DEPRECATION")
        val uris = if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        else listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM) as Uri?)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        LinkService.run(this)
        thread {
            val r = runCatching {
                Core.begin(this)
                if (uris.isEmpty()) { Core.go("clip", "text" to text.orEmpty()); return@runCatching "Text sent" }
                val box = File(filesDir, "outbox/${UUID.randomUUID()}").apply { mkdirs() }
                val files = uris.filter { it.scheme == "content" }.mapIndexed { n, u ->
                    val name = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                    val f = File(File(box, "$n").apply { mkdirs() }, File(name ?: "file $n").name.ifBlank { "file $n" })
                    (contentResolver.openInputStream(u) ?: throw WrapError("Could not read that item")).use { i -> f.outputStream().use { i.copyTo(it) } }
                    f.path
                }
                Core.go("send", "paths" to files, "move" to true)
                "${files.size} queued for your laptop"
            }
            finishWith(r.getOrElse { it.message ?: "Could not send" })
        }
    }
}
