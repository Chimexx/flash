package app.flash

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** Finds new versions on GitHub and installs them. Android itself refuses anything not signed with Flash's own key. */
object Update {
    private const val BASE = "https://github.com/Chimexx/flash/releases/download/latest/"
    enum class Step { NONE, CHECKING, CURRENT, READY, LOADING, INSTALLING, FAILED }
    data class State(val step: Step, val version: String = "", val size: Long = 0, val part: Int = 0, val why: String = "", val notes: String = "", val sha: String = "", val build: Int = 0)
    val state = MutableStateFlow(State(Step.NONE))

    private fun open(name: String) = (URL(BASE + name).openConnection() as HttpURLConnection).apply { connectTimeout = 10_000; readTimeout = 20_000; useCaches = false }

    /** Looks a few times a day at most, or right now when asked. */
    fun check(now: Boolean = false) {
        val s = state.value.step
        if (s in listOf(Step.CHECKING, Step.LOADING, Step.INSTALLING)) return
        if (!now && (s == Step.READY || System.currentTimeMillis() - Store.long("checked") < 6 * 3_600_000)) return
        state.value = State(Step.CHECKING)
        thread(name = "update") {
            state.value = try {
                val j = JSONObject(open("version.json").run { try { if (responseCode != 200) throw IOException("code $responseCode"); inputStream.use { it.readBytes() }.decodeToString() } finally { disconnect() } })
                Store.long("checked", System.currentTimeMillis())
                if (j.getInt("build") > BuildConfig.APP_BUILD) State(Step.READY, j.getString("version"), j.getLong("size"), notes = j.optString("notes"), sha = j.getString("sha256"), build = j.getInt("build")) else State(Step.CURRENT)
            } catch (e: Exception) { if (now) State(Step.FAILED, why = "Could not check. Your phone needs internet for this.") else State(Step.NONE) }
        }
    }

    fun start(c: Context) {
        val s = state.value; if (s.sha.isEmpty() || s.step !in listOf(Step.READY, Step.FAILED)) return
        if (FlashService.busy) { state.value = s.copy(step = Step.FAILED, why = "Wait for the transfer to finish, then try again."); return }
        if (!c.packageManager.canRequestPackageInstalls()) { runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; return }
        val app = c.applicationContext; state.value = s.copy(step = Step.LOADING, part = 0)
        thread(name = "update") {
            try {
                val f = File(app.cacheDir, "Flash.apk"); val d = MessageDigest.getInstance("SHA-256"); var n = 0L
                val h = open("Flash.apk")
                try {
                    if (h.responseCode != 200) throw IOException("code ${h.responseCode}")
                    h.inputStream.use { i -> f.outputStream().use { o -> val b = ByteArray(64 * 1024)
                        while (true) { val g = i.read(b); if (g < 0) break; o.write(b, 0, g); d.update(b, 0, g); n += g; if (n > s.size + 1_000_000) throw IOException("wrong size"); state.value = s.copy(step = Step.LOADING, part = (n * 100 / maxOf(s.size, 1)).toInt().coerceAtMost(100)) } } }
                } finally { h.disconnect() }
                if (d.digest().joinToString("") { "%02x".format(it) } != s.sha) throw IOException("The download was not complete. Try again in a minute.")
                state.value = s.copy(step = Step.INSTALLING); install(app, f)
            } catch (e: Exception) { android.util.Log.w("Flash", "update", e); state.value = s.copy(step = Step.FAILED, why = e.message?.takeIf { it.startsWith("The ") } ?: "The download stopped. Check your internet, then try again.") }
        }
    }
    @SuppressLint("RequestInstallPackagesPolicy")
    private fun install(c: Context, f: File) {
        val p = c.packageManager.packageInstaller
        val id = p.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName); setSize(f.length())
            // After the first update through Flash, Android lets the next ones install without asking.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED) })
        p.openSession(id).use { s ->
            s.openWrite("flash", 0, f.length()).use { o -> f.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            s.commit(PendingIntent.getBroadcast(c, 9, Intent(c, UpdateReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
    }
}
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val s = Update.state.value
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> { @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                runCatching { c.startActivity(ask!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Update.state.value = s.copy(step = Update.Step.FAILED, why = "Android blocked the install. Open Flash and try again.") } }
            PackageInstaller.STATUS_SUCCESS -> Update.state.value = Update.State(Update.Step.CURRENT)
            PackageInstaller.STATUS_FAILURE_ABORTED -> Update.state.value = s.copy(step = Update.Step.READY)
            else -> Update.state.value = s.copy(step = Update.Step.FAILED, why = "Android could not install it: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"}")
        }
    }
}
