package app.wrap.net

import android.net.wifi.ScanResult
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor

fun bandOf(mhz: Int) = when (mhz) { in 2400..2500 -> "2.4 GHz"; in 4900..5900 -> "5 GHz"; in 5925..7125 -> "6 GHz"; in 57000..71000 -> "60 GHz"; else -> "Unknown band" }
fun channelOf(mhz: Int) = when (mhz) { 2484 -> 14; in 2412..2472 -> (mhz - 2407) / 5; 5935 -> 2; in 4900..5900 -> (mhz - 5000) / 5; in 5955..7115 -> (mhz - 5950) / 5; else -> 0 }
fun strength(dbm: Int) = when { dbm >= -55 -> "Very strong"; dbm >= -67 -> "Good"; dbm >= -75 -> "Fair"; else -> "Weak" }
fun standardOf(n: Int) = when (n) { ScanResult.WIFI_STANDARD_LEGACY -> "Wi-Fi 1 to 3"; ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4"; ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5"; ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6"; ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7"; ScanResult.WIFI_STANDARD_11AD -> "WiGig"; else -> "Unknown" }

/** Networks that disturb a channel: on 2.4 GHz neighbours up to 4 channels away overlap, on the other bands they do not. */
fun crowd(mhz: Int, all: List<Int>) = all.count { bandOf(it) == bandOf(mhz) && abs(channelOf(it) - channelOf(mhz)) <= if (bandOf(mhz) == "2.4 GHz") 4 else 0 }

data class Port(val udp: Boolean, val number: Int, val uid: Int, val onlyHere: Boolean)
/** `/proc/net/{tcp,tcp6,udp,udp6}`, each after a line with its name. Keeps TCP ports that listen and UDP ports that are open to anyone. */
fun parsePorts(text: String): List<Port> {
    var udp = false; val out = LinkedHashSet<Port>()
    for (l in text.lines()) {
        if (l.startsWith("== ")) { udp = "udp" in l; continue }
        val p = l.trim().split(Regex("\\s+")); if (p.size < 8 || ':' !in p[1] || p[3] != if (udp) "07" else "0A") continue
        val (ip, port) = p[1].split(':'); val n = port.toIntOrNull(16)?.takeIf { it > 0 } ?: continue
        out += Port(udp, n, p[7].toIntOrNull() ?: continue, ip == "0100007F" || ip.endsWith("0100007F") || ip == "00000000000000000000000001000000")
    }
    return out.sortedWith(compareBy({ it.onlyHere }, { it.number }))
}
/** `ip neigh` lines that have a hardware address, as address to MAC. */
fun parseNeighbours(text: String) = Regex("""^(\d+\.\d+\.\d+\.\d+) .*lladdr ([0-9a-f:]{17}) (?!FAILED)""", RegexOption.MULTILINE).findAll(text).associate { it.groupValues[1] to it.groupValues[2] }

data class Client(val mac: String, val name: String)
/** The "Client Information" part of `dumpsys tethering`. */
fun parseClients(text: String) = text.lines().mapNotNull { l -> Regex("(?:[0-9a-f]{2}:){5}[0-9a-f]{2}", RegexOption.IGNORE_CASE).find(l)?.let { m -> Client(m.value.lowercase(), Regex("""hostname:? ?([^,\s\]]+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.takeIf { it != "null" } ?: "Unnamed device") } }.distinctBy { it.mac }

/** All addresses of a home-sized network; null for a larger, shared one, where asking every address could look like an attack. */
fun homeAddresses(ip: ByteArray, prefix: Int): List<ByteArray>? {
    if (ip.size != 4 || prefix !in 23..30) return null
    val v = ip.fold(0) { a, b -> (a shl 8) or (b.toInt() and 255) }; val hosts = 1 shl (32 - prefix); val base = v and (hosts - 1).inv()
    return (1 until hosts - 1).map { n -> (base + n).let { byteArrayOf((it ushr 24).toByte(), (it ushr 16).toByte(), (it ushr 8).toByte(), it.toByte()) } }
}

/** Signal readings by place, averaged per half metre because one reading jumps around. */
class SignalMap {
    class Spot(val at: FloatArray) { var sum = 0; var n = 0; val dbm get() = Math.round(sum.toFloat() / n) }
    private val cells = LinkedHashMap<Pair<Int, Int>, Spot>()
    fun add(p: FloatArray, dbm: Int) { cells.getOrPut(floor(p[0] * 2).toInt() to floor(p[2] * 2).toInt()) { Spot(p.copyOf()) }.apply { sum += dbm; n++ } }
    val spots get() = cells.values.toList()
    val best get() = cells.values.maxByOrNull { it.dbm }
}
/** Which way to turn, seen from above. `forward` is where the camera looks. */
fun way(from: FloatArray, forward: FloatArray, to: FloatArray): String {
    val dx = to[0] - from[0]; val dz = to[2] - from[2]
    val a = Math.toDegrees((atan2(dx, -dz) - atan2(forward[0], -forward[2])).toDouble()).let { ((it + 540) % 360) - 180 }
    return when { abs(a) < 30 -> "straight ahead"; abs(a) > 150 -> "behind you"; a > 0 -> "to your right"; else -> "to your left" }
}
