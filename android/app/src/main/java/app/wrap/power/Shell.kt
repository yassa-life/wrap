package app.wrap.power

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.wrap.LocalNav
import app.wrap.Page
import app.wrap.link.WrapError
import app.wrap.live
import app.wrap.theme.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Runs inside Shizuku with adb-level rights (not root). Started by Shizuku, never by us. */
class ShellService : IShell.Stub() {
    private val clips by lazy { ClipWatch() }
    override fun destroy() = exitProcess(0)
    private val spot by lazy { HotspotControl() }
    override fun hotspot(op: String, mac: String) = spot.run(op, mac)
    override fun nextClip(ms: Long): String? = clips.next(ms.coerceIn(0, 30_000))
    override fun run(command: String): String {
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        thread { if (!p.waitFor(40, TimeUnit.SECONDS)) p.destroyForcibly() }
        // Binder replies are limited to about 1 MB, so callers filter their output first.
        return p.inputStream.bufferedReader().readText().take(400_000)
    }
}

object Shell {
    enum class State { MISSING, STOPPED, NOT_ALLOWED, READY }
    private var bound: IShell? = null
    private val lock = Mutex()

    fun state(c: Context): State = when {
        runCatching { Shizuku.pingBinder() }.getOrDefault(false) ->
            if (runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) State.READY else State.NOT_ALLOWED
        runCatching { c.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0) }.isSuccess -> State.STOPPED
        else -> State.MISSING
    }

    /** Only fixed commands written in this app are ever passed here. */
    suspend fun run(c: Context, command: String): String = withContext(Dispatchers.IO) { service(c).run(command) }
    suspend fun service(c: Context): IShell {
        if (state(c) != State.READY) throw WrapError("Advanced access is off")
        return lock.withLock { bound?.takeIf { it.asBinder().pingBinder() } ?: connect(c).also { bound = it } }
    }
    private suspend fun connect(c: Context): IShell {
        val got = CompletableDeferred<IShell>()
        val args = Shizuku.UserServiceArgs(ComponentName(c.packageName, ShellService::class.java.name)).daemon(false).processNameSuffix("shell").version(3)
        Shizuku.bindUserService(args, object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName, b: IBinder) { got.complete(IShell.Stub.asInterface(b)) }
            override fun onServiceDisconnected(n: ComponentName) { bound = null }
        })
        return withTimeout(15_000) { got.await() }
    }
}

/** "UID u0a378: 634 fg: ..." lines of `dumpsys batterystats`, as uid to mAh. */
fun parsePower(text: String): Map<Int, Double> = Regex("""^\s*UID (u(\d+)a(\d+)|-?\d+): ([\d.]+)""", RegexOption.MULTILINE).findAll(text).associate { m ->
    val uid = if (m.groupValues[2].isNotEmpty()) m.groupValues[2].toInt() * 100_000 + 10_000 + m.groupValues[3].toInt() else m.groupValues[1].toInt()
    uid to m.groupValues[4].toDouble()
}
/** "  1,002,902K: com.whatsapp (pid 5227 / activities)" lines, as process to bytes, summed per app. */
fun parseMemory(text: String): Map<String, Long> = Regex("""^\s*([\d,]+)K: (\S+) \(pid""", RegexOption.MULTILINE).findAll(text)
    .groupBy({ it.groupValues[2].substringBefore(':') }, { it.groupValues[1].replace(",", "").toLong() * 1024 }).mapValues { it.value.sum() }

@Composable
fun AccessScreen() {
    val c = LocalContext.current
    val nav = LocalNav.current
    val state by live(1500, Shell.state(c)) { Shell.state(c) }
    Page("Advanced access", back = true) {
        Panel {
            Title(when (state) { Shell.State.READY -> "On"; Shell.State.NOT_ALLOWED -> "One step left"; Shell.State.STOPPED -> "Shizuku is installed but not running"; else -> "Off" })
            Note("Shizuku is a separate free app. It gives Wrap the same rights as a USB debugging session. It does not root your phone, and you can remove it at any time.", Modifier.padding(vertical = 8.dp))
            when (state) {
                Shell.State.MISSING -> Act("Get Shizuku", strong = true) { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"))) }
                Shell.State.STOPPED -> { Note("Open Shizuku and follow \"Start via Wireless debugging\". Android stops it at every restart, so repeat this after a reboot.", Modifier.padding(bottom = 10.dp)); Act("Open Shizuku", strong = true) { c.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let(c::startActivity) } }
                Shell.State.NOT_ALLOWED -> Act("Allow Wrap", strong = true) { nav.act { Shizuku.requestPermission(1) } }
                Shell.State.READY -> {}
            }
        }
        Panel { Title("What it adds"); listOf("Switch USB between charging and file transfer in one tap", "Real battery use per app, in mAh", "Memory per app", "Devices connected to your hotspot", "Send copied text to the laptop by itself").forEach { Line(it, if (state == Shell.State.READY) "On" else "") } }
        UsbPanel()
    }
}

/** Switches what the cable does, or opens the phone's own page for it. True when it was switched here. */
suspend fun usbMode(c: Context, fn: String): Boolean {
    if (Shell.state(c) != Shell.State.READY) { c.startActivity(Intent(if (fn == "ncm") "android.settings.TETHER_SETTINGS" else "android.settings.CONNECTED_DEVICES")); return false }
    val out = Shell.run(c, "svc usb setFunctions $fn")
    if (out.contains("Exception", true) || out.contains("usage:", true)) throw WrapError("The phone refused that mode")
    // Android hides from everyone whether a phone can be a webcam, so look if it became one.
    if (fn == "uvc") { kotlinx.coroutines.delay(2500); if (!Shell.run(c, "svc usb getFunctions").contains("uvc")) throw WrapError("The phone did not become a webcam. Check the cable, or this phone may not support it.") }
    return true
}
@Composable
fun UsbPanel() {
    val c = LocalContext.current
    val nav = LocalNav.current
    val ready = live(2000, false) { Shell.state(c) == Shell.State.READY }.value
    Panel {
        Title("USB cable mode")
        if (!ready) Note("Android only lets Wrap open the settings page. Tap USB there. With advanced access these buttons switch directly.", Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Charging only" to "", "File transfer" to "mtp", "USB tethering" to "ncm", "Webcam" to "uvc", "Photos" to "ptp", "MIDI" to "midi").forEach { (label, fn) ->
                Act(label) { nav.act { if (usbMode(c, fn)) nav.say("Switched to ${label.lowercase()}") } }
            }
        }
    }
}
