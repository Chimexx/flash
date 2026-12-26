package app.flash

import android.annotation.SuppressLint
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
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class Phase { FINDING, CONNECTING, MOVING, DONE, FAILED, WAITING, ASKING, OFFLINE }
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
    /** Sends something from the history once more. False when Android no longer lets Flash read it. */
    fun again(c: Context, p: Past): Boolean {
        val u = p.uris.map(Uri::parse)
        val job = if (p.text != null) Job(text = p.text) else if (u.isNotEmpty() && u.all { x -> runCatching { c.contentResolver.openAssetFileDescriptor(x, "r")?.use { true } }.getOrNull() == true }) Job(u) else return false
        send(c, job); return true
    }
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
        fun answer(ok: Boolean) { answers.offer(ok) }
        private const val SWITCHING = "Your Wi-Fi is slow, switching to a faster link"
        /** Waits between tries after a drop. */
        private val WAITS = longArrayOf(1500, 3000, 5000, 8000)
        val busy get() = me?.running == true
    }

    @Volatile private var running = false
    @Volatile private var stopping = false
    @Volatile private var link: Link? = null
    @Volatile private var socket: Closeable? = null
    private var ping: BluetoothDevice? = null
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); me = this }
    override fun onDestroy() { me = null; super.onDestroy() }
    private fun halt() { stopping = true; answers.offer(false); link?.let { l -> thread { runCatching { l.send(JSONObject().put("op", "cancel")) }; l.stop(); runCatching { socket?.close() } } } }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        startForeground(1, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val dev = if (Build.VERSION.SDK_INT >= 33) i?.getParcelableExtra("device", BluetoothDevice::class.java) else @Suppress("DEPRECATION") i?.getParcelableExtra("device")
        synchronized(this) { if (dev != null) ping = dev; if (!running) { running = true; stopping = false; thread(name = "flash") { work() } } }
        return START_NOT_STICKY
    }

    /** Nothing to do, so the service and its notification go away. Android keeps listening for the Mac, see [Wake]. */
    private fun rest() { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    private fun ongoing(): Notification {
        val l = Flash.live.value?.takeIf { running && it.phase in listOf(Phase.FINDING, Phase.CONNECTING, Phase.MOVING, Phase.WAITING, Phase.OFFLINE) }
        val b = Notification.Builder(this, Notes.QUIET).setSmallIcon(R.drawable.ic_bolt).setColor(0xFF1F5EFF.toInt()).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, SendActivity::class.java).setAction("show").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        if (l == null) return b.setContentTitle(if (holding) "Ready for more" else "Connecting to your Mac").build()
        b.setContentTitle(if (l.toMac) "${Names.show(l.title)} to ${Store.mac.value?.name ?: "Mac"}" else "${Names.show(l.title)} from ${Store.mac.value?.name ?: "Mac"}")
        if (l.phase == Phase.MOVING) b.setContentText(Words.moving(l)) else if (l.phase == Phase.OFFLINE) b.setContentText("Your Mac will be off its Wi-Fi for about ${l.left} min") else if (l.phase == Phase.WAITING) b.setContentText("Still looking for your Mac") else if (l.detail.isNotEmpty()) b.setContentText(l.detail)
        b.setProgress(100, if (l.total > 0) (l.sent * 100 / l.total).toInt() else 0, l.phase != Phase.MOVING)
        return b.addAction(Notification.Action.Builder(null, "Cancel", ActionReceiver.pending(this, "cancel", null)).build()).build()
    }

    private fun work() {
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flash:transfer").apply { setReferenceCounted(false); acquire(60 * 60_000L) }
        val wifi = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "flash:transfer").apply { acquire() }
        try {
            while (true) {
                val dev = synchronized(this) { ping.also { ping = null } }
                if (Flash.queue.isEmpty() && dev == null) break
                if (!attempt(dev)) break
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

    /** The job being sent right now, if any. */
    @Volatile private var current: Job? = null
    /** Bytes moved since the service started. Shows whether a retry is getting anywhere. */
    private var moved = 0L

    /** One connection. If it drops, it is picked up again from the same place, for as long as each try gets further. False stops the queue. */
    private fun attempt(dev: BluetoothDevice?): Boolean {
        current = Flash.queue.peek()
        val mac = Store.mac.value ?: run { fail(current, Trouble(Trouble.Kind.NOT_PAIRED)); return false }
        var n = 0; var d = dev; var mark = moved
        route = if (noDirect != 0L && SystemClock.elapsedRealtime() - noDirect < 600_000) Route.SHARED else Route.ANY; accepted = null; seen = null
        while (true) try {
            session(mac, d); return true
        } catch (e: Exception) {
            val job = current
            if (stopping || e is Cancelled) {
                (job ?: Flash.queue.peek().takeIf { stopping })?.let { Flash.queue.remove(it); Items.forget(this, it) }
                Flash.live.value = null; return Flash.queue.isNotEmpty()
            }
            if (e is Slow) {
                android.util.Log.i("Flash", "shared Wi-Fi gives ${e.rate} bytes/s, moving to a direct link")
                Flash.live.update { it?.copy(phase = Phase.CONNECTING, detail = SWITCHING) }
                route = Route.DIRECT; d = seen; Thread.sleep(300); continue
            }
            d = dev
            val t = when (e) { is Trouble -> e; is BadFile, is SecurityException, is java.io.FileNotFoundException -> Trouble(Trouble.Kind.FILE, e.message ?: "")
                is IOException -> Trouble(Trouble.Kind.LOST, e.message ?: e.toString()); else -> Trouble(Trouble.Kind.OTHER, e.message ?: e.toString()) }
            android.util.Log.w("Flash", "attempt ${n + 1}: ${t.message}", e)
            // A direct link was only a way to go faster. Without it, the shared Wi-Fi still works.
            if (route == Route.DIRECT && !moving && t.kind != Trouble.Kind.FILE) { route = Route.SHARED; noDirect = SystemClock.elapsedRealtime(); Flash.live.update { it?.copy(phase = Phase.CONNECTING, detail = "") }; Thread.sleep(1500); continue }
            if (moved > mark) { mark = moved; n = 0 }
            if (t.kind == Trouble.Kind.LOST && n < WAITS.size) { Flash.live.update { it?.copy(phase = Phase.CONNECTING, detail = "Reconnecting") }; pause(WAITS[n++]); if (!stopping) continue; else { job?.let { Flash.queue.remove(it); Items.forget(this, it) }; Flash.live.value = null; return Flash.queue.isNotEmpty() } }
            fail(job, t); return false
        }
    }
    private fun pause(ms: Long) { val end = SystemClock.elapsedRealtime() + ms; while (!stopping && SystemClock.elapsedRealtime() < end) Thread.sleep(100) }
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
    private var accepted: String? = null
    @Volatile private var holding = false
    /** When a direct link last failed, so it is not tried again for every file. */
    private var noDirect = 0L
    /** When the Bluetooth channel last let us down. */
    private var noRadio = 0L
    /** The send that was already told it takes the Mac offline. */
    private var told: Job? = null
    /** When something last moved, to notice a Bluetooth channel that has gone quiet. */
    @Volatile private var beat = 0L

    /** One open connection for files. */
    private class Road(val inp: InputStream, val out: OutputStream, val radio: Boolean, val tcp: Socket?, private val end: () -> Unit) : Closeable { override fun close() { runCatching { end() } } }

    /** How much Bluetooth can carry in about ten seconds, which is what opening a direct link would cost. */
    private fun radioLimit() = ((Store.long("radio").takeIf { it > 0 } ?: 100_000L) * 10).coerceIn(300_000, 2_000_000)
    private fun radioOk() = noRadio == 0L || SystemClock.elapsedRealtime() - noRadio > 600_000

    /** How the two are connected. The phone's own network stays open between files, so the next one starts at once. */
    private inner class Way(val l: Link) {
        var net: Direct? = null; private var ip: String? = null; private var early: CompletableFuture<Direct>? = null
        val direct get() = net != null
        var how = "shared Wi-Fi"; private set

        private fun host(): Direct { val n = Direct(this@FlashService); try { n.open("DIRECT-FL-" + Crypto.hex(Crypto.random(3)), Crypto.hex(Crypto.random(12))); return n } catch (e: Exception) { runCatching { n.close() }; n.release(); throw e } }
        /** Opens the phone's network while the two are still greeting each other, when it is clear that it will be needed. */
        fun warm() { if (early == null && !(Store.long("psm") > 0 && radioOk() && (current?.bytes ?: 0) <= radioLimit()) && (route == Route.DIRECT || wifi() == null)) early = CompletableFuture<Direct>().also { f -> thread { try { f.complete(host()) } catch (e: Throwable) { f.completeExceptionally(e) } } } }

        /** The quickest way that does not cost the Mac its Wi-Fi: shared Wi-Fi, then Bluetooth for small things, then the phone's own network. */
        fun open(st: JSONObject, bytes: Long): Road {
            val port = st.getInt("port"); val ips = st.optString("ips").split(','); val psm = st.optInt("psm"); Store.long("psm", psm.toLong())
            val small = psm > 0 && net == null && route != Route.DIRECT && radioOk() && bytes <= radioLimit()
            if (net == null && route != Route.DIRECT) near(if (small) ips.filter(::sameNet) else ips, port)?.let { return tcp(it) }
            check()
            if (small) radio(psm)?.let { how = "Bluetooth"; return it }
            how = "shared Wi-Fi"
            val secs = bytes / (Store.long("direct").takeIf { it > 0 } ?: 20_000_000L)
            if (net == null && current != null && secs >= 60 && told !== current && st.optBoolean("wifi")) warn(((secs + 30) / 60).toInt())
            return tcp(dial(port, secs))
        }
        private fun tcp(s: Socket) = Road(s.getInputStream().also { s.soTimeout = 30_000; s.tcpNoDelay = true }, s.getOutputStream(), false, s) { s.close() }
        /** Says that a long send takes the Mac offline. It goes on by itself, so walking away is fine. */
        private fun warn(min: Int) {
            told = current; answers.clear(); Flash.live.update { it?.copy(phase = Phase.OFFLINE, left = min) }; nm.notify(1, ongoing())
            val no = answers.poll(15, TimeUnit.SECONDS) == false; check(); Flash.live.update { it?.copy(phase = Phase.CONNECTING, left = null) }
            if (no) { if (route == Route.DIRECT) throw Trouble(Trouble.Kind.DECLINED, "staying on shared Wi-Fi") else throw Cancelled() }
        }
        @SuppressLint("MissingPermission")
        private fun radio(psm: Int): Road? {
            val s = try { seen!!.createInsecureL2capChannel(psm) } catch (e: Exception) { return null }
            val late = java.util.Timer(true).apply { schedule(object : java.util.TimerTask() { override fun run() { runCatching { s.close() } } }, 8000) }
            return try { s.connect(); late.cancel(); Road(s.inputStream, s.outputStream, true, null) { s.close() } }
            catch (e: IOException) { late.cancel(); android.util.Log.w("Flash", "no Bluetooth channel: ${e.message}"); runCatching { s.close() }; noRadio = SystemClock.elapsedRealtime(); null }
        }

        private fun dial(port: Int, secs: Long): Socket {
            if (net == null) {
                val n = try { early?.get(40, TimeUnit.SECONDS) ?: host() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e } finally { early = null }
                net = n; how = "direct, " + if (n.mhz >= 4900) "5 GHz" else "2.4 GHz"; check()
                l.send(JSONObject().put("op", "join").put("ssid", n.name).put("pass", n.pass).put("secs", secs))
                ip = l.await(150, "joined").getString("ip")
            }
            return dial(null, ip!!, port, 8000) ?: throw Trouble(Trouble.Kind.LOST, "Mac joined but did not answer")
        }
        fun close() {
            early?.let { f -> runCatching { f.get(40, TimeUnit.SECONDS) }.getOrNull()?.let { net = net ?: it } }; early = null
            net?.let { runCatching { it.close() }; runCatching { it.release() } }
        }
    }

    private fun begin(job: Job, p: Phase) {
        Flash.live.value = Flash.preview(job, p); Items.prepare(this, job)
        Flash.live.value = Flash.preview(job, p).copy(detail = if (route == Route.DIRECT) SWITCHING else "")
    }

    private fun session(mac: Mac, dev: BluetoothDevice?) {
        moving = false; current = Flash.queue.peek()?.also { begin(it, Phase.FINDING) }
        nm.notify(1, ongoing())
        val l = Link(this); link = l; check()
        val way = Way(l)
        try {
            reach(l, dev, current); check()
            if (current != null) Flash.live.update { it?.copy(phase = Phase.CONNECTING) }
            nm.notify(1, ongoing())
            if (current?.text == null) way.warm()
            val keys = l.hello(mac); seen?.let(Flash::spot); if (dev != null && route != Route.DIRECT) Store.woke()
            var k = 0
            while (round(l, way, mac, keys, k++) && linger(l, way)) current = Flash.queue.peek()?.also { begin(it, Phase.CONNECTING); nm.notify(1, ongoing()) }
        } finally {
            runCatching { l.send(JSONObject().put("op", "bye")) }
            way.close()
            if (!way.direct) Thread.sleep(150)
            l.close(); link = null; socket = null
        }
    }

    /** Stays connected for a moment, so another file from either side starts straight away. False when it is time to let go. */
    private fun linger(l: Link, way: Way): Boolean {
        l.send(JSONObject().put("op", "idle"))
        // Short, because the Mac may be away from its own Wi-Fi and Android shows a notification meanwhile.
        val t0 = SystemClock.elapsedRealtime(); val keep = 20_000
        holding = true; nm.notify(1, ongoing())
        try {
            while (SystemClock.elapsedRealtime() - t0 < keep) {
                check(); if (Store.mac.value == null) return false
                if (Flash.queue.isNotEmpty()) return true
                when (l.listen(200)) { "more" -> return true; "lost" -> return false }
                if (SystemClock.elapsedRealtime() - t0 > 4000 && Flash.live.value?.phase == Phase.DONE) Flash.live.value = null
            }
        } finally { holding = false }
        return false
    }

    /** Sends what is waiting here and receives what is waiting on the Mac. True when the Mac can stay connected for more. */
    private fun round(l: Link, way: Way, mac: Mac, keys: Session, k: Int): Boolean {
        val job = current
        val up = job?.let { j -> JSONObject().put("x", j.id).put("title", j.title).put("bytes", j.bytes).put("n", j.ready!!.size).apply { j.text?.let { put("text", it.take(20_000)) } } }
        l.send(JSONObject().put("op", "hi").put("name", phoneName(this)).put("build", BuildConfig.APP_BUILD).put("ask", Store.ask.value).put("up", up ?: JSONObject.NULL))
        val st = l.await(10, "state"); Store.macBuild(st.optInt("build", 1))
        if (job != null && st.optBoolean("ask")) { Flash.live.update { it?.copy(phase = Phase.ASKING) }; Items.picture(this, job)?.let { p -> l.send(JSONObject().put("op", "pic").put("jpg", p)) }; l.await(90, "yes"); Flash.live.update { it?.copy(phase = Phase.CONNECTING) } }
        var down = st.optJSONObject("down")
        if (down != null && Store.ask.value && accepted != down.optString("x", down.getString("title"))) {
            answers.clear(); Notes.ask(this, down.getString("title"), mac.name, down.getLong("bytes"), Items.picture(down.optString("pic")))
            val ok = answers.poll(90, TimeUnit.SECONDS) == true; Notes.clearAsk(this); check()
            if (!ok) { l.send(JSONObject().put("op", "refuse")); down = null } else accepted = down.optString("x", down.getString("title"))
        }
        down?.optString("text")?.takeIf { it.isNotEmpty() }?.let { t -> Notes.text(this, t, mac.name); val link = Regex("https?://\\S+").matches(t.trim())
            Store.add(Past(if (link) t.trim().substringAfter("://").take(60) else t.take(60), false, System.currentTimeMillis(), "text/plain", if (link) "LINK" else "TEXT", if (link) t.trim() else null, link, text = t)); buzz(true); l.send(JSONObject().put("op", "got")); down = null }
        val files = job != null && job.text == null
        if (files || down != null) {
            l.send(JSONObject().put("op", "go").put("up", files).put("down", down != null).put("k", k))
            if (job == null) Flash.live.value = Live(false, down!!.getString("title"), Phase.CONNECTING, 0, down.getLong("bytes"), ext = Items.ext(down.getString("title")))
            val big = (if (files) job!!.bytes else 0L) + (down?.getLong("bytes") ?: 0L)
            val key = "${st.optString("net")} ${gateway()}"; val known = Store.net(key)
            if (known != null && Speed.worthMoving(known, big) && route == Route.ANY && big > radioLimit()) route = Route.DIRECT
            val s = way.open(st, big)
            socket = s; moving = true; beat = SystemClock.elapsedRealtime()
            // Bluetooth shares the radio, so it steps back while files move over Wi-Fi.
            if (!s.radio) l.quiet(true)
            val may = !s.radio && !way.direct && route == Route.ANY
            // A network that was quick before gets a little longer to show it.
            val from = if ((known ?: 0) >= 12_000_000) 5000L else 2500L
            fun leave(rate: Long): Nothing { Store.net(key, rate); s.tcp?.setSoLinger(true, 0); throw Slow(rate) }
            fun learn(rate: Long) { if (rate > 0) when { s.radio -> Store.long("radio", rate); way.direct -> Store.long("direct", rate); else -> Store.net(key, rate) } }
            val watch = if (s.radio) java.util.Timer(true).apply { schedule(object : java.util.TimerTask() { override fun run() { if (SystemClock.elapsedRealtime() - beat > 20_000) s.close() } }, 2000, 2000) } else null
            // Every connection gets its own keys, because the counters start again.
            val x = if (k == 0) "" else " $k"
            try { s.use {
                val r = Records(s.inp, s.out, keys.key("tcp p2m$x"), keys.key("tcp m2p$x"))
                if (files) { val m = Meter(job!!.bytes, from, if (may) ::leave else null); Transfer.send(r, job.id, job.ready!!, { stopping }, if (s.radio) 8192 else CHUNK) { n, _ -> m.at(n) }; learn(m.end(way.how)) }
                if (down != null) {
                    Flash.live.value = Live(false, down.getString("title"), Phase.MOVING, 0, down.getLong("bytes"), ext = Items.ext(down.getString("title")))
                    val box = Saver(this); val m = Meter(down.getLong("bytes"), from, if (may && !files) ::leave else null); Transfer.receive(r, box, { stopping }) { n, _ -> m.at(n) }; learn(m.end(way.how))
                    val got = box.saved; val title = down.getString("title")
                    got.firstOrNull()?.let { g -> Store.add(Past(title, false, System.currentTimeMillis(), g.getString("mime"), Items.ext(g.getString("name")), g.getString("uri"), dir = Folder.of(this, Uri.parse(g.getString("uri"))), uris = got.take(100).map { it.getString("uri") })) }
                    buzz(true)
                    Notes.arrived(this, title, down.getLong("bytes"), mac.name, got.map { Uri.parse(it.getString("uri")) to it.getString("mime") })
                }
            } } catch (e: Slow) { throw e } catch (e: BadFile) { throw e } catch (e: IOException) { check(); if (s.radio) noRadio = SystemClock.elapsedRealtime(); l.quiet(false); l.reason(); throw e } finally { watch?.cancel() }
            socket = null; l.quiet(false)
        }
        if (job != null) {
            if (!files) l.await(10, "got")
            val done = Flash.preview(job, Phase.DONE)
            Flash.live.value = done.copy(sent = done.total)
            if (!job.test) Store.add(Past(if (job.isLink) job.text!!.trim().substringAfter("://").take(60) else job.text?.take(60) ?: job.title, true, System.currentTimeMillis(),
                job.ready!!.firstOrNull()?.mime ?: "text/plain", done.ext, null, job.isLink, Folder.of(this, job.files.firstOrNull()), job.files.take(100).map { it.toString() }, job.text))
            buzz(); Flash.queue.remove(job); Items.forget(this, job)
        } else if (down != null) Flash.live.value = null
        current = null
        return st.optInt("hold") == 1
    }

    /** The Mac on the Wi-Fi the phone is already using, if it can be reached. */
    private fun wifi(): android.net.Network? {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let { (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true }
    }
    /** This Wi-Fi's router, to tell networks apart. */
    private fun gateway(): String = wifi()?.let { n -> getSystemService(ConnectivityManager::class.java).getLinkProperties(n)?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway?.hostAddress } ?: ""
    private fun sameNet(ip: String): Boolean { val mine = wifi()?.let { n -> getSystemService(ConnectivityManager::class.java).getLinkProperties(n)?.linkAddresses }?.firstOrNull { it.address is java.net.Inet4Address }?.address?.hostAddress ?: return false
        return ip.isNotBlank() && ip.substringBeforeLast('.') == mine.substringBeforeLast('.') }
    private fun near(ips: List<String>, port: Int): Socket? {
        val net = wifi() ?: return null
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
    private inner class Meter(val total: Long, val from: Long, val leave: ((Long) -> Nothing)?) {
        private var shown = 0L; private var noted = 0L; private var t0 = 0L; private var first = -1L; private var last = 0L; private val speed = Speed()
        fun at(n: Long) {
            val now = SystemClock.elapsedRealtime(); if (first < 0) { first = n; t0 = now }
            moved += maxOf(0, n - last.coerceAtLeast(first)); last = n; beat = now
            if (now - shown < 50 && n < total) return
            shown = now
            val rate = speed.at(now, n)
            // The first second mostly fills buffers, so wait for a fair picture.
            if (leave != null && now - t0 in from..from + 5500 && Speed.worthMoving(rate, total - n)) leave.invoke(rate)
            val left = if (rate > 0) Math.ceil((total - n).toDouble() / rate).toInt() else null
            Flash.live.update { it?.copy(phase = Phase.MOVING, sent = n, left = left, speed = rate, detail = "") }
            if (now - noted > 700) { noted = now; nm.notify(1, ongoing()) }
        }
        /** The average speed, or 0 when too little moved to tell. */
        fun end(how: String): Long {
            val ms = SystemClock.elapsedRealtime() - t0; val rate = if (ms > 0) (last - first) * 1000 / ms else 0
            val told = last - first > (if (how == "Bluetooth") 50_000 else 5_000_000)
            if (rate > 0 && (told || last - first > 1_000_000)) Store.speed("${pace(rate)}, $how")
            return if (told) rate else 0
        }
    }
    /** One tap when something has gone, two when something has come. */
    private fun buzz(twice: Boolean = false) = runCatching { getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createPredefined(if (twice) VibrationEffect.EFFECT_DOUBLE_CLICK else VibrationEffect.EFFECT_CLICK), VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION)) }
}
