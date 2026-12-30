package app.wrap.safety

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.wrap.Header
import app.wrap.LocalNav
import app.wrap.link.Core
import app.wrap.link.WrapError
import app.wrap.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class Risk(val label: String) { HIGH("Look closely"), MEDIUM("Be aware"), LOW("No risky permissions") }
data class Checked(val pkg: String, val name: String, val source: String, val risk: Risk, val reasons: List<String>, val cert: String, val apk: String, val version: String)

private const val P = "android.permission."
/** Signs that fraud apps commonly combine. They are reasons to look, not proof. */
fun judge(granted: Set<String>, services: Set<String>, debuggable: Boolean, targetSdk: Int): Pair<Risk, List<String>> {
    val why = ArrayList<String>(); var score = 0
    fun add(n: Int, t: String) { score += n; why += t }
    val accessibility = P + "BIND_ACCESSIBILITY_SERVICE" in services
    val overlay = P + "SYSTEM_ALERT_WINDOW" in granted
    val sms = granted.any { it in setOf(P + "READ_SMS", P + "RECEIVE_SMS", P + "SEND_SMS") }
    if (accessibility) add(3, "Can read the screen and press buttons for you (accessibility)")
    if (P + "BIND_DEVICE_ADMIN" in services) add(3, "Can act as device administrator")
    if (P + "BIND_NOTIFICATION_LISTENER_SERVICE" in services) add(2, "Can read all your notifications")
    if (sms) add(2, "Can read or send text messages, including login codes")
    if (overlay) add(1, "Can draw over other apps")
    if (overlay && (accessibility || sms)) add(2, "This combination is common in banking fraud apps")
    if (P + "REQUEST_INSTALL_PACKAGES" in granted) add(1, "Can ask to install other apps")
    if (granted.any { it == P + "READ_CONTACTS" || it == P + "READ_CALL_LOG" }) add(1, "Can read contacts or call history")
    if (P + "RECORD_AUDIO" in granted) add(1, "Can use the microphone")
    if (P + "ACCESS_BACKGROUND_LOCATION" in granted) add(1, "Can follow your location in the background")
    if (debuggable) add(1, "Built as a test version")
    if (targetSdk < 29) add(1, "Made for a very old Android version, which avoids newer protections")
    return (if (score >= 5) Risk.HIGH else if (score >= 2) Risk.MEDIUM else Risk.LOW) to why
}
private val STORES = mapOf("com.android.vending" to "Play Store", "com.sec.android.app.samsungapps" to "Galaxy Store", "com.amazon.venezia" to "Amazon Appstore", "org.fdroid.fdroid" to "F-Droid")

@Suppress("DEPRECATION")
fun checkApps(c: Context): List<Checked> {
    val pm = c.packageManager
    val f = PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_SIGNING_CERTIFICATES
    return pm.getInstalledPackages(PackageManager.MATCH_DISABLED_COMPONENTS).mapNotNull { runCatching { pm.getPackageInfo(it.packageName, f) }.getOrNull() }.mapNotNull { p: PackageInfo ->
        val a = p.applicationInfo ?: return@mapNotNull null
        if (a.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 || p.packageName == c.packageName) return@mapNotNull null
        val from = runCatching { pm.getInstallSourceInfo(p.packageName).installingPackageName }.getOrNull()
        if (from == "com.android.vending") return@mapNotNull null
        val granted = p.requestedPermissions.orEmpty().filterIndexed { i, _ -> p.requestedPermissionsFlags!![i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }.toMutableSet()
        // These are switched on in special settings pages, so asking for them is what can be seen.
        p.requestedPermissions.orEmpty().filter { it == P + "SYSTEM_ALERT_WINDOW" || it == P + "REQUEST_INSTALL_PACKAGES" }.let(granted::addAll)
        val special = (p.services.orEmpty().mapNotNull { it.permission } + p.receivers.orEmpty().mapNotNull { it.permission }).toSet()
        val (risk, why) = judge(granted, special, a.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, a.targetSdkVersion)
        val cert = p.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()?.let(::sha256).orEmpty()
        Checked(p.packageName, a.loadLabel(pm).toString(), STORES[from] ?: if (from == null || from == "com.google.android.packageinstaller" || from == "com.android.shell") "Installed from a file or computer" else "Installed by " + runCatching { pm.getApplicationInfo(from, 0).loadLabel(pm).toString() }.getOrDefault(from), risk, why, cert, a.sourceDir, p.versionName.orEmpty())
    }.sortedWith(compareBy({ it.risk }, { it.name.lowercase() }))
}
private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
private fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
private fun sha256(f: File): String { val d = MessageDigest.getInstance("SHA-256"); f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }; return hex(d.digest()) }

