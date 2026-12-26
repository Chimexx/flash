package app.flash.ui

import app.flash.core.Names
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import app.flash.*

@Composable fun Frame(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().background(LocalPal.current.bg).systemBarsPadding().padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 20.dp), content = content)

@Composable fun Welcome(next: () -> Unit) = Frame {
    val p = LocalPal.current
    Column(Modifier.weight(1f), Arrangement.spacedBy(44.dp, Alignment.CenterVertically)) {
        Row(Modifier.fillMaxWidth().height(200.dp), Arrangement.Center, Alignment.CenterVertically) {
            Phone(74.dp, 1.5f); Box(Modifier.padding(start = 6.dp).size(32.dp, 5.dp).background(Blue)); Bolt(60.dp, Blue); Box(Modifier.size(32.dp, 5.dp).background(Blue)); Laptop(130.dp, 1.5f)
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { T("Send files straight to your Mac", 34, 700, height = 1.1f); T("No shared Wi-Fi, no internet and no account.", 17, color = p.soft) }
    }
    Btn("Get started", m = Modifier.fillMaxWidth(), f = next)
}

class Perm(val name: String, val why: String, val ok: Boolean, val go: () -> Unit)
@Composable private fun Title(h: String, s: String) { T(h, 30, 700, height = 1.12f); Spacer(Modifier.height(8.dp)); T(s, 16, color = LocalPal.current.soft) }
@Composable fun Permissions(perms: List<Perm>, next: () -> Unit) = Frame {
    val p = LocalPal.current
    Title("Allow three things", "You only do this once."); Spacer(Modifier.height(26.dp))
    Column(Modifier.weight(1f), Arrangement.spacedBy(12.dp)) {
        perms.forEach { x -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(p.card).padding(18.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { T(x.name, 17, 600); T(x.why, 15, color = p.soft) }
            if (x.ok) Box(Modifier.size(44.dp).clip(CircleShape).background(Blue), Alignment.Center) { Tick(20.dp) } else Btn("Allow", false, 44, 16, f = x.go)
        } }
    }
    Btn("Continue", m = Modifier.fillMaxWidth(), on = perms.all { it.ok }, f = next)
}

@Composable fun PickMac(name: String?, problem: String?, note: String? = null, retry: () -> Unit, pick: () -> Unit) = Frame {
    val p = LocalPal.current
    Title(if (name == null) "Looking for your Mac" else "Pick your Mac", "Keep Flash open on the Mac.")
    Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
        val pulse = rememberInfiniteTransition(label = "look").animateFloat(0f, 1f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "ring").value
        val ring = if (name == null && problem == null) 14 + 24 * pulse else 26f
        Box(Modifier.size(260.dp).drawBehind { drawCircle(Blue.copy(alpha = .18f), size.width / 2 + ring.dp.toPx()) }.tap(on = name != null, f = pick).clip(CircleShape).background(Blue), Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) { Laptop(104.dp, 2f, Color.White); if (name != null) T(name, 20, 700, Color.White, Modifier.padding(horizontal = 24.dp), TextAlign.Center, 2) }
        }
    }
    if (problem != null) { T(problem, 16, m = Modifier.fillMaxWidth(), align = TextAlign.Center); Spacer(Modifier.height(16.dp)); Btn("Try again", m = Modifier.fillMaxWidth(), f = retry) }
    else T(if (name == null) note ?: "Not here? Turn on Bluetooth on your Mac." else "Tap your Mac to pair.", 16, color = p.soft, m = Modifier.fillMaxWidth(), align = TextAlign.Center)
}

