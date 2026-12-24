import app.flash.core.*
import java.io.*
import java.net.Socket

/** The phone's side of protocol/interop.sh */
fun main(a: Array<String>) {
    fun file(n: String, z: Int): Pair<ByteArray, Outgoing> { val b = ByteArray(z).also { java.util.Random(z.toLong()).nextBytes(it) }; return b to Outgoing(n, z.toLong(), 1_700_000_000_000, "image/jpeg") { ByteArrayInputStream(b, it.toInt(), z - it.toInt()) } }
    Socket("127.0.0.1", a[0].toInt()).use { s ->
        s.soTimeout = 15000
        val r = Records(s.getInputStream(), s.getOutputStream(), ByteArray(32) { 3 }, ByteArray(32) { 4 })
        val out = listOf(file("a photo.jpg", 5_000_000), file("Album/é.png", 33), file("empty.txt", 0), file("Album/deep/x.bin", CHUNK * 2))
        Transfer.send(r, "a", out.map { it.second }) { _, _ -> }
        out.forEach { println("SENT ${it.second.path} ${it.first.size} ${Crypto.hex(Crypto.hash(it.first))}") }
        Transfer.receive(r, object : Inbox {
            val b = ByteArrayOutputStream(); var n = ""
            override fun begin(id: String, print: String, count: Int, bytes: Long) = 0 to 0L
            override fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long): OutputStream { n = path; b.reset(); return b }
            override fun finish(index: Int) = println("GOT $n ${b.size()} ${Crypto.hex(Crypto.hash(b.toByteArray()))}")
            override fun end() {}
        }) { _, _ -> }
    }
}
