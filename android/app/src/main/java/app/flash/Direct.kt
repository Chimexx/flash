package app.flash

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.*
import android.os.Looper
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The private network the phone hosts. */
@SuppressLint("MissingPermission")
class Direct(private val c: Context) {
    private val p2p = c.getSystemService(WifiP2pManager::class.java)
    lateinit var name: String; private set
    lateinit var pass: String; private set
    var mhz = 0; private set
    private val ch = p2p.initialize(c, Looper.getMainLooper(), null) ?: throw IOException("Wi-Fi Direct unavailable")

    private fun act(f: (WifiP2pManager.ActionListener) -> Unit): Int {
        val r = CompletableFuture<Int>()
        f(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { r.complete(-1) }
            override fun onFailure(reason: Int) { r.complete(reason) }
        })
        return r.get(10, TimeUnit.SECONDS)
    }

    private fun group(): WifiP2pGroup? {
        val r = CompletableFuture<WifiP2pGroup?>()
        p2p.requestGroupInfo(ch) { r.complete(it) }
        return r.get(5, TimeUnit.SECONDS)
    }

    /** Returns the channel frequency in MHz. */
    fun open(name: String, pass: String): Int {
        this.name = name; this.pass = pass
        if (!c.getSystemService(WifiManager::class.java).isWifiEnabled) throw Trouble(Trouble.Kind.WIFI_OFF)
        close()
        var reason = 0
        for (band in listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO)) {
            val cfg = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(pass)
                .setGroupOperatingBand(band).enablePersistentMode(false).build()
            reason = act { p2p.createGroup(ch, cfg, it) }
            if (reason == -1) {
                val end = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < end) {
                    val g = group()
                    if (g != null && g.networkName == name) { mhz = g.frequency; return mhz }
                    Thread.sleep(100)
                }
            }
            runCatching { close() }
            Thread.sleep(700)
        }
        throw Trouble(Trouble.Kind.NETWORK, "Phone network, reason $reason")
    }

    fun close() {
        if (group() == null) return
        act { p2p.removeGroup(ch, it) }
        val end = System.currentTimeMillis() + 4_000
        while (group() != null && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    /** Removes a network Flash left open, for example after the phone ended it in the middle of a transfer. */
    fun sweep() { runCatching { if (group()?.networkName?.startsWith("DIRECT-FL-") == true) close() }; release() }
    fun release() { ch.close() }
}