@Composable fun Digits(code: String, waiting: Boolean, yes: () -> Unit, no: () -> Unit) = Frame {
    Title("Do both screens match?", "Look for the same number on your Mac.")
    Row(Modifier.weight(1f).fillMaxWidth(), Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) { T(code.take(3), 64, 700, tab = true); T(code.drop(3), 64, 700, tab = true) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { Btn(if (waiting) "Now confirm on your Mac" else "They match", m = Modifier.fillMaxWidth(), on = !waiting, f = yes); Btn("They are different", false, m = Modifier.fillMaxWidth(), f = no) }
}

@Composable fun Paired(live: Live?, retry: () -> Unit, next: () -> Unit) = Frame {
    val p = LocalPal.current; val done = live == null || live.phase == Phase.DONE; val bad = live?.phase == Phase.FAILED
    Column(Modifier.weight(1f), Arrangement.spacedBy(28.dp, Alignment.CenterVertically)) {
        if (done) Box(Modifier.size(104.dp).clip(CircleShape).background(Blue), Alignment.Center) { Tick(54.dp) } else Journey(live!!)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            T(if (bad) Words.trouble(live!!).first else "Your Mac is paired", 34, 700, height = 1.1f)
            T(if (bad) Words.trouble(live!!).second else if (done) "A test file just arrived there. From any app, tap Share, then your Mac." else "Sending a test file to check the connection. If your Mac asks to use its Downloads folder, choose Allow.", 17, color = p.soft)
        }
    }
    if (bad) { Btn("Try the test again", m = Modifier.fillMaxWidth(), f = retry); Spacer(Modifier.height(10.dp)); Btn("Skip", false, m = Modifier.fillMaxWidth(), f = next) }
    else Btn("Finish", m = Modifier.fillMaxWidth(), on = done, f = next)
}

