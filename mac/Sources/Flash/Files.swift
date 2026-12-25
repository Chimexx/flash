import AppKit
import FlashCore
import UniformTypeIdentifiers

/// Something waiting to go to the phone.
final class Job {
    let id = hex(FlashCrypto.random(4)), files: [Outgoing], text: String?, title: String, ext: String, sources: [String]
    private(set) var icon: NSImage?
    /// A small picture of what is inside, for the other side to look at before accepting.
    private(set) var pic: Data?
    var source: String? { sources.first }
    var bytes: Int64 { files.reduce(0) { $0 + $1.size } }

    init(text t: String) {
        files = []; text = String(t.prefix(20_000)); icon = nil; sources = []
        let link = Job.isLink(t); title = link ? "Link" : "Text"; ext = link ? "LINK" : "TEXT"
    }
    init(urls: [URL], data: [(String, Data)] = []) throws {
        text = nil
        var out: [Outgoing] = [], names = Set<String>()
        for u in urls {
            let top = Names.unique(u.lastPathComponent) { names.contains($0) }; names.insert(top)
            var dir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: u.path, isDirectory: &dir) else { throw Problem("\(u.lastPathComponent) could not be found") }
            if !dir.boolValue { out.append(try Job.file(u, top)); continue }
            let base = u.standardizedFileURL.path
            let keys: [URLResourceKey] = [.isRegularFileKey, .fileSizeKey, .contentModificationDateKey]
            guard let walk = FileManager.default.enumerator(at: u.standardizedFileURL, includingPropertiesForKeys: keys) else { continue }
            for case let f as URL in walk where (try? f.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true && f.lastPathComponent != ".DS_Store" {
                out.append(try Job.file(f, top + String(f.standardizedFileURL.path.dropFirst(base.count))))
            }
        }
        for (n, d) in data {
            let name = Names.unique(n) { names.contains($0) }; names.insert(name)
            out.append(Outgoing(path: name, size: Int64(d.count), modified: Int64(Date().timeIntervalSince1970 * 1000), mime: Job.mime(name)) { off in
                var at = Int(off); return { k in defer { at += k }; return at < d.count ? d.subdata(in: at..<min(at + k, d.count)) : Data() } })
        }
        guard !out.isEmpty else { throw Problem("There are no files to send") }
        files = out
        title = urls.count == 1 && data.isEmpty ? urls[0].lastPathComponent : Job.title(out)
        ext = Job.ext(title); sources = urls.map(\.path); icon = urls.first.map { NSWorkspace.shared.icon(forFile: $0.path) }
        if let u = urls.first { Task { @MainActor [weak self] in if let i = await Thumbs.make(u.path), let self { self.icon = i; self.pic = Thumbs.small(i) } } }
    }
    static func isLink(_ t: String) -> Bool { t.trimmingCharacters(in: .whitespacesAndNewlines).range(of: "^https?://\\S+$", options: .regularExpression) != nil }
    static func mime(_ n: String) -> String { UTType(filenameExtension: (n as NSString).pathExtension)?.preferredMIMEType ?? "application/octet-stream" }
    static func ext(_ n: String) -> String { let e = (n as NSString).pathExtension.uppercased(); return e.isEmpty ? "FILE" : String(e.prefix(4)) }
    static func title(_ f: [Outgoing]) -> String {
        if f.count == 1 { return (f[0].path as NSString).lastPathComponent }
        if f.allSatisfy({ $0.mime.hasPrefix("image/") }) { return "\(f.count) photos" }
        if f.allSatisfy({ $0.mime.hasPrefix("video/") }) { return "\(f.count) videos" }
        return "\(f.count) files"
    }
    private static func file(_ u: URL, _ path: String) throws -> Outgoing {
        let a = try FileManager.default.attributesOfItem(atPath: u.resolvingSymlinksInPath().path)
        let n = (a[.size] as? NSNumber)?.int64Value ?? 0, m = (a[.modificationDate] as? Date ?? Date()).timeIntervalSince1970
        return Outgoing(path: path, size: n, modified: Int64(m * 1000), mime: mime(path)) { off in
            let h = try FileHandle(forReadingFrom: u); try h.seek(toOffset: UInt64(off))
            return { k in
                var d = Data()
                while d.count < k, let x = try h.read(upToCount: k - d.count), !x.isEmpty { d.append(x) }
                return d
            }
        }
    }
}

