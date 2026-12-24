package app.flash.proof

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private val tests = ArrayList<Button>()
    private lateinit var stopBtn: Button
    private val perms = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.setOnApplyWindowInsetsListener { v, w ->
            val s = w.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val p = (16 * d).toInt(); v.setPadding(p, s.top + p, p, s.bottom + p); w
        }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } }.also { col.addView(it) }
        status = TextView(this).apply { textSize = 16f }; col.addView(status)
        button("1. Allow permissions") { setup() }
        tests += button("2. Quick test (about 1 minute)") { run("quick") }
        tests += button("3. Full test (about 10 minutes)") { run("full") }
        tests += button("4. Same Wi-Fi test (optional)") { run("same") }
        stopBtn = button("Stop after this round") { TestService.stop = true }
        button("Share report") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Report.read(this)), "Share report"))
        }
        button("Clear report") { Report.clear(this) }
        logView = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(logView) }
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(col)
    }

    private fun run(mode: String) = startForegroundService(TestService.intent(this, mode)).let { }
    private fun missing() = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    private fun exempt() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife")
    private fun setup() {
        val m = missing()
        if (m.isNotEmpty()) requestPermissions(m.toTypedArray(), 1)
        else if (!exempt()) startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (missing().isEmpty() && !exempt()) setup()
        refresh(true)
    }

    override fun onResume() { super.onResume(); Report.onChange = { refresh(false) }; refresh(true) }
    override fun onPause() { Report.onChange = null; super.onPause() }

    private var wake = ""
    private fun refresh(arm: Boolean) {
        val ok = missing().isEmpty()
        if (ok && arm) wake = Wake.arm(this)
        val busy = TestService.busy.get()
        status.text = when {
            !ok -> "Tap step 1 first"
            !exempt() -> "Tap step 1 again to allow background use"
            busy -> "Testing. Keep both devices near each other"
            else -> "Ready. Wake-up: $wake"
        }
        tests.forEach { it.isEnabled = ok && !busy }
        stopBtn.visibility = if (busy) View.VISIBLE else View.GONE
        logView.text = Report.read(this)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
