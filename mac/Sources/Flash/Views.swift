import AppKit
import FlashCore
import ServiceManagement
import SwiftUI
import UniformTypeIdentifiers

let blue = Color(red: 31 / 255, green: 94 / 255, blue: 1)
/// Sent is blue, received is orange. Slightly lighter in dark mode, so both stay easy to see.
func way(_ sent: Bool, _ dark: Bool) -> Color {
    dark ? (sent ? Color(red: 108 / 255, green: 151 / 255, blue: 1) : Color(red: 1, green: 138 / 255, blue: 51 / 255)) : (sent ? blue : Color(red: 232 / 255, green: 101 / 255, blue: 10 / 255))
}
private func show(_ path: String) { NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: path)]) }
struct FolderButton: View {
    var name: String, path: String
    var body: some View {
        Button { show(path) } label: { Image(systemName: "folder").font(.system(size: 12, weight: .medium)).frame(width: 28, height: 28).background(Color.primary.opacity(0.08), in: Circle()).contentShape(Circle()) }
            .buttonStyle(.plain).help("Show in Finder").accessibilityLabel("Show \(name) in Finder")
    }
}

/// Windows are white on macOS 26 and grey before it, so cards need a different fill to stand out.
var cardFill: Color { if #available(macOS 26, *) { return Color(nsColor: .quaternarySystemFill) } else { return Color(nsColor: .controlBackgroundColor) } }

struct Bolt: Shape {
    func path(in r: CGRect) -> Path {
        var p = Path(); let k = r.width / 48
        for (i, q) in [(27, 4), (10, 27), (22, 27), (19, 44), (38, 19), (25, 19)].enumerated() { let c = CGPoint(x: r.minX + Double(q.0) * k, y: r.minY + Double(q.1) * k); if i == 0 { p.move(to: c) } else { p.addLine(to: c) } }
        p.closeSubpath(); return p
    }
}
struct PhoneShape: View { var w: CGFloat; var body: some View { let k = w / 26
    ZStack { RoundedRectangle(cornerRadius: 6 * k).stroke(Color.primary, lineWidth: 2.6 * k).frame(width: 22 * k, height: 40 * k); Capsule().fill(Color.primary).frame(width: 6.6 * k, height: 2.6 * k).offset(y: 14.5 * k) }.foregroundStyle(Color.primary).frame(width: w, height: 44 * k).accessibilityHidden(true) } }
struct LaptopShape: View { var w: CGFloat; var body: some View { let k = w / 54
    ZStack(alignment: .top) { RoundedRectangle(cornerRadius: 4 * k).stroke(Color.primary, lineWidth: 2.6 * k).frame(width: 38 * k, height: 27 * k).offset(y: 3 * k); Capsule().fill(Color.primary).frame(width: 52 * k, height: 2.6 * k).offset(y: 35 * k) }.foregroundStyle(Color.primary).frame(width: w, height: 40 * k, alignment: .top).accessibilityHidden(true) } }

struct Pill: ButtonStyle {
    var hot = false, height: CGFloat = 30
    @Environment(\.isEnabled) private var on
    func makeBody(configuration c: Configuration) -> some View {
        c.label.font(.system(size: 13, weight: .semibold)).lineLimit(1).fixedSize().padding(.horizontal, 15).frame(height: height)
            .foregroundStyle(hot && on ? Color.white : Color.primary.opacity(on ? 1 : 0.5)).background(hot && on ? AnyShapeStyle(blue) : AnyShapeStyle(Color.primary.opacity(0.08)), in: Capsule())
            .scaleEffect(c.isPressed ? 0.96 : 1).animation(.easeOut(duration: 0.12), value: c.isPressed).contentShape(Capsule())
    }
}
struct Glass: ViewModifier {
    var r: CGFloat
    func body(content: Content) -> some View {
        #if compiler(>=6.2)
        if #available(macOS 26, *) { content.background { Color.clear.glassEffect(.regular, in: RoundedRectangle(cornerRadius: r, style: .continuous)) } } else { old(content) }
        #else
        old(content)
        #endif
    }
    private func old(_ c: Content) -> some View {
        c.background(Blur()).clipShape(RoundedRectangle(cornerRadius: r, style: .continuous)).overlay(RoundedRectangle(cornerRadius: r, style: .continuous).strokeBorder(Color.primary.opacity(0.12)))
    }
}
private struct Blur: NSViewRepresentable {
    func makeNSView(context: Context) -> NSVisualEffectView { let v = NSVisualEffectView(); v.material = .popover; v.blendingMode = .behindWindow; v.state = .active; return v }
    func updateNSView(_ v: NSVisualEffectView, context: Context) {}
}
func tileColor(_ e: String) -> Color {
    switch e {
    case "PDF": return Color(red: 0.72, green: 0.20, blue: 0.16)
    case "XLSX", "XLS", "CSV": return Color(red: 0.11, green: 0.48, blue: 0.27)
    case "DOCX", "DOC", "KEY", "PPTX", "LINK": return Color(red: 0.12, green: 0.39, blue: 0.71)
    case "M4A", "MP3", "WAV": return Color(red: 0.42, green: 0.31, blue: 0.70)
    case "ZIP", "RAR", "APK": return Color(red: 0.48, green: 0.35, blue: 0.12)
    default: return Color(red: 0.33, green: 0.33, blue: 0.35)
    }
}
struct Tile: View {
    var path: String?, ext: String
    @Local private var pic: NSImage?
    var body: some View {
        ZStack {
            if let p = pic { Image(nsImage: p).resizable().aspectRatio(contentMode: .fill) } else { tileColor(ext); Text(ext).font(.system(size: 9, weight: .bold)).foregroundStyle(.white) }
        }
        .frame(width: 36, height: 36).clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        .task(id: path) { if let p = path { pic = await Thumbs.make(p) } }
    }
}

struct PanelView: View {
    @Environment(\.colorScheme) private var scheme
    @ObservedObject var e: Engine
    @ObservedObject var s: Store
    @ObservedObject var up = Update.shared
    @Local private var over = false
    @Local private var hover: UUID? = nil
    @FocusState private var typing: Bool
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 10) {
                PhoneShape(w: 18)
                VStack(alignment: .leading, spacing: 0) { Text(s.phone?.name ?? "No phone yet").font(.system(size: 15, weight: .bold)).lineLimit(1); Text(status).foregroundStyle(.secondary) }
                Spacer()
                Button { NotificationCenter.default.post(name: .showSettings, object: nil) } label: { Image(systemName: "slider.horizontal.3").font(.system(size: 13, weight: .medium)).frame(width: 32, height: 32).background(Color.primary.opacity(0.08), in: Circle()).contentShape(Circle()) }.buttonStyle(.plain).accessibilityLabel("Settings")
            }
            Group { if s.phone == nil { pairFirst } else if let l = e.live { card(l) } else { drop } }.frame(height: 118)
            if let b = news { banner(b.0, b.1, b.2) }
            if !s.past.isEmpty {
                VStack(alignment: .leading, spacing: 2) {
                    HStack { Text("Recent").fontWeight(.semibold).foregroundStyle(.secondary); Spacer(); if s.past.count > 3 { small(e.finding ? "xmark" : "magnifyingglass", e.finding ? "Close search" : "Search") { e.finding.toggle(); e.find = ""; e.only = 0; typing = e.finding } } }.frame(height: 28).padding(.bottom, 2)
                    if e.finding { search } else { ForEach(s.past.prefix(5)) { row($0) } }
                }
            }
        }
        .font(.system(size: 13)).padding(16).frame(width: 340).modifier(Glass(r: 22))
        .animation(.easeOut(duration: 0.2), value: s.past.count)
    }
    /// A new version, or a phone that has fallen behind.
    private var news: (String, String, String?)? {
        switch up.step {
        case .ready: return ("Flash \(up.info?.version ?? "") is ready", up.info?.notes ?? "", "Update")
        case .building: return ("Updating Flash", "This takes a minute or two. Flash reopens by itself.", nil)
        case .failed(let w) where up.info != nil: return ("The update did not finish", w, "Try again")
        default: return s.phone != nil && e.phoneBuild > 0 && e.phoneBuild < Update.build ? ("Update Flash on your phone", "It has an older version. Open Flash there and tap Update.", nil) : nil
        }
    }
    private func banner(_ a: String, _ b: String, _ button: String?) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 1) { Text(a).fontWeight(.semibold); Text(b).foregroundStyle(.secondary).lineLimit(4).fixedSize(horizontal: false, vertical: true) }
            Spacer(minLength: 0)
            if let button { Button(button) { up.install() }.buttonStyle(Pill(hot: true, height: 28)) } else if up.step == .building { ProgressView().controlSize(.small) }
        }.padding(.horizontal, 14).padding(.vertical, 11).background(Color.primary.opacity(0.07), in: RoundedRectangle(cornerRadius: 16))
    }
    private func small(_ icon: String, _ name: String, _ f: @escaping () -> Void) -> some View {
        Button(action: f) { Image(systemName: icon).font(.system(size: 12, weight: .medium)).frame(width: 28, height: 28).background(Color.primary.opacity(0.08), in: Circle()).contentShape(Circle()) }.buttonStyle(.plain).help(name).accessibilityLabel(name)
    }
    private var found: [Past] {
        s.past.filter { p in
            let media = ["image/", "video/"].contains { Job.mime(p.title).hasPrefix($0) } || ["JPG", "JPEG", "PNG", "HEIC", "GIF", "MP4", "MOV", "WEBP"].contains(p.ext)
            let kind = [true, p.toPhone, !p.toPhone, media, p.words][e.only]
            return kind && e.find.split(separator: " ").allSatisfy { p.title.localizedCaseInsensitiveContains($0) || Names.show(p.title).localizedCaseInsensitiveContains($0) || p.ext.localizedCaseInsensitiveContains($0) || p.text?.localizedCaseInsensitiveContains($0) == true }
        }
    }
    private var search: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 7) { Image(systemName: "magnifyingglass").foregroundStyle(.secondary); TextField("Search by name or type", text: $e.find).textFieldStyle(.plain).focused($typing) }.padding(.horizontal, 12).frame(height: 32).background(Color.primary.opacity(0.08), in: Capsule())
            HStack(spacing: 4) { ForEach(Array(["All", "Sent", "Received", "Media", "Links"].enumerated()), id: \.offset) { i, n in
                Button { e.only = i } label: { Text(n).font(.system(size: 12, weight: .semibold)).padding(.horizontal, 10).frame(height: 26).foregroundStyle(e.only == i ? .white : .primary).background(e.only == i ? blue : Color.primary.opacity(0.08), in: Capsule()).contentShape(Capsule()) }.buttonStyle(.plain) } }
            ScrollView { LazyVStack(alignment: .leading, spacing: 2) { ForEach(found) { row($0) } }; if found.isEmpty { Text("Nothing matches.").foregroundStyle(.secondary).padding(.vertical, 8).frame(maxWidth: .infinity, alignment: .leading) } }.frame(height: 236)
        }
    }
    private var status: String {
        if s.phone == nil { return "Set up to start" }
        if e.bluetooth == .poweredOff { return "Bluetooth is off" }
        if e.bluetooth == .unauthorized { return "Allow Bluetooth in System Settings" }
        if e.missed { return "Not found nearby" }
        if let t = e.lastSeen { return Date().timeIntervalSince(t) < 180 ? "Nearby" : "Last seen \(ago(t))" }
        return "Ready"
    }
    private var pairFirst: some View { Button("Set up Flash") { NotificationCenter.default.post(name: .showSetup, object: nil) }.buttonStyle(Pill(hot: true, height: 34)).frame(maxWidth: .infinity, maxHeight: .infinity) }
    private var drop: some View {
        Button(action: choose) {
            VStack(spacing: 4) { Text(over ? "Let go to send" : "Drop files here").font(.system(size: 15, weight: .semibold)); Text("or click to choose").foregroundStyle(.secondary) }.frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(over ? blue.opacity(0.16) : .clear, in: RoundedRectangle(cornerRadius: 16)).overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(over ? blue : Color.primary.opacity(0.3), style: StrokeStyle(lineWidth: 2, dash: [6, 5]))).contentShape(Rectangle())
        }.buttonStyle(.plain)
        .onDrop(of: [.fileURL, .url, .plainText], isTargeted: Binding(get: { over }, set: { over = $0 })) { p in take(p); return true }
    }
    private func choose() {
        let o = NSOpenPanel(); o.allowsMultipleSelection = true; o.canChooseDirectories = true; o.prompt = "Send"
        NSApp.activate(ignoringOtherApps: true); if o.runModal() == .OK { e.send(urls: o.urls) }
    }
    private func take(_ ps: [NSItemProvider]) {
        let g = DispatchGroup(), lock = NSLock(); var urls: [URL] = [], text: String?
        for p in ps { g.enter(); _ = p.loadObject(ofClass: URL.self) { u, _ in
            if let u { lock.lock(); if u.isFileURL { urls.append(u) } else { text = u.absoluteString }; lock.unlock(); g.leave() }
            else { _ = p.loadObject(ofClass: String.self) { t, _ in lock.lock(); text = t; lock.unlock(); g.leave() } } } }
        g.notify(queue: .main) { if !urls.isEmpty { e.send(urls: urls) } else if let t = text, !t.isEmpty { e.send(Job(text: t)) } }
    }

    @ViewBuilder private func card(_ l: Live) -> some View { if l.phase == .failed { problem(l) } else { journey(l) } }
    /// Problems need room for words, so the picture makes way.
    private func problem(_ l: Live) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(Names.show(l.title)).fontWeight(.semibold).lineLimit(1).truncationMode(.middle)
            Text(l.note).foregroundStyle(.secondary).lineLimit(3).fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            HStack(spacing: 8) { Button("Fix") { NotificationCenter.default.post(name: .showDoctor, object: nil) }.buttonStyle(Pill(height: 28)).help("Check what the connection needs"); Spacer(minLength: 0); Button(l.toPhone ? "Cancel" : "Close") { e.dismiss() }.buttonStyle(Pill(height: 28)); if l.toPhone { Button("Try again") { e.retry() }.buttonStyle(Pill(hot: true, height: 28)) } }
        }
        .padding(.horizontal, 14).padding(.vertical, 12).frame(maxWidth: .infinity, alignment: .leading).background(Color.primary.opacity(0.07), in: RoundedRectangle(cornerRadius: 16))
    }
    private func journey(_ l: Live) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                if l.toPhone { LaptopShape(w: 38) } else { PhoneShape(w: 18) }
                if l.phase == .askReceive || l.phase == .askWifi {
                    Line().stroke(Color.secondary, style: StrokeStyle(lineWidth: 3, dash: [5, 6])).frame(height: 3)
                        .overlay { if l.phase == .askReceive, let i = l.icon { Image(nsImage: i).resizable().aspectRatio(contentMode: .fill).frame(width: 46, height: 46).clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous)).shadow(color: .black.opacity(0.25), radius: 4, y: 2).transition(.scale(scale: 0.6).combined(with: .opacity)).accessibilityLabel("Preview") } }
                        .animation(.spring(response: 0.35, dampingFraction: 0.7), value: l.icon != nil) } else { travel(l) }
                if l.toPhone { PhoneShape(w: 18) } else { LaptopShape(w: 38) }
            }.frame(height: 46)
            Spacer(minLength: 0)
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 0) { Text(head(l)).fontWeight(.semibold).lineLimit(1).truncationMode(.middle); Text(sub(l)).foregroundStyle(.secondary).monospacedDigit().lineLimit(2).fixedSize(horizontal: false, vertical: true) }
                Spacer(minLength: 0)
                switch l.phase {
                case .done: if !l.toPhone, let x = s.past.first?.path, FileManager.default.fileExists(atPath: x) { FolderButton(name: l.title, path: x) }; Button("Done") { e.dismiss(); NotificationCenter.default.post(name: .hidePanel, object: nil) }.buttonStyle(Pill(hot: true, height: 28))
                case .askReceive, .askWifi: Button("No") { e.reply(false) }.buttonStyle(Pill(height: 28)); Button(l.phase == .askWifi ? "Continue" : "Receive") { e.reply(true) }.buttonStyle(Pill(hot: true, height: 28))
                default: Button("Cancel") { e.cancel() }.buttonStyle(Pill(height: 28))
                }
            }
        }
        .padding(.horizontal, 14).padding(.vertical, 12).background(Color.primary.opacity(0.07), in: RoundedRectangle(cornerRadius: 16))
    }
    private struct Line: Shape { func path(in r: CGRect) -> Path { Path { $0.move(to: CGPoint(x: 0, y: r.midY)); $0.addLine(to: CGPoint(x: r.maxX, y: r.midY)) } } }
    private func travel(_ l: Live) -> some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(Color.primary.opacity(0.12)).frame(height: 4); Capsule().fill(blue).frame(width: g.size.width * l.part, height: 4)
                Group { if let i = l.icon { Image(nsImage: i).resizable().aspectRatio(contentMode: .fit).frame(width: 42, height: 42) } else { tileColor(l.ext).frame(width: 34, height: 40).overlay(Text(l.ext).font(.system(size: 9, weight: .bold)).foregroundStyle(.white)).clipShape(RoundedRectangle(cornerRadius: 6)) } }
                    .overlay(alignment: .bottomTrailing) { if l.phase == .done { Image(systemName: "checkmark.circle.fill").symbolRenderingMode(.palette).foregroundStyle(.white, blue).font(.system(size: 18)).offset(x: 5, y: 3).transition(.scale(scale: 0.2).combined(with: .opacity)) } }
                    .shadow(color: .black.opacity(0.25), radius: 4, y: 2).offset(x: (g.size.width - 42) * l.part)
            }.frame(maxHeight: .infinity).animation(.easeOut(duration: 0.3), value: l.part).animation(.spring(response: 0.35, dampingFraction: 0.55), value: l.phase == .done)
        }
    }
    private func head(_ l: Live) -> String { switch l.phase { case .done: return l.toPhone ? "On your phone" : Names.show(l.title); case .askWifi: return "Pause your Wi-Fi?"; default: return Names.show(l.title) } }
    private func sub(_ l: Live) -> String {
        switch l.phase {
        case .looking: return l.note.isEmpty ? "Looking for your phone" : l.note
        case .connecting: return l.viaPhone ? "Wi-Fi pauses for a few seconds" : "Connecting"
        case .moving:
            let time = l.left.map { $0 >= 90 ? "\(($0 + 30) / 60) min left" : "\($0) s left" }
            return "\(size(l.sent)) of \(size(l.total))\n" + [l.speed > 0 ? pace(l.speed) : nil, time].compactMap { $0 }.joined(separator: ", ")
        case .done, .failed: return l.note
        case .askReceive: return "\(size(l.total)) from \(s.phone?.name ?? "your phone")"
        case .askWifi: return l.note.isEmpty ? "A call or VPN is active" : l.note
        }
    }
    private func row(_ p: Past) -> some View {
        let there = p.path.map { FileManager.default.fileExists(atPath: $0) } ?? false
        return HStack(spacing: 11) {
            Tile(path: there ? p.path : nil, ext: p.ext)
            VStack(alignment: .leading, spacing: 0) { Text(Names.show(p.title)).fontWeight(.semibold).lineLimit(1).truncationMode(.middle).help(p.title); Text((p.toPhone ? "To phone, " : "From phone, ") + ago(p.time)).foregroundStyle(.secondary) }
            Spacer(minLength: 0); Image(systemName: p.toPhone ? "arrow.up" : "arrow.down").font(.system(size: 13, weight: .bold)).foregroundStyle(way(p.toPhone, scheme == .dark)).accessibilityLabel(p.toPhone ? "Sent" : "Received")
            if hover == p.id, Engine.canRepeat(p) { small("arrow.clockwise", "Send \(p.title) again") { e.again(p) } }
            if there, let x = p.path { FolderButton(name: p.title, path: x) }
        }
        .padding(.vertical, 6).padding(.horizontal, 2).contentShape(Rectangle())
        .onHover { on in if on { hover = p.id } else if hover == p.id { hover = nil } }
        .onTapGesture { if there, let x = p.path { NSWorkspace.shared.open(URL(fileURLWithPath: x)) } else if let l = p.link, let u = URL(string: l) { NSWorkspace.shared.open(u) } }
        .onDrag { there ? NSItemProvider(object: URL(fileURLWithPath: p.path!) as NSURL) : NSItemProvider(object: (p.link ?? p.title) as NSString) }
        .contextMenu {
            if there { Button("Open") { NSWorkspace.shared.open(URL(fileURLWithPath: p.path!)) }; Button("Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: p.path!)]) } }
            if Engine.canRepeat(p) { Button(p.toPhone ? "Send again" : "Send to phone") { e.again(p) } }
            if let t = p.text, p.link == nil { Button("Copy text") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(t, forType: .string) } }
            if let l = p.link { Button("Copy link") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(l, forType: .string) } }
        }
    }
}

