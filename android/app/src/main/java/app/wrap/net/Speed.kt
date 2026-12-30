package app.wrap.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private const val HOST = "https://speed.cloudflare.com"
private fun open(path: String) = (URL(HOST + path).openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 5000; useCaches = false }

/** Middle of five small requests on one open connection. */
suspend fun delayMs(): Double = withContext(Dispatchers.IO) {
    List(6) { val t = System.nanoTime(); open("/__down?bytes=0").run { inputStream.use { it.readBytes() } }; (System.nanoTime() - t) / 1e6 }.drop(1).sorted()[2]
}

/** Megabits per second over four connections. Stops after `ms` or `cap` bytes. The first second is left out because speed is still climbing. */
suspend fun flow(up: Boolean, ms: Long, cap: Long, now: (Double) -> Unit): Double = coroutineScope {
    val bytes = AtomicLong(); val start = System.nanoTime(); fun age() = (System.nanoTime() - start) / 1e6
    fun more() = isActive && age() < ms && bytes.get() < cap
    val work = List(4) { async(Dispatchers.IO) {
        val b = Random.nextBytes(1 shl 16)
        while (more()) {
            val c = open(if (up) "/__up" else "/__down?bytes=25000000")
            try {
                if (up) { c.doOutput = true; c.setChunkedStreamingMode(b.size); c.outputStream.use { o -> var n = 0; while (more() && n++ < 400) { o.write(b); bytes.addAndGet(b.size.toLong()) } }; c.responseCode }
                else c.inputStream.use { i -> while (more()) { val n = i.read(b); if (n < 0) break; bytes.addAndGet(n.toLong()) } }
            } finally { c.disconnect() }
        }
    } }
    var b0 = 0L; var t0 = 0.0; var last = 0.0
    while (work.any { it.isActive } && more()) {
        delay(250); if (t0 == 0.0 && age() >= 1000) { b0 = bytes.get(); t0 = age() }
        val t = age() - t0; if (t > 200) { last = (bytes.get() - b0) * 8 / t / 1000; now(last) }
    }
    work.awaitAll(); last
}
