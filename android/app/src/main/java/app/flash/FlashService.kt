package app.flash

import android.app.*
import android.bluetooth.BluetoothDevice
import android.content.*
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import app.flash.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class Phase { FINDING, CONNECTING, MOVING, DONE, FAILED, WAITING, ASKING }
data class Live(val toMac: Boolean, val title: String, val phase: Phase, val sent: Long = 0, val total: Long = 0, val left: Int? = null, val speed: Long = 0,
                val thumbs: List<Uri> = emptyList(), val ext: String = "FILE", val trouble: Trouble.Kind? = null, val detail: String = "", val test: Boolean = false)

/** What the screens show, and what is waiting to go. */
object Flash {
    val live = MutableStateFlow<Live?>(null)
    val nearby = MutableStateFlow(0L)
    val queue = ConcurrentLinkedDeque<Job>()
    /** The Mac as last seen over Bluetooth. Its address changes now and then, so only a fresh one is of use. */
    @Volatile private var spotted: Pair<BluetoothDevice, Long>? = null
    fun spot(d: BluetoothDevice) { spotted = d to SystemClock.elapsedRealtime(); nearby.value = System.currentTimeMillis() }
    fun spotted() = spotted?.takeIf { SystemClock.elapsedRealtime() - it.second < 20_000 }?.first

    fun send(c: Context, job: Job) {
        queue.add(job)
        if (live.value.let { it == null || it.phase in listOf(Phase.DONE, Phase.FAILED) }) live.value = preview(job, Phase.FINDING)
        val i = FlashService.intent(c, "run")
        // The files stay readable for as long as the service runs, even after the sending app closes.
        if (job.files.isNotEmpty()) { i.clipData = ClipData("files", arrayOf("*/*"), ClipData.Item(job.files[0])).apply { job.files.drop(1).forEach { addItem(ClipData.Item(it)) } }; i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        try { c.startForegroundService(i) } catch (e: RuntimeException) { i.clipData = null; i.flags = 0; c.startForegroundService(i) }
    }
    fun preview(j: Job, p: Phase) = Live(true, j.title, p, 0, j.bytes, thumbs = j.files.take(3), ext = j.ready?.firstOrNull()?.let { Items.ext(it.path) } ?: if (j.text != null) (if (j.isLink) "LINK" else "TEXT") else "FILE", test = j.test)
    fun retry(c: Context) { queue.peek()?.let { live.value = preview(it, Phase.FINDING) }; c.startForegroundService(FlashService.intent(c, "run")) }
    fun cancel(c: Context) {
        if (!FlashService.cancel()) { queue.poll()?.let { Items.forget(c, it) }; live.value = null; Wake.arm(c) }
    }
}

class FlashService : Service() {
    companion object {
        fun intent(c: Context, mode: String) = Intent(c, FlashService::class.java).setAction(mode)
        @Volatile private var me: FlashService? = null
        fun cancel(): Boolean { val s = me ?: return false; if (!s.running) return false; s.halt(); return true }
        val answers = LinkedBlockingQueue<Boolean>()
        val busy get() = me?.running == true
    }

