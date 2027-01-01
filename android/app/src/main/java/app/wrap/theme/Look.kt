package app.wrap.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wrap.link.strings
import org.json.JSONObject

/** The `.wrap` design, as the screens use it. */
data class Look(
    val name: String = "Default", val mode: String = "dark",
    val accent: Color = Color(0xFFF2B544), val background: Color = Color(0xFF11161C), val surface: Color = Color(0xFF1B232C), val text: Color = Color(0xFFEEF1F4),
    val radius: Float = 14f, val spacing: Float = 12f, val fontScale: Float = 1f, val icons: String = "line",
    val cards: List<String> = listOf("link", "data", "screen_time", "battery", "wifi", "storage", "memory", "backup", "transfers", "sensors"),
    val actions: List<String> = listOf("lock", "unlock", "touchpad", "clipboard", "send_files", "ring"),
) {
    val dim get() = lerp(background, text, 0.66f)
    val line get() = lerp(surface, text, 0.14f)
    val onAccent get() = if (accent.luminance() > 0.35f) Color(0xFF11161C) else Color.White
    val gap: Dp get() = spacing.dp
    val shape get() = RoundedCornerShape(radius.dp)

    fun json(): String {
        fun hex(c: Color) = "#%06X".format(0xFFFFFF and c.toArgb())
        return JSONObject().put("wrap", 1).put("name", name).put("mode", mode).put("accent", hex(accent)).put("background", hex(background))
            .put("surface", hex(surface)).put("text", hex(text)).put("radius", radius.toDouble()).put("spacing", spacing.toDouble()).put("font_scale", fontScale.toDouble())
            .put("icons", icons).put("cards", org.json.JSONArray(cards)).put("actions", org.json.JSONArray(actions)).toString(2)
    }
    companion object {
        fun of(j: JSONObject): Look {
            fun c(k: String) = Color(android.graphics.Color.parseColor(j.getString(k)))
            return Look(j.getString("name"), j.getString("mode"), c("accent"), c("background"), c("surface"), c("text"), j.getDouble("radius").toFloat(),
                j.getDouble("spacing").toFloat(), j.getDouble("font_scale").toFloat(), j.getString("icons"), j.getJSONArray("cards").strings(), j.getJSONArray("actions").strings())
        }
    }
}
val LocalLook = staticCompositionLocalOf { Look() }
val look: Look @Composable get() = LocalLook.current

@Composable
fun WrapTheme(l: Look, content: @Composable () -> Unit) {
    val base = if (l.mode == "light") lightColorScheme() else darkColorScheme()
    val scheme = base.copy(primary = l.accent, secondary = l.accent, onPrimary = l.onAccent, background = l.background, onBackground = l.text, surface = l.background, onSurface = l.text,
        onSurfaceVariant = l.dim, surfaceVariant = l.surface, surfaceContainer = l.surface, surfaceContainerHigh = l.surface, surfaceContainerHighest = l.surface, surfaceContainerLow = l.surface,
        outline = l.line, outlineVariant = l.line, secondaryContainer = lerp(l.surface, l.accent, .22f), onSecondaryContainer = l.text, error = Color(0xFFEB6263))
    val d = LocalDensity.current
    CompositionLocalProvider(LocalLook provides l, LocalDensity provides Density(d.density, d.fontScale * l.fontScale)) {
        MaterialTheme(colorScheme = scheme) { Surface(color = l.background, contentColor = l.text, content = content) }
    }
}

val numbers = TextStyle(fontFeatureSettings = "tnum")

@Composable
fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val l = look
    Column(modifier.fillMaxWidth().clip(l.shape).background(l.surface).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding((l.spacing * 1.3f).dp), content = content)
}
@Composable fun Title(t: String, modifier: Modifier = Modifier) = Text(t, modifier, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
@Composable fun Note(t: String, modifier: Modifier = Modifier) = Text(t, modifier, color = look.dim, fontSize = 13.sp, lineHeight = 18.sp)
@Composable fun Big(t: String, modifier: Modifier = Modifier) = Text(t, modifier, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, style = numbers, lineHeight = 34.sp)

@Composable
fun Act(text: String, icon: ImageVector? = null, strong: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val l = look
    val colors = if (strong) ButtonDefaults.buttonColors(l.accent, l.onAccent) else ButtonDefaults.buttonColors(lerp(l.surface, l.text, .09f), l.text)
    Button(onClick, modifier.heightIn(min = 48.dp), enabled, l.shape, colors, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
        if (icon != null) { Icon(icon, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, maxLines = 2)
    }
}

@Composable
fun Line(left: String, right: String, sub: String? = null, icon: @Composable (() -> Unit)? = null, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { icon(); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) { Text(left, maxLines = 2); if (sub != null) Note(sub) }
        if (right.isNotEmpty()) Text(right, Modifier.padding(start = 12.dp), style = numbers)
    }
}

@Composable
fun Meter(fraction: Float, modifier: Modifier = Modifier, color: Color = look.accent) {
    val r = RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)
    Box(modifier.fillMaxWidth().height(8.dp).background(look.line, r)) { Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(color, r)) }
}

