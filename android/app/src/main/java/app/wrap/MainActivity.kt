package app.wrap

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.wrap.files.CleanerScreen
import app.wrap.files.FilesScreen
import app.wrap.link.Core
import app.wrap.link.LinkScreen
import app.wrap.link.LinkService
import app.wrap.link.sendNewCopy
import app.wrap.measure.DistanceScreen
import app.wrap.monitor.HomeScreen
import app.wrap.monitor.UsageScreen
import app.wrap.power.AccessScreen
import app.wrap.safety.SafetyScreen
import app.wrap.sensors.SensorsScreen
import app.wrap.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What any screen may ask of the whole app. */
class Nav(val go: (String) -> Unit, val back: () -> Unit, val say: (String) -> Unit, val scope: CoroutineScope) {
    /** Runs work and shows its error, if any, in plain words. */
    fun act(done: String? = null, work: suspend () -> Unit) {
        scope.launch { runCatching { work() }.onSuccess { if (done != null) say(done) }.onFailure { say(it.message ?: "That did not work") } }
    }
}
val LocalNav = staticCompositionLocalOf<Nav> { error("no nav") }

class MainActivity : ComponentActivity() {
    val pairUri = MutableStateFlow<String?>(null)
    private val startAt = MutableStateFlow<String?>(null)

    private fun take(i: Intent?) {
        i?.data?.toString()?.takeIf { it.startsWith("wrap://pair/") }?.let { pairUri.value = it; startAt.value = "link" }
        i?.getStringExtra("tab")?.let { startAt.value = it }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }

    override fun onWindowFocusChanged(focus: Boolean) { super.onWindowFocusChanged(focus); if (focus) sendNewCopy(this) }
    override fun onStart() { super.onStart(); kotlin.concurrent.thread { runCatching { Core.go("dial") } } }
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (b == null) take(intent)
        setContent {
            var state by remember { mutableStateOf<Any?>(null) } // Look when ready, String when it failed
            val version by Core.themeVersion.collectAsState()
            LaunchedEffect(version) {
                state = withContext(Dispatchers.IO) { runCatching<Any> { Core.begin(applicationContext); Look.of(Core.go("theme_get")) }.getOrElse { it.message ?: "Wrap could not start" } }
                if (state is Look) LinkService.run(applicationContext)
            }
            val l = state as? Look ?: Look()
            LaunchedEffect(l.mode, androidx.compose.ui.platform.LocalConfiguration.current) { // turning the phone resets the bar
                val bar = if (l.mode == "light") SystemBarStyle.light(0, 0) else SystemBarStyle.dark(0)
                enableEdgeToEdge(bar, bar)
            }
            WrapTheme(l) {
                when (state) {
                    null -> Box(Modifier.fillMaxSize())
                    is String -> Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) { Text("Wrap could not start.\n${state}") }
                    else -> App()
                }
            }
        }
    }

    @Composable
    private fun App() {
        var stack by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(listOf("home")) }
        val snack = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val tabs = listOf("home" to "Home", "usage" to "Usage", "files" to "Files", "link" to "Link", "tools" to "Tools")
        val nav = remember { Nav({ to -> stack = if (tabs.any { it.first == to }) listOf("home", to).distinct() else stack + to }, { stack = stack.dropLast(1).ifEmpty { listOf("home") } }, { t -> scope.launch { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(t) } }, scope) }
        val jump by startAt.collectAsState()
        LaunchedEffect(jump) { jump?.let { nav.go(it); startAt.value = null } }
        val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
        LaunchedEffect(Unit) {
            val want = buildList { if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS); if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK") }
            if (want.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) notify.launch(want.toTypedArray())
        }
        BackHandler(stack.size > 1) { nav.back() }
        val at = stack.last()
        CompositionLocalProvider(LocalNav provides nav) {
            Scaffold(containerColor = if (at == "screen") androidx.compose.ui.graphics.Color.Black else look.background, // no pale strip beside the camera hole
                snackbarHost = { SnackbarHost(snack) }, bottomBar = {
                if (at != "screen") NavigationBar(containerColor = look.surface) {
                    val top = stack.last { s -> tabs.any { it.first == s } }
                    tabs.forEach { (id, label) -> NavigationBarItem(id == top, { nav.go(id) }, { Icon(icon(id), null) }, label = { Text(label, fontSize = 12.sp) }) }
                }
            }) { pad ->
                Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad)) {
                    when (at) {
                        "home" -> HomeScreen()
                        "usage" -> UsageScreen()
                        "files" -> FilesScreen()
                        "link" -> LinkScreen(pairUri)
                        "tools" -> ToolsScreen()
                        "cleaner" -> CleanerScreen()
                        "safety" -> SafetyScreen()
                        "sensors" -> SensorsScreen()
                        "distance" -> DistanceScreen()
                        "widgets" -> WidgetsScreen()
                        "backup" -> Page("Photo backup", true) { app.wrap.files.BackupPanel() }
                        "control" -> app.wrap.link.ControlScreen()
                        "screen" -> app.wrap.link.ScreenScreen()
                        "webcam" -> app.wrap.link.WebcamScreen()
                        "network" -> app.wrap.net.NetworkScreen()
                        "signal" -> app.wrap.measure.SignalScreen()
                        "design" -> DesignScreen()
                        "access" -> AccessScreen()
                    }
                }
            }
        }
    }
}

