package app.flash.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.Normalizer

/** Splits and joins Bluetooth messages. */
object Chunks {
    fun split(m: ByteArray, max: Int): List<ByteArray> {
        val n = max - 1
        if (m.isEmpty()) return listOf(byteArrayOf(1))
        return (m.indices step n).map { s -> val e = minOf(s + n, m.size); byteArrayOf(if (e == m.size) 1 else 0) + m.copyOfRange(s, e) }
    }
}
class Joiner {
    private val b = ByteArrayOutputStream()
    fun add(c: ByteArray): ByteArray? {
        if (c.isEmpty()) return null
        if (b.size() + c.size > 65_536) { b.reset(); throw IOException("message too long") }
        b.write(c, 1, c.size - 1)
        return if (c[0].toInt() == 1) b.toByteArray().also { b.reset() } else null
    }
}

/** JSON messages over Bluetooth, plain until [secure] is called. */
class Envelope {
    private var out: Sealer? = null
    private var inn: Sealer? = null
    val isSecure get() = out != null
    fun secure(outKey: ByteArray, inKey: ByteArray) { out = Sealer(outKey); inn = Sealer(inKey) }
    fun reset() { out = null; inn = null }
    fun wrap(j: JSONObject): ByteArray {
        val p = j.toString().toByteArray()
        val s = out ?: return byteArrayOf('P'.code.toByte()) + p
        val n = s.counter
        return byteArrayOf('E'.code.toByte()) + ByteArray(8) { (n ushr (56 - 8 * it)).toByte() } + s.seal(p)
    }
    fun open(m: ByteArray): JSONObject {
        val s = inn
        if (m.isEmpty()) throw IOException("empty message")
        if (s == null) { if (m[0] != 'P'.code.toByte()) throw IOException("unexpected secure message"); return JSONObject(String(m, 1, m.size - 1)) }
        if (m[0] != 'E'.code.toByte() || m.size < 25) throw IOException("unexpected plain message")
        var n = 0L; for (i in 1..8) n = (n shl 8) or (m[i].toLong() and 0xff)
        if (n != s.counter) throw IOException("message out of order")
        return JSONObject(String(s.open(m, 9, m.size - 9)))
    }
}

/** File names from the other side are never trusted. */
object Names {
    private const val BAD = "\\:*?\"<>|"
    private fun size(s: String) = s.toByteArray().size
    private fun part(raw: String): String {
        var c = Normalizer.normalize(raw, Normalizer.Form.NFC)
            .map { if (it in BAD || it.code < 32 || it.code in 127..159) '_' else it }.joinToString("").trimEnd(' ', '.')
        if (c.startsWith(".")) c = "_$c"
        if (size(c) > 200) {
            val dot = c.lastIndexOf('.')
            val ext = if (dot > 0 && size(c.substring(dot)) <= 20) c.substring(dot) else ""
            var stem = c.removeSuffix(ext)
            while (size(stem + ext) > 200) stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
            c = stem + ext
        }
        return c
    }
    fun clean(p: String): String =
        p.split('/').filter { it !in listOf("", ".", "..") }.map(::part).filter { it.isNotEmpty() }.joinToString("/").ifEmpty { "file" }
    fun unique(n: String, taken: (String) -> Boolean): String {
        if (!taken(n)) return n
        val d = n.lastIndexOf('.'); val stem = if (d > 0) n.substring(0, d) else n; val ext = if (d > 0) n.substring(d) else ""
        var i = 2; while (taken("$stem ($i)$ext")) i++
        return "$stem ($i)$ext"
    }
}
