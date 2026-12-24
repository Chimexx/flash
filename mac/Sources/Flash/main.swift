import AppKit
import Combine
import FlashCore
import SwiftUI

final class KeyPanel: NSPanel { override var canBecomeKey: Bool { true } }

final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    private let e = Engine.shared, s = Store.shared
    private var item: NSStatusItem!, panel: KeyPanel!, host: NSHostingView<PanelView>!, outside: Any?, watch: [AnyCancellable] = []
    private var setup: NSWindow?, settings: NSWindow?

    func applicationDidFinishLaunching(_ n: Notification) {
        s.applyTheme()
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        item.button?.action = #selector(toggle); item.button?.target = self; item.button?.setAccessibilityLabel("Flash")
        // Files can be dropped straight on the bolt.
        item.button?.window?.registerForDraggedTypes([.fileURL, .URL, .string]); item.button?.window?.delegate = self

        host = NSHostingView(rootView: PanelView(e: e, s: s)); host.sizingOptions = [.intrinsicContentSize]
        panel = KeyPanel(contentRect: .init(x: 0, y: 0, width: 340, height: 300), styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        panel.isOpaque = false; panel.backgroundColor = .clear; panel.hasShadow = true; panel.level = .popUpMenu; panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]; panel.contentView = host; panel.isReleasedWhenClosed = false

        let c = NotificationCenter.default
        c.addObserver(forName: .showPanel, object: nil, queue: .main) { [weak self] _ in self?.open() }
        c.addObserver(forName: .showSetup, object: nil, queue: .main) { [weak self] _ in self?.showSetup() }
        c.addObserver(forName: .showSettings, object: nil, queue: .main) { [weak self] _ in self?.showSettings() }
        Publishers.Merge4(e.$live.map { _ in () }, e.$missed.map { _ in () }, e.$bluetooth.map { _ in () }, s.objectWillChange.map { _ in () })
            .receive(on: DispatchQueue.main).sink { [weak self] in self?.icon(); self?.place() }.store(in: &watch)

        NSApp.servicesProvider = self; NSUpdateDynamicServices()
        e.start(); Hotkey.shared.start(); icon()
        if s.phone == nil { showSetup() }
    }
    func applicationWillTerminate(_ n: Notification) { e.wifi.quitting() }
    func applicationShouldHandleReopen(_ a: NSApplication, hasVisibleWindows: Bool) -> Bool { s.phone == nil ? showSetup() : open(); return false }

    // MARK: Menu bar bolt: solid when ready, filling while it sends, outline when the phone is not around

    private func icon() {
        let away = s.phone == nil || e.missed || e.bluetooth != .poweredOn
        let part = e.live.map { $0.phase == .moving ? $0.part : $0.phase == .done ? 1 : $0.phase == .failed ? 0 : 0.08 } ?? (away ? 0 : 1)
        let i = NSImage(size: NSSize(width: 18, height: 18), flipped: true) { r in
            let p = Bolt().path(in: r.insetBy(dx: 0.5, dy: 0.5)).cgPath; guard let g = NSGraphicsContext.current?.cgContext else { return false }
            g.setLineWidth(1.2); g.setLineJoin(.round); g.addPath(p); g.strokePath()
            let top = 1.5 + 15 * (1 - part); g.clip(to: CGRect(x: 0, y: top, width: 18, height: 18 - top)); g.addPath(p); g.fillPath(); return true
        }
        i.isTemplate = true; item.button?.image = i
    }

    @objc private func toggle() { panel.isVisible ? close() : open() }
    private func open() {
        guard panel != nil else { return }
        place(); guard !panel.isVisible else { return }
        panel.alphaValue = 0; panel.makeKeyAndOrderFront(nil); item.button?.highlight(true)
        NSAnimationContext.runAnimationGroup { $0.duration = 0.16; panel.animator().alphaValue = 1 }
        outside = NSEvent.addGlobalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown]) { [weak self] _ in self?.close() }
    }
    private func close() { if let o = outside { NSEvent.removeMonitor(o); outside = nil }; panel.orderOut(nil); item.button?.highlight(false) }
    private func place() {
        guard let b = item.button?.window?.frame, let scr = item.button?.window?.screen ?? NSScreen.main else { return }
        let z = host.fittingSize; let x = min(max(b.midX - z.width / 2, scr.visibleFrame.minX + 8), scr.visibleFrame.maxX - z.width - 8)
        panel.setFrame(NSRect(x: x, y: b.minY - z.height - 6, width: z.width, height: z.height), display: true); panel.invalidateShadow()
    }

    // MARK: Dropping on the bolt

    @objc func draggingEntered(_ i: NSDraggingInfo) -> NSDragOperation { open(); return .copy }
    @objc func performDragOperation(_ i: NSDraggingInfo) -> Bool { take(i.draggingPasteboard) }
    @discardableResult private func take(_ pb: NSPasteboard) -> Bool {
        if let u = pb.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL], !u.isEmpty { e.send(urls: u); return true }
        if let t = pb.string(forType: .URL) ?? pb.string(forType: .string), !t.isEmpty { e.send(Job(text: t)); return true }
        return false
    }

    // MARK: Right-click "Send with Flash", and the Share menu

    @objc func sendWithFlash(_ pb: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) { if !take(pb) { error.pointee = "Nothing to send" } }
    func application(_ a: NSApplication, open urls: [URL]) {
        let f = urls.filter(\.isFileURL); if !f.isEmpty { e.send(urls: f) }
        guard urls.contains(where: { $0.scheme == "flash" }) else { return }
        let pb = NSPasteboard(name: .init("app.flash.share")); var files: [URL] = [], data: [(String, Data)] = [], text: String?
        for i in pb.pasteboardItems ?? [] {
            if let u = i.string(forType: .fileURL).flatMap(URL.init(string:)) { files.append(u) }
            else if let n = i.string(forType: .init("app.flash.name")), let d = i.data(forType: .init("app.flash.data")) { data.append((n, d)) }
            else if let t = i.string(forType: .string) { text = t }
        }
        pb.clearContents()
        if !files.isEmpty || !data.isEmpty { e.send(urls: files, data: data) } else if let t = text { e.send(Job(text: t)) }
    }

    // MARK: Windows

    private func window<V: View>(_ v: V, _ t: String) -> NSWindow {
        let w = NSWindow(contentRect: .init(x: 0, y: 0, width: 560, height: 540), styleMask: [.titled, .closable, .miniaturizable], backing: .buffered, defer: false)
        w.title = t; w.titlebarAppearsTransparent = true; w.isReleasedWhenClosed = false; w.contentView = NSHostingView(rootView: v); w.delegate = self; w.center(); return w
    }
    private func front(_ w: NSWindow) { close(); NSApp.activate(ignoringOtherApps: true); w.makeKeyAndOrderFront(nil) }
    private func showSetup() { if s.phone == nil { e.pairing = .none }; if setup == nil { setup = window(SetupView(e: e, w: e.wifi) { [weak self] in self?.setup?.close(); self?.open() }, "") }; e.setupOpen = true; front(setup!) }
    private func showSettings() { if settings == nil { settings = window(SettingsView(s: s), "Flash settings") }; front(settings!) }
    func windowWillClose(_ n: Notification) { if n.object as? NSWindow === setup { setup = nil; e.setupOpen = false; e.pairing = .none } }

    // MARK: Pictures of every screen, for comparing with the design: Flash --shots <folder>

    func shots(_ dir: String) {
        let t: [Past] = [Past(title: "IMG_2041.jpg", toPhone: false, time: Date().addingTimeInterval(-120), ext: "JPG", path: nil, link: nil), Past(title: "Voice note.m4a", toPhone: false, time: Date().addingTimeInterval(-3700), ext: "M4A", path: nil, link: nil), Past(title: "Trip plan.pdf", toPhone: true, time: Date().addingTimeInterval(-90_000), ext: "PDF", path: nil, link: nil)]
        s.demo(t)
        func snap<V: View>(_ v: V, _ n: String, _ dark: Bool) {
            let glass = v is PanelView; let h = NSHostingView(rootView: v); let z = h.fittingSize
            let w = NSWindow(contentRect: NSRect(origin: .zero, size: z), styleMask: .borderless, backing: .buffered, defer: false); w.appearance = NSAppearance(named: dark ? .darkAqua : .aqua); w.contentView = h; if glass { w.isOpaque = false; w.backgroundColor = .clear }; w.level = .floating; w.center()
            w.orderFrontRegardless(); RunLoop.main.run(until: Date().addingTimeInterval(0.5))
            let f = w.frame, top = (NSScreen.screens.first?.frame.maxY ?? 0) - f.maxY
            let p = Process(); p.executableURL = URL(fileURLWithPath: "/usr/sbin/screencapture")
            p.arguments = ["-x", "-R\(Int(f.minX) - 12),\(Int(top) - 12),\(Int(f.width) + 24),\(Int(f.height) + 24)", "\(dir)/\(n)-\(dark ? "dark" : "light").png"]
            try? p.run(); p.waitUntilExit(); w.orderOut(nil)
        }
        for d in [false, true] {
            e.live = nil; snap(PanelView(e: e, s: s), "panel", d)
            e.live = Live(toPhone: true, title: "Budget.xlsx", ext: "XLSX", phase: .moving, sent: 13_200_000, total: 24_000_000, left: 1, speed: 24_000_000); snap(PanelView(e: e, s: s), "sending", d)
            e.live = Live(toPhone: false, title: "3 photos", ext: "JPG", phase: .done, total: 24, note: "Saved in Downloads"); snap(PanelView(e: e, s: s), "done", d)
            e.live = Live(toPhone: true, title: "Budget.xlsx", ext: "XLSX", phase: .failed, note: "Your phone did not answer. Unlock it, keep it close, then try again."); snap(PanelView(e: e, s: s), "failed", d)
            e.pairing = .none; snap(SetupView(e: e, w: e.wifi) {}, "setup", d); e.pairing = .digits("482913", "S21+"); snap(SetupView(e: e, w: e.wifi) {}, "digits", d); e.pairing = .done; snap(SetupView(e: e, w: e.wifi) {}, "paired", d)
            snap(SettingsView(s: s), "settings", d)
        }
    }
}

let app = NSApplication.shared, delegate = AppDelegate()
if let i = CommandLine.arguments.firstIndex(of: "--shots"), CommandLine.arguments.count > i + 1 { app.setActivationPolicy(.accessory); delegate.shots(CommandLine.arguments[i + 1]); exit(0) }
// Only one copy runs at a time.
if let id = Bundle.main.bundleIdentifier, let o = NSRunningApplication.runningApplications(withBundleIdentifier: id).first(where: { $0 != .current }) { o.activate(); exit(0) }
app.delegate = delegate; app.setActivationPolicy(.accessory); app.run()
