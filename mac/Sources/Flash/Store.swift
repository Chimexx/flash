import AppKit
import FlashCore
import Security

struct Phone: Codable { var id: String, name: String, since: Date }
struct Past: Codable, Identifiable { var id = UUID(); var title: String, toPhone: Bool, time: Date, ext: String, path: String?, link: String?, paths: [String]?, text: String?
    var words: Bool { link != nil || text != nil }
}
/// Which folder each type of file goes to.
enum Kind: String, CaseIterable {
    case photos = "Photos", videos = "Videos", music = "Music and voice notes", documents = "Documents"
    static func of(_ mime: String, _ name: String) -> Kind? {
        if mime.hasPrefix("image/") { return .photos }; if mime.hasPrefix("video/") { return .videos }; if mime.hasPrefix("audio/") { return .music }
        return ["pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "rtf", "md", "pages", "numbers", "key", "epub", "odt", "ods", "odp"].contains((name as NSString).pathExtension.lowercased()) ? .documents : nil
    }
}

/// Pairing, settings and history. The pairing secret is kept in the Keychain.
final class Store: ObservableObject {
    static let shared = Store()
    private let d = UserDefaults.standard
    @Published private(set) var phone: Phone?
    private(set) var secret: Data?
    @Published private(set) var past: [Past] = []
    @Published var folder: URL { didSet { d.set(folder.path, forKey: "folder") } }
    @Published private(set) var folders: [String: String] = UserDefaults.standard.dictionary(forKey: "folders") as? [String: String] ?? [:]
    func folder(for k: Kind) -> URL? { folders[k.rawValue].map { URL(fileURLWithPath: $0) } }
    func set(_ u: URL?, for k: Kind) { folders[k.rawValue] = u?.path; d.set(folders, forKey: "folders") }
    @Published var ask: Bool { didSet { d.set(ask, forKey: "ask") } }
    @Published var askWifi: Bool { didSet { d.set(askWifi, forKey: "askWifi") } }
    @Published var openArrivals: Bool { didSet { d.set(openArrivals, forKey: "openArrivals") } }
    @Published var sounds: Bool { didSet { d.set(sounds, forKey: "sounds") } }
    @Published var theme: Int { didSet { d.set(theme, forKey: "theme"); applyTheme() } }

    private init() {
        d.register(defaults: ["askWifi": true, "sounds": true])
        folder = d.string(forKey: "folder").map { URL(fileURLWithPath: $0) } ?? FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        ask = d.bool(forKey: "ask"); askWifi = d.bool(forKey: "askWifi"); theme = d.integer(forKey: "theme"); openArrivals = d.bool(forKey: "openArrivals"); sounds = d.bool(forKey: "sounds")
        if let j = d.data(forKey: "phone"), let p = try? JSONDecoder().decode(Phone.self, from: j), let s = Store.keychain(p.id) { phone = p; secret = s }
        if let j = d.data(forKey: "past"), let p = try? JSONDecoder().decode([Past].self, from: j) { past = p }
    }
    func applyTheme() { NSApp.appearance = theme == 1 ? NSAppearance(named: .aqua) : theme == 2 ? NSAppearance(named: .darkAqua) : nil }

    private static func query(_ id: String) -> [String: Any] { [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "app.flash.mac", kSecAttrAccount as String: id] }
    private static func keychain(_ id: String) -> Data? {
        var q = query(id); q[kSecReturnData as String] = true; var r: CFTypeRef?
        return SecItemCopyMatching(q as CFDictionary, &r) == errSecSuccess ? r as? Data : nil
    }
    func pair(name: String, secret s: Data) throws {
        unpair()
        let id = FlashCrypto.pairId(s); var q = Store.query(id); q[kSecValueData as String] = s
        SecItemDelete(Store.query(id) as CFDictionary)
        let r = SecItemAdd(q as CFDictionary, nil)
        guard r == errSecSuccess else { throw Problem("The Keychain refused to save (\(r))") }
        phone = Phone(id: id, name: name, since: Date()); secret = s; d.set(try? JSONEncoder().encode(phone), forKey: "phone")
    }
    func unpair() { if let p = phone { SecItemDelete(Store.query(p.id) as CFDictionary) }; phone = nil; secret = nil; d.removeObject(forKey: "phone") }
    func rename(_ n: String) { if var p = phone, p.name != n, !n.isEmpty { p.name = n; phone = p; d.set(try? JSONEncoder().encode(p), forKey: "phone") } }
    /// Sample content for pictures of the screens. Nothing is saved.
    func demo(_ p: [Past]) { past = p; phone = Phone(id: "demo", name: "S21+", since: Date()) }
    func add(_ p: Past) { past = Array(([p] + past).prefix(200)); d.set(try? JSONEncoder().encode(past), forKey: "past") }
}

func pace(_ b: Int64) -> String { b >= 100_000 && b < 10_000_000 ? String(format: "%.1f MB/s", Double(b) / 1e6) : size(b) + "/s" }
func size(_ b: Int64) -> String {
    let x = Double(b)
    if b >= 1_000_000_000 { return String(format: "%.1f GB", x / 1e9) }
    if b >= 10_000_000 { return "\(Int((x / 1e6).rounded())) MB" }
    if b >= 1_000_000 { return String(format: "%.1f MB", x / 1e6) }
    return b >= 1000 ? "\(Int((x / 1e3).rounded())) KB" : "\(b) bytes"
}
func ago(_ t: Date) -> String {
    let m = Int(Date().timeIntervalSince(t) / 60), c = Calendar.current
    if m < 1 { return "just now" }; if m < 60 { return "\(m) min ago" }; if m < 720 { return "\(m / 60) hr ago" }
    if c.isDateInToday(t) { return "today" }; if c.isDateInYesterday(t) { return "yesterday" }
    let f = DateFormatter(); f.dateFormat = m < 10_080 ? "EEEE" : "d MMM"; return f.string(from: t)
}
