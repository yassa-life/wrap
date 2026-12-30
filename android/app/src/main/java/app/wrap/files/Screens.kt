package app.wrap.files

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.storage.StorageManager
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.wrap.*
import app.wrap.link.Core
import app.wrap.link.WrapError
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

private val ROOT: File get() = Environment.getExternalStorageDirectory()
private data class Row1(val file: File, val dir: Boolean, val size: Long, val time: Long)

private fun openFile(c: Context, f: File) {
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
    val u = FileProvider.getUriForFile(c, c.packageName + ".files", f)
    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.name))
}
private fun freeName(dir: File, name: String): File { val f = File(dir, name); var n = 1; var t = f; while (t.exists()) t = File(dir, "${f.nameWithoutExtension} (${n++})" + if (f.extension.isEmpty()) "" else ".${f.extension}"); return t }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FilesScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    val ok = live(0, allFiles()) { allFiles() }.value
    if (!ok) return Page("Files") { NeedAccess("To browse, clean and send folders, Wrap needs \"All files access\". It is used only for what you choose here.", "Allow file access") { askAllFiles(c) } }
    var dir by remember { mutableStateOf(ROOT) }; var hidden by remember { mutableStateOf(false) }; var query by remember { mutableStateOf<String?>(null) }
    var picked by remember { mutableStateOf(setOf<File>()) }; var clip by remember { mutableStateOf<Pair<Set<File>, Boolean>?>(null) }; var tick by remember { mutableIntStateOf(0) }
    var ask by remember { mutableStateOf<Triple<String, String, (String) -> Unit>?>(null) }; var confirmMove by remember { mutableStateOf(false) }
    val list by produceState(emptyList<Row1>(), dir, hidden, query, tick) {
        val q = query?.trim().orEmpty(); if (q.isNotEmpty()) delay(300)
        value = withContext(Dispatchers.IO) {
            val src = if (q.isEmpty()) dir.listFiles().orEmpty().asSequence() else dir.walkTopDown().onEnter { hidden || !it.name.startsWith(".") || it == dir }.filter { it != dir && it.name.contains(q, true) }.take(500)
            src.filter { hidden || !it.name.startsWith(".") }.map { Row1(it, it.isDirectory, it.length(), it.lastModified()) }.sortedWith(compareBy({ !it.dir }, { it.file.name.lowercase() })).toList()
        }
    }
    val change = { done: String, f: () -> Unit -> nav.act(done) { withContext(Dispatchers.IO) { f() }; picked = emptySet(); tick++ } }
    val send = { mv: Boolean -> val p = picked.map { it.path }; nav.act { val n = Core.ask("send", "paths" to p, "move" to mv).getInt("queued"); picked = emptySet(); nav.say("$n ${if (n == 1) "file" else "files"} queued") } }
    BackHandler(picked.isNotEmpty() || query != null || dir != ROOT) { when { picked.isNotEmpty() -> picked = emptySet(); query != null -> query = null; else -> dir = dir.parentFile ?: ROOT } }
    ask?.let { (title, start, then) -> var t by remember(title) { mutableStateOf(start) }
        AlertDialog({ ask = null }, { TextButton({ ask = null; then(t.trim()) }, enabled = t.isNotBlank() && '/' !in t && t.trim() !in setOf(".", "..")) { Text("OK") } }, dismissButton = { TextButton({ ask = null }) { Text("Cancel") } }, title = { Text(title) }, text = { OutlinedTextField(t, { t = it }, singleLine = true) }) }
    if (confirmMove) AlertDialog({ confirmMove = false }, { TextButton({ confirmMove = false; send(true) }) { Text("Move") } }, dismissButton = { TextButton({ confirmMove = false }) { Text("Cancel") } }, title = { Text("Move to laptop?") }, text = { Text("Each file is deleted from this phone after the laptop confirms it arrived intact.") })
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) {
        Header(if (picked.isNotEmpty()) "${picked.size} chosen" else if (dir == ROOT) "Files" else dir.name, if (dir != ROOT || picked.isNotEmpty()) ({ if (picked.isNotEmpty()) picked = emptySet() else dir = dir.parentFile ?: ROOT }) else null) {
            if (picked.isNotEmpty()) TextButton({ picked = list.map { it.file }.toSet() }) { Text("All") } else TextButton({ query = if (query == null) "" else null }) { Text(if (query == null) "Search" else "Close") }
        }
        query?.let { OutlinedTextField(it, { q -> query = q }, Modifier.fillMaxWidth().padding(bottom = 8.dp), label = { Text("Search in ${if (dir == ROOT) "phone storage" else dir.name}") }, singleLine = true) }
        if (picked.isNotEmpty()) FlowRow(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            Act("Copy to laptop", icon("send"), strong = true) { send(false) }; Act("Move to laptop") { confirmMove = true }
            Act("Copy") { clip = picked to false; picked = emptySet() }; Act("Cut") { clip = picked to true; picked = emptySet() }
            if (picked.size == 1) Act("Rename") { val f = picked.first(); ask = Triple("Rename", f.name) { n -> change("Renamed") { val to = File(f.parentFile, n); if (to.exists()) throw WrapError("That name is taken"); if (!f.renameTo(to)) throw WrapError("Could not rename") } } }
            Act("Trash") { val p = picked; change("Moved to trash. Restore it from Cleaner.") { val t = Trash(ROOT); val now = System.currentTimeMillis(); p.forEach { t.put(it, now) } } }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(hidden, { hidden = !hidden }, { Text("Hidden items") }); Spacer(Modifier.width(8.dp)); AssistChip({ ask = Triple("New folder", "") { n -> change("Folder created") { if (!File(dir, n).mkdir()) throw WrapError("Could not create that folder") } } }, { Text("New folder") })
            clip?.let { (files, cut) -> Spacer(Modifier.width(8.dp)); AssistChip({ clip = null; val d = dir; change(if (cut) "Moved" else "Copied") {
                files.forEach { f -> if (d.canonicalFile.startsWith(f.canonicalFile)) throw WrapError("A folder cannot go inside itself"); val to = freeName(d, f.name)
                    if (cut) { if (f.parentFile != d && !f.renameTo(to)) throw WrapError("Could not move ${f.name}") } else if (!f.copyRecursively(to)) throw WrapError("Could not copy ${f.name}") } } }, { Text("Paste ${files.size}") }) }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (list.isEmpty()) item { Note(if (query.isNullOrBlank()) "This folder is empty, or only has hidden items." else "Nothing found.", Modifier.padding(vertical = 20.dp)) }
            items(list, key = { it.file.path }) { r ->
                val on = r.file in picked; val flip = { picked = if (on) picked - r.file else picked + r.file }
                Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = flip) { if (picked.isNotEmpty()) flip() else if (r.dir) { dir = r.file; query = null } else runCatching { openFile(c, r.file) }.onFailure { nav.say("No app can open this file") } }, verticalAlignment = Alignment.CenterVertically) {
                    Line(r.file.name, "", (if (r.dir) "Folder" else size(r.size)) + ", " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(r.time)), { Icon(icon(if (r.dir) "folder" else "file"), null, tint = if (r.dir) look.accent else look.dim) }, Modifier.weight(1f))
                    if (picked.isNotEmpty()) Checkbox(on, { flip() })
                }
            }
        }
    }
}

