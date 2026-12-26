import Foundation

public typealias JSON = [String: Any]
public func encode(_ j: JSON) throws -> Data { try JSONSerialization.data(withJSONObject: j) }
public func decode(_ d: Data) throws -> JSON {
    guard let j = try? JSONSerialization.jsonObject(with: d) as? JSON else { throw Problem("bad message") }
    return j
}
public extension Dictionary where Key == String, Value == Any {
    func text(_ k: String) -> String? { self[k] as? String }
    func number(_ k: String) -> Int64? { (self[k] as? NSNumber)?.int64Value ?? (self[k] as? Int).map(Int64.init) }
    func flag(_ k: String) -> Bool { (self[k] as? NSNumber)?.boolValue ?? (self[k] as? Bool) ?? false }
    func bytes(_ k: String) -> Data? { text(k).flatMap(unhex) }
    func object(_ k: String) -> JSON? { self[k] as? JSON }
}

/// Splits and joins Bluetooth messages.
public enum Chunks {
    public static func split(_ m: Data, _ max: Int) -> [Data] {
        if m.isEmpty { return [Data([1])] }
        let b = [UInt8](m), n = max - 1
        return stride(from: 0, to: b.count, by: n).map { s in let e = min(s + n, b.count); return Data([e == b.count ? 1 : 0]) + Data(b[s..<e]) }
    }
}
public struct Joiner {
    private var b = Data()
    public init() {}
    public mutating func add(_ c: Data) throws -> Data? {
        guard let f = c.first else { return nil }
        if b.count + c.count > 65_536 { b = Data(); throw Problem("message too long") }
        b.append(contentsOf: c.dropFirst())
        guard f == 1 else { return nil }
        defer { b = Data() }
        return b
    }
}

/// JSON messages over Bluetooth, plain until `secure` is called.
public final class Envelope {
    private var out: Sealer?, inn: Sealer?
    public init() {}
    public var isSecure: Bool { out != nil }
    public func secure(out o: Data, in i: Data) { out = Sealer(o); inn = Sealer(i) }
    public func reset() { out = nil; inn = nil }
    public func wrap(_ j: JSON) throws -> Data {
        let p = try encode(j)
        guard let s = out else { return Data("P".utf8) + p }
        var m = Data("E".utf8); withUnsafeBytes(of: s.counter.bigEndian) { m.append(contentsOf: $0) }
        return try m + s.seal(p)
    }
    public func open(_ data: Data) throws -> JSON {
        let m = Data(data)
        guard let k = m.first else { throw Problem("empty message") }
        guard let s = inn else {
            guard k == UInt8(ascii: "P") else { throw Problem("unexpected secure message") }
            return try decode(Data(m.dropFirst()))
        }
        guard k == UInt8(ascii: "E"), m.count >= 25 else { throw Problem("unexpected plain message") }
        guard m[1..<9].reduce(UInt64(0), { $0 << 8 | UInt64($1) }) == s.counter else { throw Problem("message out of order") }
        return try decode(s.open(Data(m.dropFirst(9))))
    }
}

/// File names from the other side are never trusted.
public enum Names {
    private static func part(_ raw: String) -> String {
        let bad = Set("\\:*?\"<>|".unicodeScalars)
        var u = String.UnicodeScalarView()
        for s in raw.precomposedStringWithCanonicalMapping.unicodeScalars { u.append(bad.contains(s) || s.value < 32 || (127..<160).contains(s.value) ? "_" : s) }
        while let l = u.last, l == " " || l == "." { u.removeLast() }
        if u.first == "." { u.insert("_", at: u.startIndex) }
        if String(u).utf8.count > 200 {
            var ext = String.UnicodeScalarView(), stem = u
            if let d = u.lastIndex(of: "."), d > u.startIndex, String(u[d...]).utf8.count <= 20 { ext = String.UnicodeScalarView(u[d...]); stem = String.UnicodeScalarView(u[..<d]) }
            while String(stem).utf8.count + String(ext).utf8.count > 200 { stem.removeLast() }
            u = stem + ext
        }
        return String(u)
    }
    public static func clean(_ p: String) -> String {
        let c = p.unicodeScalars.split(separator: "/").map { String($0) }.filter { $0 != "." && $0 != ".." }.map(part).filter { !$0.isEmpty }
        return c.isEmpty ? "file" : c.joined(separator: "/")
    }
    /// A name to read on screen; the file keeps its own. App files lose their package and build details, and long names are cut in the middle.
    public static func show(_ n: String, _ max: Int = 30) -> String {
        let plain = { (c: Character) in c.isASCII && (c.isLetter || c.isNumber) }
        var stem = n, ext = ""
        if let d = n.lastIndex(of: "."), d > n.startIndex { let e = String(n[n.index(after: d)...]); if (1...5).contains(e.count), e.allSatisfy(plain) { ext = e; stem = String(n[..<d]) } }
        if ["apk", "apks", "apkm", "xapk"].contains(ext.lowercased()) {
            let id = String(stem.prefix { !"_- (".contains($0) }); var seg = id.components(separatedBy: ".")
            let tops: Set = ["com", "org", "net", "io", "dev", "app", "de", "me", "co", "ai", "tv", "uk", "fr", "eu", "in", "xyz"]
            if seg.count >= 2, seg.count > 2 || tops.contains(seg[0]), seg.allSatisfy({ $0.first.map { $0.isASCII && $0.isLetter } ?? false }) {
                while seg.count > 2, ["android", "app", "mobile", "client", "main", "release"].contains(seg.last!.lowercased()) { seg.removeLast() }
                let v = String(stem.dropFirst(id.count).drop { "_- (v".contains($0) }.prefix { $0.isASCII && $0.isNumber || $0 == "." }).trimmingCharacters(in: CharacterSet(charactersIn: "."))
                let w = seg.last!; return [w.prefix(1).uppercased() + w.dropFirst(), v].filter { !$0.isEmpty }.joined(separator: " ")
            }
        }
        if n.count <= max { return n }
        let trim = { (s: Substring) in String(s).trimmingCharacters(in: .whitespaces) }
        if ext.isEmpty { return trim(n.prefix(max - 1)) + "…" }
        let keep = max - 2 - ext.count, front = keep * 2 / 3
        return trim(stem.prefix(front)) + "…" + trim(stem.suffix(keep - front)) + "." + ext
    }
    public static func unique(_ n: String, _ taken: (String) -> Bool) -> String {
        if !taken(n) { return n }
        var stem = n, ext = ""
        if let d = n.lastIndex(of: "."), d > n.startIndex { stem = String(n[..<d]); ext = String(n[d...]) }
        var i = 2; while taken("\(stem) (\(i))\(ext)") { i += 1 }
        return "\(stem) (\(i))\(ext)"
    }
}
