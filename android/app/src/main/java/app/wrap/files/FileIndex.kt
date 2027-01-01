package app.wrap.files

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

enum class Kind(val label: String) { PHOTO("Photos"), VIDEO("Videos"), SOUND("Audio"), DOC("Documents"), APP("App installers"), ZIP("Archives"), OTHER("Other files"), FOLDER("Folders") }
enum class Age(val label: String, val days: Int) { ANY("Any date", 0), DAY1("Last 24 hours", 1), WEEK("Last 7 days", 7), MONTH("Last 30 days", 30), YEAR("Last year", 365) }
enum class Least(val label: String, val bytes: Long) { ANY("Any size", 0), M1("Over 1 MB", 1_000_000), M10("Over 10 MB", 10_000_000), M100("Over 100 MB", 100_000_000), G1("Over 1 GB", 1_000_000_000) }
enum class Order(val label: String, val sql: String) {
    NAME("Name A to Z", "name COLLATE NOCASE"), NAME_Z("Name Z to A", "name COLLATE NOCASE DESC"), NEW("Newest first", "MAX(time,added) DESC"), OLD("Oldest first", "MAX(time,added)"),
    LARGE("Largest first", "size DESC"), SMALL("Smallest first", "kind='FOLDER',size"), MADE_NEW("Created, newest first", "time DESC"), MADE_OLD("Created, oldest first", "time");
    /** Android does not keep when a file was created, so only the laptop's files can be sorted by it. */
    companion object { val PHONE = entries - setOf(MADE_NEW, MADE_OLD) }
    /** Folders always come first. Equal ones go by name. */
    fun <T> sort(all: List<T>, dir: (T) -> Boolean, name: (T) -> String, time: (T) -> Long, size: (T) -> Long, made: (T) -> Long = time): List<T> {
        val az = compareBy<T> { name(it).lowercase() }
        val by = when (this) { NAME -> az; NAME_Z -> az.reversed(); NEW -> compareByDescending(time); OLD -> compareBy(time); LARGE -> compareByDescending(size); SMALL -> compareBy(size); MADE_NEW -> compareByDescending(made); MADE_OLD -> compareBy(made) }
        return all.sortedWith(compareBy<T> { !dir(it) }.then(by).then(az))
    }
}
data class Find(val text: String = "", val kind: Kind? = null, val age: Age = Age.ANY, val least: Least = Least.ANY) { val on get() = text.isNotBlank() || kind != null || age != Age.ANY || least != Least.ANY }

private val DOCS = setOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md", "csv", "xls", "xlsx", "ods", "ppt", "pptx", "odp", "epub")
fun kindOf(name: String): Kind = when (name.substringAfterLast('.', "").lowercase()) {
    in PHOTOS, "gif" -> Kind.PHOTO; in VIDEOS -> Kind.VIDEO; in SOUNDS -> Kind.SOUND; in DOCS -> Kind.DOC
    "apk", "apks", "apkm", "xapk" -> Kind.APP; "zip", "rar", "7z", "tar", "gz" -> Kind.ZIP; else -> Kind.OTHER
}

/** The SQL condition for one search inside `dir`. Every word must be somewhere in the name. */
fun where(dir: String, f: Find, hidden: Boolean, now: Long): Pair<String, List<String>> {
    val w = mutableListOf("path>?", "path<?"); val a = mutableListOf("$dir/", "${dir}0") // '0' follows '/', so this is everything below dir
    f.text.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { t -> w += "name LIKE ? ESCAPE '\\'"; a += "%" + t.replace(Regex("[\\\\%_]")) { "\\" + it.value } + "%" }
    f.kind?.let { w += "kind=?"; a += it.name }
    if (f.least != Least.ANY) w += "size>=${f.least.bytes}"
    if (f.age != Age.ANY) w += "MAX(time,added)>=${now - f.age.days * DAY}"
    if (!hidden) w += "hidden=0"
    return w.joinToString(" AND ") to a
}

/** Every file and folder once. Leaves out other apps' private folders, our trash and unfinished transfers. */
fun walk(root: File, each: (path: String, name: String, dir: Boolean, size: Long, time: Long, hidden: Boolean) -> Unit) {
    val base = root.toPath(); val skip = setOf("Android/data", "Android/obb", TRASH, "Download/Wrap/.wrap-part").map { base.resolve(it) }.toSet()
    fun give(p: Path, a: BasicFileAttributes) = each(p.toString(), p.fileName.toString(), a.isDirectory, if (a.isDirectory) 0 else a.size(), a.lastModifiedTime().toMillis(), base.relativize(p).any { it.toString().startsWith(".") })
    Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(d: Path, a: BasicFileAttributes): FileVisitResult { if (d in skip) return FileVisitResult.SKIP_SUBTREE; if (d != base) give(d, a); return FileVisitResult.CONTINUE }
        override fun visitFile(f: Path, a: BasicFileAttributes): FileVisitResult { if (a.isRegularFile) give(f, a); return FileVisitResult.CONTINUE }
        override fun visitFileFailed(f: Path, e: IOException) = FileVisitResult.CONTINUE
        override fun postVisitDirectory(d: Path, e: IOException?) = FileVisitResult.CONTINUE
    })
}

