package app.flash.core

import java.io.IOException
import java.math.BigInteger
import java.security.*
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** See protocol/README.md. Checked against protocol/vectors.json. */
object Crypto {
    private val rng = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }
    fun hash(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach { update(it) }; doFinal() }
    fun hkdf(key: ByteArray, salt: ByteArray, info: String): ByteArray = hmac(hmac(salt, key), info.toByteArray(), byteArrayOf(1))
    fun same(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1"), rng); generateKeyPair() }

    private fun fixed(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return ByteArray(32).also { val n = minOf(32, b.size); b.copyInto(it, 32 - n, b.size - n) }
    }
    fun encode(k: PublicKey): ByteArray = (k as ECPublicKey).w.let { byteArrayOf(4) + fixed(it.affineX) + fixed(it.affineY) }

    val curve: ECParameterSpec by lazy { (newKeys().public as ECPublicKey).params }
    fun decode(b: ByteArray): PublicKey {
        if (b.size != 65 || b[0] != 4.toByte()) throw IOException("bad key")
        val x = BigInteger(1, b.copyOfRange(1, 33)); val y = BigInteger(1, b.copyOfRange(33, 65))
        val p = (curve.curve.field as ECFieldFp).p
        // Reject points that are not on the curve.
        if (x >= p || y >= p || y.modPow(BigInteger.TWO, p) != (x.pow(3) + curve.curve.a * x + curve.curve.b).mod(p)) throw IOException("bad key")
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve))
    }
    fun agree(own: PrivateKey, other: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run { init(own); doPhase(other, true); generateSecret() }

    fun commit(pk: ByteArray, nonce: ByteArray) = hash(pk, nonce)
    fun code(pkP: ByteArray, pkM: ByteArray, nP: ByteArray, nM: ByteArray): String {
        val h = hash("flash code".toByteArray(), pkP, pkM, nP, nM)
        val v = ((h[0].toInt() and 0x7f) shl 24) or ((h[1].toInt() and 0xff) shl 16) or ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
        return (v % 1_000_000).toString().padStart(6, '0')
    }
    fun pairSecret(shared: ByteArray, nP: ByteArray, nM: ByteArray) = hkdf(shared, nP + nM, "flash pair v1")
    fun pairId(secret: ByteArray) = hex(hash("flash id".toByteArray(), secret).copyOf(8))
}

/** Keys for one connection. */
class Session(val secret: ByteArray, val nP: ByteArray, val nM: ByteArray) {
    fun proof(side: String) = Crypto.hmac(secret, side.toByteArray(), nP, nM)
    fun key(info: String) = Crypto.hkdf(secret, nP + nM, info)
}

/** AES-256-GCM with a counter that only moves forward. */
class Sealer(key: ByteArray) {
    private val k = SecretKeySpec(key, "AES")
    private val c = Cipher.getInstance("AES/GCM/NoPadding")
    private val iv = ByteArray(12)
    var counter = 0L; private set
    private fun ready(mode: Int) {
        for (i in 0..7) iv[4 + i] = (counter ushr (56 - 8 * i)).toByte()
        c.init(mode, k, GCMParameterSpec(128, iv)); counter++
    }
    fun seal(b: ByteArray, off: Int = 0, len: Int = b.size): ByteArray { ready(Cipher.ENCRYPT_MODE); return c.doFinal(b, off, len) }
    fun open(b: ByteArray, off: Int = 0, len: Int = b.size): ByteArray {
        ready(Cipher.DECRYPT_MODE)
        return try { c.doFinal(b, off, len) } catch (e: GeneralSecurityException) { throw IOException("message could not be verified") }
    }
}
