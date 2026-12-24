import Foundation

/// Listens for the phone. The Mac never dials out, so macOS shows no local network prompt.
final class Sink {
    private(set) var port: UInt16 = 0
    private let lock = NSLock()
    private var token = ""
    private let log: (String) -> Void

    init(log: @escaping (String) -> Void) throws {
        self.log = log
        signal(SIGPIPE, SIG_IGN)
        let s = socket(AF_INET, SOCK_STREAM, 0)
        var a = sockaddr_in(); a.sin_family = sa_family_t(AF_INET); a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let ok = withUnsafeMutablePointer(to: &a) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, len) == 0 && listen(s, 4) == 0 && getsockname(s, $0, &len) == 0 }
        }
        guard s >= 0, ok else { throw Oops(why: "cannot listen (\(errno))") }
        port = UInt16(bigEndian: a.sin_port)
        Thread.detachNewThread { [weak self] in
            while true {
                let c = accept(s, nil, nil)
                if c < 0 { usleep(100_000); continue }
                Thread.detachNewThread { self?.serve(c); close(c) }
            }
        }
    }

    func expect(_ t: String) { lock.lock(); token = t; lock.unlock() }

    private func serve(_ c: Int32) {
        var on: Int32 = 1, tv = timeval(tv_sec: 20, tv_usec: 0)
        setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &on, 4)
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(c, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        var head = [UInt8](repeating: 0, count: 48)
        guard readAll(c, &head) else { return }
        lock.lock(); let want = token; token = ""; lock.unlock()
        guard want.utf8.count == 32, Array(want.utf8) == Array(head[0..<32]) else { return }
        func num(_ r: Range<Int>) -> Int { head[r].reduce(0) { $0 << 8 | Int($1) } }
        var up = num(32..<40), down = num(40..<48)
        guard up >= 0, down >= 0, up <= 2 << 30, down <= 2 << 30 else { return }
        let total = up
        guard writeAll(c, [1]) else { return }
        var buf = [UInt8](repeating: 0, count: 512 * 1024)
        while up > 0 {
            let n = recv(c, &buf, min(up, buf.count), 0)
            if n <= 0 { log("Data stopped early, \(up >> 20) MB missing"); return }
            up -= n
        }
        guard writeAll(c, [2]) else { return }
        log("Received \(total >> 20) MB")
        arc4random_buf(&buf, buf.count)
        while down > 0 {
            let n = send(c, buf, min(down, buf.count), 0)
            if n <= 0 { log("Sending stopped early"); return }
            down -= n
        }
        var end = [UInt8](repeating: 0, count: 1); _ = readAll(c, &end)
    }

    private func readAll(_ c: Int32, _ b: inout [UInt8]) -> Bool {
        var got = 0; let want = b.count
        while got < want {
            let n = b.withUnsafeMutableBytes { recv(c, $0.baseAddress! + got, want - got, 0) }
            if n <= 0 { return false }; got += n
        }
        return true
    }
    private func writeAll(_ c: Int32, _ b: [UInt8]) -> Bool { send(c, b, b.count, 0) == b.count }
}