@Composable fun Home(mac: String, near: Boolean, past: List<Past>, live: Live?, pics: Map<String, ImageBitmap> = emptyMap(), settings: () -> Unit, send: () -> Unit, open: (Past) -> Unit, locate: (Past) -> Unit, again: (Past) -> Unit, panel: () -> Unit, update: Update.State = Update.State(Update.Step.NONE), macOld: Boolean = false, install: () -> Unit = {}, look: Pair<String, Int>? = null) {
    val p = LocalPal.current
    var finding by rememberSaveable { mutableStateOf(look != null) }; var find by rememberSaveable { mutableStateOf(look?.first ?: "") }; var only by rememberSaveable { mutableIntStateOf(look?.second ?: 0) }
    androidx.activity.compose.BackHandler(finding) { finding = false; find = ""; only = 0 }
    val shown = if (!finding) past.take(30) else past.filter { Recent.match(it, find, only) }
    LazyColumn(Modifier.fillMaxSize().background(p.bg), contentPadding = WindowInsets.systemBars.asPaddingValues().let { PaddingValues(16.dp, it.calculateTopPadding() + 20.dp, 16.dp, it.calculateBottomPadding() + 20.dp) }) {
        item { Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) { T("Flash", 32, 700); Round("Settings", settings) { Sliders() } }; Spacer(Modifier.height(16.dp)) }
        item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(Blue).padding(start = 22.dp, end = 22.dp, top = 26.dp, bottom = 20.dp), Arrangement.spacedBy(22.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                    Column(Modifier.weight(1f)) { T(mac, 25, 700, Color.White, height = 1.15f, lines = 2); T(if (near) "Nearby and ready" else "Not nearby right now", 16, 500, Color.White) }
                    Laptop(96.dp, 1.9f, Color.White)
                }
                Box(Modifier.fillMaxWidth().height(56.dp).tap(f = send).clip(CircleShape).background(Color.White), Alignment.Center) { T("Send files", 17, 600, Blue) }
            }
            Spacer(Modifier.height(16.dp))
        }
        if (live != null) item { Column(Modifier.fillMaxWidth().tap(f = panel).clip(RoundedCornerShape(28.dp)).background(p.card).padding(horizontal = 20.dp, vertical = 12.dp)) {
            Journey(live); T(if (live.phase == Phase.FAILED) Words.trouble(live).first else Names.show(live.title), 16, 600, lines = 1); T(when (live.phase) { Phase.FAILED -> "Tap to fix"; Phase.DONE -> if (live.toMac) "On your Mac" else "On your phone"; Phase.MOVING -> Words.moving(live); Phase.WAITING -> "Still looking for your Mac"; Phase.OFFLINE -> "Your Mac will go offline. Tap to choose"; else -> "Connecting" }, 14, color = p.soft, tab = true)
        }; Spacer(Modifier.height(16.dp)) }
        if (update.step in listOf(Update.Step.READY, Update.Step.LOADING, Update.Step.INSTALLING) || update.step == Update.Step.FAILED && update.sha.isNotEmpty()) item { Banner(
            if (update.step == Update.Step.FAILED) "The update did not finish" else "Flash ${update.version} is ready",
            when (update.step) { Update.Step.LOADING -> "Downloading, ${update.part}%"; Update.Step.INSTALLING -> "Installing"; Update.Step.FAILED -> update.why; else -> "${size(update.size)}. ${update.notes}" },
            if (update.step == Update.Step.READY) "Update" else if (update.step == Update.Step.FAILED) "Try again" else null, install) }
        else if (macOld) item { Banner("Update Flash on your Mac", "It has an older version. Click the bolt in its menu bar, then Update.", null) {} }
        item { Row(Modifier.fillMaxWidth().padding(start = 6.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) { T("Recent", 18, 700); if (past.size > 3) Round(if (finding) "Close search" else "Search", { finding = !finding; find = ""; only = 0 }) { if (finding) CloseIcon() else SearchIcon() } else Spacer(Modifier.height(48.dp)) }; Spacer(Modifier.height(8.dp)) }
        if (finding) item {
            val focus = remember { FocusRequester() }; if (look == null) LaunchedEffect(Unit) { focus.requestFocus() }
            Row(Modifier.fillMaxWidth().height(52.dp).clip(CircleShape).background(p.card).padding(horizontal = 18.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { SearchIcon()
                BasicTextField(find, { find = it }, Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search Recent" }, singleLine = true, textStyle = TextStyle(p.ink, 16.sp, fontFamily = Figtree), cursorBrush = SolidColor(Blue),
                    decorationBox = { f -> Box { if (find.isEmpty()) T("Search by name or type", 16, color = p.soft); f() } }) }
            Row(Modifier.padding(vertical = 12.dp).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { Recent.kinds.forEachIndexed { i, n -> Box(Modifier.height(40.dp).tap(Role.Tab) { only = i }.clip(CircleShape).background(if (only == i) Blue else p.card).padding(horizontal = 16.dp), Alignment.Center) { T(n, 15, 600, if (only == i) Color.White else p.ink) } } }
            if (shown.isEmpty()) T("Nothing matches.", 16, color = p.soft, m = Modifier.padding(horizontal = 6.dp, vertical = 10.dp))
        }
        if (past.isEmpty()) item { T("Files you send and receive will show here. In any app, tap Share, then $mac.", 16, color = p.soft, m = Modifier.padding(horizontal = 6.dp)) }
        itemsIndexed(shown) { i, r ->
            val sh = RoundedCornerShape(if (i == 0) 28.dp else 0.dp, if (i == 0) 28.dp else 0.dp, if (i == shown.lastIndex) 28.dp else 0.dp, if (i == shown.lastIndex) 28.dp else 0.dp)
            Row(Modifier.fillMaxWidth().clip(sh).background(p.card).clickable(enabled = r.uri != null) { open(r) }.padding(start = 16.dp, end = 16.dp, top = if (i == 0) 16.dp else 10.dp, bottom = if (i == shown.lastIndex) 16.dp else 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                Box { Thumb(if (r.link) null else (r.uri ?: r.uris.firstOrNull())?.let(Uri::parse), r.ext, 48.dp, 14.dp, bitmap = pics[r.title]); Badge(r.toMac, Modifier.align(Alignment.BottomEnd).offset(7.dp, 5.dp)) }
                Column(Modifier.weight(1f)) { T(Names.show(r.title), 16, 600, lines = 1); T((if (r.toMac) "To Mac, " else "From Mac, ") + ago(r.time), 14, color = p.soft, lines = 1) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!r.link && r.text == null && (r.dir != null || r.uri != null)) Small("Show ${r.title} in its folder", { locate(r) }) { FolderIcon() }
                    if (r.text != null || r.uris.isNotEmpty()) Small("Send ${r.title} again", { again(r) }) { AgainIcon() }
                }
            }
        }
    }
}

@Composable private fun Small(name: String, f: () -> Unit, icon: @Composable () -> Unit) = Box(Modifier.size(44.dp).tap(f = f).clip(CircleShape).background(LocalPal.current.fill).semantics { contentDescription = name }, Alignment.Center) { icon() }
@Composable private fun Banner(a: String, b: String, button: String?, f: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(LocalPal.current.card).padding(horizontal = 20.dp, vertical = 16.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { T(a, 16, 600); T(b, 14, color = LocalPal.current.soft) }; if (button != null) Btn(button, true, 44, 15, f = f) }
    Spacer(Modifier.height(16.dp))
}
/** Finding things in the history. */
object Recent {
    val kinds = listOf("All", "Sent", "Received", "Photos and videos", "Files", "Links and text")
    fun match(r: Past, q: String, only: Int): Boolean {
        val words = r.link || r.text != null; val media = r.mime.startsWith("image/") || r.mime.startsWith("video/")
        return when (only) { 1 -> r.toMac; 2 -> !r.toMac; 3 -> media; 4 -> !words && !media; 5 -> words; else -> true } &&
            q.trim().split(' ').all { w -> r.title.contains(w, true) || Names.show(r.title).contains(w, true) || r.ext.contains(w, true) || r.text?.contains(w, true) == true }
    }
}

/** One thing the connection needs. [ok] null means it is only worth knowing. */
class Test(val name: String, val why: String, val ok: Boolean?, val button: String? = null, val go: () -> Unit = {})
@Composable fun Doctor(tests: List<Test>, live: Live?, back: () -> Unit, run: () -> Unit) {
    val p = LocalPal.current; val bad = tests.count { it.ok == false }
    Column(Modifier.fillMaxSize().background(p.bg).verticalScroll(rememberScrollState()).systemBarsPadding().padding(horizontal = 16.dp, vertical = 20.dp), Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) { Round("Back", back) { Back() }; T("Fix connection", 26, 700) }
        T(if (bad == 0) "Everything on this phone looks right." else if (bad == 1) "One thing needs attention." else "$bad things need attention.", 16, color = p.soft, m = Modifier.padding(horizontal = 6.dp))
        Card { tests.sortedBy { it.ok != false }.forEachIndexed { i, t -> if (i > 0) Line(); Row2(t.name, t.why) {
            if (t.ok == false && t.button != null) Btn(t.button, true, 44, 15, f = t.go)
            else if (t.ok == true) Box(Modifier.size(28.dp).clip(CircleShape).background(Blue).semantics { contentDescription = "OK" }, Alignment.Center) { Tick(14.dp) } } } }
        Card { Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), Arrangement.spacedBy(14.dp)) {
            var kept by remember { mutableStateOf<Live?>(null) }; LaunchedEffect(live) { if (live != null) kept = live }
            @Suppress("NAME_SHADOWING") val live = live ?: kept?.takeIf { it.phase in listOf(Phase.DONE, Phase.FAILED) }
            val busy = live != null && live.phase !in listOf(Phase.DONE, Phase.FAILED)
            Column { T(when { live == null -> "Try it now"; live.phase == Phase.DONE -> "It works"; live.phase == Phase.FAILED -> Words.trouble(live).first; else -> "Testing" }, 16, 600)
                T(when { live == null -> "Sends a tiny file to your Mac."; live.phase == Phase.DONE -> "The test file arrived on your Mac."; live.phase == Phase.FAILED -> Words.trouble(live).second; live.phase == Phase.WAITING -> "Your Mac has not answered yet. Check that it is awake and Flash is in its menu bar."; live.phase == Phase.FINDING -> "Looking for your Mac"; else -> "Connecting" }, 14, color = p.soft) }
            Btn(if (busy) "Testing" else "Test the connection", bad == 0, 50, 16, Modifier.fillMaxWidth(), !busy, run)
        } }
    }
}

