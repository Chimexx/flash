package app.flash

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.flash.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.util.UUID

/** Something waiting to go to the Mac: files, or a piece of text. */
class Job(val files: List<Uri> = emptyList(), val text: String? = null, val test: Boolean = false) {
    val id: String = UUID.randomUUID().toString().take(8)
    @Volatile var ready: List<Outgoing>? = null
    var tries = 0
    val title: String get() = when {
        test -> "Test file"
        text != null -> if (isLink) "Link" else "Text"
        else -> ready?.let { r -> Items.title(r.map { it.path to it.mime }) } ?: if (files.size == 1) "1 file" else "${files.size} files"
    }
    val isLink get() = text != null && Regex("https?://\\S+").matches(text.trim())
    val bytes get() = ready?.sumOf { it.size } ?: 0L
}

object Items {
    /** A small picture of the first file, as text that fits in a Bluetooth message. */
    fun picture(c: Context, j: Job): String? = runCatching {
        val u = j.files.firstOrNull() ?: return null
        val b = c.contentResolver.loadThumbnail(u, android.util.Size(160, 160), null)
        val o = ByteArrayOutputStream(); b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, o)
        if (o.size() > 30_000) null else android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP)
    }.getOrNull()
    fun picture(s: String?): android.graphics.Bitmap? = runCatching { if (s.isNullOrEmpty() || s.length > 60_000) null else android.util.Base64.decode(s, android.util.Base64.DEFAULT).let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()

    fun title(f: List<Pair<String, String>>): String = when {
        f.size == 1 -> f[0].first.substringAfterLast('/')
        f.isNotEmpty() && f.all { it.second.startsWith("image/") } -> "${f.size} photos"
        f.isNotEmpty() && f.all { it.second.startsWith("video/") } -> "${f.size} videos"
        else -> "${f.size} files"
    }

    /** Reads names and sizes. Items without a reliable size are copied first, so the total is exact. */
    fun prepare(c: Context, job: Job): List<Outgoing> {
        job.ready?.let { return it }
        if (job.test) {
            val b = "Flash works. Your phone and Mac are paired.\n".toByteArray(); val now = System.currentTimeMillis()
            return listOf(Outgoing("Hello from your phone.txt", b.size.toLong(), now, "text/plain") { ByteArrayInputStream(b, it.toInt(), b.size - it.toInt()) }).also { job.ready = it }
        }
        val cr = c.contentResolver; val used = HashSet<String>()
        return job.files.map { u ->
            var name: String? = null; var size = -1L; var time = 0L
            runCatching { cr.query(u, null, null, null, null)?.use { q -> if (q.moveToFirst()) {
                q.getColumnIndex(OpenableColumns.DISPLAY_NAME).let { if (it >= 0) name = q.getString(it) }
                q.getColumnIndex(OpenableColumns.SIZE).let { if (it >= 0 && !q.isNull(it)) size = q.getLong(it) }
                q.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).let { if (it >= 0) time = q.getLong(it) }
                if (time == 0L) q.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED).let { if (it >= 0) time = q.getLong(it) * 1000 }
            } } }
            val mime = cr.getType(u) ?: "application/octet-stream"
            val exact = runCatching { cr.openAssetFileDescriptor(u, "r")?.use { it.length } }.getOrNull() ?: -1L
            var n = Names.clean((name ?: u.lastPathSegment ?: "file").substringAfterLast('/'))
            if ('.' !in n) android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n = "$n.$it" }
            n = Names.unique(n) { it in used }; used += n
            if (exact >= 0) Outgoing(n, exact, time, mime) { off -> open(c, u, off) }
            else {
                val f = File(File(c.cacheDir, "out/${job.id}").apply { mkdirs() }, used.size.toString())
                (cr.openInputStream(u) ?: throw BadFile("$n could not be opened")).use { i -> f.outputStream().use { i.copyTo(it, CHUNK) } }
                Outgoing(n, f.length(), time, mime) { off -> FileInputStream(f).apply { channel.position(off) } }
            }
        }.also { job.ready = it }
    }
    private fun open(c: Context, u: Uri, off: Long): InputStream {
        val s = c.contentResolver.openInputStream(u) ?: throw BadFile("The file could not be opened")
        var left = off
        while (left > 0) { val n = s.skip(left); if (n > 0) left -= n else { if (s.read() < 0) throw BadFile("The file changed"); left-- } }
        return s
    }
    fun forget(c: Context, job: Job) { File(c.cacheDir, "out/${job.id}").deleteRecursively() }
    fun ext(n: String) = n.substringAfterLast('.', "").uppercase().take(4).ifEmpty { "FILE" }
}

