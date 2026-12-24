package app.flash

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.flash.ui.*
import kotlinx.coroutines.delay

/** The glass panel that appears over the app you are sharing from. */
class SendActivity : ComponentActivity() {
    companion object { @Volatile var visible = false }
    private var fixing = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (b == null && !take(intent)) return
        glass()
        setContent {
            val live by Flash.live.collectAsStateWithLifecycle(); val theme by Store.theme.collectAsStateWithLifecycle()
            var last by remember { mutableStateOf(live) }
            LaunchedEffect(live) { if (live != null) last = live else finish(); if (live?.phase == Phase.DONE) { delay(2600); close() } }
            Look(theme) { last?.let { l -> PanelBody(l, Store.mac.value?.name ?: "your Mac", cancel = { Flash.cancel(this); finish() }, hide = ::finish, done = ::close, main = { fix(l.trouble) }, fix = { startActivity(Intent(this, MainActivity::class.java).setAction("fix")); finish() }) } }
        }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }

    /** Reads what was shared. Returns false when there is nothing to show. */
    private fun take(i: Intent): Boolean {
        if (Store.mac.value == null) { startActivity(Intent(this, MainActivity::class.java)); finish(); return false }
        val job = when (i.action) {
            Intent.ACTION_PROCESS_TEXT -> i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.let { Job(text = it.toString()) }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val u = LinkedHashSet<Uri>()
                @Suppress("DEPRECATION") if (i.action == Intent.ACTION_SEND) (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { u += it } else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { u += it }
                // Never let another app make Flash read its own private files.
                u.removeAll { it.scheme != "content" || it.authority?.contains(packageName) == true }
                val t = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (u.isNotEmpty()) Job(u.toList()) else if (!t.isNullOrBlank()) Job(text = t) else null
            }
            else -> { if (Flash.live.value == null) finish(); return Flash.live.value != null }
        }
        if (job == null) { finish(); return false }
        Share.used(this); Flash.send(this, job); return true
    }

    private fun glass() {
        val dark = when (Store.theme.value) { 1 -> false; 2 -> true; else -> resources.configuration.uiMode and 0x30 == 0x20 }
        val p = if (dark) Dark else Light; val d = resources.displayMetrics.density
        val blur = getSystemService(WindowManager::class.java).isCrossWindowBlurEnabled
        val g = GradientDrawable().apply { cornerRadius = 32 * d; setColor((if (blur) p.glass else p.card).toArgb()); setStroke(d.toInt(), p.line.toArgb()) }
        window.setBackgroundDrawable(g)
        if (blur) window.setBackgroundBlurRadius((34 * d).toInt())
        window.setLayout(minOf(resources.displayMetrics.widthPixels - (20 * d).toInt(), (480 * d).toInt()), WindowManager.LayoutParams.WRAP_CONTENT)
        window.attributes = window.attributes.apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = (14 * d).toInt() }
        setFinishOnTouchOutside(true)
    }

    private fun fix(k: Trouble.Kind?) {
        when (k) {
            Trouble.Kind.WIFI_OFF -> { fixing = true; startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
            Trouble.Kind.BLUETOOTH_OFF -> { fixing = true; runCatching { @Suppress("DEPRECATION") startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 1) } }
            Trouble.Kind.NOT_PAIRED -> { startActivity(Intent(this, MainActivity::class.java)); close() }
            else -> Flash.retry(this)
        }
    }
    private fun close() { if (Flash.live.value?.phase in listOf(Phase.DONE, Phase.FAILED)) Flash.live.value = null; finish() }

    override fun onResume() {
        super.onResume(); visible = true
        if (fixing) { fixing = false; val k = Flash.live.value?.trouble
            if (k == Trouble.Kind.WIFI_OFF && getSystemService(WifiManager::class.java).isWifiEnabled || k == Trouble.Kind.BLUETOOTH_OFF && getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled == true) Flash.retry(this) }
    }
    override fun onPause() { visible = false; super.onPause() }
    override fun finish() { super.finish(); if (Build.VERSION.SDK_INT < 34) @Suppress("DEPRECATION") overridePendingTransition(0, R.anim.panel_out) }
}