@Composable private fun Card(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(LocalPal.current.card).padding(vertical = 6.dp), content = content)
@Composable private fun Line() = Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().height(1.dp).background(LocalPal.current.line))
@Composable private fun Row2(a: String, b: String, right: @Composable () -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 18.dp, vertical = 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { T(a, 16, 600); T(b, 14, color = LocalPal.current.soft) }; right() }
@Composable fun Switch(name: String, on: Boolean, f: (Boolean) -> Unit) {
    val x by animateFloatAsState(if (on) 1f else 0f, label = "switch")
    Box(Modifier.size(56.dp, 34.dp).semantics { contentDescription = name; stateDescription = if (on) "On" else "Off" }.tap(Role.Switch) { f(!on) }.clip(CircleShape).background(if (on) Blue else LocalPal.current.fill).padding(3.dp)) {
        Box(Modifier.offset((22 * x).dp).size(28.dp).shadow(2.dp, CircleShape).background(Color.White, CircleShape)) }
}
@Composable private fun Pick(names: List<String>, at: Int, label: String, f: (Int) -> Unit) = Row(Modifier.clip(CircleShape).background(LocalPal.current.fill).padding(3.dp).semantics { contentDescription = label }) { names.forEachIndexed { i, n ->
    Box(Modifier.height(38.dp).tap(Role.Tab) { f(i) }.clip(CircleShape).background(if (at == i) Blue else Color.Transparent).padding(horizontal = 11.dp), Alignment.Center) { T(n, 13, 600, if (at == i) Color.White else LocalPal.current.ink) } } }
