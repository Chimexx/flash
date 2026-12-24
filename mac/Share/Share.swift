import AppKit
import UniformTypeIdentifiers

/// The "Flash" entry in Share menus. It hands the items to the Flash app and closes.
@objc(ShareController) final class ShareController: NSViewController {
    override func loadView() { view = NSView(frame: NSRect(x: 0, y: 0, width: 1, height: 1)) }
    override func viewDidAppear() {
        super.viewDidAppear()
        let ps = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        let g = DispatchGroup(), lock = NSLock(); var out: [NSPasteboardItem] = []
        func add(_ f: (NSPasteboardItem) -> Void) { let i = NSPasteboardItem(); f(i); lock.lock(); out.append(i); lock.unlock() }
        for p in ps {
            g.enter()
            if p.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
                _ = p.loadObject(ofClass: URL.self) { u, _ in if let u { add { $0.setString(u.absoluteString, forType: .fileURL) } }; g.leave() }
            } else if p.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                _ = p.loadObject(ofClass: URL.self) { u, _ in if let u { add { $0.setString(u.isFileURL ? u.absoluteString : u.absoluteString, forType: u.isFileURL ? .fileURL : .string) } }; g.leave() }
            } else if let t = p.registeredTypeIdentifiers.first(where: { UTType($0)?.conforms(to: .image) == true || UTType($0)?.conforms(to: .audiovisualContent) == true || UTType($0)?.conforms(to: .pdf) == true }) {
                p.loadFileRepresentation(forTypeIdentifier: t) { u, _ in
                    if let u, let d = try? Data(contentsOf: u) { add { $0.setString(p.suggestedName.map { n in (n as NSString).pathExtension.isEmpty ? n + "." + u.pathExtension : n } ?? u.lastPathComponent, forType: .init("app.flash.name")); $0.setData(d, forType: .init("app.flash.data")) } }
                    g.leave()
                }
            } else { _ = p.loadObject(ofClass: String.self) { t, _ in if let t { add { $0.setString(t, forType: .string) } }; g.leave() } }
        }
        g.notify(queue: .main) { [self] in
            let pb = NSPasteboard(name: .init("app.flash.share")); pb.clearContents(); pb.writeObjects(out)
            if !out.isEmpty { NSWorkspace.shared.open(URL(string: "flash://share")!) }
            extensionContext?.completeRequest(returningItems: nil)
        }
    }
}
