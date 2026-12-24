package app.flash

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import app.flash.core.*
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

val SERVICE: UUID = UUID.fromString("F1A50011-5C0E-4B7A-9E55-0F1A5B000002")
val WAKE: UUID = UUID.fromString("F1A50012-5C0E-4B7A-9E55-0F1A5B000002")
val CTRL: UUID = UUID.fromString("F1A50013-5C0E-4B7A-9E55-0F1A5B000002")
val EVT: UUID = UUID.fromString("F1A50014-5C0E-4B7A-9E55-0F1A5B000002")
// Short ids for adverts: they fit even when another Mac app is advertising too. The long ones are from the first version.
private val HERE16: UUID = UUID.fromString("0000F1A5-0000-1000-8000-00805F9B34FB")
private val CALL16: UUID = UUID.fromString("0000F1A6-0000-1000-8000-00805F9B34FB")
val HERE = arrayOf(HERE16, SERVICE)
val CALLING = arrayOf(CALL16, WAKE)
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

class Trouble(val kind: Kind, detail: String = kind.name) : IOException(detail) {
    enum class Kind { BLUETOOTH_OFF, WIFI_OFF, NOT_FOUND, NOT_PAIRED, NETWORK, JOIN, DECLINED, MAC_FULL, PHONE_FULL, FILE, OLD_VERSION, LOST, OTHER }
}

fun filters(vararg u: UUID) = u.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }

/** Encrypted Bluetooth LE link to the Mac. Calls block, so use a worker thread. */
@SuppressLint("MissingPermission")
class Link(private val c: Context) {
    private val adapter: BluetoothAdapter? = c.getSystemService(BluetoothManager::class.java).adapter
    private var gatt: BluetoothGatt? = null
    private var ctrl: BluetoothGattCharacteristic? = null
    private val steps = LinkedBlockingQueue<Pair<String, Int>>()
    private val events = LinkedBlockingQueue<JSONObject>()
    private val env = Envelope()
    private var join = Joiner()
    @Volatile private var mtu = 23
    @Volatile var stopped = false; private set