@Composable
fun ToolsScreen() {
    val nav = LocalNav.current
    Page("Tools") {
        listOf(
            Triple("laptop_files", "Laptop files", "See, preview and download files from your laptop"),
            Triple("backup", "Photo backup", "Photos you put in one folder are copied to the laptop"),
            Triple("webcam", "Webcam", "Use this phone as the laptop's camera, over Wi-Fi or the cable"),
            Triple("control", "Laptop control", "Use this phone as a mouse, or see the laptop's screen"),
            Triple("network", "Network", "Speed, Wi-Fi band and signal, devices, hotspot, ports"),
            Triple("sensors", "Sensors and hardware", "See every sensor and test it"),
            Triple("distance", "Distance", "Measure with AR or the infrared laser"),
            Triple("cleaner", "Cleaner", "Duplicates, large files, old downloads"),
            Triple("safety", "App safety", "Apps from outside the Play Store"),
            Triple("widgets", "Widgets", "Put the laptop and today's numbers on the home screen"),
            Triple("design", "Design", "Colours, corners, cards, .wrap files"),
            Triple("access", "Advanced access", "Shizuku: per-app RAM, power, USB switch"),
        ).forEach { (id, t, s) -> Panel(onClick = { when (id) { "laptop_files" -> { app.wrap.files.startOnLaptop = true; nav.go("files") }; else -> nav.go(id) } }) { Line(t, "", s, { Icon(icon(when (id) { "design" -> "tools"; "widgets" -> "clipboard"; "access" -> "usb"; "laptop_files" -> "folder"; "backup" -> "send"; else -> id }), null, tint = look.accent) }) } }
    }
}

/** Standard scrolling page. */
@Composable
fun Page(title: String, back: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(look.gap), Arrangement.spacedBy(look.gap)) {
        Header(title, if (back) nav.back else null)
        content()
    }
}
@Composable
fun Header(title: String, onBack: (() -> Unit)? = null, end: @Composable RowScope.() -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
    if (onBack != null) IconButton(onBack) { Icon(icon("back"), "Back") }
    Text(title, Modifier.weight(1f).padding(start = 4.dp), fontSize = 24.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
    end()
}
fun allFiles() = Environment.isExternalStorageManager()
fun askAllFiles(c: android.content.Context) = c.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${c.packageName}")))

/** Re-reads something every time the user comes back from Settings, and optionally on a timer. */
@Composable
fun <T> live(everyMs: Long = 0, start: T, vararg keys: Any?, read: suspend () -> T): State<T> {
    val owner = LocalLifecycleOwner.current
    return produceState(start, *keys) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            do { runCatching { read() }.onSuccess { value = it }; if (everyMs > 0) delay(everyMs) } while (everyMs > 0)
        }
    }
}
