package app.flash

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.flash.core.Cancelled
import app.flash.ui.*
import kotlinx.coroutines.delay
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    companion object { @Volatile var visible = false }
    private var step by mutableIntStateOf(0)
    private var settings by mutableStateOf(false)
    private var doctor by mutableStateOf(false)
    private var checks by mutableIntStateOf(0)
    private var macName by mutableStateOf<String?>(null)
    private var problem by mutableStateOf<String?>(null)
    private var note by mutableStateOf<String?>(null)
    private var code by mutableStateOf("")
    private var waiting by mutableStateOf(false)
    private var pairing: Pairing? = null
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { checks++ }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { u -> if (u.isNotEmpty()) { u.take(100).forEach { x -> runCatching { contentResolver.takePersistableUriPermission(x, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }; trim(); Flash.send(this, Job(u)); startActivity(Intent(this, SendActivity::class.java).setAction("show")) } }

    private val near get() = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private fun has(vararg p: String) = p.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    /** Keeps the right to read picked files only while they are in the history, for "send again". */
    private fun trim() = runCatching { val keep = Store.past.value.take(60).flatMap { it.uris }.toSet(); val held = contentResolver.persistedUriPermissions
        if (held.size > 300) held.sortedBy { it.persistedTime }.filter { it.uri.toString() !in keep }.take(held.size - 200).forEach { contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
    private fun tests(mac: String): List<Test> {
        val bt = getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true; val wifi = getSystemService(android.net.wifi.WifiManager::class.java)
        val hotspot = runCatching { wifi.javaClass.getMethod("isWifiApEnabled").invoke(wifi) as Boolean }.getOrNull()
        val cm = getSystemService(android.net.ConnectivityManager::class.java); val vpn = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        val gap = System.currentTimeMillis() - Flash.nearby.value
        return listOfNotNull(
            Test("Bluetooth", if (bt) "On" else "Off. Flash uses it to find your Mac.", bt, "Turn on") { runCatching { @Suppress("DEPRECATION") startActivityForResult(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE), 1) } },
            Test("Wi-Fi", if (wifi.isWifiEnabled) "On. It does not need to be connected." else "Off. Files travel over it, straight to your Mac.", wifi.isWifiEnabled, "Turn on") { startActivity(Intent(android.provider.Settings.Panel.ACTION_WIFI)) },
            hotspot?.let { h -> Test("Mobile hotspot", if (h) "On. Turn it off, because it blocks the direct link." else "Off, as it should be", !h, "Settings") { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) } },
            *perms().map { x -> Test(x.name, if (x.ok) "Allowed" else x.why, x.ok, "Allow", x.go) }.toTypedArray(),
            Test(mac, if (gap < 20_000) "In range right now" else if (!bt) "Bluetooth is off" else "Not seen yet. Check that the Mac is awake, close, and has the bolt in its menu bar.", gap < 20_000),
            if (vpn) Test("VPN", "A VPN is on. If transfers fail, turn it off and try again.", null) else null)
    }
    private fun exempt() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    @SuppressLint("BatteryLife")
    private fun perms() = listOf(
        Perm("Nearby devices", "Finds and connects to your Mac", has(*near)) { ask.launch(near) },
        Perm("Notifications", "Tells you when files arrive", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS)) { if (Build.VERSION.SDK_INT >= 33) ask.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) },
        Perm("Run in the background", "Receives while Flash is closed", exempt()) { runCatching { startActivity(Intent(ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } })

    override fun onCreate(b: Bundle?) {
        super.onCreate(b); enableEdgeToEdge()
        if (b == null) handle(intent)
        setContent {
            val theme by Store.theme.collectAsStateWithLifecycle(); val mac by Store.mac.collectAsStateWithLifecycle(); val live by Flash.live.collectAsStateWithLifecycle()
            val dark = when (theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
            LaunchedEffect(dark) { val s = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0); enableEdgeToEdge(s, s) }
            Look(theme) {
                val set = mac == null || step > 0
                BackHandler(settings || doctor || (set && step in 1..3)) { if (doctor) doctor = false else if (settings) settings = false else { stopPairing(); step-- } }
                AnimatedContent(if (set) step else if (doctor) 12 else if (settings) 11 else 10, transitionSpec = { val d = if (targetState > initialState) 1 else -1
                    (slideInHorizontally(tween(300)) { it / 6 * d } + fadeIn(tween(220))) togetherWith (slideOutHorizontally(tween(300)) { -it / 6 * d } + fadeOut(tween(160))) }, label = "screen") { at ->
                    when (at) {
                        0 -> Welcome { step = if (perms().all { it.ok }) 2.also { look() } else 1 }
                        1 -> { checks; Permissions(perms()) { step = 2; look() } }
                        2 -> PickMac(macName, problem, note, ::look, ::begin)
                        3 -> Digits(code, waiting, ::agree) { pairing?.let { p -> thread { p.reject() } }; step = 2; look() }
                        4 -> Paired(live, { Flash.retry(this@MainActivity) }) { if (live?.phase != Phase.MOVING) { if (live?.phase == Phase.FAILED) Flash.cancel(this@MainActivity); Flash.live.value = null }; step = 0 }
                        11 -> {
                            val a by Store.ask.collectAsStateWithLifecycle(); val w by Store.always.collectAsStateWithLifecycle(); val woke by Store.lastWake.collectAsStateWithLifecycle(); val speed by Store.lastSpeed.collectAsStateWithLifecycle(); val sorted by Store.sorting.collectAsStateWithLifecycle(); val up by Update.state.collectAsStateWithLifecycle()
                            Settings(mac?.name ?: "", java.text.SimpleDateFormat("d MMMM", java.util.Locale.getDefault()).format(mac?.since ?: 0), a, w, theme, BuildConfig.VERSION_NAME,
                                if (!exempt()) "Off. Allow Flash to run in the background." else if (woke == 0L) "On. Not used yet." else "On, last used ${ago(woke)}", speed, { settings = false },
                                { Store.unpair(); settings = false; step = 0; FlashService.cancel(); Flash.queue.clear(); Flash.live.value = null }, Store::ask, { Store.always(it); Wake.arm(this@MainActivity); startForegroundService(FlashService.intent(this@MainActivity, "ready")) }, Store::theme,
                                sorted, Store::sort, up, { if (up.sha.isNotEmpty()) Update.start(this@MainActivity) else Update.check(true) }, { doctor = true })
                        }
                        12 -> { var tick by remember { mutableIntStateOf(0) }; LaunchedEffect(Unit) { while (true) { delay(1500); tick++ } }; checks; tick
                            Doctor(tests(mac?.name ?: "your Mac"), live, { doctor = false }) { Flash.live.value = null; Flash.send(this@MainActivity, Job(test = true)) } }
                        else -> {
                            val up by Update.state.collectAsStateWithLifecycle(); val macBuild by Store.macBuild.collectAsStateWithLifecycle()
                            val past by Store.past.collectAsStateWithLifecycle(); val seen by Flash.nearby.collectAsStateWithLifecycle(); var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                            LaunchedEffect(Unit) { while (true) { delay(5000); now = System.currentTimeMillis() } }
                            Home(mac?.name ?: "", maxOf(now, seen) - seen < 20_000, past, live, settings = { settings = true }, send = { picker.launch(arrayOf("*/*")) }, open = ::open, again = { r -> if (Flash.again(this@MainActivity, r)) startActivity(Intent(this@MainActivity, SendActivity::class.java).setAction("show")) else { android.widget.Toast.makeText(this@MainActivity, "Pick it once more. Android no longer lets Flash open it.", android.widget.Toast.LENGTH_LONG).show(); picker.launch(arrayOf("*/*")) } }, locate = { r -> (r.dir ?: Folder.of(this@MainActivity, r.uri?.let(Uri::parse)))?.let { Folder.show(this@MainActivity, it) } ?: android.widget.Toast.makeText(this@MainActivity, "That file is no longer there", android.widget.Toast.LENGTH_SHORT).show() }, panel = { if (live?.phase == Phase.DONE) Flash.live.value = null else startActivity(Intent(this@MainActivity, SendActivity::class.java).setAction("show")) },
                                update = up, macOld = macBuild in 1 until BuildConfig.APP_BUILD, install = { Update.start(this@MainActivity) })
                        }
                    }
                }
            }
        }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); handle(i) }
    private fun handle(i: Intent) { if (i.action == "fix" && Store.mac.value != null) { settings = false; doctor = true }; if (i.action == "pick" && Store.mac.value != null) picker.launch(arrayOf("*/*")) }

    private fun open(p: Past) { runCatching { startActivity(if (p.link) Intent(Intent.ACTION_VIEW, Uri.parse(p.uri)) else Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(p.uri), p.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } }

    // ---- pairing ----
    private fun stopPairing() { pairing?.close(); pairing = null; waiting = false }
    private fun work(f: (Pairing) -> Unit) { val p = pairing ?: return; thread { try { f(p) } catch (e: Cancelled) { } catch (e: Exception) { runOnUiThread { if (pairing === p) { val step = step; stopPairing(); macName = null; this@MainActivity.step = 2
        problem = when ((e as? Trouble)?.kind) {
            Trouble.Kind.BLUETOOTH_OFF -> "Bluetooth is off on your phone."
            Trouble.Kind.NOT_FOUND -> when (val n = e.message?.toIntOrNull()) {
                null -> "Android refused the search (${e.message}). Turn Bluetooth off and on, then try again."
                0 -> "Your phone cannot see any Bluetooth devices. Turn Bluetooth off and on, then try again."
                else -> "Your phone sees $n Bluetooth devices, but not Flash. Turn Bluetooth off and on on the Mac, then try again." }
            Trouble.Kind.OLD_VERSION -> "${e.message} was found, but setup is not open there. Click the bolt in its menu bar, then Set up Flash."
            Trouble.Kind.DECLINED -> if (step == 3 || code.isNotEmpty()) "The numbers did not match. Try again." else "${e.message} is already paired. On the Mac, click the bolt, open settings and choose Unpair."
            Trouble.Kind.NOT_PAIRED -> "The numbers did not match. Try again."
            else -> "Your Mac was found, but the connection failed. (${e.message})" } } } } } }
    private fun look() { stopPairing(); macName = null; problem = null; note = null; code = ""; pairing = Pairing(this); work { p -> val n = p.find { t -> runOnUiThread { if (pairing === p) note = t } }; runOnUiThread { if (pairing === p) macName = n } } }
    private fun begin() = work { p -> val d = p.digits(); runOnUiThread { if (pairing === p) { code = d; waiting = false; step = 3 } } }
    private fun agree() { waiting = true; work { p -> p.confirm(); runOnUiThread { pairing = null; waiting = false; step = 4; Flash.send(this, Job(test = true)) } } }

    // ---- is the Mac nearby? Only checked while this screen is open. ----
    private val seen = object : ScanCallback() { override fun onScanResult(t: Int, r: ScanResult) { Flash.spot(r.device) } }
    @SuppressLint("MissingPermission") private fun scan(on: Boolean) = runCatching {
        val s = getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner ?: return@runCatching
        if (on && Store.mac.value != null) s.startScan(filters(*HERE, *CALLING), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), seen) else s.stopScan(seen)
    }
    override fun onResume() { super.onResume(); visible = true; checks++; scan(true); Update.check(); if (!FlashService.busy && Store.mac.value != null) thread { runCatching { Direct(applicationContext).sweep() } }; Wake.arm(this, soon = true) }
    override fun onPause() { visible = false; scan(false); super.onPause() }
    override fun onDestroy() { if (isFinishing) stopPairing(); super.onDestroy() }
}