@Composable
fun Tabs(items: List<String>, at: Int, onPick: (Int) -> Unit) {
    val l = look
    Row(Modifier.fillMaxWidth().clip(l.shape).background(l.surface).padding(4.dp), Arrangement.spacedBy(4.dp)) {
        items.forEachIndexed { i, t ->
            Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(l.shape).background(if (i == at) l.line else Color.Transparent).clickable(role = Role.Tab) { onPick(i) }, Alignment.Center) {
                Text(t, color = if (i == at) l.text else l.dim, fontSize = 14.sp, fontWeight = if (i == at) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
            }
        }
    }
}

@Composable
fun NeedAccess(why: String, button: String, onClick: () -> Unit) = Panel { Text(why); Spacer(Modifier.height(look.gap)); Act(button, strong = true, onClick = onClick) }

fun size(n: Long): String {
    if (n < 1000) return "$n B"
    var v = n.toDouble(); var u = -1
    while (v >= 1000) { v /= 1000; u++ }
    return (if (v < 10) "%.1f" else "%.0f").format(v) + " " + "KMGTP"[u] + "B"
}

/** One path per icon; the design file chooses outline or solid. */
object Icons {
    private val paths = mapOf(
        "home" to "M4,11L12,4L20,11V20H14V14H10V20H4Z", "usage" to "M4,20V12H8V20ZM10,20V5H14V20ZM16,20V9H20V20Z", "files" to "M3,6H10L12,8H21V19H3Z",
        "link" to "M3,5H15V14H3ZM17,8H21V19H17Z", "tools" to "M4,6H20V8H4ZM4,11H20V13H4ZM4,16H20V18H4Z", "send" to "M4,12L20,4L14,20L11,13Z",
        "clipboard" to "M6,5H9V3H15V5H18V21H6Z", "ping" to "M12,4A8,8 0 1 0 12,20A8,8 0 1 0 12,4ZM12,9A3,3 0 1 1 12,15A3,3 0 1 1 12,9Z", "usb" to "M9,3H15V9H18V15L14,18V21H10V18L6,15V9H9Z",
        "tether" to "M6,3H18V21H6ZM10,17H14V18H10Z", "cleaner" to "M7,4H17V8H7ZM5,10H19L17,21H7Z", "safety" to "M12,3L20,6V12C20,17 16,20 12,21C8,20 4,17 4,12V6Z",
        "folder" to "M3,6H10L12,8H21V19H3Z", "file" to "M6,3H14L18,7V21H6Z", "distance" to "M3,8H21V16H3ZM7,8V11M11,8V12M15,8V11", "control" to "M5,3L5,18L9,14.5L11.5,20L14,19L11.5,13.5L17,13.5Z", "network" to "M4,10A12,12 0 0 1 20,10M7,13.5A7.5,7.5 0 0 1 17,13.5M10,17A3,3 0 0 1 14,17", "back" to "M14,5L7,12L14,19", "sensors" to "M3,12H7L10,5L14,19L17,12H21",
        "webcam" to "M12,3A7,7 0 1 0 12,17A7,7 0 1 0 12,3ZM12,7.5A2.5,2.5 0 1 1 12,12.5A2.5,2.5 0 1 1 12,7.5ZM12,17V20M7,21H17",
        "full" to "M4,9V4H9M15,4H20V9M20,15V20H15M9,20H4V15", "shrink" to "M9,4V9H4M20,9H15V4M15,20V15H20M4,15H9V20",
        "lock" to "M6,11H18V21H6ZM8,11V8A4,4 0 0 1 16,8V11", "unlock" to "M6,11H18V21H6ZM8,11V8A4,4 0 0 1 15.5,6", "ring" to "M6,17V11A6,6 0 0 1 18,11V17L20,19H4ZM10,21.5H14", "screen" to "M3,5H21V16H3ZM8,20H16",
    )
    private val made = HashMap<String, ImageVector>()
    fun get(name: String, style: String): ImageVector = made.getOrPut("$name/$style") {
        val open = name in setOf("back", "sensors", "network", "full", "shrink")
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(paths.getValue(name)), fill = if (style == "solid" && !open) SolidColor(Color.Black) else null,
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    }
}
@Composable fun icon(name: String) = Icons.get(name, look.icons)
