package app.wrap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.wrap.link.Core
import app.wrap.link.WrapError
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val CARDS = linkedMapOf("link" to "Laptop link", "data" to "Data today", "screen_time" to "Screen time", "battery" to "Battery", "wifi" to "Wi-Fi", "storage" to "Storage", "memory" to "Memory", "backup" to "Photo backup", "transfers" to "Transfers", "sensors" to "Sensors")
/** The buttons of the home page and of the laptop widget. The same names are in core/src/wrap.rs. */
internal val ACTIONS = linkedMapOf("lock" to "Lock laptop", "unlock" to "Unlock laptop", "touchpad" to "Touchpad", "screen" to "Laptop screen", "ring" to "Ring laptop", "send_files" to "Send files", "clipboard" to "Send clipboard", "ping" to "Ping laptop", "usb" to "USB mode", "webcam" to "Webcam", "tether" to "Hotspot", "cleaner" to "Clean up", "safety" to "Check apps", "network" to "Network", "distance" to "Distance")
private val READY = listOf(Look(), Look("Slate", "dark", Color(0xFF7FB7E6), Color(0xFF15181D), Color(0xFF20252C), Color(0xFFEDEFF2), 6f, 10f), Look("Paper", "light", Color(0xFF1F6F54), Color(0xFFF3F4F1), Color(0xFFFFFFFF), Color(0xFF1C211E), 20f, 14f), Look("Contrast", "dark", Color(0xFFFFD400), Color(0xFF000000), Color(0xFF141414), Color(0xFFFFFFFF), 0f, 12f, 1.15f, "solid"))

@Composable
fun DesignScreen() {
    val c = LocalContext.current; val nav = LocalNav.current; val l = look
    val save = { n: Look -> nav.act { Core.ask("theme_set", "text" to n.json()); Core.themeVersion.value++; withContext(Dispatchers.IO) { refreshWidgets(c) } } }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) nav.act("Design loaded") {
        val t = withContext(Dispatchers.IO) { c.contentResolver.openInputStream(u)?.use { it.readNBytesCompat(70_000) } } ?: throw WrapError("Could not read that file")
        Core.ask("theme_set", "text" to t); Core.themeVersion.value++; withContext(Dispatchers.IO) { refreshWidgets(c) } } }
    val write = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> if (u != null) nav.act("Design saved") { withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(u, "wt")?.use { it.write(l.json().toByteArray()) } ?: throw WrapError("Could not write that file") } } }
    Page("Design", back = true) {
        Panel { Title("Design file"); Note("Everything on this page is stored in one .wrap file. Load it here or on the laptop and the whole look follows.", Modifier.padding(vertical = 6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Act("Load file", strong = true) { open.launch(arrayOf("*/*")) }; Act("Save file") { write.launch(l.name.replace(Regex("[^A-Za-z0-9 _-]"), "_") + ".wrap") }; Act("Send to laptop") { nav.act("Design sent") { Core.ask("theme_send") } } } }
        Panel { Title("Start from"); FlowRow(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) { READY.forEach { r -> FilterChip(r.name == l.name, { save(r) }, { Text(r.name) }) } } }
        Panel { Title("Shape and size")
            Slide("Corner radius", l.radius, 0f..40f) { save(l.copy(name = "My design", radius = it)) }
            Slide("Spacing", l.spacing, 4f..32f) { save(l.copy(name = "My design", spacing = it)) }
            Slide("Text size", l.fontScale * 100, 80f..150f, "%") { save(l.copy(name = "My design", fontScale = it / 100)) }
            Line("Icons", ""); Tabs(listOf("Outline", "Solid"), if (l.icons == "line") 0 else 1) { save(l.copy(name = "My design", icons = if (it == 0) "line" else "solid")) }
            Line("System bars and menus", ""); Tabs(listOf("Dark", "Light"), if (l.mode == "dark") 0 else 1) { save(l.copy(name = "My design", mode = if (it == 0) "dark" else "light")) } }
        Panel { Title("Colours")
            Colour("Accent", l.accent) { save(l.copy(name = "My design", accent = it)) }; Colour("Background", l.background) { save(l.copy(name = "My design", background = it)) }
            Colour("Cards", l.surface) { save(l.copy(name = "My design", surface = it)) }; Colour("Text", l.text) { save(l.copy(name = "My design", text = it)) } }
        Panel { Title("Home and widget buttons"); Order(ACTIONS, l.actions) { save(l.copy(name = "My design", actions = it)) } }
        Panel { Title("Home cards"); Order(CARDS, l.cards) { save(l.copy(name = "My design", cards = it)) } }
    }
}
private fun java.io.InputStream.readNBytesCompat(max: Int): String { val o = java.io.ByteArrayOutputStream(); val b = ByteArray(8192); while (o.size() < max) { val n = read(b); if (n < 0) break; o.write(b, 0, n) }; return o.toString("UTF-8") }

@Composable
private fun Slide(name: String, v: Float, range: ClosedFloatingPointRange<Float>, unit: String = "", done: (Float) -> Unit) {
    var x by remember(v) { mutableFloatStateOf(v) }
    Line(name, "%.0f%s".format(x, unit)); Slider(x, { x = it }, Modifier.semantics { contentDescription = name }, valueRange = range, onValueChangeFinished = { done(Math.round(x).toFloat()) })
}
@Composable
private fun Colour(name: String, v: Color, done: (Color) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) { Text(name, Modifier.weight(1f)); Box(Modifier.size(30.dp).clip(CircleShape).background(v).border(1.dp, look.line, CircleShape)) }
    if (open) {
        val hsv = remember { FloatArray(3).also { android.graphics.Color.RGBToHSV((v.red * 255).toInt(), (v.green * 255).toInt(), (v.blue * 255).toInt(), it) } }
        var h by remember { mutableFloatStateOf(hsv[0]) }; var s by remember { mutableFloatStateOf(hsv[1]) }; var b by remember { mutableFloatStateOf(hsv[2]) }
        val now = Color(android.graphics.Color.HSVToColor(floatArrayOf(h, s, b)))
        AlertDialog({ open = false }, { TextButton({ open = false; done(now) }) { Text("Use") } }, dismissButton = { TextButton({ open = false }) { Text("Cancel") } }, title = { Text(name) }, text = { Column {
            Box(Modifier.fillMaxWidth().height(56.dp).clip(look.shape).background(now)); Line("Hue", ""); Slider(h, { h = it }, valueRange = 0f..360f); Line("Strength", ""); Slider(s, { s = it }); Line("Brightness", ""); Slider(b, { b = it }) } })
    }
}
/** Keeps every row where it is when it is switched, or the next tap lands on another one. Only the chosen ones trade places, to follow their order. */
internal fun arrange(rows: List<String>, on: List<String>): List<String> { val next = on.iterator(); return rows.map { if (it in on) next.next() else it } }
@Composable
private fun Order(all: Map<String, String>, on: List<String>, done: (List<String>) -> Unit) {
    val kept = remember { arrayOf(on + all.keys.filter { it !in on }) }; val rows = arrange(kept[0], on); kept[0] = rows
    rows.forEach { id ->
        val i = on.indexOf(id)
        Row(verticalAlignment = Alignment.CenterVertically) { Text(all[id] ?: id, Modifier.weight(1f)); if (i > 0) TextButton({ done(on.toMutableList().apply { removeAt(i); add(i - 1, id) }) }) { Text("Move up") }; Switch(i >= 0, { done(rows.filter { (it in on) != (it == id) }) }, Modifier.semantics { contentDescription = all[id] ?: id }) }
    }
}
