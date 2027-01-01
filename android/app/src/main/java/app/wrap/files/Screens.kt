package app.wrap.files

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.storage.StorageManager
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
/** The folder the Files page opens next, used once. */
internal var startIn: File? = null
/** Open the laptop's side next, used once. */
internal var startOnLaptop = false

private fun openFile(c: Context, f: File) {
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
    val u = FileProvider.getUriForFile(c, c.packageName + ".files", f)
    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.name))
}
internal fun freeName(dir: File, name: String): File { val f = File(dir, name); var n = 1; var t = f; while (t.exists()) t = File(dir, "${f.nameWithoutExtension} (${n++})" + if (f.extension.isEmpty()) "" else ".${f.extension}"); return t }

@Composable
fun FilesScreen() {
    var side by remember { mutableIntStateOf(if (startOnLaptop) 1 else 0).also { startOnLaptop = false } }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(start = look.gap, end = look.gap, top = look.gap)) { Tabs(listOf("Phone", "Laptop"), side) { side = it } }
        if (side == 0) PhoneFiles() else LaptopFiles()
    }
}

/** How files are shown: 0 as a list, 1 and 2 as small and large pictures. Remembered, and the same for the phone and the laptop. */
@Composable
internal fun viewSetting(): MutableIntState {
    val view = remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { runCatching { view.intValue = Core.ask("setting", "k" to "ui_view").optString("v").toIntOrNull()?.coerceIn(0, 2) ?: 0 } }
    return view
}
@Composable
internal fun ViewChip(view: MutableIntState) {
    val nav = LocalNav.current
    AssistChip({ view.intValue = (view.intValue + 1) % 3; nav.act { Core.ask("setting", "k" to "ui_view", "v" to "${view.intValue}") } }, { Text(listOf("View: list", "View: medium", "View: large")[view.intValue]) })
}
internal fun cells(view: Int) = when (view) { 0 -> GridCells.Fixed(1); 1 -> GridCells.Adaptive(100.dp); else -> GridCells.Adaptive(160.dp) }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhoneFiles() {
    val c = LocalContext.current; val nav = LocalNav.current
    val ok = live(0, allFiles()) { allFiles() }.value
    if (!ok) return Page("Files") { NeedAccess("To browse, clean and send folders, Wrap needs \"All files access\". It is used only for what you choose here.", "Allow file access") { askAllFiles(c) } }
    var dir by remember { mutableStateOf(startIn ?: ROOT).also { startIn = null } }; var hidden by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<File>()) }; var clip by remember { mutableStateOf<Pair<Set<File>, Boolean>?>(null) }; var tick by remember { mutableIntStateOf(0) }
    var ask by remember { mutableStateOf<Triple<String, String, (String) -> Unit>?>(null) }
    var find by remember { mutableStateOf(Find()) }; var order by remember { mutableStateOf(Order.NAME) }; var showIndex by remember { mutableStateOf(false) }
    val index = remember { FileIndex.of(c) }; val busy by index.busy.collectAsState(); val at by index.at.collectAsState()
    LaunchedEffect(Unit) { index.refresh() }
    val hits by produceState(Hits(emptyList(), 0, 0), dir, hidden, find, order, tick, at) {
        if (find.text.isNotBlank()) delay(200)
        value = withContext(Dispatchers.IO) {
            if (find.on) index.find(dir, find, order, hidden)
            else dir.listFiles().orEmpty().filter { hidden || !it.name.startsWith(".") }.map { Hit(it, it.isDirectory, it.length(), it.lastModified()) }.let { order.sort(it, Hit::dir, { h -> h.file.name }, Hit::time, Hit::size) }.let { Hits(it, it.size, 0) }
        }
    }
    val list = hits.rows
    val change = { done: String, f: () -> Unit -> nav.act(done) { withContext(Dispatchers.IO) { f() }; picked = emptySet(); tick++; index.refresh(true) } }
    var asking by remember { mutableStateOf<Pair<List<File>, Boolean>?>(null) }; var photo by remember { mutableStateOf<File?>(null) }
    val shown = viewSetting(); val view by shown
    if (showIndex) IndexAsk(index, { showIndex = false }) { dir = ROOT; find = it; order = if (it.age != Age.ANY) Order.NEW else Order.LARGE; showIndex = false }
    asking?.let { (f, mv) -> SendAsk(f, mv, { asking = null }) { picked = emptySet() } }
    photo?.let { f -> PhotoView(f, { photo = null }, { asking = listOf(f) to false; photo = null }) { runCatching { openFile(c, f) }.onFailure { nav.say("No app can open this file") } } }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current; LaunchedEffect(dir) { focus.clearFocus() } // the keyboard would cover the folder that was just opened
    BackHandler(picked.isNotEmpty() || find.on || dir != ROOT) { when { picked.isNotEmpty() -> picked = emptySet(); find.on -> find = Find(); else -> dir = dir.parentFile ?: ROOT } }
    ask?.let { (title, start, then) -> var t by remember(title) { mutableStateOf(start) }
        AlertDialog({ ask = null }, { TextButton({ ask = null; then(t.trim()) }, enabled = t.isNotBlank() && '/' !in t && t.trim() !in setOf(".", "..")) { Text("OK") } }, dismissButton = { TextButton({ ask = null }) { Text("Cancel") } }, title = { Text(title) }, text = { OutlinedTextField(t, { t = it }, singleLine = true) }) }
    Column(Modifier.fillMaxSize().padding(horizontal = look.gap)) {
        Header(if (picked.isNotEmpty()) "${picked.size} chosen" else if (dir == ROOT) "Files" else dir.name, if (dir != ROOT || picked.isNotEmpty()) ({ if (picked.isNotEmpty()) picked = emptySet() else dir = dir.parentFile ?: ROOT }) else null) {
            if (picked.isNotEmpty()) TextButton({ picked = list.map { it.file }.toSet() }) { Text("All") } else TextButton({ showIndex = true }) { Text("Index") }
        }
        OutlinedTextField(find.text, { find = find.copy(text = it) }, Modifier.fillMaxWidth(), placeholder = { Text("Search ${if (dir == ROOT) "all files" else "in ${dir.name}"}", maxLines = 1, overflow = TextOverflow.Ellipsis) }, trailingIcon = if (find.on) ({ TextButton({ find = Find() }) { Text("Clear") } }) else null, singleLine = true, shape = look.shape)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Choice(listOf(null) + Kind.entries, find.kind, { it?.label ?: "Any type" }) { find = find.copy(kind = it) }
            Choice(Age.entries, find.age, { it.label }) { find = find.copy(age = it) }
            Choice(Least.entries, find.least, { it.label }) { find = find.copy(least = it) }
            Choice(Order.PHONE, order, { it.label }) { order = it }
        }
        if (find.on) Note((if (hits.count == 1) "1 item" else "%,d items".format(hits.count)) + ", " + size(hits.bytes) + (if (hits.count > FileIndex.SHOWN) ". Showing the first %,d".format(FileIndex.SHOWN) else "") + (if (busy) ". Updating the index" else ""), Modifier.padding(bottom = 8.dp))
        if (picked.isNotEmpty()) FlowRow(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            Act("Copy to laptop", icon("send"), strong = true) { asking = picked.toList() to false }; Act("Move to laptop") { asking = picked.toList() to true }
            Act("Copy") { clip = picked to false; picked = emptySet() }; Act("Cut") { clip = picked to true; picked = emptySet() }
            if (picked.size == 1) Act("Rename") { val f = picked.first(); ask = Triple("Rename", f.name) { n -> change("Renamed") { val to = File(f.parentFile, n); if (to.exists()) throw WrapError("That name is taken"); if (!f.renameTo(to)) throw WrapError("Could not rename") } } }
            Act("Trash") { val p = picked; change("Moved to trash. Restore it from Cleaner.") { val t = Trash(ROOT); val now = System.currentTimeMillis(); p.forEach { t.put(it, now) } } }
        } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(hidden, { hidden = !hidden }, { Text("Hidden items") }); AssistChip({ ask = Triple("New folder", "") { n -> change("Folder created") { if (!File(dir, n).mkdir()) throw WrapError("Could not create that folder") } } }, { Text("New folder") })
            ViewChip(shown)
            clip?.let { (files, cut) -> AssistChip({ clip = null; val d = dir; change(if (cut) "Moved" else "Copied") {
                files.forEach { f -> if (d.canonicalFile.startsWith(f.canonicalFile)) throw WrapError("A folder cannot go inside itself"); val to = freeName(d, f.name)
                    if (cut) { if (f.parentFile != d && !f.renameTo(to)) throw WrapError("Could not move ${f.name}") } else if (!f.copyRecursively(to)) throw WrapError("Could not copy ${f.name}") } } }, { Text("Paste ${files.size}") }) }
        }
        LazyVerticalGrid(cells(view), Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(if (view == 0) 0.dp else 8.dp)) {
            if (list.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Note(if (!find.on) "This folder is empty, or only has hidden items." else if (at == 0L && busy) "Making the index. The first time takes a little longer." else "Nothing found.", Modifier.padding(vertical = 20.dp)) }
            items(list, key = { it.file.path }) { r ->
                val on = r.file in picked; val flip = { picked = if (on) picked - r.file else picked + r.file }
                val touch = Modifier.fillMaxWidth().combinedClickable(onLongClick = flip) { when {
                    picked.isNotEmpty() -> flip()
                    r.dir -> { dir = r.file; find = Find() }
                    isPhoto(r.file) -> photo = r.file
                    else -> runCatching { openFile(c, r.file) }.onFailure { nav.say("No app can open this file") }
                } }
                if (view == 0) Row(touch, verticalAlignment = Alignment.CenterVertically) {
                    Line(r.file.name, "", (if (r.dir) "Folder" else size(r.size)) + ", " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(r.time)) + if (find.on) ", in ${r.file.parentFile?.name?.takeIf { r.file.parentFile != ROOT } ?: "phone storage"}" else "", { Thumb(r.file, r.time, r.dir, Modifier.size(44.dp)) }, Modifier.weight(1f))
                    if (picked.isNotEmpty()) Checkbox(on, { flip() })
                } else Column(touch) {
                    Box { Thumb(r.file, r.time, r.dir, Modifier.fillMaxWidth().aspectRatio(1f), if (view == 1) 300 else 500); if (picked.isNotEmpty()) Checkbox(on, { flip() }, Modifier.align(Alignment.TopEnd)) }
                    Text(r.file.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, fontSize = 13.sp); if (!r.dir) Note(size(r.size))
                }
            }
        }
    }
}

