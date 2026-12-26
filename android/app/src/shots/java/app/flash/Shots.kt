package app.flash

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import app.flash.ui.*
import org.junit.Rule
import org.junit.Test

class Shots {
    @get:Rule val pz = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 1080, screenHeight = 2400), theme = "android:Theme.Material.Light.NoActionBar", showSystemUi = false)
    private fun pic(sky: Int, sea: Int) = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).also { b -> val c = android.graphics.Canvas(b); val p = Paint(); p.color = sky; c.drawRect(0f, 0f, 120f, 72f, p); p.color = sea; c.drawRect(0f, 72f, 120f, 120f, p); p.color = 0xFFFFF3B8.toInt(); c.drawCircle(74f, 58f, 14f, p) }.asImageBitmap()
    private val pics by lazy { listOf(pic(0xFFF2985B.toInt(), 0xFF2F5673.toInt()), pic(0xFF46B1CF.toInt(), 0xFFE8C98D.toInt()), pic(0xFF31435A.toInt(), 0xFF182338.toInt())) }
    private fun shot(n: String, dark: Boolean = false, f: @Composable () -> Unit) = pz.snapshot(n) { CompositionLocalProvider(LocalPal provides if (dark) Dark else Light) { f() } }
    private val LONG = "com.samsung.systemui.lockstar_7.0.00.14-700014000_minAPI35(arm64-v8a,armeabi-v7a)(nodpi)_apkmirror.com.apk"
    private val live = Live(true, "3 photos", Phase.MOVING, 46_000_000, 96_000_000, 2, 24_000_000)
    @Composable private fun over(dark: Boolean, l: Live) = Box(Modifier.fillMaxSize().background(Brush.verticalGradient(if (dark) listOf(Color(0xFF1B2745), Color(0xFF5A5F90)) else listOf(Color(0xFF1F6F99), Color(0xFFF3CF98)))).padding(10.dp), Alignment.BottomCenter) {
        Box(Modifier.clip(RoundedCornerShape(32.dp)).background(LocalPal.current.glass)) { PanelBody(l, "MacBook Air", pics, {}, {}, {}, {}) } }
    private fun now(min: Long) = System.currentTimeMillis() - min * 60_000
    private val past = listOf(Past("3 photos", true, now(0), "image/jpeg", "JPG", null, dir = "x", uris = listOf("x")), Past("Budget.xlsx", false, now(20), "", "XLSX", null, dir = "x", uris = listOf("x")), Past("Trip plan.pdf", false, now(200), "", "PDF", null, dir = "x", uris = listOf("x")), Past("maps.app.goo.gl", true, now(400), "", "LINK", null, true, text = "x"), Past("Voice note.m4a", true, now(500), "", "M4A", null, dir = "x", uris = listOf("x")))

    @Test fun setup() {
        shot("1-welcome") { Welcome {} }
        shot("2-permissions") { Permissions(listOf(Perm("Nearby devices", "Finds and connects to your Mac", true) {}, Perm("Notifications", "Tells you when files arrive", false) {}, Perm("Run in the background", "Receives while Flash is closed", false) {})) {} }
        shot("3-pick") { PickMac("MacBook Air", null, null, {}, {}) }
        shot("4-digits") { Digits("482913", false, {}, {}) }
        shot("5-paired") { Paired(null, {}, {}) }
    }
    @Test fun home() {
        for (d in listOf(false, true)) {
            shot("12-search-$d", d) { Home("MacBook Air", true, past + past, null, mapOf("3 photos" to pics[0]), {}, {}, {}, {}, {}, {}, look = "p" to 1) }
            shot("13-update-$d", d) { Home("MacBook Air", true, past, null, mapOf("3 photos" to pics[0]), {}, {}, {}, {}, {}, {}, update = Update.State(Update.Step.READY, "1.2", 14_500_000, notes = "Faster transfers.", sha = "x")) }
            shot("14-fix-$d", d) { Doctor(listOf(Test("Bluetooth", "On", true), Test("Wi-Fi", "Off. Files travel over it, straight to your Mac.", false, "Turn on"), Test("Mobile hotspot", "Off, as it should be", true), Test("Nearby devices", "Allowed", true), Test("Notifications", "Allowed", true), Test("Run in the background", "Allowed", true), Test("MacBook Air", "In range right now", true)), null, {}, {}) }
            shot("6-home-$d", d) { Home("MacBook Air", true, past, null, mapOf("3 photos" to pics[0]), {}, {}, {}, {}, {}, {}) }
            shot("7-settings-$d", d) { Settings("MacBook Air", "24 December", false, false, 0, "1.0", "On, last used today", "24 MB/s, direct, 5 GHz", {}, {}, {}, {}, {}) }
        }
    }
    @Test fun panel() {
        for (d in listOf(false, true)) {
            shot("8-sending-$d", d) { over(d, live) }
            shot("9-done-$d", d) { over(d, live.copy(phase = Phase.DONE)) }
            shot("10-wifi-$d", d) { over(d, live.copy(phase = Phase.FAILED, trouble = Trouble.Kind.WIFI_OFF)) }
            shot("15-lost-$d", d) { over(d, live.copy(phase = Phase.FAILED, trouble = Trouble.Kind.LOST)) }
            shot("16-offline-$d", d) { over(d, live.copy(phase = Phase.OFFLINE, left = 3)) }
            shot("17-long-$d", d) { over(d, live.copy(title = LONG, phase = Phase.FINDING, sent = 0, ext = "APK")) }
            shot("11-asleep-$d", d) { over(d, live.copy(title = LONG, phase = Phase.WAITING)) }
        }
    }
}
