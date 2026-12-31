package app.wrap.link

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class WrapError(message: String) : Exception(message)

/** Kotlin side of the shared Rust engine. */
object Core {
    init { System.loadLibrary("wrapcore") }
    @JvmStatic private external fun start(context: Context, dir: String, downloads: String, name: String): String
    @JvmStatic private external fun call(message: String): String
    /** The laptop's screen: JSON, a zero byte, then a JPEG if the screen changed. Blocks. */
    @JvmStatic external fun screen(message: String): ByteArray

    /** Goes up whenever the design changed, from here or from the laptop. */
    val themeVersion = MutableStateFlow(0)

    fun begin(c: Context) {
        val name = Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
        val downloads = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Wrap")
        val why = start(c.applicationContext, File(c.filesDir, "link").path, downloads.path, name)
        if (why.isNotEmpty()) throw WrapError(why)
    }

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

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
