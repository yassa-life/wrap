package app.wrap.files

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

enum class Junk(val label: String, val why: String) {
    DUPLICATE("Duplicates", "Exact copies. The oldest copy is kept."), LARGE("Large files", "Over 100 MB"), OLD("Old downloads", "In Download, untouched for 6 months"),
    APK("App installers", "APK files, usually not needed after installing"), EMPTY("Empty folders", "Nothing inside"), TEMP("Temporary files", "Unfinished downloads and temp files")
}
data class Found(val file: File, val size: Long, val kind: Junk)

/** Never looks inside other apps' folders, our trash, unfinished transfers, or through links that lead elsewhere. */
fun scan(root: File, now: Long, stop: () -> Boolean = { false }): List<Found> {
    val base = root.canonicalFile
    val skip = setOf(File(base, "Android"), File(base, TRASH), File(base, "Download/Wrap/.wrap-part"))
    val standard = setOf("Alarms", "Audiobooks", "DCIM", "Documents", "Download", "Movies", "Music", "Notifications", "Pictures", "Podcasts", "Recordings", "Ringtones", "DCIM/Camera").map { File(base, it) }.toSet()
    val files = ArrayList<File>(); val out = ArrayList<Found>()
    fun walk(d: File) {
        if (stop()) return
        val kids = d.listFiles() ?: return // unreadable is not the same as empty
        if (kids.isEmpty() && d != base && d !in standard) out += Found(d, 0, Junk.EMPTY)
        for (k in kids) { if (k in skip || k.canonicalPath != k.path) continue; if (k.isDirectory) walk(k) else if (k.isFile) files += k }
    }
    walk(base)
    val taken = HashSet<File>()
    fun add(f: File, k: Junk) { if (taken.add(f)) out += Found(f, f.length(), k) }
    for (f in files) { val n = f.name.lowercase(); if (n.endsWith(".apk") || n.endsWith(".apkm") || n.endsWith(".xapk")) add(f, Junk.APK) else if (n.endsWith(".tmp") || n.endsWith(".crdownload") || n.endsWith(".temp")) { if (now - f.lastModified() > DAY) add(f, Junk.TEMP) } }
    files.filter { it.length() > 0 && it !in taken }.groupBy { it.length() }.values.filter { it.size > 1 }.forEach { same ->
        same.groupBy { hash(it, 64 * 1024) }.values.filter { it.size > 1 }.forEach { near ->
            if (stop()) return out
            near.groupBy { hash(it, Long.MAX_VALUE) }.filterKeys { it != null }.values.filter { it.size > 1 }.forEach { g -> g.sortedWith(compareBy({ it.lastModified() }, { it.path.length }, { it.path })).drop(1).forEach { add(it, Junk.DUPLICATE) } }
        }
    }
    val downloads = File(base, "Download")
    for (f in files) if (f.length() > 100_000_000) add(f, Junk.LARGE) else if (f.startsWith(downloads) && now - f.lastModified() > 182 * DAY) add(f, Junk.OLD)
    return out.sortedByDescending { it.size }
}
const val DAY = 86_400_000L
const val TRASH = ".wrap-trash"

private fun hash(f: File, limit: Long): String? = runCatching {
    val d = MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 16); var left = limit
    f.inputStream().use { i: InputStream -> while (left > 0) { val n = i.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n < 0) break; d.update(b, 0, n); left -= n } }
    d.digest().joinToString("") { "%02x".format(it) }
}.getOrNull()

/** Moves things aside instead of deleting. `<trash>/<time>/<original path>` is enough to put them back. */
class Trash(private val root: File) {
    private val dir = File(root, TRASH)
    data class Item(val file: File, val original: File, val at: Long)
    fun put(f: File, now: Long) {
        val rel = f.canonicalFile.relativeToOrNull(root.canonicalFile)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") && !it.startsWith(TRASH) } ?: throw java.io.IOException("${f.name} is outside phone storage")
        val to = File(dir, "$now/$rel"); to.parentFile!!.mkdirs(); File(dir, ".nomedia").createNewFile()
        if (to.exists() || !f.renameTo(to)) throw java.io.IOException("Could not move ${f.name}")
    }
    fun list(): List<Item> = dir.listFiles().orEmpty().mapNotNull { t -> t.name.toLongOrNull()?.let { t to it } }.flatMap { (t, at) ->
        t.walkTopDown().filter { it != t && (it.isFile || it.listFiles()?.isEmpty() == true) }.map { Item(it, File(root, it.relativeTo(t).path), at) }.toList() }.sortedByDescending { it.at }
    fun restore(i: Item): File {
        var to = i.original; var n = 1
        while (to.exists()) to = File(i.original.parentFile, "${i.original.nameWithoutExtension} (${n++})" + i.original.extension.let { if (it.isEmpty()) "" else ".$it" })
        to.parentFile!!.mkdirs(); if (!i.file.renameTo(to)) throw java.io.IOException("Could not restore ${to.name}"); return to
    }
    fun erase(items: List<Item>) { items.forEach { it.file.delete() }; dir.listFiles().orEmpty().filter { it.isDirectory }.forEach { t -> t.walkBottomUp().filter { it.isDirectory }.forEach { it.delete() } } }
}
