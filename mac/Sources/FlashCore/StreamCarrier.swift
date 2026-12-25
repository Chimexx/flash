#if canImport(Darwin)
import Foundation

/// Blocking reads and writes over a pair of system streams, which is what a Bluetooth channel offers on the Mac.
/// The streams only work on a thread with a run loop, so they get one of their own.
public final class StreamCarrier: NSObject, Carrier, StreamDelegate {
    private let input: InputStream, output: OutputStream, keep: AnyObject?, timeout: Double
    private let c = NSCondition()
    private var got = Data(), due = Data(), dead = false, ending = false, loop: CFRunLoop?

    /// `keep` is held for as long as the streams are in use.
    public init(_ i: InputStream, _ o: OutputStream, keep: AnyObject? = nil, timeout: Double = 25) {
        input = i; output = o; self.keep = keep; self.timeout = timeout; super.init()
        let t = Thread { [self] in run() }; t.name = "flash.stream"; t.start()
    }
    private func run() {
        c.lock(); loop = CFRunLoopGetCurrent(); c.unlock()
        for s in [input, output] as [Stream] { s.delegate = self; s.schedule(in: .current, forMode: .default); s.open() }
        var until = Date.distantFuture
        while true {
            RunLoop.current.run(mode: .default, before: Date().addingTimeInterval(0.2)); fill(); pump()
            c.lock(); if ending, until == .distantFuture { until = Date().addingTimeInterval(2) }; let over = dead || ending && (due.isEmpty || Date() > until); c.unlock()
            if over { break }
        }
        for s in [input, output] as [Stream] { s.delegate = nil; s.close(); s.remove(from: .current, forMode: .default) }
        c.lock(); dead = true; c.broadcast(); c.unlock()
    }
    public func stream(_ s: Stream, handle e: Stream.Event) {
        switch e {
        case .hasBytesAvailable: fill()
        case .hasSpaceAvailable: pump()
        case .errorOccurred, .endEncountered: fill(); c.lock(); dead = true; c.broadcast(); c.unlock()
        default: break
        }
    }
    private func fill() {
        var b = [UInt8](repeating: 0, count: 8192)
        while input.hasBytesAvailable { let n = input.read(&b, maxLength: b.count); guard n > 0 else { break }; c.lock(); got.append(contentsOf: b[0..<n]); c.broadcast(); c.unlock() }
    }
    private func pump() {
        while output.hasSpaceAvailable {
            c.lock(); let part = due.prefix(4096); c.unlock(); if part.isEmpty { return }
            let n = part.withUnsafeBytes { output.write($0.bindMemory(to: UInt8.self).baseAddress!, maxLength: part.count) }
            c.lock(); if n > 0 { due = Data(due.dropFirst(n)) } else if n < 0 { dead = true }; c.broadcast(); c.unlock()
            if n <= 0 { return }
        }
    }
    private func nudge() { if let l = loop { CFRunLoopPerformBlock(l, CFRunLoopMode.defaultMode.rawValue) { [weak self] in self?.pump() }; CFRunLoopWakeUp(l) } }

    public func read(_ n: Int) throws -> Data {
        c.lock(); defer { c.unlock() }
        var end = Date().addingTimeInterval(timeout), had = got.count
        while got.count < n {
            if dead || ending || !c.wait(until: end) { throw Problem("connection lost") }
            if got.count > had { had = got.count; end = Date().addingTimeInterval(timeout) }
        }
        let d = Data(got.prefix(n)); got = Data(got.dropFirst(n)); return d
    }
    public func write(_ d: Data) throws {
        c.lock(); defer { c.unlock() }
        if dead || ending { throw Problem("connection lost") }
        due.append(d); nudge()
        // Keep little waiting, so progress shows what has really left.
        var end = Date().addingTimeInterval(timeout), had = due.count
        while due.count > 8192 {
            if dead || ending || !c.wait(until: end) { throw Problem("connection lost") }
            if due.count < had { had = due.count; end = Date().addingTimeInterval(timeout) }
        }
    }
    /// Lets the last bytes leave, then closes.
    public func stop() { c.lock(); ending = true; c.broadcast(); if let l = loop { CFRunLoopWakeUp(l) }; c.unlock() }
}
#endif