/** Which folder each type of file goes to. */
enum class Kinds(val title: String, val own: String, val offAtFirst: Boolean) {
    MEDIA("Photos and videos", "Gallery", false), MUSIC("Music", "Music", true), DOCS("Documents", "Documents", true);
    companion object {
        private val docs = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "rtf", "md", "pages", "numbers", "key", "epub", "odt", "ods", "odp")
        fun of(type: String, name: String) = when { type.startsWith("image/") || type.startsWith("video/") -> MEDIA; type.startsWith("audio/") -> MUSIC; name.substringAfterLast('.', "").lowercase() in docs -> DOCS; else -> null }
        fun place(type: String, name: String): Pair<Uri, String> {
            val k = of(type, name); if (k == null || !Store.sorted(k)) return MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/Flash"
            return when (k) { MEDIA -> if (type.startsWith("image/")) MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/Flash" else MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/Flash"
                MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/Flash"; DOCS -> MediaStore.Files.getContentUri("external") to "Documents/Flash" }
        }
    }
}

/** Where a file sits on the phone, and showing it there. */
object Folder {
    private val root: String get() = Environment.getExternalStorageDirectory().path
    /** The folder a shared or saved file is in, or null when the app it came from does not say. */
    fun of(c: Context, u: Uri?): String? = runCatching {
        if (u == null) return null
        if (u.authority == "com.android.externalstorage.documents") {
            val (vol, path) = DocumentsContract.getDocumentId(u).split(":", limit = 2)
            return (if (vol == "primary") root else "/storage/$vol") + "/" + path.substringBeforeLast('/', "")
        }
        if (DocumentsContract.isDocumentUri(c, u)) DocumentsContract.getDocumentId(u).let { if (it.startsWith("raw:")) return it.removePrefix("raw:").substringBeforeLast('/') }
        val m = if (u.authority == MediaStore.AUTHORITY) u else MediaStore.getMediaUri(c, u) ?: return null
        c.contentResolver.query(m, null, null, null, null)?.use { q ->
            if (!q.moveToFirst()) return null
            @Suppress("DEPRECATION") q.getColumnIndex(MediaStore.MediaColumns.DATA).takeIf { it >= 0 }?.let(q::getString)?.takeIf { it.startsWith("/storage/") }?.let { return it.substringBeforeLast('/') }
            q.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH).takeIf { it >= 0 }?.let(q::getString)?.let { "$root/${it.trimEnd('/')}" }
        }
    }.getOrNull()

    /** Samsung's My Files first, then the file browser that comes with Android. */
    fun show(c: Context, dir: String) {
        val id = if (dir.startsWith(root)) "primary:" + dir.removePrefix(root).trim('/') else dir.removePrefix("/storage/").let { it.substringBefore('/') + ":" + it.substringAfter('/', "") }
        val at = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", id)
        val tries = listOf(
            Intent("samsung.myfiles.intent.action.LAUNCH_MY_FILES").setPackage("com.sec.android.app.myfiles").putExtra("samsung.myfiles.intent.extra.START_PATH", dir),
            Intent(Intent.ACTION_VIEW).setPackage("com.google.android.documentsui").setDataAndType(at, DocumentsContract.Document.MIME_TYPE_DIR),
            Intent(Intent.ACTION_VIEW).setPackage("com.android.documentsui").setDataAndType(at, DocumentsContract.Document.MIME_TYPE_DIR),
            Intent(Intent.ACTION_VIEW).setDataAndType(at, DocumentsContract.Document.MIME_TYPE_DIR))
        if (tries.none { i -> runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess })
            android.widget.Toast.makeText(c, "It is in " + dir.removePrefix("$root/"), android.widget.Toast.LENGTH_LONG).show()
    }
}