    @Volatile private var running = false
    @Volatile private var stopping = false
    @Volatile private var link: Link? = null
    @Volatile private var socket: Socket? = null
    private var ping: BluetoothDevice? = null
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); me = this }
    override fun onDestroy() { me = null; super.onDestroy() }
    private fun halt() { stopping = true; answers.offer(false); link?.let { l -> thread { runCatching { l.send(JSONObject().put("op", "cancel")) }; l.stop(); runCatching { socket?.close() } } } }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        startForeground(1, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val dev = if (Build.VERSION.SDK_INT >= 33) i?.getParcelableExtra("device", BluetoothDevice::class.java) else @Suppress("DEPRECATION") i?.getParcelableExtra("device")
        when (i?.action) {
            "ready" -> if (!running) rest()
            else -> synchronized(this) { if (dev != null) ping = dev; if (!running) { running = true; stopping = false; thread(name = "flash") { work() } } }
        }
        return if (Store.always.value) START_STICKY else START_NOT_STICKY
    }

    /** Nothing to do: stay quietly ready if asked to, otherwise stop. */
    private fun rest() {
        if (Store.always.value && Store.mac.value != null) nm.notify(1, ongoing()) else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    private fun ongoing(): Notification {
        val l = Flash.live.value?.takeIf { running && it.phase in listOf(Phase.FINDING, Phase.CONNECTING, Phase.MOVING, Phase.WAITING) }
        val b = Notification.Builder(this, Notes.QUIET).setSmallIcon(R.drawable.ic_bolt).setColor(0xFF1F5EFF.toInt()).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, SendActivity::class.java).setAction("show").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        if (l == null) return b.setContentTitle(if (running) "Connecting to your Mac" else "Ready to receive").build()
        b.setContentTitle(if (l.toMac) "${l.title} to ${Store.mac.value?.name ?: "Mac"}" else "${l.title} from ${Store.mac.value?.name ?: "Mac"}")
        if (l.phase == Phase.MOVING) b.setContentText(Words.moving(l)) else if (l.phase == Phase.WAITING) b.setContentText("Still looking for your Mac") else if (l.detail.isNotEmpty()) b.setContentText(l.detail)
        b.setProgress(100, if (l.total > 0) (l.sent * 100 / l.total).toInt() else 0, l.phase != Phase.MOVING)
        return b.addAction(Notification.Action.Builder(null, "Cancel", ActionReceiver.pending(this, "cancel", null)).build()).build()
    }

    private fun work() {
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flash:transfer").apply { setReferenceCounted(false); acquire(60 * 60_000L) }
        val wifi = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "flash:transfer").apply { acquire() }
        try {
            while (true) {
                val dev = synchronized(this) { ping.also { ping = null } }; val job = Flash.queue.peek()
                if (job == null && dev == null) break
                if (!attempt(job, dev)) break
                stopping = false
            }
        } finally {
            runCatching { wifi.release() }; runCatching { wake.release() }
            synchronized(this) { running = false }
            Wake.arm(this)
            Handler(mainLooper).postDelayed({ if (Flash.live.value?.phase == Phase.DONE) Flash.live.value = null }, 4000)
            Handler(mainLooper).post { if (!running) { if (ping != null || (Flash.queue.isNotEmpty() && Flash.live.value?.phase == Phase.FINDING)) onStartCommand(intent(this, "run"), 0, 0) else rest() } }
        }
    }

    /** One connection, with up to two automatic retries that carry on from where the last one stopped. Returns false to stop the queue. */
    private fun attempt(job: Job?, dev: BluetoothDevice?): Boolean {
        val mac = Store.mac.value ?: run { fail(job, Trouble(Trouble.Kind.NOT_PAIRED)); return false }
        var n = 0; var d = dev; route = if (noDirect != 0L && SystemClock.elapsedRealtime() - noDirect < 600_000) Route.SHARED else Route.ANY; accepted = false; seen = null
        while (true) try {
            session(mac, job, d)
            if (job != null) { Flash.queue.remove(job); Items.forget(this, job) }
            return true
        } catch (e: Exception) {
            if (stopping || e is Cancelled) {
                if (job != null) { Flash.queue.remove(job); Items.forget(this, job) }
                Flash.live.value = null; return Flash.queue.isNotEmpty()
            }
            if (e is Slow) {
                android.util.Log.i("Flash", "shared Wi-Fi gives ${e.rate} bytes/s, moving to a direct link")
                Flash.live.update { it?.copy(phase = Phase.CONNECTING, detail = "Your Wi-Fi is slow, switching to a faster link") }
                route = Route.DIRECT; d = seen; Thread.sleep(300); continue
            }
            d = dev
            val t = e as? Trouble ?: Trouble(if (e is IOException) Trouble.Kind.LOST else Trouble.Kind.OTHER, e.message ?: e.toString())
            android.util.Log.w("Flash", "attempt ${n + 1}: ${t.message}", e)
            // A direct link was only a way to go faster. Without it, the shared Wi-Fi still works.
            if (route == Route.DIRECT && !moving) { route = Route.SHARED; noDirect = SystemClock.elapsedRealtime(); Flash.live.update { it?.copy(phase = Phase.CONNECTING, detail = "") }; Thread.sleep(1500); continue }
            if (t.kind == Trouble.Kind.LOST && n++ < 2) { Flash.live.update { it?.copy(phase = Phase.CONNECTING) }; Thread.sleep(1500); continue }
            fail(job, t); return false
        }
    }
    private fun fail(job: Job?, t: Trouble) {
        // A wake-up that came to nothing is not worth a message.
        if (job == null && Flash.live.value == null) return
        Flash.live.value = (job?.let { Flash.preview(it, Phase.FAILED) } ?: Flash.live.value!!.copy(phase = Phase.FAILED)).copy(trouble = t.kind, detail = t.message ?: "")
        if (!SendActivity.visible && !MainActivity.visible) Notes.trouble(this, Flash.live.value!!)
    }
    private fun check() { if (stopping) throw Cancelled() }

    /**
     * Connects to the Mac. With something to send, keeps looking for ten minutes, so a slow or sleeping Mac needs nothing from the user.
     * The service stays up meanwhile, which also keeps the shared files readable.
     */
    private fun reach(l: Link, dev: BluetoothDevice?, job: Job?) {
        (dev ?: Flash.spotted().takeIf { seen == null })?.let { d ->
            seen = d
            try { l.connect(d); return } catch (e: Trouble) { if (dev != null && job == null) throw e; check() }
        }
        val t0 = SystemClock.elapsedRealtime()
        while (true) try {
            val gone = SystemClock.elapsedRealtime() - t0
            l.find(if (gone < 15_000) 15 else 30, gone > 60_000).let { seen = it; l.connect(it) }; return
        } catch (e: Trouble) {
            check()
            val gone = SystemClock.elapsedRealtime() - t0
            if (e.kind !in listOf(Trouble.Kind.NOT_FOUND, Trouble.Kind.LOST) || job == null || gone > 600_000) throw e
            android.util.Log.i("Flash", "Mac not reached after ${gone / 1000} s: ${e.message}")
            if (gone > 14_000 && Flash.live.value?.phase != Phase.WAITING) { Flash.live.value = Flash.preview(job, Phase.WAITING); nm.notify(1, ongoing()) }
            Thread.sleep(500)
        }
    }

    /** ANY starts on a Wi-Fi both already use, and leaves it if it turns out slow. */
    private enum class Route { ANY, DIRECT, SHARED }
    private var route = Route.ANY
    private var seen: BluetoothDevice? = null
    /** Got as far as moving data in this session. */
    private var moving = false
    private var accepted = false
    /** When a direct link last failed, so it is not tried again for every file. */
    private var noDirect = 0L
    /** The Mac's address on a Wi-Fi that was slow, its speed, and when. Saves trying it again for each file. */
    private var slow: Triple<String, Long, Long>? = null

    private fun session(mac: Mac, job: Job?, dev: BluetoothDevice?) {
        if (job != null) { Flash.live.value = Flash.preview(job, Phase.FINDING); Items.prepare(this, job); Flash.live.value = Flash.preview(job, Phase.FINDING).copy(detail = if (route == Route.DIRECT) "Your Wi-Fi is slow, switching to a faster link" else "") }
        moving = false
        nm.notify(1, ongoing())
        val l = Link(this); link = l; check()
        var net: Direct? = null; var joined = false
        try {
            reach(l, dev, job); check()
            if (job != null) Flash.live.update { it?.copy(phase = Phase.CONNECTING) }
            nm.notify(1, ongoing())
            val keys = l.hello(mac); seen?.let(Flash::spot); if (dev != null && route != Route.DIRECT) Store.woke()
            val up = job?.let { j -> JSONObject().put("x", j.id).put("title", j.title).put("bytes", j.bytes).put("n", j.ready!!.size).apply { j.text?.let { put("text", it.take(20_000)) } } }
            l.send(JSONObject().put("op", "hi").put("name", phoneName(this)).put("up", up ?: JSONObject.NULL))
            val st = l.await(10, "state")
            if (job != null && st.optBoolean("ask")) { Flash.live.update { it?.copy(phase = Phase.ASKING) }; l.await(90, "yes"); Flash.live.update { it?.copy(phase = Phase.CONNECTING) } }
            var down = st.optJSONObject("down")
            if (down != null && Store.ask.value && !accepted) {
                answers.clear(); Notes.ask(this, down.getString("title"), mac.name)
                val ok = answers.poll(90, TimeUnit.SECONDS) == true; Notes.clearAsk(this); check()
                if (!ok) { l.send(JSONObject().put("op", "refuse")); down = null } else accepted = true
            }
            down?.optString("text")?.takeIf { it.isNotEmpty() }?.let { t -> Notes.text(this, t, mac.name); val link = Regex("https?://\\S+").matches(t.trim())
                Store.add(Past(if (link) t.trim().substringAfter("://").take(60) else t.take(60), false, System.currentTimeMillis(), "text/plain", if (link) "LINK" else "TEXT", if (link) t.trim() else null, link)); l.send(JSONObject().put("op", "got")); down = null }
            val files = job != null && job.text == null
            if (files || down != null) {
                l.send(JSONObject().put("op", "go").put("up", files).put("down", down != null))
                if (job == null) Flash.live.value = Live(false, down!!.getString("title"), Phase.CONNECTING, 0, down.getLong("bytes"), ext = Items.ext(down.getString("title")))
                val port = st.getInt("port")
                val ips = st.optString("ips"); val big = (if (files) job!!.bytes else 0L) + (down?.getLong("bytes") ?: 0L)
                val known = slow?.takeIf { it.first == ips && SystemClock.elapsedRealtime() - it.third < 1_800_000 && Speed.worthMoving(it.second, big) }
                if (known != null && route == Route.ANY) route = Route.DIRECT
                var how = "shared Wi-Fi"
                val s = (if (route == Route.DIRECT) null else near(ips.split(','), port)) ?: run {
                    check(); net = Direct(this)
                    val name = "DIRECT-FL-" + Crypto.hex(Crypto.random(3)); val pass = Crypto.hex(Crypto.random(12))
                    how = "direct, " + if (net!!.open(name, pass) >= 4900) "5 GHz" else "2.4 GHz"; check(); joined = true
                    l.send(JSONObject().put("op", "join").put("ssid", name).put("pass", pass))
                    dial(null, l.await(150, "joined").getString("ip"), port, 8000) ?: throw Trouble(Trouble.Kind.LOST, "Mac joined but did not answer")
                }
                socket = s; moving = true
                // Bluetooth shares the radio, so it steps back while files move.
                l.quiet(true)
                val may = how == "shared Wi-Fi" && route == Route.ANY
                fun leave(rate: Long): Nothing { slow = Triple(ips, rate, SystemClock.elapsedRealtime()); s.setSoLinger(true, 0); throw Slow(rate) }
                try { s.use {
                    s.soTimeout = 30_000; s.tcpNoDelay = true
                    val r = Records(s.getInputStream(), s.getOutputStream(), keys.key("tcp p2m"), keys.key("tcp m2p"))
                    if (files) { val m = Meter(job!!.bytes, if (may) ::leave else null); Transfer.send(r, job.id, job.ready!!, { stopping }) { n, _ -> m.at(n) }; m.end(how) }
                    if (down != null) {
                        Flash.live.value = Live(false, down.getString("title"), Phase.MOVING, 0, down.getLong("bytes"), ext = Items.ext(down.getString("title")))
                        val box = Saver(this); val m = Meter(down.getLong("bytes"), if (may && !files) ::leave else null); Transfer.receive(r, box, { stopping }) { n, _ -> m.at(n) }; m.end(how)
                        val got = box.saved; val title = down.getString("title")
                        got.firstOrNull()?.let { Store.add(Past(title, false, System.currentTimeMillis(), it.getString("mime"), Items.ext(it.getString("name")), it.getString("uri"), dir = Folder.of(this, Uri.parse(it.getString("uri"))))) }
                        Notes.arrived(this, title, down.getLong("bytes"), mac.name, got.map { Uri.parse(it.getString("uri")) to it.getString("mime") })
                    }
                } } catch (e: Slow) { throw e } catch (e: IOException) { check(); l.quiet(false); l.reason(); throw e }
                l.quiet(false)
            }
            if (job != null) {
                if (!files) l.await(10, "got")
                val done = Flash.preview(job, Phase.DONE)
                Flash.live.value = done.copy(sent = done.total)
                if (!job.test) Store.add(Past(if (job.isLink) job.text!!.trim().substringAfter("://").take(60) else job.text?.take(60) ?: job.title, true, System.currentTimeMillis(),
                    job.ready!!.firstOrNull()?.mime ?: "text/plain", done.ext, null, dir = Folder.of(this, job.files.firstOrNull())))
                buzz()
            } else if (down != null) Flash.live.value = null
        } finally {
            runCatching { l.send(JSONObject().put("op", "bye")) }
            runCatching { net?.close(); net?.release() }
            if (!joined) Thread.sleep(150)
            l.close(); link = null; socket = null
        }
    }

    /** The Mac on the Wi-Fi the phone is already using, if it can be reached. */
    private fun near(ips: List<String>, port: Int): Socket? {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val net = cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let { (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true } ?: return null
        return ips.filter { it.isNotBlank() }.firstNotNullOfOrNull { dial(net, it, port, 900, 1) }
    }
    private fun dial(net: android.net.Network?, ip: String, port: Int, ms: Int, tries: Int = 3): Socket? {
        repeat(tries) {
            val s = net?.socketFactory?.createSocket() ?: Socket()
            try { s.connect(InetSocketAddress(ip, port), ms); return s } catch (e: IOException) { runCatching { s.close() }; if (tries > 1) Thread.sleep(250) }
        }
        return null
    }

    /** Works out speed and time left. [leave] is called when the shared Wi-Fi is too slow to stay on. */
    private inner class Meter(val total: Long, val leave: ((Long) -> Nothing)?) {
        private var shown = 0L; private var noted = 0L; private var t0 = 0L; private var first = -1L; private var last = 0L; private val speed = Speed()
        fun at(n: Long) {
            val now = SystemClock.elapsedRealtime(); if (first < 0) { first = n; t0 = now }
            last = n
            if (now - shown < 50 && n < total) return
            shown = now
            val rate = speed.at(now, n)
            // The first second mostly fills buffers, so wait for a fair picture.
            if (leave != null && now - t0 in 2500..8000 && Speed.worthMoving(rate, total - n)) leave.invoke(rate)
            val left = if (rate > 0) Math.ceil((total - n).toDouble() / rate).toInt() else null
            Flash.live.update { it?.copy(phase = Phase.MOVING, sent = n, left = left, speed = rate, detail = "") }
            if (now - noted > 700) { noted = now; nm.notify(1, ongoing()) }
        }
        fun end(how: String) {
            val ms = SystemClock.elapsedRealtime() - t0
            if (last - first > 1_000_000 && ms > 0) Store.speed("${pace((last - first) * 1000 / ms)}, $how")
        }
    }
    private fun buzz() { getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)) }
}
