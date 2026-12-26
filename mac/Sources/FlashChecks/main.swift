import Foundation
import FlashCore
#if canImport(Glibc)
import Glibc
#endif

// Plain checks, because the Command Line Tools have no XCTest. Run: swift run FlashChecks ../protocol/vectors.json
// Talks to the Android code: receives its files, then sends two back. Used by protocol/interop.sh
if CommandLine.arguments.contains("--serve") {
    let sem = DispatchSemaphore(value: 0); var code: Int32 = 1
    let l = try Listener { s in
        let r = Records(s, out: Data(repeating: 4, count: 32), in: Data(repeating: 3, count: 32)), m = Mem()
        do {
            try Transfer.receive(r, into: m) { _, _ in }
            for (n, d) in m.done.sorted(by: { $0.key < $1.key }) { print("GOT \(n) \(d.count) \(hex(FlashCrypto.hash(d)))") }
            let back = [file("Résumé.pdf", 700_001), file("Trip/😀 notes.txt", 12)]
            try Transfer.send(r, id: "b", files: back.map(\.1)) { _, _ in }
            for (d, o) in back { print("SENT \(o.path) \(d.count) \(hex(FlashCrypto.hash(d)))") }
            code = 0
        } catch { print("FAIL \(error)") }
        sem.signal()
    }
    print("PORT \(l.port)"); fflush(stdout); sem.wait(); fflush(stdout); exit(code)
}

var bad = 0
func check(_ name: String, _ f: () throws -> Void) { do { try f(); print("PASS \(name)") } catch { bad += 1; print("FAIL \(name): \(error)") } }
func eq<T: Equatable>(_ a: T, _ b: T, _ w: String = "") throws { if a != b { throw Problem("\(w) expected \(a), got \(b)") } }
func yes(_ b: Bool, _ w: String) throws { if !b { throw Problem(w) } }
func fails(_ w: String, _ f: () throws -> Void) throws { do { try f() } catch { return }; throw Problem("should have failed: \(w)") }

let v = try decode(Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments.dropFirst().first ?? "../protocol/vectors.json")))
func h(_ k: String) -> Data { v.bytes(k)! }

check("pairing matches the reference") {
    let p = try PairKeys(raw: h("privP")), m = try PairKeys(raw: h("privM"))
    try eq(h("pubP"), p.publicKey); try eq(h("pubM"), m.publicKey)
    let s = try p.secret(with: m.publicKey, nP: h("nP"), nM: h("nM"))
    try eq(h("secret"), s); try eq(s, m.secret(with: p.publicKey, nP: h("nP"), nM: h("nM")))
    try eq(v.text("code")!, FlashCrypto.code(pkP: h("pubP"), pkM: h("pubM"), nP: h("nP"), nM: h("nM")))
    try eq(h("commit"), FlashCrypto.commit(h("pubP"), h("nP"))); try eq(v.text("id")!, FlashCrypto.pairId(s))
    try eq(h("okPhone"), FlashCrypto.hmac(s, Data("phone ok".utf8))); try eq(h("okMac"), FlashCrypto.hmac(s, Data("mac ok".utf8)))
    let k = Session(secret: s, nP: h("sP"), nM: h("sM"))
    try eq(h("authMac"), k.proof("mac")); try eq(h("authPhone"), k.proof("phone"))
    for (i, x) in v.object("keys")! { try eq(x as! String, hex(k.key(i)), i) }
}
check("bad keys are refused") {
    var k = h("pubP"); k[40] &+= 1; let p = PairKeys()
    try fails("off curve") { _ = try p.secret(with: k, nP: Data(), nM: Data()) }; try fails("short") { _ = try p.secret(with: Data(count: 9), nP: Data(), nM: Data()) }
}
check("sealing matches the reference and refuses tampering") {
    let key = v.object("keys")!.bytes("ble p2m")!, s = Sealer(key), o = Sealer(key)
    for (c, p) in zip(v["sealed"] as! [String], v["sealedPlain"] as! [String]) { let x = try s.seal(Data(p.utf8)); try eq(c, hex(x)); try eq(Data(p.utf8), o.open(x)) }
    var x = try s.seal(Data("x".utf8)); x[x.startIndex] &+= 1; try fails("tampered") { _ = try o.open(x) }
}
check("names are safe") {
    for p in v["paths"] as! [[String]] { try eq(p[1], Names.clean(p[0]), p[0]) }
    for u in v["unique"] as! [[Any]] { try eq(u[2] as! String, Names.unique(u[0] as! String) { (u[1] as! [String]).contains($0) }) }
}
check("bluetooth messages") {
    for n in [0, 1, 18, 19, 20, 38, 5000] {
        let m = Data((0..<n).map { UInt8(truncatingIfNeeded: $0) }); var j = Joiner(); let c = Chunks.split(m, 20)
        for x in c.dropLast() { try yes(try j.add(x) == nil, "early") }; try eq(m, try j.add(c.last!)!)
    }
    let a = Envelope(), b = Envelope(), k1 = Data(repeating: 1, count: 32), k2 = Data(repeating: 2, count: 32)
    try eq("hi é", try b.open(a.wrap(["op": "hi é"])).text("op")!)
    a.secure(out: k1, in: k2); let w = try a.wrap(["op": "x"]); try fails("early") { _ = try b.open(w) }
    b.secure(out: k2, in: k1); try eq("x", try b.open(w).text("op")!); try fails("replay") { _ = try b.open(w) }
    try fails("plain") { _ = try b.open(Envelope().wrap(["op": "x"])) }; try eq("x", try b.open(a.wrap(["op": "x"])).text("op")!)
}

