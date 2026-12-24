package app.flash.proof

import android.app.*
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val MB = 1024 * 1024

class TestService : Service() {
    companion object {
        val busy = AtomicBoolean(false)
        @Volatile var stop = false
        fun intent(c: Context, mode: String) = Intent(c, TestService::class.java).putExtra("mode", mode)
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Tests", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "t").setSmallIcon(R.drawable.ic_bolt).setContentTitle("Flash proof is testing").build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!busy.compareAndSet(false, true)) return START_NOT_STICKY
        stop = false
        val mode = i?.getStringExtra("mode") ?: "quick"
        val dev = i?.getParcelableExtra("device", BluetoothDevice::class.java)
        thread(name = "test") {
            val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flash:test")
            val wifi = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "flash:test")
            wake.acquire(30 * 60_000L); wifi.acquire()
            try {
                when (mode) {
                    "wake" -> onWake(dev!!)
                    "same" -> batch("SAME WI-FI TEST", 3, direct = false)
                    "full" -> batch("FULL TEST", 10, direct = true)
                    else -> batch("QUICK TEST", 1, direct = true)
                }
            } catch (e: Exception) { log("Stopped: ${e.message ?: e}") }
            finally {
                if (wifi.isHeld) wifi.release()
                if (wake.isHeld) wake.release()
                busy.set(false); Report.onChange?.let { cb -> mainExecutor.execute { cb() } }
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun log(s: String) = Report.add(this, s)

    private class Result(var join: Double? = null, var start: Double? = null, var up: Double? = null, var down: Double? = null,
                         var back: Double? = null, var backHow: String = "", var keptWifi: Boolean? = null, var error: String? = null)

    private fun batch(title: String, rounds: Int, direct: Boolean) {
        log("=== $title  ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} ===")
        val all = ArrayList<Result>()
        for (n in 1..rounds) {
            if (stop) { log("Stopped by you"); break }
            val big = n == 1 && rounds > 1
            val r = round(null, direct, if (big) 500 else 20, if (big) 200 else 10)
            all += r
            log("Round $n/$rounds: " + (r.error?.let { "FAILED, $it. " } ?: "") + listOfNotNull(
                r.join?.let { "joined %.1fs".format(it) }, r.start?.let { "data started %.1fs".format(it) },
                r.up?.let { "to Mac %.0f MB/s".format(it) }, r.down?.let { "to phone %.0f MB/s".format(it) },
                r.back?.let { "Mac Wi-Fi back %.1fs (%s)".format(it, r.backHow) },
                r.keptWifi?.let { if (it) "phone kept Wi-Fi" else "phone lost Wi-Fi" }).joinToString(", "))
            if (n < rounds) Thread.sleep(3000)
        }
        fun mid(v: List<Double>) = if (v.isEmpty()) "-" else "%.1f".format(v.sorted()[v.size / 2])
        val m = all.size
        log("RESULT: transfers ${all.count { it.up != null }}/$m, start median ${mid(all.mapNotNull { it.start })}s, " +
            "best to Mac ${all.mapNotNull { it.up }.maxOrNull()?.toInt() ?: "-"} MB/s, best to phone ${all.mapNotNull { it.down }.maxOrNull()?.toInt() ?: "-"} MB/s" +
            if (direct) ", Mac Wi-Fi back ${all.count { it.back != null }}/$m, median ${mid(all.mapNotNull { it.back })}s" else "")
    }

    private fun onWake(dev: BluetoothDevice) {
        val screen = getSystemService(PowerManager::class.java).isInteractive
        log("Woken by the Mac, screen ${if (screen) "on" else "off"}")
        val link = Link(this)
        var round = false
        try {
            link.connect(dev)
            link.send(JSONObject().put("op", "woke").put("screen", screen))
            round = link.await(10, "ok").optBoolean("round")
        } finally { link.close() }
        if (round) {
            Thread.sleep(1500)
            val r = round(null, true, 20, 10)
            log("Transfer after wake: " + (r.error ?: "OK, data started %.1fs".format(r.start ?: 0.0)))
        }
    }

    private fun onWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { val k = cm.getNetworkCapabilities(it)
            k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && k.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
    }

    private fun random(n: Int): String {
        val a = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"; val r = SecureRandom()
        return String(CharArray(n) { a[r.nextInt(a.length)] })
    }

    private fun round(dev: BluetoothDevice?, direct: Boolean, upMb: Int, downMb: Int): Result {
        val r = Result()
        val t0 = System.nanoTime()
        fun since(t: Long = t0) = (System.nanoTime() - t) / 1e9
        val link = Link(this)
        var net: Direct? = null
        val hadWifi = onWifi()
        var asked = false
        try {
            link.connect(dev ?: link.find())
            val token = random(32)
            val hosts = ArrayList<String>()
            val port: Int
            if (direct) {
                net = Direct(this)
                val name = "DIRECT-FL-" + random(6); val pass = random(16)
                val mhz = net.open(name, pass)
                log("Phone network open on $mhz MHz after %.1fs".format(since()))
                asked = true
                link.send(JSONObject().put("op", "join").put("ssid", name).put("pass", pass).put("token", token))
                val j = link.await(100, "joined")
                r.join = since(); hosts += j.getString("ip"); port = j.getInt("port")
                log("Mac: ${j.optString("note")}")
            } else {
                link.send(JSONObject().put("op", "here").put("token", token))
                val j = link.await(10, "addr")
                j.getString("ips").split(",").filter { it.isNotBlank() }.forEach { hosts += it }; port = j.getInt("port")
            }
            val s = dial(hosts, port, if (direct) 8000 else 1500)
            s.use { transfer(it, token, upMb, downMb, r) { r.start = since() } }
            if (direct && hadWifi) r.keptWifi = onWifi()
        } catch (e: Exception) { r.error = e.message ?: e.toString() }
        // Always tidy up, and always let the Mac get its Wi-Fi back.
        if (asked) runCatching { link.send(JSONObject().put("op", "done")) }
        runCatching { net?.close(); net?.release() }
        if (asked) try {
            val b = link.await(90, "back")
            if (b.optBoolean("ok")) { r.back = b.getDouble("s"); r.backHow = b.optString("how") }
            else r.error = listOfNotNull(r.error, "Mac Wi-Fi: ${b.optString("how")}").joinToString("; ")
        } catch (e: Exception) { r.error = listOfNotNull(r.error, "after: ${e.message}").joinToString("; ") }
        link.close()
        return r
    }

    private fun dial(hosts: List<String>, port: Int, ms: Int): Socket {
        var last: Exception = IOException("Mac has no network address")
        for (h in hosts) repeat(2) {
            val s = Socket()
            try { s.tcpNoDelay = true; s.connect(InetSocketAddress(h, port), ms); s.soTimeout = 20_000; return s }
            catch (e: Exception) { last = IOException("cannot reach Mac at $h: ${e.message}"); runCatching { s.close() }; Thread.sleep(200) }
        }
        throw last
    }

    private fun transfer(s: Socket, token: String, upMb: Int, downMb: Int, r: Result, started: () -> Unit) {
        val out = DataOutputStream(s.getOutputStream()); val inp = DataInputStream(s.getInputStream())
        val buf = ByteArray(256 * 1024).also { SecureRandom().nextBytes(it) }
        out.write(token.toByteArray()); out.writeLong(upMb.toLong() * MB); out.writeLong(downMb.toLong() * MB); out.flush()
        if (inp.read() != 1) throw IOException("Mac refused the connection")
        started()
        var t = System.nanoTime(); var left = upMb.toLong() * MB
        while (left > 0) { val n = minOf(left, buf.size.toLong()).toInt(); out.write(buf, 0, n); left -= n }
        out.flush()
        if (inp.read() != 2) throw IOException("Mac did not confirm the data")
        r.up = upMb / ((System.nanoTime() - t) / 1e9)
        t = System.nanoTime(); left = downMb.toLong() * MB
        while (left > 0) { val n = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (n < 0) throw IOException("Mac closed early"); left -= n }
        r.down = downMb / ((System.nanoTime() - t) / 1e9)
        out.write(3); out.flush()
    }
}
