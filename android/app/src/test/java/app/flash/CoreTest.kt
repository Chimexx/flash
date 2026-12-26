package app.flash

import app.flash.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.spec.ECPrivateKeySpec
import java.util.Random
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

class CoreTest {
    private val v = JSONObject(File(System.getProperty("vectors") ?: "../../protocol/vectors.json").readText())
    private fun h(k: String) = Crypto.unhex(v.getString(k))
    private fun priv(k: String) = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(v.getString(k), 16), Crypto.curve))
    private fun fails(what: String, f: () -> Unit) { try { f() } catch (e: IOException) { return }; fail("should have failed: $what") }

    @Test fun pairingMatchesReference() {
        val a = Crypto.agree(priv("privP"), Crypto.decode(h("pubM"))); val b = Crypto.agree(priv("privM"), Crypto.decode(h("pubP")))
        assertArrayEquals(a, b)
        val s = Crypto.pairSecret(a, h("nP"), h("nM"))
        assertArrayEquals(h("secret"), s)
        assertEquals(v.getString("code"), Crypto.code(h("pubP"), h("pubM"), h("nP"), h("nM")))
        assertArrayEquals(h("commit"), Crypto.commit(h("pubP"), h("nP")))
        assertEquals(v.getString("id"), Crypto.pairId(s))
        assertArrayEquals(h("okPhone"), Crypto.hmac(s, "phone ok".toByteArray())); assertArrayEquals(h("okMac"), Crypto.hmac(s, "mac ok".toByteArray()))
        val k = Session(s, h("sP"), h("sM"))
        assertArrayEquals(h("authMac"), k.proof("mac")); assertArrayEquals(h("authPhone"), k.proof("phone"))
        v.getJSONObject("keys").let { o -> o.keys().forEach { assertEquals(it, o.getString(it), Crypto.hex(k.key(it))) } }
        repeat(20) { val p = Crypto.newKeys().public; assertEquals(p, Crypto.decode(Crypto.encode(p))) }
    }

    @Test fun badKeysAreRefused() {
        val k = h("pubP"); k[40] = (k[40] + 1).toByte()
        fails("off curve") { Crypto.decode(k) }; fails("short") { Crypto.decode(ByteArray(10)) }; fails("zero") { Crypto.decode(byteArrayOf(4) + ByteArray(64)) }
    }

    @Test fun sealingMatchesReferenceAndRefusesTampering() {
        val key = Crypto.unhex(v.getJSONObject("keys").getString("ble p2m"))
        val s = Sealer(key); val o = Sealer(key)
        for (i in 0..2) {
            val c = s.seal(v.getJSONArray("sealedPlain").getString(i).toByteArray())
            assertEquals(v.getJSONArray("sealed").getString(i), Crypto.hex(c)); assertEquals(v.getJSONArray("sealedPlain").getString(i), String(o.open(c)))
        }
        val c = s.seal("x".toByteArray()); c[0] = (c[0] + 1).toByte(); fails("tampered") { o.open(c) }
    }

    @Test fun namesAreSafe() {
        for (x in v.getJSONArray("paths")) (x as JSONArray).let { assertEquals(it.getString(1), Names.clean(it.getString(0))) }
        for (x in v.getJSONArray("unique")) (x as JSONArray).let { val t = it.getJSONArray(1).toList(); assertEquals(it.getString(2), Names.unique(it.getString(0)) { n -> n in t }) }
    }

    @Test fun bluetoothMessages() {
        for (n in listOf(0, 1, 18, 19, 20, 38, 5000)) {
            val m = ByteArray(n) { it.toByte() }; val j = Joiner(); val c = Chunks.split(m, 20)
            c.dropLast(1).forEach { assertNull(j.add(it)) }; assertArrayEquals(m, j.add(c.last()))
        }
        val a = Envelope(); val b = Envelope(); val m = JSONObject().put("op", "hi é")
        assertEquals("hi é", b.open(a.wrap(m)).getString("op"))
        a.secure(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        val w = a.wrap(m); fails("secure before keys") { b.open(w) }
        b.secure(ByteArray(32) { 2 }, ByteArray(32) { 1 })
        assertEquals("hi é", b.open(w).getString("op")); fails("replay") { b.open(w) }
        fails("plain after keys") { b.open(Envelope().wrap(m)) }
        assertEquals("hi é", b.open(a.wrap(m)).getString("op"))
    }

    // ---- whole transfers over a real socket ----

    private class Mem(val keep: Boolean = false) : Inbox {
        val done = LinkedHashMap<String, ByteArray>(); var partial = ByteArrayOutputStream(); var name = ""; var count = 0; var print = ""; var ended = false; var resumedAt = 0L
        override fun begin(id: String, print: String, count: Int, bytes: Long): Pair<Int, Long> {
            if (print != this.print) { this.print = print; this.count = 0; done.clear(); partial.reset() }
            resumedAt = partial.size().toLong(); return this.count to resumedAt
        }
        override fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long): OutputStream {
            assertEquals(count, index); assertEquals(partial.size().toLong(), offset); name = path
            return object : FilterOutputStream(partial) { override fun close() {}; override fun write(b: ByteArray, o: Int, l: Int) { partial.write(b, o, l) } }
        }
        override fun finish(index: Int) { done[name] = partial.toByteArray(); partial.reset(); count++ }
        override fun end() { ended = true }
    }
    private fun files(vararg s: Pair<String, Int>, slow: Boolean = false) = s.map { (n, z) ->
        val b = ByteArray(z).also { Random(z.toLong()).nextBytes(it) }
        n to b to Outgoing(n, z.toLong(), 5, "x/y") { off -> object : ByteArrayInputStream(b, off.toInt(), z - off.toInt()) {
            override fun read(d: ByteArray, o: Int, l: Int) = super.read(d, o, if (slow) minOf(l, 777) else l) } }
    }
    private fun run(send: (Records, Socket) -> Unit, recv: (Records, Socket) -> Unit): Pair<Throwable?, Throwable?> {
        val k1 = ByteArray(32) { 3 }; val k2 = ByteArray(32) { 4 }
        ServerSocket(0).use { ss ->
            val r = CompletableFuture<Throwable?>()
            thread { ss.accept().use { s -> r.complete(runCatching { recv(Records(s.getInputStream(), s.getOutputStream(), k2, k1), s) }.exceptionOrNull()) } }
            val e = Socket("127.0.0.1", ss.localPort).use { s -> runCatching { send(Records(s.getInputStream(), s.getOutputStream(), k1, k2), s) }.exceptionOrNull() }
            return e to r.get()
        }
    }

    @Test fun manyFilesArriveIntact() {
        val f = files("a.bin" to 1_000_003, "empty" to 0, "Trip/b.jpg" to CHUNK, "c" to 1, "../evil" to 10, slow = true)
        val box = Mem(); var up = 0L; var down = 0L
        val (a, b) = run({ r, _ -> Transfer.send(r, "t", f.map { it.second }) { n, _ -> up = n } }, { r, _ -> Transfer.receive(r, box) { n, _ -> down = n } })
        assertNull(a); assertNull(b); assertTrue(box.ended)
        val total = f.sumOf { it.second.size }; assertEquals(total, up); assertEquals(total, down)
        f.forEach { assertArrayEquals(it.first.second, box.done[Names.clean(it.first.first)]) }
        assertEquals(setOf("a.bin", "empty", "Trip/b.jpg", "c", "evil"), box.done.keys)
    }

    @Test fun resumesAfterACut() {
        val f = files("one" to 900_000, "two" to 3_000_000, "three" to 50); val box = Mem()
        val (a, b) = run({ r, s -> Transfer.send(r, "t", f.map { it.second }) { n, _ -> if (n > 2_000_000) s.close() } }, { r, _ -> Transfer.receive(r, box) { _, _ -> } })
        assertNotNull(a); assertNotNull(b); assertEquals(1, box.count); assertTrue(box.partial.size() > 0)
        var first = -1L
        val (c, d) = run({ r, _ -> Transfer.send(r, "t", f.map { it.second }) { n, _ -> if (first < 0) first = n } }, { r, _ -> Transfer.receive(r, box) { _, _ -> } })
        assertNull(c); assertNull(d); assertTrue(box.resumedAt > 0); assertEquals(900_000 + box.resumedAt, first)
        f.forEach { assertArrayEquals(it.first.second, box.done[it.first.first]) }
    }

    @Test fun speedFollowsTheLink() {
        val s = Speed(); assertEquals(0L, s.at(0, 0)); assertEquals(0L, s.at(300, 9_000_000))
        var n = 9_000_000L; var r = 0L
        for (t in 400L..6000L step 100) { n += 80_000; r = s.at(t, n) }
        assertTrue(r in 780_000..820_000)
        assertTrue(Speed.worthMoving(r, 200_000_000)); assertTrue(!Speed.worthMoving(r, 5_000_000)); assertTrue(!Speed.worthMoving(30_000_000, 5_000_000_000))
    }
    /** Encryption and framing must never be what limits a transfer. */
    @Test fun codeIsFasterThanWifi() {
        val z = 200_000_000; val f = Outgoing("big", z.toLong(), 0, "") { object : InputStream() { override fun read() = 0; override fun read(b: ByteArray, o: Int, l: Int) = l } }
        val sink = object : Inbox { override fun begin(id: String, print: String, count: Int, bytes: Long) = 0 to 0L
            override fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long) = object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, o: Int, l: Int) {} }
            override fun finish(index: Int) {}; override fun end() {} }
        val t = System.nanoTime(); val (a, b) = run({ r, _ -> Transfer.send(r, "t", listOf(f)) { _, _ -> } }, { r, _ -> Transfer.receive(r, sink) { _, _ -> } })
        assertNull(a); assertNull(b); val mb = z / ((System.nanoTime() - t) / 1e3); println("CODE SPEED %.0f MB/s".format(mb)); assertTrue(mb > 40)
    }

    /** Cuts the connection at random places, over and over, until everything is across. */
    @Test fun survivesManyRandomCuts() {
        val rnd = Random(7); var cuts = 0
        repeat(25) { n ->
            val f = files("a$n.bin" to 1_500_000 + rnd.nextInt(900_000), "Trip/b" to rnd.nextInt(5), "Trip/c.jpg" to 700_000, "d" to CHUNK * 2); val box = Mem(); var tries = 0
            while (!box.ended) {
                val at = if (tries++ > 12) Long.MAX_VALUE else rnd.nextInt(1_200_000).toLong(); val far = rnd.nextBoolean(); var from = -1L
                val (a, b) = run({ r, s -> Transfer.send(r, "t", f.map { it.second }) { x, _ -> if (from < 0) from = x; if (!far && x - from > at) s.close() } }, { r, s -> var g = -1L; Transfer.receive(r, box) { x, _ -> if (g < 0) g = x; if (far && x - g > at) s.close() } })
                if (a != null || b != null) cuts++
                assertTrue(tries < 30)
            }
            f.forEach { assertArrayEquals(it.first.second, box.done[Names.clean(it.first.first)]) }
        }
        println("CUTS $cuts"); assertTrue(cuts > 50)
    }

    @Test fun nothingIsSentTwiceAfterItArrived() {
        val f = files("one" to 900_000); val box = object : Inbox by Mem() { override fun begin(id: String, print: String, count: Int, bytes: Long) = count to 0L; override fun open(index: Int, path: String, size: Long, modified: Long, mime: String, offset: Long) = throw IOException("sent again") }
        val (a, b) = run({ r, _ -> Transfer.send(r, "t", f.map { it.second }) { _, _ -> } }, { r, _ -> Transfer.receive(r, box) { _, _ -> } }); assertNull(a); assertNull(b)
    }

    @Test fun namesAreReadable() {
        assertEquals("Lockstar 7.0.00.14", Names.show("com.samsung.systemui.lockstar_7.0.00.14-700014000_minAPI35(arm64-v8a,armeabi-v7a)(nodpi)_apkmirror.com.apk"))
        assertEquals("Whatsapp", Names.show("com.whatsapp.apk"))
        assertEquals("Music 9.1", Names.show("com.spotify.music.android-v9.1.apk"))
        assertEquals("Flash.apk", Names.show("Flash.apk"))
        assertEquals("my.holiday.photo.jpg", Names.show("my.holiday.photo.jpg"))
        assertEquals("3 photos", Names.show("3 photos"))
        assertEquals("Quarterly report…version 3.pdf", Names.show("Quarterly report for the board, final version 3.pdf"))
        assertEquals("A long sentence that was share…", Names.show("A long sentence that was shared as plain text"))
    }

    @Test fun cancelReachesTheOtherSide() {
        val f = files("big" to 5_000_000); var n = 0L
        val (a, b) = run({ r, _ -> Transfer.send(r, "t", f.map { it.second }, { n > 1_000_000 }) { x, _ -> n = x } }, { r, _ -> Transfer.receive(r, Mem()) { _, _ -> } })
        assertTrue(a is Cancelled); assertTrue(b is Cancelled)
    }

    @Test fun wrongKeyAndChangedFileFail() {
        val (a, b) = run({ _, s -> val r = Records(s.getInputStream(), s.getOutputStream(), ByteArray(32), ByteArray(32)); s.soTimeout = 2000; Transfer.send(r, "t", emptyList()) { _, _ -> } }, { r, _ -> Transfer.receive(r, Mem()) { _, _ -> } })
        assertNotNull(a); assertNotNull(b)
        val short = Outgoing("s", 100, 0, "") { ByteArrayInputStream(ByteArray(10)) }
        val (c, d) = run({ r, _ -> Transfer.send(r, "t", listOf(short)) { _, _ -> } }, { r, _ -> Transfer.receive(r, Mem()) { _, _ -> } })
        assertNotNull(c); assertNotNull(d)
    }
}