/// Saves into the chosen folder. Files stay hidden until they are complete, and an interrupted transfer carries on later.
final class Saver: Inbox {
    private struct State: Codable { var x = "", fp = "", at = Date(), done: [String] = [], tops: [String: String] = [:], folder = "" }
    private var s = State(), name = "", time: Int64 = 0
    private let folder: URL, places: [Kind: URL], fm = FileManager.default
    private var type = "", again = false
    /// The last delivery that arrived whole. If its confirmation got lost, the phone asks again, and nothing needs to be sent twice.
    private static var finished = ""
    var repeated: Bool { again }
    var saved: [URL] { s.done.map { URL(fileURLWithPath: $0) } }
    /// Removes what is left of a transfer that was given up on more than a day ago.
    static func sweep() {
        guard let j = UserDefaults.standard.data(forKey: "partial"), let o = try? JSONDecoder().decode(State.self, from: j), Date().timeIntervalSince(o.at) > 86_400 else { return }
        try? FileManager.default.removeItem(at: URL(fileURLWithPath: o.folder).appendingPathComponent(".flash-\(Names.clean(o.x))-\(o.done.count)")); UserDefaults.standard.removeObject(forKey: "partial")
    }
    /// What to show in history: the file itself, or the folder it came in.
    var top: URL? { s.tops.count == 1 && saved.count > 1 ? folder.appendingPathComponent(s.tops.values.first!) : saved.first }
    init(_ f: URL, _ p: [Kind: URL] = [:]) { folder = f; places = p }
    private var part: URL { folder.appendingPathComponent(".flash-\(Names.clean(s.x))-\(s.done.count)") }
    private func keep() { UserDefaults.standard.set(try? JSONEncoder().encode(s), forKey: "partial") }

    func begin(id: String, print p: String, count: Int, bytes: Int64) throws -> (Int, Int64) {
        if id == Saver.finished { again = true; return (count, 0) }
        if let j = UserDefaults.standard.data(forKey: "partial"), let o = try? JSONDecoder().decode(State.self, from: j) {
            s = o
            if o.x == id, o.fp == p, o.folder == folder.path, Date().timeIntervalSince(o.at) < 86_400 {
                let n = ((try? fm.attributesOfItem(atPath: part.path)[.size]) as? NSNumber)?.int64Value ?? 0
                return (s.done.count, n)
            }
            try? fm.removeItem(at: URL(fileURLWithPath: o.folder).appendingPathComponent(part.lastPathComponent))
        }
        s = State(x: id, fp: p, at: Date(), folder: folder.path)
        try fm.createDirectory(at: folder, withIntermediateDirectories: true); keep()
        return (0, 0)
    }
    private final class Out: Writer {
        let h: FileHandle
        init(_ u: URL, _ off: Int64) throws { h = try FileHandle(forWritingTo: u); try h.truncate(atOffset: UInt64(off)); try h.seekToEnd() }
        func write(_ d: Data) throws { try h.write(contentsOf: d) }
        func close() throws { try h.close() }
    }
    func open(index: Int, path: String, size: Int64, modified: Int64, mime: String, offset: Int64) throws -> Writer {
        name = path; time = modified; type = mime
        if !fm.fileExists(atPath: part.path) { guard fm.createFile(atPath: part.path, contents: nil) else { throw Problem("Flash cannot save to \(folder.lastPathComponent). Choose another folder in settings.") } }
        return try Out(part, offset)
    }
    func finish(index: Int) throws {
        var c = name.split(separator: "/").map(String.init); let first = c[0], from = part
        // Single files can have their own folder by type. Folders stay together.
        let folder = c.count == 1 ? Kind.of(type, name).flatMap { k in places[k] }.flatMap { u in (try? fm.createDirectory(at: u, withIntermediateDirectories: true)) != nil ? u : nil } ?? self.folder : self.folder
        let taken = { (n: String) in self.fm.fileExists(atPath: folder.appendingPathComponent(n).path) }
        if c.count > 1 { c[0] = s.tops[first] ?? Names.unique(first, taken); s.tops[first] = c[0] } else { c[0] = Names.unique(first, taken); s.tops[c[0]] = c[0] }
        var to = folder.appendingPathComponent(c.joined(separator: "/"))
        // The name is already clean, and this makes sure it can never land outside the folder.
        guard to.standardizedFileURL.path.hasPrefix(folder.standardizedFileURL.path + "/") else { throw Problem("unsafe name") }
        try fm.createDirectory(at: to.deletingLastPathComponent(), withIntermediateDirectories: true)
        if fm.fileExists(atPath: to.path) { let d = to.deletingLastPathComponent(); to = d.appendingPathComponent(Names.unique(to.lastPathComponent) { self.fm.fileExists(atPath: d.appendingPathComponent($0).path) }) }
        try fm.moveItem(at: from, to: to)
        if time > 0 { try? fm.setAttributes([.modificationDate: Date(timeIntervalSince1970: Double(time) / 1000)], ofItemAtPath: to.path) }
        s.done.append(to.path); keep()
    }
    func end() { if !again { Saver.finished = s.x }; UserDefaults.standard.removeObject(forKey: "partial") }
}