@Composable
fun CleanerScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    val ok = live(0, allFiles()) { allFiles() }.value
    if (!ok) return Page("Cleaner", true) { NeedAccess("To look for unwanted files, Wrap needs \"All files access\".", "Allow file access") { askAllFiles(c) } }
    var again by remember { mutableIntStateOf(0) }; var showTrash by remember { mutableStateOf(false) }; var open by remember { mutableStateOf<Junk?>(null) }
    var picked by remember { mutableStateOf(setOf<File>()) }; var erase by remember { mutableStateOf<List<Trash.Item>?>(null) }
    val found by produceState(null as List<Found>?, again) { value = null; value = withContext(Dispatchers.IO) { scan(ROOT, System.currentTimeMillis()) { !isActive() } } }
    val trash by produceState(emptyList<Trash.Item>(), again) { value = withContext(Dispatchers.IO) { Trash(ROOT).list() } }
    BackHandler(open != null || showTrash) { open = null; showTrash = false; picked = emptySet() }
    erase?.let { e -> AlertDialog({ erase = null }, { TextButton({ erase = null; nav.act("Deleted") { withContext(Dispatchers.IO) { Trash(ROOT).erase(e) }; again++ } }) { Text("Delete forever") } }, dismissButton = { TextButton({ erase = null }) { Text("Keep") } }, title = { Text("Delete ${e.size} items forever?") }, text = { Text("This frees ${size(e.sumOf { it.file.length() })}. It cannot be undone.") }) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(look.gap), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Header(open?.label ?: if (showTrash) "Trash" else "Cleaner", { if (open != null || showTrash) { open = null; showTrash = false; picked = emptySet() } else nav.back() }) }
        if (showTrash) {
            val old = trash.filter { System.currentTimeMillis() - it.at > 30 * DAY }
            item { Note("Items stay here until you delete them. They still take up space.") }
            if (trash.isNotEmpty()) item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { if (old.isNotEmpty()) Act("Delete ${old.size} older than 30 days") { erase = old }; Act("Delete all") { erase = trash } } }
            items(trash, key = { it.file.path }) { t -> Row(verticalAlignment = Alignment.CenterVertically) { Line(t.original.name, "", size(t.file.length()) + ", from " + (t.original.parentFile?.name ?: ""), null, Modifier.weight(1f)); TextButton({ nav.act("Restored") { withContext(Dispatchers.IO) { Trash(ROOT).restore(t) }; again++ } }) { Text("Restore") } } }
            if (trash.isEmpty()) item { Note("Trash is empty.") }
        } else if (open == null) {
            if (found == null) item { Panel { Text("Looking through your files"); LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp)) } }
            else {
                val by = found!!.groupBy { it.kind }
                if (by.isEmpty()) item { Panel { Text("Nothing unwanted was found.") } }
                items(Junk.entries.filter { it in by }) { k -> val l = by.getValue(k); Panel(onClick = { open = k; picked = emptySet() }) { Line(k.label, if (k == Junk.EMPTY) "${l.size}" else size(l.sumOf { it.size }), "${l.size} found. ${k.why}") } }
            }
            item { Panel { Title("App caches"); Note("Android clears the temporary files of every app at once. Apps rebuild them when needed.", Modifier.padding(vertical = 6.dp)); Act("Clear all app caches") { runCatching { c.startActivity(Intent(StorageManager.ACTION_CLEAR_APP_CACHE)) }.onFailure { nav.say("This phone does not offer that") } } } }
            item { Panel(onClick = { showTrash = true }) { Line("Trash", size(trash.sumOf { it.file.length() }), "${trash.size} items") } }
        } else {
            val l = found.orEmpty().filter { it.kind == open }
            item { Note(open!!.why + ". Nothing is chosen for you.") }
            item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Act(if (picked.size == l.size && l.isNotEmpty()) "Choose none" else "Choose all") { picked = if (picked.size == l.size) emptySet() else l.map { it.file }.toSet() }
                Act("Move ${picked.size} to trash", strong = true, enabled = picked.isNotEmpty()) { val p = picked; nav.act("Moved to trash. Delete it there to free the space.") { withContext(Dispatchers.IO) { val t = Trash(ROOT); val now = System.currentTimeMillis(); p.forEach { t.put(it, now) } }; picked = emptySet(); again++ } } } }
            items(l, key = { it.file.path }) { f -> val on = f.file in picked; Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Checkbox(on, { picked = if (on) picked - f.file else picked + f.file }); Line(f.file.name, if (f.size > 0) size(f.size) else "", f.file.parentFile?.relativeToOrNull(ROOT)?.path.orEmpty().ifEmpty { "Phone storage" }) } }
        }
    }
}
private fun <T> ProduceStateScope<T>.isActive() = coroutineContext[kotlinx.coroutines.Job]?.isActive != false
