package app.flash

import app.flash.core.Names
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.*
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Size
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

class App : Application() { override fun onCreate() { super.onCreate(); Store.init(this); Notes.init(this); Share.publish(this); Wake.arm(this, soon = true) } }

/** Puts the Mac itself in the share sheet, next to people. */
object Share {
    fun publish(c: Context) = runCatching {
        val m = Store.mac.value
        if (m == null) { ShortcutManagerCompat.removeAllDynamicShortcuts(c); ShortcutManagerCompat.removeLongLivedShortcuts(c, listOf("mac")); return@runCatching }
        ShortcutManagerCompat.pushDynamicShortcut(c, ShortcutInfoCompat.Builder(c, "mac").setShortLabel(m.name).setLongLived(true).setRank(0)
            .setIcon(IconCompat.createWithResource(c, R.drawable.ic_mac)).setCategories(setOf("app.flash.MAC")).setPerson(Person.Builder().setName(m.name).setImportant(true).build())
            .setIntent(Intent(c, MainActivity::class.java).setAction(Intent.ACTION_VIEW)).build())
    }
    fun used(c: Context) { ShortcutManagerCompat.reportShortcutUsed(c, "mac") }
}

/** A scan held by Android itself. It wakes Flash when the Mac asks, even if the app is closed. */
object Wake {
    private var armed = 0L
    /** [soon]: skip it if this was done moments ago. Android counts every start against a small allowance. */
    @SuppressLint("MissingPermission")
    fun arm(c: Context, soon: Boolean = false) {
        val now = SystemClock.elapsedRealtime(); if (soon && armed != 0L && now - armed < 60_000) return
        if (Store.mac.value == null) return
        ListenJob.plan(c)
        val s = runCatching { c.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner }.getOrNull() ?: return
        val pi = PendingIntent.getBroadcast(c, 1, Intent(c, WakeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        runCatching {
            runCatching { s.stopScan(pi) }
            s.startScan(filters(*CALLING), ScanSettings.Builder().setScanMode(if (Store.always.value) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER).build(), pi); armed = now
        }
    }
}
class WakeReceiver : BroadcastReceiver() {
    companion object { private var last = 0L }
    override fun onReceive(c: Context, i: Intent) {
        val r = (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
            else @Suppress("DEPRECATION") i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT))?.firstOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        if (FlashService.busy || (last != 0L && now - last < 6_000)) return
        last = now
        runCatching { c.startForegroundService(FlashService.intent(c, "run").putExtra("device", r.device)) }
            .onFailure { Notes.trouble(c, Live(false, "Files from your Mac", Phase.FAILED, trouble = Trouble.Kind.OTHER, detail = "Android blocked Flash in the background")) }
    }
}
/** Starts the listening again every so often. Android drops it when Bluetooth is turned off, and tells no closed app when it is back. */
class ListenJob : android.app.job.JobService() {
    companion object { fun plan(c: Context) = runCatching {
        val js = c.getSystemService(android.app.job.JobScheduler::class.java); if (js.getPendingJob(1) != null) return@runCatching
        js.schedule(android.app.job.JobInfo.Builder(1, ComponentName(c, ListenJob::class.java)).setPeriodic(15 * 60_000L).setPersisted(true).build()) } }
    override fun onStartJob(p: android.app.job.JobParameters): Boolean { if (!FlashService.busy) Wake.arm(this); return false }
    override fun onStopJob(p: android.app.job.JobParameters) = false
}
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { Wake.arm(c, soon = i.action == android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED); Share.publish(c) }
}
class SendTile : TileService() {
    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val i = Intent(this, MainActivity::class.java).setAction("pick").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (android.os.Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 5, i, PendingIntent.FLAG_IMMUTABLE)) else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}