@Composable fun Settings(mac: String, since: String, ask: Boolean, always: Boolean, theme: Int, version: String, woke: String, speed: String, back: () -> Unit, unpair: () -> Unit, setAsk: (Boolean) -> Unit, setAlways: (Boolean) -> Unit, setTheme: (Int) -> Unit, sorted: Set<Kinds> = setOf(Kinds.MEDIA), sort: (Kinds, Boolean) -> Unit = { _, _ -> }, update: Update.State = Update.State(Update.Step.NONE), check: () -> Unit = {}, fix: () -> Unit = {}) {
    val p = LocalPal.current; var sure by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(p.bg).verticalScroll(rememberScrollState()).systemBarsPadding().padding(horizontal = 16.dp, vertical = 20.dp), Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) { Round("Back", back) { Back() }; T("Settings", 26, 700) }
        Card { Row2(mac, if (sure) "Tap again to unpair. Do the same on the Mac." else "Paired $since") { Btn(if (sure) "Unpair now" else "Unpair", sure, 44, 15) { if (sure) unpair() else sure = true } } }
        Card {
            Row2("Ask before receiving", "Off means files from your Mac just arrive") { Switch("Ask before receiving", ask, setAsk) }; Line()
            Kinds.entries.forEach { k -> Row2(k.title, if (k in sorted) (if (k == Kinds.MEDIA) "Gallery, Flash album" else "${k.own}/Flash") else "Downloads/Flash") { Pick(listOf(k.own, "Downloads"), if (k in sorted) 0 else 1, k.title) { sort(k, it == 0) } }; Line() }
            Row2("Everything else", "Downloads/Flash")
        }
        Card { Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
            T("Theme", 16, 600)
            Row(Modifier.fillMaxWidth().clip(CircleShape).background(p.fill).padding(4.dp), Arrangement.spacedBy(4.dp)) { listOf("System", "Light", "Dark").forEachIndexed { i, n ->
                Box(Modifier.weight(1f).height(44.dp).tap(Role.Tab) { setTheme(i) }.clip(CircleShape).background(if (theme == i) Blue else Color.Transparent), Alignment.Center) { T(n, 15, 600, if (theme == i) Color.White else p.ink) } } }
        } }
        Card { Row2("Wake up faster", "Turn on if files from your Mac arrive late. Uses a little more battery.") { Switch("Wake up faster", always, setAlways) }; Line()
            Row2("Receive while closed", woke); Line(); if (speed.isNotEmpty()) { Row2("Last transfer", speed); Line() }; Row2("Fix connection", "Checks everything Flash needs") { Btn("Check", false, 44, 15, f = fix) } }
        Card { Row2("Flash $version", when (update.step) { Update.Step.CHECKING -> "Checking"; Update.Step.CURRENT -> "You have the latest version"; Update.Step.READY -> "Flash ${update.version} is ready"; Update.Step.LOADING -> "Downloading, ${update.part}%"; Update.Step.INSTALLING -> "Installing"; Update.Step.FAILED -> update.why; else -> "Developer: Chimezie" }) {
            if (update.step !in listOf(Update.Step.CHECKING, Update.Step.LOADING, Update.Step.INSTALLING)) Btn(if (update.sha.isNotEmpty()) "Update" else "Check for update", update.sha.isNotEmpty(), 44, 15, f = check) } }
    }
}
