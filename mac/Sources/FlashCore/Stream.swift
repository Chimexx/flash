import Foundation
#if canImport(Glibc)
import Glibc
private let streamType = Int32(SOCK_STREAM.rawValue)
private let quiet = Int32(MSG_NOSIGNAL)
#else
import Darwin
private let streamType = SOCK_STREAM
private let quiet: Int32 = 0
#endif

public let chunkSize = 256 * 1024

/// Something that carries bytes both ways: a network socket, or a Bluetooth channel.
public protocol Carrier: AnyObject { func read(_ n: Int) throws -> Data; func write(_ d: Data) throws; func stop() }

/// A connected TCP socket. Closing it from another thread stops a blocked read or write.
public final class Socket: Carrier {
    private let fd: Int32
    private let lock = NSLock()
    private var open = true
    public init(_ fd: Int32, timeout: Int = 30) {
        self.fd = fd
        var on: Int32 = 1, tv = timeval(tv_sec: .init(timeout), tv_usec: 0)
        setsockopt(fd, Int32(IPPROTO_TCP), TCP_NODELAY, &on, 4)
        #if canImport(Darwin)
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, 4)
        #endif
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    }
    public func stop() { lock.lock(); if open { shutdown(fd, Int32(2)) }; lock.unlock() }
    deinit { close(fd) }
    public func read(_ n: Int) throws -> Data {
        var d = Data(count: n); var got = 0
        while got < n {
            let r = d.withUnsafeMutableBytes { recv(fd, $0.baseAddress! + got, n - got, 0) }
            if r < 0 && errno == EINTR { continue }
            if r <= 0 { throw Problem("connection lost") }
            got += r
        }
        return d
    }
    public func write(_ d: Data) throws {
        try d.withUnsafeBytes { p in
            var sent = 0
            while sent < p.count {
                let r = send(fd, p.baseAddress! + sent, p.count - sent, quiet)
                if r < 0 && errno == EINTR { continue }
                if r <= 0 { throw Problem("connection lost") }
                sent += r
            }
        }
    }
}

/// Listens for the phone. The Mac never dials out, so macOS shows no local network prompt.
public final class Listener {
    private let fd: Int32
    public let port: Int
    public init(_ onConnect: @escaping (Socket) -> Void) throws {
        let s = socket(AF_INET, streamType, 0)
        guard s >= 0 else { throw Problem("cannot open a socket") }
        var a = sockaddr_in(); a.sin_family = sa_family_t(AF_INET)
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let ok = withUnsafeMutablePointer(to: &a) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, len) == 0 && listen(s, 4) == 0 && getsockname(s, $0, &len) == 0 }
        }
        guard ok else { close(s); throw Problem("cannot listen (\(errno))") }
        fd = s; port = Int(UInt16(bigEndian: a.sin_port))
        Thread.detachNewThread {
            while true {
                let c = accept(s, nil, nil)
                if c < 0 { if errno == EBADF || errno == EINVAL { return }; usleep(100_000); continue }
                let k = Socket(c); Thread.detachNewThread { onConnect(k) }
            }
        }
    }
    public func stop() { shutdown(fd, Int32(2)); close(fd) }
}

/// Encrypted records over a socket.
public final class Records {
    private let s: Carrier, out: Sealer, inn: Sealer
    public init(_ s: Carrier, out: Data, in i: Data) { self.s = s; self.out = Sealer(out); inn = Sealer(i) }
    private func put(_ type: UInt8, _ d: Data) throws {
        guard d.count <= chunkSize else { throw Problem("record too long") }
        var p = Data(capacity: d.count + 1); p.append(type); p.append(d)
        let c = try out.seal(p)
        var m = Data(capacity: c.count + 4)
        withUnsafeBytes(of: UInt32(c.count).bigEndian) { m.append(contentsOf: $0) }
        m.append(c)
        try s.write(m)
    }
    public func json(_ j: JSON) throws { try put(UInt8(ascii: "J"), encode(j)) }
    public func data(_ d: Data) throws { try put(UInt8(ascii: "D"), d) }
    /// The first byte is the type.
    public func next() throws -> Data {
        let n = try s.read(4).reduce(0) { $0 << 8 | Int($1) }
        guard n >= 17, n <= chunkSize + 17 else { throw Problem("bad record") }
        return try inn.open(s.read(n))
    }
    public func nextJson() throws -> JSON {
        let r = try next()
        guard r.first == UInt8(ascii: "J") else { throw Problem("expected a message") }
        let j = try decode(Data(r.dropFirst()))
        if j.text("t") == "cancel" { throw Cancelled() }
        return j
    }
}