@Composable
internal fun <T> Choice(all: List<T>, at: T, label: (T) -> String, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(at != all[0], { open = true }, { Text(label(at)) })
        DropdownMenu(open, { open = false }) { all.forEach { DropdownMenuItem({ Text(label(it)) }, { open = false; pick(it) }) } }
    }
}

/** What is on the phone, by type. Tapping a line shows those files. */
@Composable
private fun IndexAsk(index: FileIndex, close: () -> Unit, show: (Find) -> Unit) {
    val busy by index.busy.collectAsState(); val at by index.at.collectAsState()
    val all by produceState(emptyMap<Kind, Pair<Int, Long>>(), at) { value = withContext(Dispatchers.IO) { index.totals() } }
    val new by produceState(null as Hits?, at) { value = withContext(Dispatchers.IO) { index.find(ROOT, Find(age = Age.WEEK), Order.NEW, false) } }
    AlertDialog(close, { TextButton(close) { Text("Close") } }, dismissButton = { TextButton({ index.refresh(true) }, enabled = !busy) { Text("Update now") } }, title = { Text("File index") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Note(if (busy) "Updating" else if (at == 0L) "Not made yet" else "Updated " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at)))
            new?.let { Line("New or changed", size(it.bytes), "%,d in the last 7 days".format(it.count), modifier = Modifier.clickable { show(Find(age = Age.WEEK)) }) }
            Kind.entries.forEach { k -> all[k]?.let { (n, b) -> Line(k.label, if (k == Kind.FOLDER) "" else size(b), "%,d".format(n), modifier = Modifier.clickable { show(Find(kind = k)) }) } }
        }
    })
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