    private val cb = object : BluetoothGattCallback() {
        private fun old(g: BluetoothGatt) = gatt != null && g !== gatt
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (old(g)) return
            if (state == BluetoothProfile.STATE_CONNECTED) steps.add("connected" to status)
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { steps.add("lost" to status); events.add(JSONObject().put("ev", "lost")) }
        }
        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) { mtu = m; steps.add("mtu" to status) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { steps.add("services" to status) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { steps.add("notify" to status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) { steps.add("write" to status) }
        @Deprecated("Used below Android 13") override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") if (android.os.Build.VERSION.SDK_INT < 33) got(ch.value ?: return)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = got(value)
        private fun got(v: ByteArray) {
            try { synchronized(env) { join.add(v)?.let { events.add(env.open(it)) } } }
            catch (e: Exception) { events.add(JSONObject().put("ev", "lost").put("why", e.message)) }
        }
    }

    private fun step(name: String, seconds: Long) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val s = steps.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw Trouble(Trouble.Kind.LOST, "Bluetooth: no '$name'")
            if (stopped) throw Cancelled()
            if (s.first == "lost") throw Trouble(Trouble.Kind.LOST, "Bluetooth: lost at '$name' (${s.second})")
            if (s.first == name) { if (s.second != 0) throw Trouble(Trouble.Kind.LOST, "Bluetooth: '$name' failed (${s.second})"); return }
        }
    }

    /** What the last search saw, for a useful message when nothing is found. */
    var seenDevices = 0; private set
    private val notOurs = HashSet<String>()
    /** Devices that might be the Mac. They get two tries, not a whole search. */
    private val guesses = HashSet<String>()
    /** The search itself ran out, as opposed to a device that turned out not to be ours. */
    var missed = false; private set

    /**
     * Finds the Mac. When other Mac apps use Bluetooth too, macOS can push Flash's id into an area only Apple devices read.
     * Such adverts are recognisable but nameless, so those devices are tried one by one if nothing better turns up.
     */
    fun find(seconds: Long, calm: Boolean = false): BluetoothDevice {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: throw Trouble(Trouble.Kind.BLUETOOTH_OFF)
        val found = LinkedBlockingQueue<BluetoothDevice>()
        val all = java.util.concurrent.ConcurrentHashMap<String, Boolean>(); val maybe = java.util.concurrent.ConcurrentHashMap<String, Pair<BluetoothDevice, Int>>()
        val failed = java.util.concurrent.atomic.AtomicInteger()
        val scan = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                all[r.device.address] = true
                val ids = r.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                if (ids.any { it in HERE || it in CALLING }) found.add(r.device)
                else if (r.scanRecord?.getManufacturerSpecificData(0x004C)?.firstOrNull() == 1.toByte()) maybe[r.device.address] = r.device to r.rssi
            }
            override fun onScanFailed(code: Int) { failed.set(code); android.util.Log.w("Flash", "scan failed $code") }
        }
        // With the screen on everything is looked at; Android only allows filtered searches with it off.
        val on = c.getSystemService(android.os.PowerManager::class.java).isInteractive
        fun start() = scanner.startScan(if (on) null else filters(*HERE, *CALLING), ScanSettings.Builder().setScanMode(if (calm) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
        start(); var again = 0
        try {
            for (n in 1..(seconds * 5).toInt()) {
                if (stopped) throw Cancelled()
                found.poll(200, TimeUnit.MILLISECONDS)?.let { return it }
                // Android refuses an app that starts searches too often. It allows them again a little later.
                if (failed.get() != 0 && ++again >= 35) { again = 0; failed.set(0); runCatching { scanner.stopScan(scan) }; start() }
                if (n > 25) maybe.values.filter { it.first.address !in notOurs }.maxByOrNull { it.second }?.let { guesses += it.first.address; return it.first }
            }
            missed = true
            throw Trouble(Trouble.Kind.NOT_FOUND, if (failed.get() != 0) "code ${failed.get()}" else "${all.size}")
        } finally { seenDevices = all.size; runCatching { scanner.stopScan(scan) } }
    }

    fun connect(d: BluetoothDevice) {
        var last: Exception? = null
        repeat(3) { n ->
            if (stopped) throw Cancelled()
            try {
                drop(); steps.clear(); events.clear(); env.reset(); join = Joiner(); mtu = 23
                // A Mac also offers classic Bluetooth, which has no Flash service, so ask for LE.
                val g = d.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE); gatt = g
                step("connected", 12); g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.requestMtu(517); step("mtu", 5)
                g.discoverServices(); step("services", 10)
                val s = g.getService(SERVICE) ?: run {
                    // The phone may hold an old copy of the Mac's service list.
                    runCatching { g.javaClass.getMethod("refresh").invoke(g) }; Thread.sleep(600)
                    g.discoverServices(); step("services", 10)
                    g.getService(SERVICE) ?: run { notOurs += d.address; throw Trouble(Trouble.Kind.NOT_FOUND, "$seenDevices") }
                }
                ctrl = s.getCharacteristic(CTRL); val e = s.getCharacteristic(EVT)
                g.setCharacteristicNotification(e, true)
                val x = e.getDescriptor(CCCD); val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (android.os.Build.VERSION.SDK_INT >= 33) g.writeDescriptor(x, on) else @Suppress("DEPRECATION") { x.value = on; g.writeDescriptor(x) }
                step("notify", 5)
                guesses -= d.address
                return
            } catch (x: Cancelled) { throw x } catch (x: Exception) {
                if (d.address in guesses && n == 1) notOurs += d.address
                if (d.address in notOurs) { drop(); throw Trouble(Trouble.Kind.NOT_FOUND, "$seenDevices") }
                last = x; drop(); Thread.sleep(400L * (n + 1)) }
        }
        throw last!!
    }

    @Synchronized fun send(j: JSONObject) {
        val g = gatt ?: throw Trouble(Trouble.Kind.LOST, "not connected"); val ch = ctrl!!
        val m = synchronized(env) { env.wrap(j) }
        for (part in Chunks.split(m, minOf(mtu - 3, 500))) {
            val ok = if (android.os.Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(ch, part, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            else @Suppress("DEPRECATION") { ch.value = part; g.writeCharacteristic(ch) }
            if (!ok) throw Trouble(Trouble.Kind.LOST, "Bluetooth: write refused")
            step("write", 8)
        }
    }

    fun await(seconds: Long, vararg names: String): JSONObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val e = events.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw Trouble(Trouble.Kind.LOST, "Mac did not answer '${names.first()}'")
            if (stopped) throw Cancelled()
            when (val n = e.optString("ev")) {
                in names -> return e
                "lost" -> throw Trouble(Trouble.Kind.LOST, "Bluetooth link lost")
                "cancel" -> throw Cancelled()
                "no" -> throw Trouble(runCatching { Trouble.Kind.valueOf(e.optString("kind")) }.getOrDefault(Trouble.Kind.OTHER), e.optString("why", n))
            }
        }
    }
    /** The name of the next message, if one comes within [ms]. */
    fun listen(ms: Long): String? = events.poll(ms, TimeUnit.MILLISECONDS)?.optString("ev")
    /** After a broken transfer: did the Mac cancel, or say why? */
    fun reason() { while (true) { val e = events.poll(700, TimeUnit.MILLISECONDS) ?: return; when (e.optString("ev")) { "cancel" -> throw Cancelled()
        "no" -> throw Trouble(runCatching { Trouble.Kind.valueOf(e.optString("kind")) }.getOrDefault(Trouble.Kind.OTHER), e.optString("why")) } } }

    /** Proves to each other that they are paired, then encrypts everything after. */
    fun hello(m: Mac): Session {
        val nP = Crypto.random(16)
        send(JSONObject().put("op", "hello").put("v", 1).put("id", m.id).put("n", Crypto.hex(nP)))
        val h = await(8, "hello")
        val s = Session(m.secret, nP, Crypto.unhex(h.getString("n")))
        if (!Crypto.same(s.proof("mac"), Crypto.unhex(h.getString("mac")))) throw Trouble(Trouble.Kind.NOT_PAIRED)
        send(JSONObject().put("op", "auth").put("mac", Crypto.hex(s.proof("phone"))))
        synchronized(env) { env.secure(s.key("ble p2m"), s.key("ble m2p")) }
        return s
    }

    fun quiet(on: Boolean) { runCatching { gatt?.requestConnectionPriority(if (on) BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER else BluetoothGatt.CONNECTION_PRIORITY_HIGH) } }
    fun stop() { stopped = true; steps.add("stopped" to 0); events.add(JSONObject().put("ev", "stopped")) }
    private fun drop() { gatt?.let { runCatching { it.disconnect() }; runCatching { it.close() } }; gatt = null }
    fun close() = drop()
}