/** Sends only the file's SHA-256 to abuse.ch, using the person's own free key. */
private fun lookup(apk: String, key: String): String {
    val h = sha256(File(apk))
    val u = URL("https://mb-api.abuse.ch/api/v1/").openConnection() as HttpURLConnection
    try {
        u.connectTimeout = 10_000; u.readTimeout = 15_000; u.requestMethod = "POST"; u.doOutput = true; u.setRequestProperty("Auth-Key", key)
        u.outputStream.use { it.write("query=get_info&hash=$h".toByteArray()) }
        if (u.responseCode == 401 || u.responseCode == 403) throw WrapError("That key was not accepted")
        if (u.responseCode != 200) throw WrapError("The malware list did not answer (${u.responseCode})")
        val r = JSONObject(u.inputStream.bufferedReader().readText())
        return when (r.getString("query_status")) {
            "ok" -> "Known malware: " + r.getJSONArray("data").getJSONObject(0).optString("signature", "listed").let { if (it == "null") "listed" else it } + ". Uninstall this app."
            "hash_not_found" -> "Not in the malware list. New malware can be missing from it."; else -> throw WrapError("The malware list could not check this file")
        }
    } finally { u.disconnect() }
}

@Composable
fun SafetyScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    var again by remember { mutableIntStateOf(0) }; var key by remember { mutableStateOf("") }; var editKey by remember { mutableStateOf<String?>(null) }; val results = remember { mutableStateMapOf<String, String>() }
    val list by app.wrap.live(0, null as List<Checked>?, again) { withContext(Dispatchers.IO) { checkApps(c) } }
    LaunchedEffect(Unit) { runCatching { key = Core.ask("setting", "k" to "ui_mb_key").optString("v", "").let { if (it == "null") "" else it } } }
    editKey?.let { k -> AlertDialog({ editKey = null }, { TextButton({ editKey = null; key = k.trim(); nav.act("Saved") { Core.ask("setting", "k" to "ui_mb_key", "v" to key) } }) { Text("Save") } }, dismissButton = { TextButton({ editKey = null }) { Text("Cancel") } },
        title = { Text("MalwareBazaar key") }, text = { Column { Note("Free from auth.abuse.ch. Only the fingerprint of an app file is sent, never the app or your data."); OutlinedTextField(k, { editKey = it }, singleLine = true, visualTransformation = PasswordVisualTransformation()) } }) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(look.gap), verticalArrangement = Arrangement.spacedBy(look.gap)) {
        item { Header("App safety", nav.back) { TextButton({ again++ }) { Text("Check again") } } }
        item { Panel { Title(list?.let { "${it.size} apps from outside the Play Store" } ?: "Checking your apps"); Note("Wrap looks at where each app came from and what it may do. This is not an antivirus, so keep Play Protect on.", Modifier.padding(vertical = 6.dp)); Act(if (key.isEmpty()) "Add malware list key" else "Change malware list key") { editKey = key } } }
        items(list.orEmpty(), key = { it.pkg }) { a ->
            var open by remember { mutableStateOf(false) }
            Panel(onClick = { open = !open }) {
                Line(a.name, a.risk.label, a.source)
                a.reasons.forEach { Note("•  $it") }
                results[a.pkg]?.let { Text(it, Modifier.padding(top = 8.dp), color = look.accent) }
                if (open) {
                    Line("Version", a.version); Line("Package", "", a.pkg); Line("Signed by (SHA-256)", "", a.cert.chunked(4).joinToString(" "))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Act("Check malware list", enabled = key.isNotEmpty()) { nav.act { results[a.pkg] = "Checking"; try { results[a.pkg] = withContext(Dispatchers.IO) { lookup(a.apk, key) } } catch (e: Exception) { results.remove(a.pkg); throw e } } }
                        Act("Permissions") { c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.pkg}"))) }
                        Act("Uninstall") { c.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${a.pkg}"))) }
                    }
                }
            }
        }
    }
}