class ActionReceiver : BroadcastReceiver() {
    companion object {
        fun pending(c: Context, a: String, data: ArrayList<Uri>?, note: Int = 0): PendingIntent = PendingIntent.getBroadcast(c, note * 10 + a.hashCode() % 9,
            Intent(c, ActionReceiver::class.java).setAction(a).putExtra("note", note).putParcelableArrayListExtra("uris", data), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "cancel" -> Flash.cancel(c)
            "yes" -> FlashService.answers.offer(true)
            "no" -> FlashService.answers.offer(false)
            "retry" -> { c.getSystemService(NotificationManager::class.java).cancel(2); Flash.retry(c) }
            "copy" -> c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Flash", i.getStringExtra("text")))
            "delete" -> {
                @Suppress("DEPRECATION") i.getParcelableArrayListExtra<Uri>("uris")?.forEach { runCatching { c.contentResolver.delete(it, null, null) } }
                c.getSystemService(NotificationManager::class.java).cancel(i.getIntExtra("note", 0))
            }
        }
    }
}

object Notes {
    const val QUIET = "progress"; private const val NEWS = "arrived"
    private var next = 100
    private const val BLUE = 0xFF1F5EFF.toInt()
    fun init(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
        NotificationChannel(QUIET, "Sending and receiving", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        NotificationChannel(NEWS, "Files that arrive", NotificationManager.IMPORTANCE_HIGH)))
    private fun nm(c: Context) = c.getSystemService(NotificationManager::class.java)
    private fun base(c: Context) = Notification.Builder(c, NEWS).setSmallIcon(R.drawable.ic_bolt).setColor(BLUE).setAutoCancel(true)
    private fun act(t: String, p: PendingIntent) = Notification.Action.Builder(null, t, p).build()