struct SetupView: View {
    @ObservedObject var e: Engine
    @ObservedObject var w: Wifi
    @ObservedObject var login = Login.shared
    @Local private var ready = false
    var close: () -> Void
    var body: some View {
        Group {
            switch e.pairing {
            case .digits(let c, let n): digits(c, n, false)
            case .waiting(let c, let n): digits(c, n, true)
            case .done: finished
            default: if ready { waiting } else { rows }
            }
        }
        .font(.system(size: 13)).frame(width: 560, height: 540).onAppear { e.setupOpen = true }
    }
    private var btOK: Bool { e.bluetooth == .poweredOn }
    private var rows: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 20) {
                RoundedRectangle(cornerRadius: 20, style: .continuous).fill(blue).frame(width: 84, height: 84).overlay(Bolt().fill(.white).frame(width: 56, height: 56))
                VStack(alignment: .leading, spacing: 2) { Text("Set up Flash").font(.system(size: 26, weight: .bold)); Text("You only do this once.").font(.system(size: 15)).foregroundStyle(.secondary) }
            }.padding(.top, 34).padding(.bottom, 26)
            VStack(spacing: 0) {
                item("Bluetooth", e.bluetooth == .poweredOff ? "Turn on Bluetooth to continue" : "Finds your phone nearby", btOK, e.bluetooth == .unauthorized ? "Open Settings" : "Allow") { if e.bluetooth == .unauthorized { open("Privacy_Bluetooth") } else { e.bluetoothOn() } }
                Divider()
                item("Location", "macOS needs this to join your phone directly. Flash never reads your location.", w.allowed, w.refused ? "Open Settings" : "Allow") { if w.refused { open("Privacy_LocationServices") } else { w.askLocation() } }
                Divider()
                item("Open at login", login.problem ?? "Optional, so Flash is always ready.", login.on, "Turn on") { login.set(true) }
            }.padding(.horizontal, 16).padding(.vertical, 4).background(cardFill, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            Spacer()
            HStack { Text(btOK && w.allowed ? "Next, open Flash on your phone." : btOK ? "Allow Location to continue." : "Allow Bluetooth to continue.").foregroundStyle(.secondary); Spacer(); Button("Continue") { ready = true; e.advertise() }.buttonStyle(Pill(hot: true)).disabled(!(btOK && w.allowed)) }
        }.padding(.horizontal, 60).padding(.bottom, 24)
    }
    private func open(_ p: String) { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?\(p)")!) }
    private func item(_ n: String, _ why: String, _ ok: Bool, _ b: String, _ f: @escaping () -> Void) -> some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 1) { Text(n).font(.system(size: 14, weight: .semibold)); Text(why).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true) }
            Spacer(minLength: 0)
            if ok { Image(systemName: "checkmark").font(.system(size: 12, weight: .bold)).foregroundStyle(.white).frame(width: 28, height: 28).background(blue, in: Circle()).accessibilityLabel("Done") } else { Button(b, action: f).buttonStyle(Pill()) }
        }.frame(minHeight: 70)
    }
    private var hint: String { if case .failed(let m) = e.pairing { return m }; return "Follow the steps there. This window will show a number to compare." }
    private var waiting: some View {
        VStack(spacing: 26) {
            HStack(spacing: 14) { LaptopShape(w: 110); Capsule().fill(blue).frame(width: 60, height: 5); PhoneShape(w: 58) }
            VStack(spacing: 4) { Text("Open Flash on your phone").font(.system(size: 26, weight: .bold)); Text(hint).font(.system(size: 15)).foregroundStyle(.secondary).multilineTextAlignment(.center) }
            HStack(spacing: 8) { Circle().fill(e.visitor || e.visible ? blue : Color.secondary).frame(width: 8, height: 8); Text(e.visitor ? "Your phone is connecting" : e.bluetooth == .poweredOff ? "Bluetooth is off on this Mac" : e.visible ? "This Mac is visible as \(e.name)" : "Bluetooth is starting") }.foregroundStyle(.secondary)
            Button("Back") { ready = false }.buttonStyle(Pill())
        }.padding(40).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
    private func digits(_ c: String, _ n: String, _ wait: Bool) -> some View {
        VStack(spacing: 26) {
            VStack(spacing: 2) { Text("Does your phone show this?").font(.system(size: 26, weight: .bold)); Text("\(n) wants to pair.").font(.system(size: 15)).foregroundStyle(.secondary) }
            HStack(spacing: 26) { Text(c.prefix(3)); Text(c.suffix(3)) }.font(.system(size: 76, weight: .bold)).monospacedDigit().textSelection(.disabled)
            HStack(spacing: 10) { Button("They are different") { e.answer(false) }.buttonStyle(Pill()).disabled(wait); Button(wait ? "Now confirm on your phone" : "They match") { e.answer(true) }.buttonStyle(Pill(hot: true)).disabled(wait) }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }
    private var finished: some View {
        VStack(spacing: 24) {
            Image(systemName: "checkmark").font(.system(size: 40, weight: .bold)).foregroundStyle(.white).frame(width: 92, height: 92).background(blue, in: Circle())
            VStack(spacing: 2) { Text("Your phone is paired").font(.system(size: 26, weight: .bold)); Text("Flash lives in your menu bar. Drop a file on the bolt to send it.").font(.system(size: 15)).foregroundStyle(.secondary); Text("If macOS asks about your \(Store.shared.folder.lastPathComponent) folder, choose Allow.").foregroundStyle(.secondary).padding(.top, 8) }
            Button("Done", action: close).buttonStyle(Pill(hot: true)).keyboardShortcut(.defaultAction)
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct SettingsView: View {
    @ObservedObject var s: Store
    @ObservedObject var login = Login.shared
    @ObservedObject var key = Hotkey.shared
    @ObservedObject var up = Update.shared
    @Local private var sure = false
    @Local private var types = false
    var body: some View {
        ScrollView { VStack(alignment: .leading, spacing: 16) {
            card {
                row(s.phone?.name ?? "No phone", sure ? "Unpair on the phone too, then set up again." : s.phone.map { "Paired \($0.since.formatted(.dateTime.day().month(.wide)))" } ?? "Set up to start") {
                    if s.phone == nil { Button("Set up") { NotificationCenter.default.post(name: .showSetup, object: nil) }.buttonStyle(Pill(hot: true)) }
                    else { Button(sure ? "Unpair now" : "Unpair") { if sure { Engine.shared.forgetQueue(); s.unpair(); sure = false } else { sure = true } }.buttonStyle(Pill(hot: sure)) } }
            }
            card {
                row("Save received files to", s.folder.lastPathComponent) { Button("Change") { let o = NSOpenPanel(); o.canChooseFiles = false; o.canChooseDirectories = true; o.canCreateDirectories = true; o.directoryURL = s.folder; if o.runModal() == .OK, let u = o.url { s.folder = u } }.buttonStyle(Pill()) }; Divider()
                row("Sort by type", s.folders.isEmpty ? "Everything goes to \(s.folder.lastPathComponent)" : Kind.allCases.compactMap { k in s.folder(for: k).map { "\(k.rawValue) to \($0.lastPathComponent)" } }.joined(separator: ", ")) { Button(types ? "Hide" : "Choose") { types.toggle() }.buttonStyle(Pill()) }; Divider()
                if types { ForEach(Kind.allCases, id: \.self) { k in
                    row(k.rawValue, s.folder(for: k)?.lastPathComponent ?? "Same as everything else") {
                        if s.folder(for: k) != nil { Button("Reset") { s.set(nil, for: k) }.buttonStyle(Pill()) }
                        Button("Change") { let o = NSOpenPanel(); o.canChooseFiles = false; o.canChooseDirectories = true; o.canCreateDirectories = true; o.directoryURL = s.folder(for: k) ?? usual(k); if o.runModal() == .OK, let u = o.url { s.set(u, for: k) } }.buttonStyle(Pill())
                    }.padding(.leading, 16); Divider() } }
                row("Ask before receiving", nil) { toggle($s.ask) }; Divider()
                row("Ask before pausing Wi-Fi", "For a call, a VPN, or a send of over a minute") { toggle($s.askWifi) }; Divider()
                row("Open links and photos when they arrive", nil) { toggle($s.openArrivals) }; Divider()
                row("Sounds", "When something arrives or is sent") { toggle($s.sounds) }
            }
            card {
                row("Open at login", login.problem) { toggle(Binding(get: { login.on }, set: { login.set($0) })) }; Divider()
                row("Shortcut to send the Finder selection", key.recording ? "Press the keys you want, or Esc" : "Needs one extra permission") {
                    if key.label != nil && !key.recording { Button("Remove") { key.clear() }.buttonStyle(Pill()) }
                    Button(key.recording ? "Listening" : key.label ?? "Set shortcut") { key.record() }.buttonStyle(Pill(hot: key.recording)) }; Divider()
                row("Theme", nil) { HStack(spacing: 2) { ForEach(Array(["System", "Light", "Dark"].enumerated()), id: \.offset) { i, n in
                    Button { s.theme = i } label: { Text(n).font(.system(size: 12, weight: .semibold)).padding(.horizontal, 12).frame(height: 26).foregroundStyle(s.theme == i ? .white : .primary).background(s.theme == i ? blue : .clear, in: Capsule()).contentShape(Capsule()) }.buttonStyle(.plain) } }.padding(2).background(Color.primary.opacity(0.08), in: Capsule()) }
            }
            card {
                row("Fix connection", "Checks everything Flash needs") { Button("Check") { NotificationCenter.default.post(name: .showDoctor, object: nil) }.buttonStyle(Pill()) }; Divider()
                row("Flash \(Update.version)", version) {
                    if case .failed = up.step, up.info != nil { Button("Show log") { NSWorkspace.shared.open(Update.log) }.buttonStyle(Pill()) }
                    if up.step == .building || up.step == .checking { ProgressView().controlSize(.small) } else if up.info != nil { Button("Update") { up.install() }.buttonStyle(Pill(hot: true)) } else { Button("Check for update") { up.check(now: true) }.buttonStyle(Pill()) } }
            }
            HStack { Text("Developer: Chimezie").foregroundStyle(.secondary); Spacer(); Button("Quit Flash") { NSApp.terminate(nil) }.buttonStyle(Pill()) }
        }.padding(.horizontal, 20).padding(.top, 8).padding(.bottom, 20) }.font(.system(size: 13)).frame(width: 560, height: 600)
    }
    private var version: String {
        switch up.step { case .checking: return "Checking"; case .current: return "You have the latest version"; case .ready: return "Flash \(up.info?.version ?? "") is ready. \(up.info?.notes ?? "")"; case .building: return "Updating. Flash reopens by itself."; case .failed(let w): return w; case .none: return "Installed from your flash folder" }
    }
    private func usual(_ k: Kind) -> URL? { FileManager.default.urls(for: [.photos: .picturesDirectory, .videos: .moviesDirectory, .music: .musicDirectory, .documents: .documentDirectory][k]!, in: .userDomainMask).first }
    private func toggle(_ b: Binding<Bool>) -> some View { Toggle("", isOn: b).toggleStyle(.switch).tint(blue).labelsHidden() }
    private func card<C: View>(@ViewBuilder _ c: () -> C) -> some View { VStack(spacing: 0, content: c).padding(.horizontal, 16).padding(.vertical, 2).background(cardFill, in: RoundedRectangle(cornerRadius: 14, style: .continuous)) }
    private func row<C: View>(_ a: String, _ b: String?, @ViewBuilder _ c: () -> C) -> some View {
        HStack(spacing: 10) { VStack(alignment: .leading, spacing: 0) { Text(a).fontWeight(.semibold); if let b { Text(b).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true) } }; Spacer(minLength: 8); c() }.padding(.vertical, 7).frame(minHeight: 54)
    }
}

/// Everything the connection needs, with a button for whatever is wrong.
struct DoctorView: View {
    @ObservedObject var e: Engine
    @ObservedObject var w: Wifi
    @ObservedObject var s: Store
    @ObservedObject var login = Login.shared
    @Local private var tick = 0
    private struct Test: Identifiable { var id: String { name }; var name: String, why: String, ok: Bool?, button = "Open Settings", go: () -> Void = {} }
    private func open(_ p: String) { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:\(p)")!) }
    private var tests: [Test] {
        _ = tick
        let wifiOn = w.on, vpn = !Wifi.addresses("utun").isEmpty || !Wifi.addresses("ppp").isEmpty
        let folder = FileManager.default.isWritableFile(atPath: s.folder.path)
        var t = [
            Test(name: "Bluetooth", why: e.bluetooth == .unauthorized ? "Not allowed. Turn it on for Flash." : e.bluetooth == .poweredOff ? "Off. Flash uses it to find your phone." : e.bluetooth == .poweredOn ? "On" : "Not started yet", ok: e.bluetooth == .poweredOn, button: e.bluetooth == .unknown ? "Turn on" : "Open Settings") { if e.bluetooth == .unknown { e.bluetoothOn() } else { open(e.bluetooth == .unauthorized ? "com.apple.preference.security?Privacy_Bluetooth" : "com.apple.BluetoothSettings") } },
            Test(name: "Visible to your phone", why: e.visible ? "Yes, as \(e.name)" : "Your phone cannot find this Mac yet.", ok: e.visible, button: "Try again") { e.advertise() },
            Test(name: "Wi-Fi", why: wifiOn == nil ? "This Mac has no Wi-Fi. Files can only move over a shared network." : wifiOn == true ? "On. It does not need to be connected." : "Off. Files travel over it.", ok: wifiOn == true, button: wifiOn == nil ? "" : "Turn on") { w.turnOn() },
            Test(name: "Location permission", why: w.allowed ? "Allowed" : "macOS needs this to join your phone directly.", ok: w.allowed, button: w.refused ? "Open Settings" : "Allow") { if w.refused { open("com.apple.preference.security?Privacy_LocationServices") } else { w.askLocation() } },
            Test(name: "Save folder", why: folder ? s.folder.lastPathComponent : "Flash cannot save to \(s.folder.lastPathComponent).", ok: folder, button: "Settings") { NotificationCenter.default.post(name: .showSettings, object: nil) },
            Test(name: s.phone?.name ?? "Your phone", why: s.phone == nil ? "Not paired yet" : e.lastSeen.map { "Last connected \(ago($0))" } ?? "Not connected since Flash opened. Send it something to test.", ok: s.phone == nil ? false : e.lastSeen == nil ? nil : true, button: "Set up") { NotificationCenter.default.post(name: .showSetup, object: nil) }]
        if !login.on { t.append(Test(name: "Open at login", why: "Off, so Flash is not ready after a restart.", ok: nil, button: "Turn on") { login.set(true) }) }
        if vpn { t.append(Test(name: "VPN", why: "A VPN may be active. If transfers fail, turn it off and try again.", ok: nil, button: "")) }
        return t.filter { $0.ok == false } + t.filter { $0.ok != false }
    }
    var body: some View {
        let t = tests, bad = t.filter { $0.ok == false }.count
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 2) { Text("Fix connection").font(.system(size: 24, weight: .bold)); Text(bad == 0 ? "Everything on this Mac looks right." : bad == 1 ? "One thing needs attention." : "\(bad) things need attention.").font(.system(size: 14)).foregroundStyle(.secondary) }
            ScrollView { VStack(spacing: 0) { ForEach(t) { x in
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 0) { Text(x.name).fontWeight(.semibold); Text(x.why).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true) }
                    Spacer(minLength: 8)
                    if x.ok == true { Image(systemName: "checkmark").font(.system(size: 11, weight: .bold)).foregroundStyle(.white).frame(width: 24, height: 24).background(blue, in: Circle()).accessibilityLabel("OK") }
                    else if !x.button.isEmpty, x.ok == false || x.name == "Open at login" { Button(x.button, action: x.go).buttonStyle(Pill(hot: x.ok == false)) }
                }.padding(.vertical, 7).frame(minHeight: 52)
                if x.id != t.last?.id { Divider() }
            } }.padding(.horizontal, 16).padding(.vertical, 2).background(cardFill, in: RoundedRectangle(cornerRadius: 14, style: .continuous)) }
            Text("To test everything, open Flash on your phone, then Settings, Fix connection, Test the connection.").foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }.font(.system(size: 13)).padding(.horizontal, 20).padding(.top, 8).padding(.bottom, 20).frame(width: 560, height: 600)
            .onReceive(Timer.publish(every: 1.5, on: .main, in: .common).autoconnect()) { _ in tick += 1 }
    }
}
