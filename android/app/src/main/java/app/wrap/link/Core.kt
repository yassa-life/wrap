package app.wrap.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.NetworkInterface

class WrapError(message: String) : Exception(message)

/** Kotlin side of the shared Rust engine. */
object Core {
    init { System.loadLibrary("wrapcore") }
    @JvmStatic private external fun start(context: Context, dir: String, downloads: String, name: String): String
    @JvmStatic private external fun call(message: String): String
    /** The laptop's screen: JSON, a zero byte, then a JPEG if the screen changed. Blocks. */
    @JvmStatic external fun screen(message: String): ByteArray

    /** Whether the laptop waits for a picture of this phone's camera (0 no, 1 only to stay in touch, 2 somebody is watching), and handing it one. */
    @JvmStatic external fun wanted(): Int
    @JvmStatic external fun show(turn: Int, jpeg: ByteArray)

    /** Goes up whenever the design changed, from here or from the laptop. */
    val themeVersion = MutableStateFlow(0)

    fun begin(c: Context) {
        val name = Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
        val downloads = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Wrap")
        val why = start(c.applicationContext, File(c.filesDir, "link").path, downloads.path, name)
        if (why.isNotEmpty()) throw WrapError(why)
        look(c)
    }

    /** Tells the engine which networks are around the phone. "Local only" sends nowhere else, and nothing at all when there are none. */
    fun look(c: Context) { val (nets, own) = nearby(c); go("lan", "nets" to nets, "own" to own) }

    /** Blocks: call from a background thread, or use [ask]. */
    fun go(cmd: String, vararg args: Pair<String, Any?>): JSONObject {
        val m = JSONObject().put("cmd", cmd)
        for ((k, v) in args) m.put(k, if (v is Collection<*>) JSONArray(v) else v)
        val text = call(m.toString())
        if (text == "null") return JSONObject()
        val r = JSONObject(text)
        if (r.has("err")) throw WrapError(r.getString("err").replaceFirstChar { it.uppercase() })
        return r
    }
    suspend fun ask(cmd: String, vararg args: Pair<String, Any?>): JSONObject = withContext(Dispatchers.IO) { go(cmd, *args) }
}

private val NEAR = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "fe80::/10", "fc00::/7")
private val NOT_NEAR = Regex("^(rmnet|ccmni|v4-|clat|dummy|tun|ppp|ip6|sit|ipsec|lo)")
/** On Wi-Fi every private address, otherwise only what hangs on the phone's own hotspot or cable. Also the phone's addresses there. */
private fun nearby(c: Context): Pair<List<String>, List<String>> {
    val m = c.getSystemService(ConnectivityManager::class.java); val n = m.activeNetwork
    val wifi = m.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } == true
    @Suppress("DEPRECATION") val joined = m.allNetworks.mapNotNull { m.getLinkProperties(it)?.interfaceName }.toSet()
    val shared = runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isPointToPoint && it.name !in joined && !NOT_NEAR.containsMatchIn(it.name) } }.getOrDefault(emptyList())
        .flatMap { it.interfaceAddresses }.map { "${it.address.hostAddress}/${it.networkPrefixLength}" }
    val own = (if (wifi) m.getLinkProperties(n)?.linkAddresses.orEmpty().map { "${it.address.hostAddress}/${it.prefixLength}" } else emptyList()) + shared
    return (if (wifi) NEAR + own else own) to own
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
