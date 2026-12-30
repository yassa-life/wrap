package app.wrap.power

import android.net.MacAddress
import android.os.IBinder

/** Runs inside Shizuku, whose adb-level user may change hotspot settings. The hotspot's name and password are never returned. */
class HotspotControl {
    private val wifi: Any = Class.forName("android.net.wifi.IWifiManager\$Stub").getMethod("asInterface", IBinder::class.java)
        .invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "wifi"))!!
    private fun call(name: String, vararg a: Any?): Any? = wifi.javaClass.methods.first { it.name == name && it.parameterCount == a.size }.invoke(wifi, *a)
    private fun config() = call("getSoftApConfiguration")!!
    @Suppress("UNCHECKED_CAST") private fun blocked(c: Any) = c.javaClass.getMethod("getBlockedClientList").invoke(c) as List<MacAddress>

    fun run(op: String, mac: String): String {
        val c = config(); val now = blocked(c)
        if (op == "stop") return call("stopSoftAp").toString()
        if (op == "list") return now.joinToString("\n")
        val m = MacAddress.fromString(mac)
        val b = Class.forName("android.net.wifi.SoftApConfiguration\$Builder").getConstructor(c.javaClass).newInstance(c)
        b.javaClass.getMethod("setBlockedClientList", List::class.java).invoke(b, if (op == "block") (now + m).distinct() else now - m)
        call("setSoftApConfiguration", b.javaClass.getMethod("build").invoke(b), "com.android.shell")
        return blocked(config()).joinToString("\n")
    }
}
