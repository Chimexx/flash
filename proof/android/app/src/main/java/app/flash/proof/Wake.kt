package app.flash.proof

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.ParcelUuid
import android.os.SystemClock

/** A system-held scan that wakes the app when the Mac asks, even if the app is closed. */
object Wake {
    @SuppressLint("MissingPermission")
    fun arm(c: Context): String {
        val scanner = c.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner ?: return "Bluetooth is off"
        val pi = PendingIntent.getBroadcast(c, 1, Intent(c, WakeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        return try {
            runCatching { scanner.stopScan(pi) }
            val code = scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(WAKE)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), pi)
            if (code == 0) "ready" else "scan error $code"
        } catch (e: SecurityException) { "permission missing" }
    }
}

class WakeReceiver : BroadcastReceiver() {
    companion object { private var last = 0L }
    override fun onReceive(c: Context, i: Intent) {
        val err = i.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (err != 0) { Report.add(c, "Wake scan error $err"); return }
        val hit = i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)?.firstOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        if (TestService.busy.get() || (last != 0L && now - last < 8_000)) return
        last = now
        try { c.startForegroundService(TestService.intent(c, "wake").putExtra("device", hit.device)) }
        catch (e: Exception) { Report.add(c, "Woken, but Android blocked the service: ${e.javaClass.simpleName}") }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { Report.add(c, "Restarted, wake scan: ${Wake.arm(c)}") }
}
