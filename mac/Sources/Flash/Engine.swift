import AppKit
import Combine
import CoreBluetooth
import FlashCore
import SystemConfiguration
import UniformTypeIdentifiers
import UserNotifications

private let SERVICE = CBUUID(string: "F1A50011-5C0E-4B7A-9E55-0F1A5B000002")
// Short ids for adverts: they fit even when another app on this Mac is advertising too.
private let HERE16 = CBUUID(string: "F1A5"), CALL16 = CBUUID(string: "F1A6")
private let CTRL = CBUUID(string: "F1A50013-5C0E-4B7A-9E55-0F1A5B000002")
private let EVT = CBUUID(string: "F1A50014-5C0E-4B7A-9E55-0F1A5B000002")

enum Phase { case looking, connecting, moving, done, failed, askReceive, askWifi }
struct Live {
    var toPhone: Bool, title: String, ext: String, phase: Phase
    var sent: Int64 = 0, total: Int64 = 0, left: Int?, speed: Int64 = 0, note = "", icon: NSImage?, viaPhone = false
    var part: Double { phase == .done ? 1 : total > 0 ? min(1, Double(sent) / Double(total)) : 0 }
}
enum Pairing: Equatable { case none, digits(String, String), waiting(String, String), done, failed(String) }

/// Everything between the Mac and the phone. State changes on the main thread; transfers run on their own.
final class Engine: NSObject, ObservableObject, CBPeripheralManagerDelegate, UNUserNotificationCenterDelegate {
    static let shared = Engine()
    @Published var live: Live?
    @Published var pairing = Pairing.none
    @Published var bluetooth = CBManagerState.unknown
    @Published var lastSeen: Date?
    @Published var missed = false
    @Published var visible = false
    @Published var visitor = false
    // Searching in Recent
    @Published var finding = false
    @Published var find = ""
    @Published var only = 0
    var setupOpen = false
    let wifi = Wifi()
    private let store = Store.shared
    private var pm: CBPeripheralManager?
    private var evt: CBMutableCharacteristic!
    private var out: [Data] = [], join = Joiner(), env = Envelope()
    private var central: CBCentral?
    private var accepted: String?, idle = false, heard = 0.0, guardian: Timer?
    var busy: Bool { central != nil && !idle || joined }
    @Published var phoneBuild = UserDefaults.standard.integer(forKey: "phoneBuild")
    private var listener: Listener?, psm = 0
    private let work = DispatchQueue(label: "flash.work")
    private var queue: [Job] = [], wakeTimer: Timer?, clear: Timer?, activity: NSObjectProtocol?

    // pairing in progress
    private var keys = PairKeys(), commit = Data(), nM = Data(), secret = Data(), pairName = "", phoneOK = false, macOK = false
    // one connection
    private var nP = Data(), session: Session?, up: JSON?, down: Job?, joined = false, askTimer: Timer?, afterAsk: ((Bool) -> Void)?
    private let lock = NSLock()
    private var tcp: (Data, Data, Bool, Job?)?, socket: Carrier?, stopFlag = false
    private var stopping: Bool { lock.lock(); defer { lock.unlock() }; return stopFlag }

