package app.flash.core

import org.json.JSONObject
import java.io.*

const val CHUNK = 256 * 1024

/** Encrypted records over a socket. */
class Records(input: InputStream, output: OutputStream, outKey: ByteArray, inKey: ByteArray) {
    private val inp = DataInputStream(BufferedInputStream(input, CHUNK + 64))
    private val out = output
    private val s = Sealer(outKey); private val o = Sealer(inKey)
    private var plain = ByteArray(CHUNK + 1)
    private var box = ByteArray(CHUNK + 64)

    private fun put(type: Char, fill: (ByteArray) -> Int) {
        plain[0] = type.code.toByte()
        val n = fill(plain) + 1
        val c = s.seal(plain, 0, n)
        val head = byteArrayOf((c.size ushr 24).toByte(), (c.size ushr 16).toByte(), (c.size ushr 8).toByte(), c.size.toByte())
        out.write(head + c)
    }
    fun json(j: JSONObject) { val b = j.toString().toByteArray(); if (b.size > CHUNK) throw IOException("record too long"); put('J') { b.copyInto(it, 1); b.size }; out.flush() }
    fun data(b: ByteArray, len: Int) = put('D') { b.copyInto(it, 1, 0, len); len }
    fun flush() = out.flush()

    /** The first byte is the type. */
    fun next(): ByteArray {
        val n = inp.readInt()
        if (n < 17 || n > CHUNK + 17) throw IOException("bad record")
        if (box.size < n) box = ByteArray(n)
        inp.readFully(box, 0, n)
        return o.open(box, 0, n)
    }
    fun nextJson(): JSONObject {
        val r = next()
        if (r[0] != 'J'.code.toByte()) throw IOException("expected a message")
        val j = JSONObject(String(r, 1, r.size - 1))
        if (j.optString("t") == "cancel") throw Cancelled()
        return j
    }
}
class Cancelled : IOException("cancelled")
/** The file itself is the problem, not the connection. */
class BadFile(why: String) : IOException(why)
/** This route works, but another one is likely to be much quicker. */
class Slow(val rate: Long) : IOException("slow route")

/** Speed over the last three seconds, in bytes a second. Zero until there is enough to go on. */
class Speed {
    private val seen = ArrayDeque<Pair<Long, Long>>()
    fun at(ms: Long, n: Long): Long {
        seen.addLast(ms to n)
        while (seen.size > 2 && ms - seen.first().first > 3000) seen.removeFirst()
        val t = ms - seen.first().first
        return if (t < 500) 0 else (n - seen.first().second) * 1000 / t
    }
    companion object {
        /** Changing route costs around ten seconds, so it has to save clearly more than that. */
        fun worthMoving(rate: Long, left: Long) = rate < 12_000_000 && left / maxOf(rate, 1) > 25
    }
}

/** One file to send. [open] starts at the given offset. */
class Outgoing(val path: String, val size: Long, val modified: Long, val mime: String, val open: (Long) -> InputStream)

/** Where received files go. */
interface Inbox {
    /** Returns how many files are already complete, and how much of the next one. */
    fun begin(id: String, print: String, count: Int, bytes: Long): Pair<Int, Long>
    fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long): OutputStream
    fun finish(index: Int)
    fun end()
}

object Transfer {
    fun print(files: List<Outgoing>): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        files.forEach { d.update("${it.path}\n${it.size}\n${it.modified}\n".toByteArray()) }
        return Crypto.hex(d.digest().copyOf(16))
    }

    fun send(r: Records, id: String, files: List<Outgoing>, stop: () -> Boolean = { false }, chunk: Int = CHUNK, progress: (Long, Int) -> Unit) {
        r.json(JSONObject().put("t", "begin").put("x", id).put("n", files.size).put("bytes", files.sumOf { it.size }).put("fp", print(files)))
        val from = r.nextJson()
        val first = from.getInt("i"); var off = from.getLong("off")
        if (first !in 0..files.size || off < 0 || (first < files.size && off > files[first].size)) throw IOException("bad resume point")
        var sent = files.take(first).sumOf { it.size } + off
        progress(sent, first)
        val buf = ByteArray(chunk)
        for (i in first until files.size) {
            val f = files[i]
            r.json(JSONObject().put("t", "f").put("i", i).put("p", f.path).put("s", f.size).put("m", f.modified).put("k", f.mime).put("a", sent))
            var left = f.size - off
            if (left > 0) f.open(off).use { s ->
                while (left > 0) {
                    if (stop()) { r.json(JSONObject().put("t", "cancel")); throw Cancelled() }
                    // Fill the chunk: content providers often return small reads.
                    var n = 0; val want = minOf(left, buf.size.toLong()).toInt()
                    while (n < want) { val g = s.read(buf, n, want - n); if (g < 0) break; n += g }
                    if (n < want) throw BadFile("${f.path.substringAfterLast('/')} changed while sending")
                    r.data(buf, n); left -= n; sent += n; progress(sent, i)
                }
            }
            off = 0
        }
        r.json(JSONObject().put("t", "end"))
        if (r.nextJson().optString("t") != "ok") throw IOException("not confirmed")
    }

    fun receive(r: Records, box: Inbox, stop: () -> Boolean = { false }, progress: (Long, Int) -> Unit) {
        val b = r.nextJson()
        if (b.optString("t") != "begin") throw IOException("unexpected message")
        val count = b.getInt("n"); val bytes = b.getLong("bytes")
        if (count < 0 || bytes < 0) throw IOException("bad list")
        val (first, partial) = box.begin(b.getString("x"), b.getString("fp"), count, bytes)
        r.json(JSONObject().put("t", "from").put("i", first).put("off", partial))
        var off = partial; var at = first
        while (true) {
            val f = r.nextJson()
            when (f.optString("t")) {
                "end" -> { if (at != count) throw IOException("files missing"); box.end(); r.json(JSONObject().put("t", "ok")); return }
                "f" -> {
                    val size = f.getLong("s")
                    if (f.getInt("i") != at || at >= count || size < off) throw IOException("files out of order")
                    var got = f.optLong("a"); progress(got, at)
                    box.open(at, Names.clean(f.getString("p")), size, f.optLong("m"), f.optString("k"), off).use { o ->
                        var left = size - off
                        while (left > 0) {
                            if (stop()) { runCatching { r.json(JSONObject().put("t", "cancel")) }; throw Cancelled() }
                            val d = r.next()
                            if (d[0] == 'J'.code.toByte()) throw if (String(d, 1, d.size - 1).contains("\"cancel\"")) Cancelled() else IOException("unexpected message")
                            val n = d.size - 1
                            if (n > left) throw IOException("too much data")
                            o.write(d, 1, n); left -= n
                            got += n; progress(got, at)
                        }
                    }
                    box.finish(at); at++; off = 0
                }
                else -> throw IOException("unexpected message")
            }
        }
    }
}
