package app.flash.proof

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

val SERVICE: UUID = UUID.fromString("F1A50001-5C0E-4B7A-9E55-0F1A5B000001")
val WAKE: UUID = UUID.fromString("F1A50002-5C0E-4B7A-9E55-0F1A5B000001")
val CTRL: UUID = UUID.fromString("F1A50003-5C0E-4B7A-9E55-0F1A5B000001")
val EVT: UUID = UUID.fromString("F1A50004-5C0E-4B7A-9E55-0F1A5B000001")
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Bluetooth LE link to the Mac. Every call blocks, so use it from a worker thread. */
@SuppressLint("MissingPermission")
class Link(private val c: Context) {
    private val adapter = c.getSystemService(BluetoothManager::class.java).adapter
    private var gatt: BluetoothGatt? = null
    private var ctrl: BluetoothGattCharacteristic? = null
    private val steps = LinkedBlockingQueue<Pair<String, Int>>()
    private val events = LinkedBlockingQueue<JSONObject>()

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (g !== gatt && gatt != null) return
            if (state == BluetoothProfile.STATE_CONNECTED) steps.add("connected" to status)
            else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                steps.add("lost" to status)
                events.add(JSONObject().put("ev", "lost").put("status", status))
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { steps.add("mtu" to status) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { steps.add("services" to status) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { steps.add("notify" to status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) { steps.add("write" to status) }
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            runCatching { events.add(JSONObject(String(value))) }
        }
    }

    private fun step(name: String, seconds: Long) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val s = steps.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw IOException("Bluetooth: no '$name' in ${seconds}s")
            if (s.first == "lost") throw IOException("Bluetooth: link lost at '$name' (${s.second})")
            if (s.first == name) { if (s.second != 0) throw IOException("Bluetooth: '$name' failed (${s.second})"); return }
        }
    }

    fun find(seconds: Long = 15): BluetoothDevice {
        if (!adapter.isEnabled) throw IOException("Bluetooth is off")
        val found = LinkedBlockingQueue<BluetoothDevice>()
        val scan = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) { found.add(r.device) }
        }
        val filters = listOf(SERVICE, WAKE).map { ScanFilter.Builder().setServiceUuid(android.os.ParcelUuid(it)).build() }
        val scanner = adapter.bluetoothLeScanner ?: throw IOException("Bluetooth is off")
        scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
        try { return found.poll(seconds, TimeUnit.SECONDS) ?: throw IOException("Mac not found over Bluetooth") }
        finally { runCatching { scanner.stopScan(scan) } }
    }

    fun connect(device: BluetoothDevice) {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                close(); steps.clear(); events.clear()
                // TRANSPORT_LE matters: a Mac also offers classic Bluetooth, which has no Flash service.
                val g = device.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE)
                gatt = g
                step("connected", 12)
                g.requestMtu(517); step("mtu", 5)
                g.discoverServices(); step("services", 10)
                val s = g.getService(SERVICE)
                if (s == null) {
                    // The phone may hold an old copy of the Mac's service list.
                    runCatching { g.javaClass.getMethod("refresh").invoke(g) }
                    throw IOException("Bluetooth: Flash service missing")
                }
                ctrl = s.getCharacteristic(CTRL)
                val e = s.getCharacteristic(EVT)
                g.setCharacteristicNotification(e, true)
                g.writeDescriptor(e.getDescriptor(CCCD), BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                step("notify", 5)
                return
            } catch (x: Exception) { last = x; close(); Thread.sleep(400L * (attempt + 1)) }
        }
        throw last!!
    }

    fun send(j: JSONObject) {
        val g = gatt ?: throw IOException("Bluetooth: not connected")
        val r = g.writeCharacteristic(ctrl!!, j.toString().toByteArray(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        if (r != BluetoothStatusCodes.SUCCESS) throw IOException("Bluetooth: write refused ($r)")
        step("write", 8)
    }

    /** Waits for one of the named events, or throws when the Mac reports a failure. */
    fun await(seconds: Long, vararg names: String): JSONObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val e = events.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw IOException("Mac did not answer '${names.first()}' in ${seconds}s")
            val n = e.optString("ev")
            if (n in names) return e
            if (n == "lost") throw IOException("Bluetooth link lost")
            if (n == "fail") throw IOException("Mac: ${e.optString("why")}")
        }
    }

    fun close() { gatt?.let { runCatching { it.disconnect() }; runCatching { it.close() } }; gatt = null }
}