/** Saves photos and videos to the Gallery album "Flash", and everything else to Downloads/Flash. Remembers its place for resume. */
class Saver(private val c: Context) : Inbox {
    private val cr = c.contentResolver
    private var st = JSONObject()
    private var current: Uri? = null
    val saved get() = st.getJSONArray("done").let { a -> List(a.length()) { a.getJSONObject(it) } }

    override fun begin(id: String, print: String, count: Int, bytes: Long): Pair<Int, Long> {
        // The last word got lost and the Mac asks again: everything is already here.
        if (id == finished) { st = JSONObject().put("done", JSONArray()); return count to 0L }
        val free = Environment.getExternalStorageDirectory().usableSpace
        val old = Store.partial()
        if (old != null && old.optString("x") == id && old.optString("fp") == print && System.currentTimeMillis() - old.optLong("at") < 86_400_000) {
            st = old
            val u = old.optString("uri"); val done = old.getJSONArray("done").length()
            if (u.isNotEmpty()) runCatching { cr.openFileDescriptor(Uri.parse(u), "r")!!.use { it.statSize } }.getOrNull()?.let { current = Uri.parse(u); return done to it }
            return done to 0L
        }
        old?.optString("uri")?.takeIf { it.isNotEmpty() }?.let { u -> runCatching { cr.delete(Uri.parse(u), null, null) } }
        if (bytes > free - 50_000_000) throw Trouble(Trouble.Kind.PHONE_FULL)
        st = JSONObject().put("x", id).put("fp", print).put("at", System.currentTimeMillis()).put("done", JSONArray()).put("uri", "")
        return 0 to 0L
    }

    override fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long): OutputStream {
        val name = path.substringAfterLast('/'); val dir = path.substringBeforeLast('/', "")
        val type = mime.ifEmpty { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream" }
        val u = current?.takeIf { offset > 0 } ?: run {
            current?.let { x -> runCatching { cr.delete(x, null, null) } }
            val (base, folder) = if (dir.isNotEmpty()) MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/Flash/$dir" else Kinds.place(type, name)
            fun row(b: Uri, f: String, t: String) = cr.insert(b, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, t)
                put(MediaStore.MediaColumns.RELATIVE_PATH, f); put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
            // Some image types are refused by the Gallery, so fall back to Downloads.
            runCatching { row(base, folder, type) }.getOrNull() ?: row(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download/Flash", "application/octet-stream") ?: throw Trouble(Trouble.Kind.PHONE_FULL)
        }
        current = u; st.put("uri", u.toString()).put("name", name).put("mime", type); Store.partial(st)
        val fd = cr.openFileDescriptor(u, "rw") ?: throw IOException("cannot save $name")
        return object : FilterOutputStream(FileOutputStream(fd.fileDescriptor).apply { channel.position(offset) }) {
            override fun write(b: ByteArray, o: Int, l: Int) { try { out.write(b, o, l) } catch (e: IOException) { if (e.message?.contains("ENOSPC") == true) throw Trouble(Trouble.Kind.PHONE_FULL); throw e } }
            override fun close() { runCatching { fd.fileDescriptor.sync() }; fd.close() }
        }
    }
    override fun finish(index: Int) {
        val u = current ?: return
        cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        st.getJSONArray("done").put(JSONObject().put("uri", u.toString()).put("name", st.getString("name")).put("mime", st.getString("mime")))
        st.put("uri", ""); current = null; Store.partial(st)
    }
    override fun end() { finished = st.optString("x", finished); Store.partial(null) }
    private companion object { @Volatile var finished = "" }
}
