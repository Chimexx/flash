package app.flash.proof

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
        if (!c.getSystemService(WifiManager::class.java).isWifiEnabled) throw IOException("Wi-Fi is off on the phone")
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
                    if (g != null && g.networkName == name) return g.frequency
                    Thread.sleep(100)
                }
            }
            runCatching { close() }
            Thread.sleep(700)
        }
        throw IOException("Phone could not open its network (reason $reason)")
    }

    fun close() {
        if (group() == null) return
        act { p2p.removeGroup(ch, it) }
        val end = System.currentTimeMillis() + 4_000
        while (group() != null && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    fun release() { ch.close() }
}
