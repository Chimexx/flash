import AppKit
import Carbon.HIToolbox
import QuickLookThumbnailing
import ServiceManagement

enum Thumbs {
    static func make(_ path: String) async -> NSImage? {
        let r = QLThumbnailGenerator.Request(fileAt: URL(fileURLWithPath: path), size: CGSize(width: 72, height: 72), scale: 2, representationTypes: .all)
        return try? await QLThumbnailGenerator.shared.generateBestRepresentation(for: r).nsImage
    }
    /// A light JPEG, small enough to go over Bluetooth in a moment.
    static func small(_ i: NSImage, _ side: CGFloat = 160) -> Data? {
        let k = side / max(i.size.width, i.size.height, 1), w = max(1, Int(i.size.width * k)), h = max(1, Int(i.size.height * k))
        guard let b = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: w, pixelsHigh: h, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0) else { return nil }
        NSGraphicsContext.saveGraphicsState(); defer { NSGraphicsContext.restoreGraphicsState() }
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: b); NSColor.white.setFill(); NSRect(x: 0, y: 0, width: w, height: h).fill()
        i.draw(in: NSRect(x: 0, y: 0, width: w, height: h)); return b.representation(using: .jpeg, properties: [.compressionFactor: 0.6])
    }
}

final class Login: ObservableObject {
    static let shared = Login()
    @Published var on = SMAppService.mainApp.status == .enabled
    @Published var problem: String?
    func set(_ v: Bool) {
        do { if v { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }; problem = nil } catch { problem = "macOS refused: \(error.localizedDescription)" }
        on = SMAppService.mainApp.status == .enabled
        if v, SMAppService.mainApp.status == .requiresApproval { problem = "Turn Flash on in Login Items"; SMAppService.openSystemSettingsLoginItems() }
    }
}

/// A shortcut that sends whatever is selected in Finder.
final class Hotkey: ObservableObject {
    static let shared = Hotkey()
    @Published var label = UserDefaults.standard.string(forKey: "keyLabel")
    @Published var recording = false
    private var ref: EventHotKeyRef?, monitor: Any?, installed = false

    func start() { let d = UserDefaults.standard; if label != nil { register(UInt32(d.integer(forKey: "keyCode")), UInt32(d.integer(forKey: "keyMods"))) } }
    private func register(_ code: UInt32, _ mods: UInt32) {
        if let r = ref { UnregisterEventHotKey(r); ref = nil }
        if !installed {
            installed = true; var t = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
            InstallEventHandler(GetApplicationEventTarget(), { _, _, _ in DispatchQueue.main.async { Hotkey.sendSelection() }; return noErr }, 1, &t, nil, nil)
        }
        RegisterEventHotKey(code, mods, EventHotKeyID(signature: 0x464C5348, id: 1), GetApplicationEventTarget(), 0, &ref)
    }
    func record() {
        guard !recording else { stop(); return }
        recording = true
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] e in
            guard let self else { return e }
            let f = e.modifierFlags.intersection([.command, .option, .control, .shift])
            if e.keyCode == 53 { stop(); return nil }
            guard !f.subtracting(.shift).isEmpty, let c = e.charactersIgnoringModifiers?.uppercased(), !c.isEmpty else { NSSound.beep(); return nil }
            var m = 0, l = ""
            if f.contains(.control) { m |= controlKey; l += "⌃" }; if f.contains(.option) { m |= optionKey; l += "⌥" }; if f.contains(.shift) { m |= shiftKey; l += "⇧" }; if f.contains(.command) { m |= cmdKey; l += "⌘" }
            l += e.keyCode == 49 ? "Space" : c
            let d = UserDefaults.standard; d.set(Int(e.keyCode), forKey: "keyCode"); d.set(m, forKey: "keyMods"); d.set(l, forKey: "keyLabel")
            label = l; register(UInt32(e.keyCode), UInt32(m)); stop(); return nil
        }
    }
    private func stop() { recording = false; if let m = monitor { NSEvent.removeMonitor(m); monitor = nil } }
    func clear() { if let r = ref { UnregisterEventHotKey(r); ref = nil }; label = nil; UserDefaults.standard.removeObject(forKey: "keyLabel") }

    static func sendSelection() {
        let src = "tell application \"Finder\"\nset r to \"\"\nrepeat with x in (get selection as alias list)\nset r to r & POSIX path of x & linefeed\nend repeat\nreturn r\nend tell"
        var err: NSDictionary?
        let r = NSAppleScript(source: src)?.executeAndReturnError(&err).stringValue ?? ""
        let u = r.split(separator: "\n").map { URL(fileURLWithPath: String($0)) }
        if u.isEmpty { NSSound.beep(); if err != nil { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Automation")!) } } else { Engine.shared.send(urls: u) }
    }
}
