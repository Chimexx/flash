package app.flash.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.*
import app.flash.*

/** Arrives with a small bounce. */
@Composable private fun Modifier.pop(): Modifier { val s = remember { Animatable(1f) }; LaunchedEffect(Unit) { s.snapTo(0.3f); s.animateTo(1f, spring(0.45f, Spring.StiffnessMediumLow)) }; return graphicsLayer { scaleX = s.value; scaleY = s.value } }

/** The line between the two devices, with the files travelling along it. */
@Composable fun Journey(l: Live, thumbs: List<ImageBitmap> = emptyList()) {
    val p = LocalPal.current
    val goal = when (l.phase) { Phase.DONE -> 1f; Phase.MOVING -> if (l.total > 0) (l.sent.toFloat() / l.total).coerceIn(0f, 1f) else 0f; else -> 0f }
    val f by animateFloatAsState(goal, if (goal == 0f) snap() else tween(320, easing = LinearOutSlowInEasing), label = "progress")
    Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (l.toMac) Phone(26.dp) else Laptop(54.dp)
        if (l.phase == Phase.FAILED || l.phase == Phase.WAITING || l.phase == Phase.OFFLINE) Canvas(Modifier.weight(1f).height(4.dp)) {
            drawLine(p.soft, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), size.height, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 8.dp.toPx())))
        } else Box(Modifier.weight(1f).fillMaxHeight()) {
            Box(Modifier.align(Alignment.CenterStart).fillMaxWidth().height(4.dp).clip(CircleShape).background(p.fill))
            Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(f).height(4.dp).clip(CircleShape).background(Blue))
            Box(Modifier.align(Alignment.CenterStart).layout { m, c -> val b = m.measure(Constraints()); layout(c.maxWidth, b.height) { b.place(((c.maxWidth - b.width) * f).toInt(), 0) } }) {
                val n = maxOf(l.thumbs.size, thumbs.size, 1)
                for (i in (minOf(n, 3) - 1) downTo 0) {
                    val (x, y, r) = listOf(Triple(0, 0, 0f), Triple(8, -1, 13f), Triple(-9, 1, -16f))[i]
                    Box(Modifier.offset(x.dp, y.dp).rotate(r).clip(RoundedCornerShape(14.dp)).background(p.card).padding(2.dp)) { Thumb(l.thumbs.getOrNull(i), l.ext, 50.dp, 12.dp, bitmap = thumbs.getOrNull(i)) }
                }
                if (l.phase == Phase.DONE) Box(Modifier.align(Alignment.BottomEnd).offset(8.dp, 8.dp).pop().size(34.dp).clip(CircleShape).background(p.card).padding(3.dp).clip(CircleShape).background(Blue), Alignment.Center) { Tick(16.dp) }
            }
        }
        if (l.toMac) Laptop(54.dp) else Phone(26.dp)
    }
}

/** The glass panel shown over other apps. */
@Composable fun PanelBody(l: Live, mac: String, thumbs: List<ImageBitmap> = emptyList(), cancel: () -> Unit, hide: () -> Unit, done: () -> Unit, main: () -> Unit, fix: () -> Unit = {}) {
    val p = LocalPal.current
    val trouble = if (l.phase == Phase.FAILED) Words.trouble(l) else null
    val head = trouble?.first ?: when (l.phase) { Phase.DONE -> if (l.toMac) "On your Mac" else "On your phone"; Phase.WAITING -> "Still looking for your Mac"; Phase.OFFLINE -> "Your Mac will go offline"; else -> if (l.toMac) "${l.title} to $mac" else "${l.title} from $mac" }
    val sub = trouble?.second ?: when (l.phase) {
        Phase.FINDING -> l.detail.ifEmpty { "Looking for your Mac" }; Phase.CONNECTING -> l.detail.ifEmpty { "Connecting" }; Phase.ASKING -> "Accept it on your Mac"
        Phase.WAITING -> "${l.title} will send as soon as it answers. If your Mac is asleep, open it. You can hide this."
        Phase.OFFLINE -> "This is a big one. Your Mac leaves its Wi-Fi for about ${l.left} min while it arrives. It starts by itself in 15 seconds."
        Phase.DONE -> if (l.total > 0) "${size(l.total)}, saved in Downloads" else "Sent"
        else -> Words.moving(l)
    }
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 16.dp), Arrangement.spacedBy(18.dp)) {
        Journey(l, thumbs)
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) { T(head, 20, 700, lines = 2); T(sub, 15, color = p.soft, tab = true) }
        when (l.phase) {
            Phase.DONE -> Btn("Done", h = 50, size = 16, m = Modifier.fillMaxWidth(), f = done)
            Phase.FAILED -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { Btn(Words.button(l.trouble), h = 54, m = Modifier.fillMaxWidth(), f = main); 
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn("Cancel", false, 50, 16, Modifier.weight(1f), f = cancel); if (l.trouble in listOf(Trouble.Kind.NOT_FOUND, Trouble.Kind.LOST, Trouble.Kind.JOIN, Trouble.Kind.NETWORK, Trouble.Kind.OTHER)) Btn("Fix connection", false, 50, 16, Modifier.weight(1f), f = fix) } }
            Phase.OFFLINE -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn("Not now", false, 50, 16, Modifier.weight(1f)) { FlashService.answer(false) }; Btn("Send now", true, 50, 16, Modifier.weight(1f)) { FlashService.answer(true) } }
            else -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn("Cancel", false, 50, 16, Modifier.weight(1f), f = cancel); Btn("Hide", false, 50, 16, Modifier.weight(1f), f = hide) }
        }
    }
}
