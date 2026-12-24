package app.flash.ui

import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import app.flash.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val Blue = Color(0xFF1F5EFF)
class Pal(val bg: Color, val card: Color, val ink: Color, val soft: Color, val fill: Color, val line: Color, val glass: Color, val dark: Boolean)
val Light = Pal(Color(0xFFF4F4F3), Color.White, Color(0xFF161616), Color(0xFF5C5C5A), Color(0x17000000), Color(0x14000000), Color(0xD1FFFFFF), false)
val Dark = Pal(Color(0xFF0C0C0D), Color(0xFF1D1D1F), Color(0xFFF5F5F4), Color(0xFFB3B3B0), Color(0x24FFFFFF), Color(0x24FFFFFF), Color(0xCC222224), true)
val LocalPal = staticCompositionLocalOf { Light }

@OptIn(ExperimentalTextApi::class)
val Figtree = FontFamily(listOf(400, 500, 600, 700).map { Font(R.font.figtree, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it))) })

@Composable fun Look(theme: Int, content: @Composable () -> Unit) {
    val d = when (theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    CompositionLocalProvider(LocalPal provides if (d) Dark else Light, content = content)
}
@Composable fun T(s: String, size: Int = 16, weight: Int = 400, color: Color = LocalPal.current.ink, m: Modifier = Modifier, align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE, height: Float = 1.35f, tab: Boolean = false) =
    BasicText(s, m, TextStyle(color = color, fontSize = size.sp, fontWeight = FontWeight(weight), fontFamily = Figtree, textAlign = align, lineHeight = (size * height).sp, fontFeatureSettings = if (tab) "tnum" else null), maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable fun Modifier.tap(role: Role = Role.Button, on: Boolean = true, f: () -> Unit): Modifier {
    val src = remember { MutableInteractionSource() }; val down by src.collectIsPressedAsState(); val s by animateFloatAsState(if (down) .96f else 1f, label = "press")
    return scale(s).clickable(src, null, on, role = role, onClick = f)
}
@Composable fun Btn(t: String, hot: Boolean = true, h: Int = 56, size: Int = 17, m: Modifier = Modifier, on: Boolean = true, f: () -> Unit) {
    val p = LocalPal.current; val lit = hot && on
    Box(m.height(h.dp).tap(on = on, f = f).clip(CircleShape).background(if (lit) Blue else p.fill).padding(horizontal = 18.dp), Alignment.Center) {
        T(t, size, if (hot) 700 else 600, if (lit) Color.White else if (on) p.ink else p.soft, lines = 1)
    }
}
@Composable fun Round(name: String, f: () -> Unit, icon: @Composable () -> Unit) =
    Box(Modifier.size(48.dp).tap(f = f).clip(CircleShape).background(LocalPal.current.card).semantics { contentDescription = name }, Alignment.Center) { icon() }

// ---- glyphs, drawn from the design's own shapes ----
private fun path(d: String) = PathParser().parsePathString(d).toPath()
private val boltP by lazy { path("M27,4 L10,27 L22,27 L19,44 L38,19 L25,19 Z") }
@Composable fun Bolt(s: Dp, color: Color) = Canvas(Modifier.size(s)) { scale(size.width / 48f, size.width / 48f, Offset.Zero) { drawPath(boltP, color) } }
@Composable fun Phone(w: Dp, stroke: Float = 2.2f, color: Color = LocalPal.current.ink) = Canvas(Modifier.size(w, w * 44 / 26)) { val k = size.width / 26f
    drawRoundRect(color, Offset(2 * k, 2 * k), Size(22 * k, 40 * k), CornerRadius(6 * k), Stroke(stroke * k)); drawLine(color, Offset(11 * k, 36.5f * k), Offset(15 * k, 36.5f * k), stroke * k, StrokeCap.Round) }
@Composable fun Laptop(w: Dp, stroke: Float = 2.2f, color: Color = LocalPal.current.ink) = Canvas(Modifier.size(w, w * 40 / 54)) { val k = size.width / 54f
    drawRoundRect(color, Offset(8 * k, 3 * k), Size(38 * k, 27 * k), CornerRadius(4 * k), Stroke(stroke * k)); drawLine(color, Offset(2 * k, 36 * k), Offset(52 * k, 36 * k), stroke * k, StrokeCap.Round) }
@Composable private fun Strokes(s: Dp, box: Float, w: Float, color: Color, d: String) { val p = remember(d) { path(d) }
    Canvas(Modifier.size(s)) { scale(size.width / box, size.width / box, Offset.Zero) { drawPath(p, color, style = Stroke(w, cap = StrokeCap.Round, join = StrokeJoin.Round)) } } }
@Composable fun Tick(s: Dp, color: Color = Color.White) = Strokes(s, 14f, 2.4f, color, "M2.5,7.5 L5.6,10.5 L11.5,4")
@Composable fun AgainIcon() = Strokes(20.dp, 20f, 1.8f, LocalPal.current.ink, "M15.8,8 A6.3,6.3 0 1 0 16.3,11.2 M16.2,3.8 L16.2,8.2 L11.8,8.2")
@Composable fun SearchIcon() = Strokes(20.dp, 20f, 1.8f, LocalPal.current.ink, "M14,8.75 A5.25,5.25 0 1 1 3.5,8.75 A5.25,5.25 0 1 1 14,8.75 M12.6,12.6 L16.5,16.5")
@Composable fun CloseIcon() = Strokes(20.dp, 20f, 1.8f, LocalPal.current.ink, "M5,5 L15,15 M15,5 L5,15")
/** The arrow on a file's picture: blue up for sent, orange down for received. */
@Composable fun Badge(sent: Boolean, m: Modifier = Modifier) = Box(m.size(24.dp).clip(CircleShape).background(LocalPal.current.card).padding(2.dp).clip(CircleShape).background(if (sent) Blue else Color(0xFFE8650A)).semantics { contentDescription = if (sent) "Sent" else "Received" }, Alignment.Center) {
    Strokes(12.dp, 20f, 3.2f, Color.White, if (sent) "M10,16.5 L10,3.5 M4.5,9 L10,3.5 L15.5,9" else "M10,3.5 L10,16.5 M4.5,11 L10,16.5 L15.5,11") }
@Composable fun FolderIcon() = Strokes(20.dp, 20f, 1.7f, LocalPal.current.ink, "M2.5,5.5 Q2.5,4 4,4 L7.6,4 L9.6,6.2 L16,6.2 Q17.5,6.2 17.5,7.7 L17.5,14.5 Q17.5,16 16,16 L4,16 Q2.5,16 2.5,14.5 Z")
@Composable fun Back() = Strokes(20.dp, 20f, 2f, LocalPal.current.ink, "M12.5,4 L6.5,10 L12.5,16")
@Composable fun Sliders() { val c = LocalPal.current.ink; Canvas(Modifier.size(20.dp)) { val k = size.width / 16f; val w = 1.5f * k
    fun l(a: Float, b: Float, y: Float) = drawLine(c, Offset(a * k, y * k), Offset(b * k, y * k), w, StrokeCap.Round)
    l(2f, 8f, 4.5f); l(12f, 14f, 4.5f); l(2f, 4f, 11.5f); l(8f, 14f, 11.5f)
    drawCircle(c, 1.9f * k, Offset(10 * k, 4.5f * k), style = Stroke(w)); drawCircle(c, 1.9f * k, Offset(6 * k, 11.5f * k), style = Stroke(w)) } }

fun tint(ext: String) = when (ext) { "PDF" -> Color(0xFFB8322A); "XLSX", "XLS", "CSV" -> Color(0xFF1D7A46); "DOCX", "DOC", "KEY", "LINK", "PPTX" -> Color(0xFF1F63B5); "M4A", "MP3", "WAV" -> Color(0xFF6A4FB3); "ZIP", "RAR", "APK" -> Color(0xFF7A5A1E); else -> Color(0xFF55555A) }

/** A small preview picture, or a coloured tile with the file type. */
@Composable fun Thumb(uri: Uri?, ext: String, s: Dp, r: Dp, m: Modifier = Modifier, bitmap: ImageBitmap? = null) {
    val c = LocalContext.current; val px = with(LocalDensityPx()) { (s * 2).roundToPx() }
    val pic by produceState(bitmap, uri) { if (uri != null) value = withContext(Dispatchers.IO) { runCatching { c.contentResolver.loadThumbnail(uri, android.util.Size(px, px), null).asImageBitmap() }.getOrNull() } }
    Box(m.size(s).clip(RoundedCornerShape(r)).background(tint(ext)), Alignment.Center) {
        val p = pic
        if (p != null) Image(p, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else T(ext, (s.value / 4).toInt().coerceAtLeast(9), 700, Color.White, lines = 1)
    }
}
@Composable private fun LocalDensityPx() = androidx.compose.ui.platform.LocalDensity.current