/** First time setup with a Mac. The same six digits appear on both screens. */
class Pairing(private val c: Context) {
    private val link = Link(c)
    lateinit var name: String; private set
    private lateinit var secret: ByteArray

    /** Keeps trying for a minute. Android quietly ignores apps that scan too often, so a Mac that was seen once is reused. */
    fun find(seen: (String) -> Unit): String {
        val end = System.currentTimeMillis() + 60_000; var mac: BluetoothDevice? = null; var bad = 0
        while (true) try {
            val d = mac ?: link.find(25).also { mac = it; seen("Mac found. Connecting") }
            link.connect(d); link.send(JSONObject().put("op", "who"))
            val w = link.await(10, "who"); name = w.getString("name")
            if (w.optBoolean("paired")) throw Trouble(Trouble.Kind.DECLINED, name)
            if (!w.optBoolean("open")) throw Trouble(Trouble.Kind.OLD_VERSION, name)
            return name
        } catch (e: Cancelled) { throw e } catch (e: Exception) {
            android.util.Log.w("Flash", "pairing: ${e.message}", e); link.close()
            val k = (e as? Trouble)?.kind
            if (k in listOf(Trouble.Kind.BLUETOOTH_OFF, Trouble.Kind.DECLINED, Trouble.Kind.OLD_VERSION) || System.currentTimeMillis() > end) throw e
            if (k == Trouble.Kind.NOT_FOUND || (mac != null && ++bad % 3 == 0)) mac = null
            Thread.sleep(2000)
        }
    }
    fun digits(): String {
        val k = Crypto.newKeys(); val pk = Crypto.encode(k.public); val nP = Crypto.random(16)
        link.send(JSONObject().put("op", "pair").put("v", 1).put("name", phoneName(c)).put("commit", Crypto.hex(Crypto.commit(pk, nP))))
        val m = link.await(10, "pairkey"); val pkM = Crypto.unhex(m.getString("pk")); val nM = Crypto.unhex(m.getString("n"))
        link.send(JSONObject().put("op", "reveal").put("pk", Crypto.hex(pk)).put("n", Crypto.hex(nP)))
        secret = Crypto.pairSecret(Crypto.agree(k.private, Crypto.decode(pkM)), nP, nM)
        return Crypto.code(pk, pkM, nP, nM)
    }
    /** The user said the digits match here. Waits for the same on the Mac. */
    fun confirm() {
        link.send(JSONObject().put("op", "ok").put("mac", Crypto.hex(Crypto.hmac(secret, "phone ok".toByteArray()))))
        val r = link.await(120, "ok")
        if (!Crypto.same(Crypto.unhex(r.getString("mac")), Crypto.hmac(secret, "mac ok".toByteArray()))) throw Trouble(Trouble.Kind.NOT_PAIRED)
        Store.pair(Mac(Crypto.pairId(secret), name, secret, System.currentTimeMillis()))
        close()
    }
    fun reject() { runCatching { link.send(JSONObject().put("op", "no")) }; close() }
    fun close() { link.stop(); link.close() }
}

fun phoneName(c: Context): String = android.provider.Settings.Global.getString(c.contentResolver, android.provider.Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