    func start() {
        let act = { (id: String, t: String) in UNNotificationAction(identifier: id, title: t, options: []) }
        UNUserNotificationCenter.current().setNotificationCategories([
            UNNotificationCategory(identifier: "file", actions: [act("open", "Open"), act("show", "Show in Finder"), act("copy", "Copy")], intentIdentifiers: []),
            UNNotificationCategory(identifier: "link", actions: [act("open", "Open"), act("copy", "Copy")], intentIdentifiers: []),
            UNNotificationCategory(identifier: "text", actions: [act("copy", "Copy again")], intentIdentifiers: [])])
        UNUserNotificationCenter.current().delegate = self
        // The early test app competes for the same Bluetooth space.
        NSRunningApplication.runningApplications(withBundleIdentifier: "app.flash.proof.mac").forEach { $0.terminate() }
        listener = try? Listener { [weak self] s in self?.serve(s) }
        work.async { self.wifi.recover(); Saver.sweep() }
        // Never stay on the phone's network once it has gone quiet, whatever went wrong.
        guardian = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in guard let self, joined, ProcessInfo.processInfo.systemUptime - heard > 100 else { return }; NSLog("Flash: the phone went quiet"); drop() }
        if store.phone != nil || CBPeripheralManager.authorization == .allowedAlways { bluetoothOn() }
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in self?.advertise() }
    }
    /// The first use shows the Bluetooth prompt, so setup calls it when the user asks.
    func bluetoothOn() { if pm == nil { pm = CBPeripheralManager(delegate: self, queue: .main) } }
    /// Read once: looking the name up can be slow, and the phone is waiting for the answer.
    let name: String = (SCDynamicStoreCopyComputerName(nil, nil) as String?) ?? "Mac"

    // MARK: Bluetooth

    func peripheralManagerDidStartAdvertising(_ p: CBPeripheralManager, error: Error?) { visible = error == nil; if let error { NSLog("Flash: advertising failed: %@", error.localizedDescription) } }
    func peripheralManagerDidUpdateState(_ p: CBPeripheralManager) {
        bluetooth = p.state; if p.state != .poweredOn { visible = false }
        guard p.state == .poweredOn else { drop(); return }
        p.removeAllServices()
        evt = CBMutableCharacteristic(type: EVT, properties: [.notify], value: nil, permissions: [.readable])
        let c = CBMutableCharacteristic(type: CTRL, properties: [.write], value: nil, permissions: [.writeable])
        let s = CBMutableService(type: SERVICE, primary: true); s.characteristics = [c, evt]
        psm = 0; p.publishL2CAPChannel(withEncryption: false); p.add(s); advertise(); if !queue.isEmpty { wake() }
    }
    // Small files go over this Bluetooth channel, so the Mac keeps its Wi-Fi. Flash encrypts everything itself.
    func peripheralManager(_ p: CBPeripheralManager, didPublishL2CAPChannel n: CBL2CAPPSM, error: Error?) { psm = error == nil ? Int(n) : 0; if let error { NSLog("Flash: no Bluetooth channel: %@", error.localizedDescription) } }
    func peripheralManager(_ p: CBPeripheralManager, didOpen ch: CBL2CAPChannel?, error: Error?) {
        guard let ch, let i = ch.inputStream, let o = ch.outputStream else { return }
        let s = StreamCarrier(i, o, keep: ch); Thread.detachNewThread { [weak self] in self?.serve(s, radio: true); s.stop() }
    }
    private var waking: Bool { wakeTimer != nil }
    func advertise() { guard let p = pm, p.state == .poweredOn else { return }; p.stopAdvertising(); p.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [waking ? CALL16 : HERE16]]) }

    private func tell(_ j: JSON) {
        guard Thread.isMainThread else { DispatchQueue.main.async { self.tell(j) }; return }
        guard let c = central, let m = try? env.wrap(j) else { return }
        out += Chunks.split(m, min(c.maximumUpdateValueLength, 500)); flush()
    }
    private func flush() { while let d = out.first, pm?.updateValue(d, for: evt, onSubscribedCentrals: nil) == true { out.removeFirst() } }
    func peripheralManagerIsReady(toUpdateSubscribers p: CBPeripheralManager) { flush() }

    func peripheralManager(_ p: CBPeripheralManager, central c: CBCentral, didSubscribeTo ch: CBCharacteristic) {
        begin(c)
    }
    /// A new connection from the phone starts from nothing.
    private func begin(_ c: CBCentral) {
        if central != nil { drop() }
        visitor = true; central = c; pm?.setDesiredConnectionLatency(.low, for: c); out = []; join = Joiner(); env = Envelope(); session = nil; up = nil; down = nil
        lock.lock(); stopFlag = false; tcp = nil; lock.unlock()
    }
    func peripheralManager(_ p: CBPeripheralManager, central c: CBCentral, didUnsubscribeFrom ch: CBCharacteristic) { if c.identifier == central?.identifier { drop() } }

    func peripheralManager(_ p: CBPeripheralManager, didReceiveWrite r: [CBATTRequest]) {
        guard let first = r.first else { return }
        p.respond(to: first, withResult: .success)
        // A phone that reconnects quickly may still count as subscribed, so no new subscription is announced.
        if first.central.identifier != central?.identifier { begin(first.central) }
        var d = Data(); r.sorted { $0.offset < $1.offset }.forEach { d.append($0.value ?? Data()) }
        do { if let m = try join.add(d) { if env.isSecure, m.first == UInt8(ascii: "P") { begin(first.central) }; try got(env.open(m)) } }
        catch { NSLog("Flash: message refused: %@", "\(error)"); tell(["ev": "no", "kind": "LOST", "why": "\(error)"]) }
    }

    // MARK: Messages

    private func got(_ m: JSON) throws {
        let op = m.text("op") ?? ""; heard = ProcessInfo.processInfo.systemUptime
        if env.isSecure { try gotSecure(op, m); return }
        switch op {
        case "who": tell(["ev": "who", "name": name, "open": store.phone == nil, "paired": store.phone != nil])
        case "pair":
            guard store.phone == nil, let c = m.bytes("commit"), c.count == 32 else { tell(["ev": "no", "kind": "NOT_FOUND"]); return }
            // The number needs a window to show in, even if setup was closed.
            if !setupOpen { NotificationCenter.default.post(name: .showSetup, object: nil) }
            guard m.number("v") == 1 else { tell(["ev": "no", "kind": "OLD_VERSION"]); return }
            keys = PairKeys(); nM = FlashCrypto.random(16); commit = c; secret = Data(); pairName = String((m.text("name") ?? "Phone").prefix(60)); phoneOK = false; macOK = false
            tell(["ev": "pairkey", "pk": hex(keys.publicKey), "n": hex(nM)])
        case "reveal":
            guard let pk = m.bytes("pk"), let n = m.bytes("n"), n.count == 16, commit.count == 32, FlashCrypto.same(FlashCrypto.commit(pk, n), commit) else { throw Problem("pairing check failed") }
            secret = try keys.secret(with: pk, nP: n, nM: nM); commit = Data()
            pairing = .digits(FlashCrypto.code(pkP: pk, pkM: keys.publicKey, nP: n, nM: nM), pairName)
        case "ok":
            guard !secret.isEmpty, let h = m.bytes("mac"), FlashCrypto.same(h, FlashCrypto.hmac(secret, Data("phone ok".utf8))) else { throw Problem("pairing check failed") }
            phoneOK = true; try pairedIfReady()
        case "no": secret = Data(); pairing = .failed("The numbers did not match. Try again on your phone.")
        case "hello":
            guard m.number("v") == 1 else { tell(["ev": "no", "kind": "OLD_VERSION"]); return }
            guard let ph = store.phone, let s = store.secret, m.text("id") == ph.id, let n = m.bytes("n"), n.count == 16 else { tell(["ev": "no", "kind": "NOT_PAIRED"]); return }
            let mine = FlashCrypto.random(16); let x = Session(secret: s, nP: n, nM: mine); session = x
            tell(["ev": "hello", "n": hex(mine), "mac": hex(x.proof("mac"))])
        case "auth":
            guard let s = session, let h = m.bytes("mac"), FlashCrypto.same(h, s.proof("phone")) else { session = nil; tell(["ev": "no", "kind": "NOT_PAIRED"]); return }
            env.secure(out: s.key("ble m2p"), in: s.key("ble p2m"))
        default: break
        }
    }

    func answer(_ yes: Bool) {
        guard case .digits(let c, let n) = pairing else { return }
        if yes { macOK = true; pairing = .waiting(c, n); tell(["ev": "ok", "mac": hex(FlashCrypto.hmac(secret, Data("mac ok".utf8)))]); do { try pairedIfReady() } catch { pairing = .failed("\(error)") } }
        else { secret = Data(); pairing = .none; tell(["ev": "no", "kind": "DECLINED"]) }
    }
    private func pairedIfReady() throws { guard phoneOK, macOK else { return }; try store.pair(name: pairName, secret: secret); secret = Data(); pairing = .done }

    private func gotSecure(_ op: String, _ m: JSON) throws {
        switch op {
        case "hi":
            idle = false; phoneBuild = Int(m.number("build") ?? 1); UserDefaults.standard.set(phoneBuild, forKey: "phoneBuild")
            lastSeen = Date(); missed = false; store.rename(String((m.text("name") ?? "").prefix(60)))
            stopWaking(); hold(true); clear?.invalidate()
            up = m.object("up"); down = queue.first
            let bytes = up?.number("bytes") ?? 0
            if up != nil, let free = try? store.folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage, free > 0, bytes > free - 200_000_000 { tell(["ev": "no", "kind": "MAC_FULL"]); return }
            // A transfer that changes route or reconnects was already accepted.
            let ask = store.ask && up != nil && (accepted == nil || accepted != up?.text("x"))
            var s: JSON = ["ev": "state", "name": name, "ips": Wifi.addresses("en").prefix(4).joined(separator: ","), "port": listener?.port ?? 0, "ask": ask, "hold": 1, "build": Update.build, "psm": psm, "net": wifi.mark, "wifi": wifi.online && !joined]
            if let j = down { var x: JSON = ["x": j.id, "title": j.title, "bytes": j.bytes, "n": j.files.count]; if let t = j.text { x["text"] = t }; if m.flag("ask"), let d = j.pic, d.count < 30_000 { x["pic"] = d.base64EncodedString() }; s["down"] = x }
            tell(s)
            if let u = up { show(false, u.text("title") ?? "Files", bytes, ask ? .askReceive : .connecting) } else if let j = down { show(true, j) }
            let go = { [self] in if let t = up?.text("text") { received(t); tell(["ev": "got"]) } }
            if ask { question { [self] ok in if ok { accepted = up?.text("x"); live?.phase = .connecting; tell(["ev": "yes"]); go() } else { tell(["ev": "no", "kind": "DECLINED"]); live = nil } } } else { go() }
        // A picture of what the phone wants to send, while the question is on screen.
        case "pic": if live?.phase == .askReceive, let t = m.text("jpg"), t.count < 60_000, let d = Data(base64Encoded: t), let i = NSImage(data: d) { live?.icon = i }
        case "got": if let j = down { finished(j) }
        case "refuse": if let j = down { queue.removeAll { $0 === j }; down = nil; fail("Not accepted on your phone") }
        case "go":
            guard let s = session else { return }
            // Every connection gets its own keys, because the counters start again.
            let k = m.number("k") ?? 0, x = k == 0 ? "" : " \(k)"
            lock.lock(); tcp = (s.key("tcp m2p" + x), s.key("tcp p2m" + x), m.flag("up"), m.flag("down") ? down : nil); lock.unlock()
        case "join":
            guard let n = m.text("ssid"), n.hasPrefix("DIRECT-FL-"), let pw = m.text("pass"), let port = listener?.port else { return }
            let start = { [self] in
                joined = true; live?.viaPhone = true
                work.async { [self] in
                    do { let ip = try wifi.join(n, pw) { self.stopping }; tell(["ev": "joined", "ip": ip, "port": port]) }
                    catch is Cancelled {} catch { tell(["ev": "no", "kind": "JOIN", "why": "\(error)"]); DispatchQueue.main.async { self.fail(self.wifi.allowed ? "Could not join your phone's network" : "Allow Location for Flash in System Settings, then try again") } }
                }
            }
            // Files sent from here: say so before a long one takes the Mac offline. It goes on by itself if nobody is looking.
            let secs = m.number("secs") ?? 0, long = secs >= 60 && down != nil && up == nil && wifi.online, busy = Wifi.busy
            if store.askWifi && (busy || long) { live?.phase = .askWifi; live?.note = busy ? "" : "Off Wi-Fi for about \((secs + 30) / 60) min. Starts by itself in 15 s."; question(after: busy ? 85 : 15, busy ? false : true) { [self] ok in if ok { live?.phase = .connecting; live?.note = ""; start() } else { tell(["ev": "no", "kind": "DECLINED"]); live = nil } } } else { start() }
        // The phone is done but stays connected for a moment, so the next file starts straight away.
        case "idle": idle = true; if !queue.isEmpty { more() }
        case "cancel": halt(); live = nil
        case "bye": drop()
        default: break
        }
    }

    private func more() { idle = false; if let j = queue.first { show(true, j); live?.viaPhone = joined }; tell(["ev": "more"]) }
    private func question(after s: Double = 85, _ otherwise: Bool = false, _ f: @escaping (Bool) -> Void) {
        afterAsk = f; NotificationCenter.default.post(name: .showPanel, object: nil)
        askTimer = Timer.scheduledTimer(withTimeInterval: s, repeats: false) { [weak self] _ in self?.reply(otherwise) }
    }
    func reply(_ ok: Bool) { askTimer?.invalidate(); let f = afterAsk; afterAsk = nil; f?(ok) }

    // MARK: Moving files

    private func serve(_ s: Carrier, radio: Bool = false) {
        var t: (Data, Data, Bool, Job?)?
        for _ in 0..<30 { lock.lock(); t = tcp; tcp = nil; if t != nil { socket = s }; lock.unlock(); if t != nil { break }; usleep(100_000) }
        guard let (o, i, isUp, job) = t else { s.stop(); return }
        // Bluetooth shares the radio, so it steps back while files move.
        DispatchQueue.main.async { [self] in if !radio, let c = central { pm?.setDesiredConnectionLatency(.high, for: c) } }
        let r = Records(s, out: o, in: i)
        do {
            if isUp {
                let box = DispatchQueue.main.sync { Saver(store.folder, Dictionary(uniqueKeysWithValues: Kind.allCases.compactMap { k in store.folder(for: k).map { (k, $0) } })) }; let m = Meter(self)
                try Transfer.receive(r, into: box, stop: { self.stopping }) { n, _ in m.at(n) }
                DispatchQueue.main.async { self.arrived(box, m.average) }
            }
            if let j = job {
                DispatchQueue.main.sync { show(true, j); live?.viaPhone = joined }
                let m = Meter(self)
                try Transfer.send(r, id: j.id, files: j.files, chunk: radio ? 8192 : chunkSize, stop: { self.stopping }) { n, _ in m.at(n) }
                DispatchQueue.main.async { self.finished(j, m.average) }
            }
        } catch {
            s.stop(); let e = error
            DispatchQueue.main.async { [self] in
                if e is Cancelled || stopping { live = nil; if let j = job { queue.removeAll { $0 === j } }; return }
                NSLog("Flash: transfer stopped: %@", "\(e)")
                let ns = e as NSError
                if ns.domain == NSCocoaErrorDomain || (e as? Problem)?.description.hasPrefix("Flash cannot") == true {
                    let full = ns.code == NSFileWriteOutOfSpaceError
                    tell(["ev": "no", "kind": full ? "MAC_FULL" : "OTHER", "why": ns.localizedDescription]); fail(full ? "Your Mac is full" : (e as? Problem)?.description ?? ns.localizedDescription)
                } else {
                    // The phone reconnects by itself and carries on.
                    live?.phase = .connecting; clear?.invalidate()
                    clear = Timer.scheduledTimer(withTimeInterval: 40, repeats: false) { [weak self] _ in if self?.live?.phase == .connecting { self?.fail("The connection dropped") } }
                }
            }
        }
    }
    private func alive(_ t: Double) { if t - heard > 1 { DispatchQueue.main.async { self.heard = t } } }
    private final class Meter {
        weak var e: Engine?; var shown = 0.0, first: Int64 = -1, last: Int64 = 0, t0 = 0.0, seen: [(Double, Int64)] = []
        init(_ e: Engine) { self.e = e }
        var average: Int64 { let t = ProcessInfo.processInfo.systemUptime - t0; return first >= 0 && t > 0 ? Int64(Double(last - first) / t) : 0 }
        func at(_ n: Int64) {
            let now = ProcessInfo.processInfo.systemUptime; if first < 0 { first = n; t0 = now }
            last = n; e?.alive(now)
            guard now - shown > 0.05 else { return }; shown = now
            // Speed over the last three seconds.
            seen.append((now, n)); while seen.count > 2, now - seen[0].0 > 3 { seen.removeFirst() }
            let t = now - seen[0].0, rate = t > 0.5 ? Double(n - seen[0].1) / t : 0
            DispatchQueue.main.async { [weak e] in guard var l = e?.live, l.phase != .done else { return }; l.phase = .moving; l.sent = n; l.speed = Int64(rate); l.left = rate > 0 ? Int(min(Double(l.total - n) / rate, 1e6).rounded(.up)) : nil; e?.live = l }
        }
    }

    private func show(_ toPhone: Bool, _ title: String, _ bytes: Int64, _ p: Phase) { live = Live(toPhone: toPhone, title: title, ext: Job.ext(title), phase: p, total: bytes) }
    private func show(_ up: Bool, _ j: Job) { live = Live(toPhone: true, title: j.title, ext: j.ext, phase: .connecting, total: j.bytes, icon: j.icon) }
    private func done(_ note: String) { live?.phase = .done; live?.note = note; clear?.invalidate(); clear = Timer.scheduledTimer(withTimeInterval: 6, repeats: false) { [weak self] _ in if self?.live?.phase == .done { self?.live = nil } } }
    func fail(_ why: String) { if live == nil { return }; live?.phase = .failed; live?.note = why }

    private func arrived(_ b: Saver, _ rate: Int64) {
        if b.repeated { done("Saved"); return }
        let t = live?.title ?? "Files", n = live?.total ?? 0
        store.add(Past(title: t, toPhone: false, time: Date(), ext: Job.ext(b.saved.first?.lastPathComponent ?? ""), path: b.top?.path, link: nil, paths: b.saved.prefix(100).map(\.path), text: nil))
        chime("Glass"); if store.openArrivals { open(b.saved) }
        done("Saved in \((b.top?.deletingLastPathComponent() ?? store.folder).lastPathComponent)" + (n > 5_000_000 && rate > 0 ? ", \(pace(rate))" : ""))
        notify(t.contains(" ") && b.saved.count > 1 ? "\(t) arrived" : t, "From \(store.phone?.name ?? "your phone"), \(size(n))", ["path": b.top?.path ?? ""], "file")
    }
    private func finished(_ j: Job, _ rate: Int64 = 0) {
        queue.removeAll { $0 === j }; down = nil; chime("Pop")
        store.add(Past(title: j.text.map { String($0.prefix(60)) } ?? j.title, toPhone: true, time: Date(), ext: j.ext, path: j.source, link: j.text.flatMap { Job.isLink($0) ? $0.trimmingCharacters(in: .whitespacesAndNewlines) : nil }, paths: j.sources, text: j.text))
        done(j.text == nil ? "Saved in Downloads/Flash or Gallery" + (j.bytes > 5_000_000 && rate > 0 ? ", \(pace(rate))" : "") : "Sent")
    }
    private func received(_ raw: String) {
        let t = raw.trimmingCharacters(in: .whitespacesAndNewlines), from = store.phone?.name ?? "your phone"; chime("Glass")
        if Job.isLink(t) { store.add(Past(title: t.replacingOccurrences(of: "^https?://", with: "", options: .regularExpression), toPhone: false, time: Date(), ext: "LINK", path: nil, link: t, paths: nil, text: t)); notify("Link from \(from)", t, ["link": t], "link"); if store.openArrivals, let u = URL(string: t) { NSWorkspace.shared.open(u); done("Opened") } else { done("Open it from Recent") } }
        else { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(raw, forType: .string); store.add(Past(title: String(t.prefix(60)), toPhone: false, time: Date(), ext: "TEXT", path: nil, link: nil, paths: nil, text: raw)); notify("Text from \(from)", "Copied, ready to paste", ["text": raw], "text"); done("Copied, ready to paste") }
    }

    private func chime(_ n: String) { if store.sounds { NSSound(named: n)?.play() } }
    /// Only pictures, and only a handful: nothing that arrives should ever start a program.
    private func open(_ f: [URL]) {
        let p = f.filter { UTType(filenameExtension: $0.pathExtension)?.conforms(to: .image) == true }
        guard !p.isEmpty, p.count == f.count, p.count <= 10, let app = NSWorkspace.shared.urlForApplication(toOpen: p[0]) else { return }
        NSWorkspace.shared.open(p, withApplicationAt: app, configuration: NSWorkspace.OpenConfiguration())
    }

    /// The connection ended, or the phone said goodbye.
    private func drop() {
        guard central != nil else { return }
        central = nil; idle = false; visitor = false; session = nil; env = Envelope(); reply(false)
        lock.lock(); tcp = nil; let s = socket; socket = nil; lock.unlock()
        if live?.phase != .done { s?.stop() }
        if case .waiting = pairing { pairing = .failed("The connection dropped. Try again on your phone.") } else if case .digits = pairing { pairing = .none }
        if joined { joined = false; work.async { [self] in let ok = wifi.comeBack(); DispatchQueue.main.async { self.live?.viaPhone = false; if !ok { self.notify("Your Wi-Fi did not come back", "Pick your network from the Wi-Fi menu.", [:]) }; self.ended() } } } else { ended() }
    }
    private func ended() { hold(false); if let l = live, l.phase == .connecting, !l.toPhone { DispatchQueue.main.asyncAfter(deadline: .now() + 25) { [weak self] in if self?.central == nil, self?.live?.phase == .connecting { self?.live = nil } } }; if !queue.isEmpty, live?.phase != .failed { DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in if self?.central == nil, self?.queue.isEmpty == false { self?.wake() } } } }
    private func hold(_ on: Bool) {
        if on, activity == nil { activity = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .idleSystemSleepDisabled], reason: "Moving files") }
        if !on, let a = activity { ProcessInfo.processInfo.endActivity(a); activity = nil }
    }
    private func halt() { lock.lock(); stopFlag = true; let s = socket; lock.unlock(); DispatchQueue.global().asyncAfter(deadline: .now() + 0.4) { s?.stop() } }

    // MARK: Sending from the Mac

    func send(_ j: Job) {
        guard store.phone != nil else { NotificationCenter.default.post(name: .showSetup, object: nil); return }
        queue.append(j); NotificationCenter.default.post(name: .showPanel, object: nil)
        if central == nil { show(true, j); wake() } else if idle { more() }
    }
    func send(urls: [URL], data: [(String, Data)] = []) {
        DispatchQueue.global(qos: .userInitiated).async {
            do { let j = try Job(urls: urls, data: data); DispatchQueue.main.async { self.send(j) } }
            catch { DispatchQueue.main.async { self.live = Live(toPhone: true, title: urls.first?.lastPathComponent ?? "Files", ext: "FILE", phase: .failed, note: "\((error as? Problem)?.description ?? error.localizedDescription)"); NotificationCenter.default.post(name: .showPanel, object: nil) } }
        }
    }
    private func wake() {
        guard pm?.state == .poweredOn else { fail("Turn on Bluetooth on your Mac"); return }
        live?.phase = .looking; hold(true); wakeTimer?.invalidate()
        // A phone deep asleep can take a while, so keep calling for ten minutes, and say what helps after half a minute.
        let t0 = Date(); live?.note = ""
        wakeTimer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in guard let self else { return }
            if Date().timeIntervalSince(t0) < 600 { missed = true; if live?.phase == .looking { live?.note = "Still looking. Unlock your phone to speed this up." }; advertise(); return }
            stopWaking(); hold(false); fail("Your phone did not answer. Check that its Bluetooth is on and it is close, then try again.") }
        advertise()
    }
    private func stopWaking() { let was = waking; wakeTimer?.invalidate(); wakeTimer = nil; if was { advertise() } }
    func retry() { if queue.isEmpty { live = nil } else { if let j = queue.first { show(true, j) }; wake() } }
    func cancel() {
        if live?.toPhone == true, !queue.isEmpty { queue.removeFirst() }
        stopWaking(); if central != nil { tell(["ev": "cancel"]); halt() } else { hold(false) }
        live = nil
    }
    func dismiss() { if live?.phase == .failed, live?.toPhone == true, !queue.isEmpty { queue.removeFirst() }; live = nil }
    func forgetQueue() { queue = []; live = nil; drop() }
    /// Sends something from the history once more.
    func again(_ p: Past) {
        if let t = p.text ?? p.link { send(Job(text: t)); return }
        let u = (p.paths ?? p.path.map { [$0] } ?? []).filter { FileManager.default.fileExists(atPath: $0) }.map { URL(fileURLWithPath: $0) }
        if !u.isEmpty { send(urls: u) }
    }
    static func canRepeat(_ p: Past) -> Bool { p.words || (p.paths ?? p.path.map { [$0] } ?? []).contains { FileManager.default.fileExists(atPath: $0) } }

    // MARK: Notifications

    func notify(_ t: String, _ b: String, _ info: [String: String], _ kind: String = "") {
        let c = UNUserNotificationCenter.current()
        c.requestAuthorization(options: [.alert, .sound]) { ok, _ in guard ok else { return }
            let n = UNMutableNotificationContent(); n.title = t; n.body = b; n.userInfo = info; n.categoryIdentifier = kind; c.add(UNNotificationRequest(identifier: UUID().uuidString, content: n, trigger: nil)) }
    }
    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification) async -> UNNotificationPresentationOptions { [.banner, .list] }
    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse) async {
        let i = r.notification.request.content.userInfo; let link = i["link"] as? String, path = i["path"] as? String
        let what = r.actionIdentifier, text = i["text"] as? String
        await MainActor.run {
            let pb = NSPasteboard.general
            switch what {
            case "copy": pb.clearContents(); if let p = path { pb.writeObjects([URL(fileURLWithPath: p) as NSURL]) } else { pb.setString(link ?? text ?? "", forType: .string) }
            case "open": if let p = path { NSWorkspace.shared.open(URL(fileURLWithPath: p)) } else if let l = link, let u = URL(string: l) { NSWorkspace.shared.open(u) }
            case UNNotificationDismissActionIdentifier: break
            default:
                if let l = link, let u = URL(string: l) { NSWorkspace.shared.open(u) }
                else if let p = path, !p.isEmpty { NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: p)]) }
            }
        }
    }
}
extension Notification.Name { static let showPanel = Notification.Name("flash.panel"), hidePanel = Notification.Name("flash.hide"), showSetup = Notification.Name("flash.setup"), showSettings = Notification.Name("flash.settings"), showDoctor = Notification.Name("flash.doctor") }