    fun arrived(c: Context, name: String, bytes: Long, from: String, got: List<Pair<Uri, String>>) {
        if (got.isEmpty()) return
        val title = Names.show(name)
        val id = next++; val uris = ArrayList(got.map { it.first }.take(200)); val one = got.size == 1
        val view = PendingIntent.getActivity(c, id * 10 + 7, open(c, got), PendingIntent.FLAG_IMMUTABLE)
        val type = if (got.all { it.second.startsWith("image/") }) "image/*" else if (one) got[0].second else "*/*"
        val send = Intent(if (one) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (one) send.putExtra(Intent.EXTRA_STREAM, uris[0]) else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.clipData = ClipData("files", arrayOf(type), ClipData.Item(uris[0])).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        val b = base(c).setContentTitle(if (one) title else "$title arrived").setContentText("From $from, ${size(bytes)}").setContentIntent(view)
            .addAction(act("Open", view)).addAction(act("Share", PendingIntent.getActivity(c, id * 10 + 8, Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)))
            .addAction(act("Delete", ActionReceiver.pending(c, "delete", uris, id)))
        if (got[0].second.startsWith("image/") || got[0].second.startsWith("video/")) runCatching { c.contentResolver.loadThumbnail(uris[0], Size(512, 512), null) }.getOrNull()?.let { b.setLargeIcon(Icon.createWithBitmap(it)) }
        nm(c).notify(id, b.build())
    }
    fun open(c: Context, got: List<Pair<Uri, String>>): Intent {
        val i = if (got.size == 1 || got.all { it.second.startsWith("image/") || it.second.startsWith("video/") }) Intent(Intent.ACTION_VIEW).setDataAndType(got[0].first, got[0].second)
        else Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
        return i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    fun text(c: Context, t: String, from: String) {
        val id = next++; val link = Regex("https?://\\S+").matches(t.trim())
        val copy = PendingIntent.getBroadcast(c, id * 10 + 6, Intent(c, ActionReceiver::class.java).setAction("copy").putExtra("text", t), PendingIntent.FLAG_IMMUTABLE)
        val b = base(c).setContentTitle(if (link) "Link from $from" else "Text from $from").setContentText(t.trim()).setStyle(Notification.BigTextStyle().bigText(t.trim()))
        if (link) { val v = PendingIntent.getActivity(c, id * 10 + 7, Intent(Intent.ACTION_VIEW, Uri.parse(t.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE); b.setContentIntent(v).addAction(act("Open", v)) } else b.setContentIntent(copy)
        nm(c).notify(id, b.addAction(act("Copy", copy)).build())
    }
    fun ask(c: Context, title: String, from: String, bytes: Long, pic: android.graphics.Bitmap?) = nm(c).notify(3, base(c).setAutoCancel(false).setContentTitle("Receive ${Names.show(title)}?").setContentText(if (bytes > 0) "From $from, ${size(bytes)}" else "From $from")
        .apply { if (pic != null) setLargeIcon(Icon.createWithBitmap(pic)) }
        .addAction(act("Receive", ActionReceiver.pending(c, "yes", null))).addAction(act("No", ActionReceiver.pending(c, "no", null))).setTimeoutAfter(90_000).build())
    fun clearAsk(c: Context) = nm(c).cancel(3)
    fun trouble(c: Context, l: Live) {
        val (h, s) = Words.trouble(l)
        val b = base(c).setContentTitle(h).setContentText(s).setStyle(Notification.BigTextStyle().bigText(s))
        if (l.toMac) b.addAction(act("Try again", ActionReceiver.pending(c, "retry", null)))
        nm(c).notify(2, b.build())
    }
}

/** All the wording for problems, in one place. */
object Words {
    fun trouble(l: Live): Pair<String, String> = when (l.trouble) {
        Trouble.Kind.WIFI_OFF -> "Wi-Fi is off on your phone" to "Flash needs it to reach your Mac directly. It will not use your mobile data."
        Trouble.Kind.BLUETOOTH_OFF -> "Bluetooth is off on your phone" to "Flash uses it to find your Mac."
        Trouble.Kind.NOT_FOUND -> "Your Mac did not answer" to "Check that it is awake and close, with Bluetooth on and Flash in its menu bar."
        Trouble.Kind.NOT_PAIRED -> "Pair your Mac again" to "This phone and Mac no longer recognise each other. Unpair both, then set up again."
        Trouble.Kind.JOIN -> "Your Mac could not connect" to "Check that Wi-Fi is on and Location is allowed for Flash on the Mac, then try again."
        Trouble.Kind.NETWORK -> "Your phone could not open its network" to "Turn off your phone's hotspot if it is on, then try again."
        Trouble.Kind.DECLINED -> "Not accepted on your Mac" to "Someone chose not to receive it."
        Trouble.Kind.MAC_FULL -> "Your Mac is full" to "Free some space, then try again."
        Trouble.Kind.PHONE_FULL -> "Your phone is full" to "Free some space, then send it again."
        Trouble.Kind.FILE -> "That file could not be sent" to "${l.detail.trimEnd('.').ifEmpty { "It may have been moved or deleted" }}. Pick it again."
        Trouble.Kind.OLD_VERSION -> "Update Flash" to "Your phone and Mac have different versions."
        else -> "The connection dropped" to "Keep both devices close. Flash carries on from where it stopped."
    }
    fun moving(l: Live) = listOfNotNull("${size(l.sent)} of ${size(l.total)}", l.speed.takeIf { it > 0 }?.let(::pace), l.left?.let { if (it >= 90) "${(it + 30) / 60} min left" else "$it s left" }).joinToString(", ")
    fun button(k: Trouble.Kind?) = when (k) { Trouble.Kind.WIFI_OFF -> "Turn on Wi-Fi"; Trouble.Kind.BLUETOOTH_OFF -> "Turn on Bluetooth"; Trouble.Kind.NOT_PAIRED -> "Open Flash"; else -> "Try again" }
}
/** Speed, with a decimal where it matters. */
fun pace(b: Long): String = if (b in 100_000 until 10_000_000) "%.1f MB/s".format(b / 1e6) else size(b) + "/s"
fun size(b: Long): String = when { b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9); b >= 1_000_000 -> "${Math.round(b / 1e6)} MB"; b >= 1000 -> "${Math.round(b / 1e3)} KB"; else -> "$b bytes" }
fun ago(t: Long, now: Long = System.currentTimeMillis()): String { val m = (now - t) / 60_000; return when {
    m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 60 * 12 -> "${m / 60} hr ago"
    android.text.format.DateUtils.isToday(t) -> "today"; android.text.format.DateUtils.isToday(t + 86_400_000) -> "yesterday"
    m < 60 * 24 * 7 -> java.text.SimpleDateFormat("EEEE", java.util.Locale.getDefault()).format(t); else -> java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).format(t) } }