final class Mem: Inbox {
    final class W: Writer { let m: Mem; init(_ m: Mem) { self.m = m }; func write(_ d: Data) { m.partial.append(d) }; func close() {} }
    var done: [String: Data] = [:], partial = Data(), name = "", count = 0, fp = "", ended = false, resumedAt: Int64 = 0
    func begin(id: String, print p: String, count c: Int, bytes: Int64) -> (Int, Int64) { if p != fp { fp = p; count = 0; done = [:]; partial = Data() }; resumedAt = Int64(partial.count); return (count, resumedAt) }
    func open(index: Int, path: String, size: Int64, modified: Int64, mime: String, offset: Int64) throws -> Writer { try eq(count, index); try eq(Int64(partial.count), offset); name = path; return W(self) }
    func finish(index: Int) { done[name] = partial; partial = Data(); count += 1 }
    func end() { ended = true }
}
func file(_ n: String, _ z: Int) -> (Data, Outgoing) {
    var x = UInt32(truncatingIfNeeded: z) | 1
    let d = Data((0..<z).map { _ in x = x &* 1_664_525 &+ 1_013_904_223; return UInt8(x >> 24) })
    return (d, Outgoing(path: n, size: Int64(z), modified: 5, mime: "x/y") { off in var at = Int(off); return { n in defer { at += n }; return d.subdata(in: at..<min(at + n, d.count)) } })
}
func dial(_ port: Int) -> Socket {
    #if canImport(Glibc)
    let s = socket(AF_INET, Int32(SOCK_STREAM.rawValue), 0)
    #else
    let s = socket(AF_INET, SOCK_STREAM, 0)
    #endif
    var a = sockaddr_in(); a.sin_family = sa_family_t(AF_INET); a.sin_port = UInt16(port).bigEndian; a.sin_addr.s_addr = inet_addr("127.0.0.1")
    _ = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(s, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
    return Socket(s, timeout: 5)
}
func run(_ tx: @escaping (Records, Socket) throws -> Void, _ rx: @escaping (Records) throws -> Void) throws -> (Error?, Error?) {
    let k1 = Data(repeating: 3, count: 32), k2 = Data(repeating: 4, count: 32), sem = DispatchSemaphore(value: 0)
    var e2: Error?
    let l = try Listener { s in do { try rx(Records(s, out: k2, in: k1)) } catch { e2 = error; s.stop() }; sem.signal() }
    var e1: Error?
    let s = dial(l.port); do { try tx(Records(s, out: k1, in: k2), s) } catch { e1 = error; s.stop() }
    sem.wait(); l.stop(); return (e1, e2)
}
check("many files arrive intact") {
    let f = [file("a.bin", 1_000_003), file("empty", 0), file("Trip/b.jpg", chunkSize), file("c", 1), file("../evil", 10)], box = Mem()
    var up: Int64 = 0, down: Int64 = 0
    let (a, b) = try run({ r, _ in try Transfer.send(r, id: "t", files: f.map(\.1)) { n, _ in up = n } }, { r in try Transfer.receive(r, into: box) { n, _ in down = n } })
    try yes(a == nil && b == nil && box.ended, "\(String(describing: a)) \(String(describing: b))")
    let t = f.reduce(0) { $0 + $1.1.size }; try eq(t, up); try eq(t, down)
    for x in f { try yes(box.done[Names.clean(x.1.path)] == x.0, x.1.path) }
}
check("resumes after a cut") {
    let f = [file("one", 900_000), file("two", 3_000_000), file("three", 50)], box = Mem()
    let (a, b) = try run({ r, s in try Transfer.send(r, id: "t", files: f.map(\.1)) { n, _ in if n > 2_000_000 { s.stop() } } }, { r in try Transfer.receive(r, into: box) { _, _ in } })
    try yes(a != nil && b != nil && box.count == 1 && box.partial.count > 0, "cut \(box.count) \(box.partial.count)")
    let (c, d) = try run({ r, _ in try Transfer.send(r, id: "t", files: f.map(\.1)) { _, _ in } }, { r in try Transfer.receive(r, into: box) { _, _ in } })
    try yes(c == nil && d == nil && box.resumedAt > 0, "resume \(String(describing: c)) \(String(describing: d))")
    for x in f { try yes(box.done[x.1.path] == x.0, x.1.path) }
}
check("cancel reaches the other side") {
    let f = [file("big", 5_000_000)]; var n: Int64 = 0
    let (a, b) = try run({ r, _ in try Transfer.send(r, id: "t", files: f.map(\.1), stop: { n > 1_000_000 }) { x, _ in n = x } }, { r in try Transfer.receive(r, into: Mem()) { _, _ in } })
    try yes(a is Cancelled && b is Cancelled, "\(String(describing: a)) \(String(describing: b))")
}
check("names are readable") {
    try eq("Lockstar 7.0.00.14", Names.show("com.samsung.systemui.lockstar_7.0.00.14-700014000_minAPI35(arm64-v8a,armeabi-v7a)(nodpi)_apkmirror.com.apk"), "show")
    try eq("Whatsapp", Names.show("com.whatsapp.apk"), "show")
    try eq("Music 9.1", Names.show("com.spotify.music.android-v9.1.apk"), "show")
    try eq("Flash.apk", Names.show("Flash.apk"), "show")
    try eq("my.holiday.photo.jpg", Names.show("my.holiday.photo.jpg"), "show")
    try eq("3 photos", Names.show("3 photos"), "show")
    try eq("Quarterly report…version 3.pdf", Names.show("Quarterly report for the board, final version 3.pdf"), "show")
    try eq("A long sentence that was share…", Names.show("A long sentence that was shared as plain text"), "show")
}
#if canImport(Darwin)
/// Two carriers joined by small pipes, like the two ends of a Bluetooth channel.
func channel() -> (StreamCarrier, StreamCarrier) {
    var i1: InputStream?, o1: OutputStream?, i2: InputStream?, o2: OutputStream?
    Stream.getBoundStreams(withBufferSize: 512, inputStream: &i1, outputStream: &o1); Stream.getBoundStreams(withBufferSize: 512, inputStream: &i2, outputStream: &o2)
    return (StreamCarrier(i1!, o2!, timeout: 5), StreamCarrier(i2!, o1!, timeout: 5))
}
func over(_ tx: @escaping (Records, StreamCarrier) throws -> Void, _ rx: @escaping (Records) throws -> Void) -> (Error?, Error?) {
    let k1 = Data(repeating: 3, count: 32), k2 = Data(repeating: 4, count: 32), sem = DispatchSemaphore(value: 0), (a, b) = channel(); var e1: Error?, e2: Error?
    Thread.detachNewThread { do { try rx(Records(b, out: k2, in: k1)) } catch { e2 = error }; b.stop(); sem.signal() }
    do { try tx(Records(a, out: k1, in: k2), a) } catch { e1 = error }; a.stop(); sem.wait(); return (e1, e2)
}
check("small files over a bluetooth channel") {
    for _ in 0..<5 {
        let f = [file("a.pdf", 600_001), file("empty", 0), file("b.jpg", 8192), file("c", 1)], box = Mem()
        let (a, b) = over({ r, _ in try Transfer.send(r, id: "t", files: f.map(\.1), chunk: 8192) { _, _ in } }, { r in try Transfer.receive(r, into: box) { _, _ in } })
        try yes(a == nil && b == nil && box.ended, "\(String(describing: a)) \(String(describing: b))")
        for x in f { try yes(box.done[x.1.path] == x.0, x.1.path) }
    }
}
check("a bluetooth channel that drops is noticed and resumed") {
    let f = [file("one", 100_000), file("two", 400_000)], box = Mem()
    let (a, b) = over({ r, s in try Transfer.send(r, id: "t", files: f.map(\.1), chunk: 8192) { n, _ in if n > 250_000 { s.stop() } } }, { r in try Transfer.receive(r, into: box) { _, _ in } })
    try yes(a != nil && b != nil && box.count == 1, "cut \(box.count)")
    let (c, d) = over({ r, _ in try Transfer.send(r, id: "t", files: f.map(\.1), chunk: 8192) { _, _ in } }, { r in try Transfer.receive(r, into: box) { _, _ in } })
    try yes(c == nil && d == nil && box.resumedAt > 0, "resume"); for x in f { try yes(box.done[x.1.path] == x.0, x.1.path) }
}
#endif
print(bad == 0 ? "ALL PASS" : "\(bad) FAILED"); exit(bad == 0 ? 0 : 1)
