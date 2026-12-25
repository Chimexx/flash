package app.flash

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Mac(val id: String, val name: String, val secret: ByteArray, val since: Long)
data class Past(val title: String, val toMac: Boolean, val time: Long, val mime: String, val ext: String, val uri: String?, val link: Boolean = false, val dir: String? = null, val uris: List<String> = emptyList(), val text: String? = null)

/** Pairing, settings and history. The pairing secret is encrypted with a key that never leaves the phone's secure hardware. */
object Store {
    private lateinit var c: Context
    private val p by lazy { c.getSharedPreferences("flash", Context.MODE_PRIVATE) }
    val mac = MutableStateFlow<Mac?>(null)
    val past = MutableStateFlow<List<Past>>(emptyList())
    val theme = MutableStateFlow(0)
    val ask = MutableStateFlow(false)
    val always = MutableStateFlow(false)
    val lastWake = MutableStateFlow(0L)
    val lastSpeed = MutableStateFlow("")

    fun init(ctx: Context) {
        c = ctx.applicationContext
        theme.value = p.getInt("theme", 0); ask.value = p.getBoolean("ask", false); always.value = p.getBoolean("always", false); lastWake.value = p.getLong("wake", 0); lastSpeed.value = p.getString("speed", "") ?: ""
        sorting.value = Kinds.entries.filter { p.getBoolean("sort ${it.name}", !it.offAtFirst) }.toSet(); macBuild.value = p.getInt("macBuild", 0)
        mac.value = runCatching {
            val j = JSONObject(p.getString("mac", null)!!)
            Mac(j.getString("id"), j.getString("name"), crypt(Cipher.DECRYPT_MODE, b64(j.getString("secret"))), j.getLong("since"))
        }.getOrNull()
        past.value = runCatching { JSONArray(p.getString("past", "[]")).let { a -> List(a.length()) { i -> a.getJSONObject(i).run {
            Past(getString("t"), getBoolean("up"), getLong("at"), getString("k"), getString("x"), optString("u").ifEmpty { null }, optBoolean("l"), optString("d").ifEmpty { null }, optJSONArray("us")?.let { a -> List(a.length(), a::getString) } ?: emptyList(), optString("tx").ifEmpty { null }) } } } }.getOrDefault(emptyList())
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun b64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("flash", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("flash", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }
    private fun crypt(mode: Int, d: ByteArray): ByteArray {
        val x = Cipher.getInstance("AES/GCM/NoPadding")
        return if (mode == Cipher.ENCRYPT_MODE) { x.init(mode, key()); x.iv + x.doFinal(d) }
        else { x.init(mode, key(), GCMParameterSpec(128, d, 0, 12)); x.doFinal(d, 12, d.size - 12) }
    }

    fun pair(m: Mac) {
        p.edit().putString("mac", JSONObject().put("id", m.id).put("name", m.name).put("since", m.since).put("secret", b64(crypt(Cipher.ENCRYPT_MODE, m.secret))).toString()).commit()
        mac.value = m; Share.publish(c)
    }
    fun unpair() { p.edit().remove("mac").commit(); mac.value = null; Share.publish(c) }
    fun theme(v: Int) { theme.value = v; p.edit().putInt("theme", v).apply() }
    fun ask(v: Boolean) { ask.value = v; p.edit().putBoolean("ask", v).apply() }
    fun always(v: Boolean) { always.value = v; p.edit().putBoolean("always", v).apply() }
    fun speed(v: String) { lastSpeed.value = v; p.edit().putString("speed", v).apply() }
    fun woke() { lastWake.value = System.currentTimeMillis(); p.edit().putLong("wake", lastWake.value).apply() }
    val sorting = MutableStateFlow<Set<Kinds>>(emptySet())
    fun sorted(k: Kinds) = k in sorting.value
    fun sort(k: Kinds, on: Boolean) { sorting.value = if (on) sorting.value + k else sorting.value - k; p.edit().putBoolean("sort ${k.name}", on).apply() }
    /** The version on the Mac, as it said itself. */
    val macBuild = MutableStateFlow(0)
    fun macBuild(v: Int) { macBuild.value = v; p.edit().putInt("macBuild", v).apply() }
    /** What each shared Wi-Fi managed last time, in bytes a second. Slow ones are given another chance after six hours. */
    fun net(k: String): Long? = runCatching { JSONObject(p.getString("nets", "{}")!!).optJSONObject(k)?.takeIf { System.currentTimeMillis() - it.getLong("at") < (if (it.getLong("r") < 12_000_000) 6 else 14 * 24) * 3_600_000L }?.getLong("r") }.getOrNull()
    fun net(k: String, rate: Long) { runCatching {
        val j = JSONObject(p.getString("nets", "{}")!!).put(k, JSONObject().put("r", rate).put("at", System.currentTimeMillis()))
        while (j.length() > 20) j.remove(j.keys().asSequence().minBy { j.getJSONObject(it).getLong("at") })
        p.edit().putString("nets", j.toString()).apply() } }
    fun long(k: String) = p.getLong(k, 0); fun long(k: String, v: Long) { p.edit().putLong(k, v).apply() }
    fun partial(): JSONObject? = p.getString("partial", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun partial(j: JSONObject?) { p.edit().apply { if (j == null) remove("partial") else putString("partial", j.toString()) }.commit() }

    @Synchronized fun add(x: Past) {
        past.value = (listOf(x) + past.value).take(200)
        p.edit().putString("past", JSONArray(past.value.map { JSONObject().put("t", it.title).put("up", it.toMac).put("at", it.time).put("k", it.mime).put("x", it.ext).put("u", it.uri ?: "").put("l", it.link).put("d", it.dir ?: "").put("us", JSONArray(it.uris)).put("tx", it.text?.takeIf { t -> t.length <= 20_000 } ?: "") }).toString()).apply()
    }
    fun uri(s: String?): Uri? = s?.let(Uri::parse)
}
