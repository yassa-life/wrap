package app.wrap.power

import android.content.ClipData
import android.content.ClipDescription
import android.content.IOnPrimaryClipChangedListener
import android.os.IBinder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Runs inside Shizuku, whose adb-level user may read the clipboard in the background.
 * Android adds parameters to these hidden calls between versions, so they are filled in by type.
 * shortcut: always user 0, change when someone needs it inside a work profile.
 */
class ClipWatch {
    private val changes = Semaphore(0)
    private val board: Any = Class.forName("android.content.IClipboard\$Stub").getMethod("asInterface", IBinder::class.java)
        .invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "clipboard"))!!

    init { call("addPrimaryClipChangedListener", object : IOnPrimaryClipChangedListener.Stub() { override fun dispatchPrimaryClipChanged() { changes.release() } }) }

    private fun call(name: String, listener: Any? = null): Any? {
        val m = board.javaClass.methods.first { it.name == name }
        var texts = 0
        return m.invoke(board, *m.parameterTypes.map { t -> when (t) {
            String::class.java -> if (texts++ == 0) "com.android.shell" else null
            Int::class.javaPrimitiveType -> 0
            Boolean::class.javaPrimitiveType -> false
            else -> listener
        } }.toTypedArray())
    }

    /** Waits for the next copy. Null when nothing was copied, or it is not text, is very long, or is marked secret. */
    fun next(ms: Long): String? {
        if (!changes.tryAcquire(ms, TimeUnit.MILLISECONDS)) return null
        changes.drainPermits()
        return current()
    }
    fun current(): String? = shareable(call("getPrimaryClip") as ClipData?)
}

const val FROM_LAPTOP = "From laptop (Wrap)"
/** Passwords are marked secret by their apps, and text from the laptop carries our label, so neither is sent back out. */
fun shareable(c: ClipData?): String? = c?.takeIf { it.itemCount > 0 && it.description?.label != FROM_LAPTOP && it.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) != true }
    ?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotEmpty() && it.length <= 100_000 }