class Hit(val file: File, val dir: Boolean, val size: Long, val time: Long)
class Hits(val rows: List<Hit>, val count: Int, val bytes: Long)

/**
 * A saved list of every file, so searching the whole phone does not read the whole phone.
 * Android's own list is not used because it leaves out folders such as WhatsApp's media.
 */
class FileIndex private constructor(c: Context) : SQLiteOpenHelper(c, "files.db", null, 1) {
    private val root = Environment.getExternalStorageDirectory(); private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO); private val one = Mutex()
    val busy = MutableStateFlow(false)
    /** When the last full look finished. */
    val at = MutableStateFlow(0L)
    init { setWriteAheadLoggingEnabled(true) } // searching keeps working while it updates

    override fun onCreate(db: SQLiteDatabase) = db.execSQL("CREATE TABLE f(path TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, size INTEGER NOT NULL, time INTEGER NOT NULL, added INTEGER NOT NULL, hidden INTEGER NOT NULL, gen INTEGER NOT NULL) WITHOUT ROWID")
    override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) { db.execSQL("DROP TABLE f"); onCreate(db) }

    fun refresh(force: Boolean = false) { scope.launch { one.withLock {
        // Reading every file costs several seconds of processor time, so it is not repeated each time Files or Wrap is opened.
        if (at.value == 0L) at.value = runCatching { readableDatabase.compileStatement("SELECT IFNULL((SELECT gen FROM f LIMIT 1),0)").simpleQueryForLong() }.getOrDefault(0)
        if (!force && System.currentTimeMillis() - at.value < 15 * 60_000) return@launch
        busy.value = true
        try { runCatching { update() }.onSuccess { at.value = System.currentTimeMillis() } } finally { busy.value = false }
    } } }

    private fun update() {
        if (root.listFiles() == null) throw IOException("storage is not available") // keep what is known
        val db = writableDatabase; val gen = System.currentTimeMillis()
        // Files copied from elsewhere keep their old date, so the index also notes when it first saw them. The first run cannot know.
        val added = if (db.compileStatement("SELECT COUNT(*) FROM f").simpleQueryForLong() == 0L) 0 else gen
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement("INSERT INTO f VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(path) DO UPDATE SET kind=excluded.kind,size=excluded.size,time=excluded.time,gen=excluded.gen").use { s ->
                walk(root) { path, name, dir, size, time, hidden ->
                    s.bindString(1, path); s.bindString(2, name); s.bindString(3, (if (dir) Kind.FOLDER else kindOf(name)).name); s.bindLong(4, size); s.bindLong(5, time); s.bindLong(6, added); s.bindLong(7, if (hidden) 1 else 0); s.bindLong(8, gen); s.execute()
                }
            }
            db.execSQL("DELETE FROM f WHERE gen<>$gen")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun find(dir: File, f: Find, order: Order, hidden: Boolean): Hits {
        val (w, a) = where(dir.path, f, hidden, System.currentTimeMillis()); val args = a.toTypedArray()
        val (n, sum) = readableDatabase.rawQuery("SELECT COUNT(*), IFNULL(SUM(size),0) FROM f WHERE $w", args).use { it.moveToFirst(); it.getInt(0) to it.getLong(1) }
        val rows = readableDatabase.rawQuery("SELECT path, kind, size, time FROM f WHERE $w ORDER BY ${order.sql} LIMIT $SHOWN", args).use { q -> buildList { while (q.moveToNext()) add(Hit(File(q.getString(0)), q.getString(1) == Kind.FOLDER.name, q.getLong(2), q.getLong(3))) } }
        return Hits(rows.filter { it.file.exists() }, n, sum)
    }
    /** Number of items and their size, for each kind. */
    fun totals(): Map<Kind, Pair<Int, Long>> = readableDatabase.rawQuery("SELECT kind, COUNT(*), SUM(size) FROM f GROUP BY kind", null).use { q -> buildMap { while (q.moveToNext()) put(Kind.valueOf(q.getString(0)), q.getInt(1) to q.getLong(2)) } }

    companion object {
        const val SHOWN = 1000
        @Volatile private var made: FileIndex? = null
        fun of(c: Context) = made ?: synchronized(this) { made ?: FileIndex(c.applicationContext).also { made = it } }
    }
}