/// One file to send. `open` starts at the given offset and returns a reader of up to n bytes.
public struct Outgoing {
    public let path: String, size: Int64, modified: Int64, mime: String
    public let open: (Int64) throws -> (Int) throws -> Data
    public init(path: String, size: Int64, modified: Int64, mime: String, open: @escaping (Int64) throws -> (Int) throws -> Data) {
        self.path = path; self.size = size; self.modified = modified; self.mime = mime; self.open = open
    }
}

public protocol Writer { func write(_ d: Data) throws; func close() throws }

/// Where received files go.
public protocol Inbox {
    /// Returns how many files are already complete, and how much of the next one.
    func begin(id: String, print: String, count: Int, bytes: Int64) throws -> (Int, Int64)
    func open(index: Int, path: String, size: Int64, modified: Int64, mime: String, offset: Int64) throws -> Writer
    func finish(index: Int) throws
    func end() throws
}

public enum Transfer {
    public static func print(_ f: [Outgoing]) -> String {
        hex(FlashCrypto.hash(Data(f.map { "\($0.path)\n\($0.size)\n\($0.modified)\n" }.joined().utf8)).prefix(16))
    }

    public static func send(_ r: Records, id: String, files: [Outgoing], chunk: Int = chunkSize, stop: () -> Bool = { false }, progress: (Int64, Int) -> Void) throws {
        try r.json(["t": "begin", "x": id, "n": files.count, "bytes": files.reduce(0) { $0 + $1.size }, "fp": print(files)])
        let from = try r.nextJson()
        guard let i0 = from.number("i"), var off = from.number("off"), i0 >= 0, i0 <= files.count, off >= 0,
              Int(i0) == files.count || off <= files[Int(i0)].size else { throw Problem("bad resume point") }
        var sent = files.prefix(Int(i0)).reduce(0) { $0 + $1.size } + off
        progress(sent, Int(i0))
        for i in Int(i0)..<files.count {
            let f = files[i]
            try r.json(["t": "f", "i": i, "p": f.path, "s": f.size, "m": f.modified, "k": f.mime, "a": sent])
            var left = f.size - off
            if left > 0 {
                let read = try f.open(off)
                while left > 0 {
                    if stop() { try r.json(["t": "cancel"]); throw Cancelled() }
                    let want = Int(min(left, Int64(chunk)))
                    let d = try read(want)
                    guard d.count == want else { throw Problem("\((f.path as NSString).lastPathComponent) changed while sending") }
                    try r.data(d); left -= Int64(want); sent += Int64(want); progress(sent, i)
                }
            }
            off = 0
        }
        try r.json(["t": "end"])
        guard try r.nextJson().text("t") == "ok" else { throw Problem("not confirmed") }
    }

    public static func receive(_ r: Records, into box: Inbox, stop: () -> Bool = { false }, progress: (Int64, Int) -> Void) throws {
        let b = try r.nextJson()
        guard b.text("t") == "begin", let x = b.text("x"), let fp = b.text("fp"), let n = b.number("n"), let bytes = b.number("bytes"), n >= 0, bytes >= 0
        else { throw Problem("unexpected message") }
        let count = Int(n)
        var (at, off) = try box.begin(id: x, print: fp, count: count, bytes: bytes)
        try r.json(["t": "from", "i": at, "off": off])
        while true {
            let f = try r.nextJson()
            switch f.text("t") {
            case "end":
                guard at == count else { throw Problem("files missing") }
                try box.end(); try r.json(["t": "ok"]); return
            case "f":
                guard let i = f.number("i"), let size = f.number("s"), let p = f.text("p"), i == at, at < count, size >= off else { throw Problem("files out of order") }
                var got = f.number("a") ?? 0; progress(got, at)
                let w = try box.open(index: at, path: Names.clean(p), size: size, modified: f.number("m") ?? 0, mime: f.text("k") ?? "", offset: off)
                do {
                    var left = size - off
                    while left > 0 {
                        if stop() { try? r.json(["t": "cancel"]); throw Cancelled() }
                        let d = try r.next()
                        if d.first == UInt8(ascii: "J") { if try decode(Data(d.dropFirst())).text("t") == "cancel" { throw Cancelled() }; throw Problem("unexpected message") }
                        guard d.count - 1 <= left else { throw Problem("too much data") }
                        try w.write(Data(d.dropFirst())); left -= Int64(d.count - 1); got += Int64(d.count - 1); progress(got, at)
                    }
                } catch { try? w.close(); throw error }
                try w.close(); try box.finish(index: at); at += 1; off = 0
            default: throw Problem("unexpected message")
            }
        }
    }
}
