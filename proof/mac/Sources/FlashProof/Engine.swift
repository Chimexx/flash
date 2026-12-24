import AppKit
import Combine
import CoreBluetooth
import Foundation

let SERVICE = CBUUID(string: "F1A50001-5C0E-4B7A-9E55-0F1A5B000001")
let WAKE = CBUUID(string: "F1A50002-5C0E-4B7A-9E55-0F1A5B000001")
let CTRL = CBUUID(string: "F1A50003-5C0E-4B7A-9E55-0F1A5B000001")
let EVT = CBUUID(string: "F1A50004-5C0E-4B7A-9E55-0F1A5B000001")

final class Engine: NSObject, ObservableObject, CBPeripheralManagerDelegate {
    @Published var lines: [String] = []
    @Published var status = "Starting"
    @Published var wakeRunning = false

    private let wifi = Wifi()
    private var sink: Sink?
    private var pm: CBPeripheralManager!
    private var evt: CBMutableCharacteristic!
    private var queue: [Data] = []
    private let work = DispatchQueue(label: "flash.work")
    private var ssid: String?            // set while on, or trying to join, the phone's network (main thread)
    private var hadWifi = false
    private var watchdog: Timer?
    private let stamp: DateFormatter = { let f = DateFormatter(); f.dateFormat = "HH:mm:ss"; return f }()

    // Wake test state (main thread)
    private var wakeTry = 0, wakeOK = 0, wakeStart: Date?, wakeDelays: [Double] = [], wakeTimer: Timer?, activity: NSObjectProtocol?

    override init() {
        super.init()
        let v = ProcessInfo.processInfo.operatingSystemVersion
        log("=== Mac report, macOS \(v.majorVersion).\(v.minorVersion).\(v.patchVersion), Wi-Fi \(wifi.name), location \(wifi.location) ===")
        do { sink = try Sink { [weak self] s in self?.log(s) } } catch { log("Problem: \((error as? Oops)?.why ?? "\(error)")") }
        pm = CBPeripheralManager(delegate: self, queue: .main)
    }

    func log(_ s: String) {
        DispatchQueue.main.async { self.lines.append("\(self.stamp.string(from: Date()))  \(s)") }
    }

    // MARK: Bluetooth

    func peripheralManagerDidUpdateState(_ p: CBPeripheralManager) {
        switch p.state {
        case .poweredOn:
            p.removeAllServices()
            evt = CBMutableCharacteristic(type: EVT, properties: [.notify], value: nil, permissions: [.readable])
            let ctrl = CBMutableCharacteristic(type: CTRL, properties: [.write], value: nil, permissions: [.writeable])
            let s = CBMutableService(type: SERVICE, primary: true); s.characteristics = [ctrl, evt]
            p.add(s); advertise(SERVICE); status = "Ready. Start the tests on your phone."
        case .unauthorized: status = "Allow Bluetooth in System Settings, Privacy & Security"
        case .poweredOff: status = "Turn on Bluetooth"
        default: status = "Waiting for Bluetooth"
        }
    }
    private func advertise(_ u: CBUUID) { pm.stopAdvertising(); pm.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [u]]) }
    func peripheralManagerDidStartAdvertising(_ p: CBPeripheralManager, error: Error?) { if let error { log("Bluetooth advertising failed: \(error.localizedDescription)") } }
    func peripheralManager(_ p: CBPeripheralManager, didAdd service: CBService, error: Error?) { if let error { log("Bluetooth service failed: \(error.localizedDescription)") } }

    private func tell(_ m: [String: Any]) {
        guard let d = try? JSONSerialization.data(withJSONObject: m) else { return }
        DispatchQueue.main.async { self.queue.append(d); self.flush() }
    }
    private func flush() { while let d = queue.first { if pm.updateValue(d, for: evt, onSubscribedCentrals: nil) { queue.removeFirst() } else { return } } }
    func peripheralManagerIsReady(toUpdateSubscribers p: CBPeripheralManager) { flush() }

    func peripheralManager(_ p: CBPeripheralManager, didReceiveWrite r: [CBATTRequest]) {
        var d = Data(); for x in r.sorted(by: { $0.offset < $1.offset }) { d.append(x.value ?? Data()) }
        p.respond(to: r[0], withResult: .success)
        guard let m = try? JSONSerialization.jsonObject(with: d) as? [String: Any], let op = m["op"] as? String else { return }
        switch op {
        case "here":
            guard let t = m["token"] as? String, let sink else { return }
            sink.expect(t); tell(["ev": "addr", "ips": Wifi.ips().prefix(4).joined(separator: ","), "port": Int(sink.port)])
        case "join":
            guard let n = m["ssid"] as? String, n.hasPrefix("DIRECT-FL-"), let pw = m["pass"] as? String,
                  let t = m["token"] as? String, let sink, ssid == nil else { tell(["ev": "fail", "why": "Mac is busy or the request was invalid"]); return }
            ssid = n; hadWifi = wifi.ownIP != nil; sink.expect(t); status = "Joining your phone"
            watchdog = Timer.scheduledTimer(withTimeInterval: 300, repeats: false) { [weak self] _ in self?.log("Phone went quiet"); self?.finish() }
            work.async { [self] in
                do {
                    let j = try wifi.join(n, pw) { self.log($0) }
                    log(j.note); DispatchQueue.main.async { if self.ssid != nil { self.status = "Testing" } }
                    tell(["ev": "joined", "ip": j.ip, "port": Int(sink.port), "note": j.note])
                } catch { let why = (error as? Oops)?.why ?? "\(error)"; log("Could not join: \(why)"); tell(["ev": "fail", "why": why]) }
            }
        case "done": finish()
        case "woke": woke(screen: m["screen"] as? Bool ?? true)
        default: break
        }
    }

    private func finish() {
        guard let n = ssid else { return }
        watchdog?.invalidate(); status = "Getting your Wi-Fi back"
        let had = hadWifi
        work.async { [self] in
            let b = wifi.comeBack(from: n, had: had)
            log(String(format: "Wi-Fi %@, %.1fs, %@", b.ok ? "back" : "NOT back", b.seconds, b.how))
            DispatchQueue.main.async {
                self.ssid = nil
                self.status = b.ok ? "Ready. Start the tests on your phone." : "Pick your Wi-Fi from the menu bar"
            }
            tell(["ev": "back", "ok": b.ok, "s": b.seconds, "how": b.how])
        }
    }
    func quitting() { if ssid != nil { wifi.bail() } }

    // MARK: Wake test. 10 tries, 3 to 6 minutes apart, with the phone locked.

    func toggleWake() { wakeRunning ? endWake("stopped") : startWake() }
    private func startWake() {
        guard pm.state == .poweredOn else { return }
        wakeRunning = true; wakeTry = 0; wakeOK = 0; wakeDelays = []
        activity = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .idleSystemSleepDisabled], reason: "Wake test")
        log("=== WAKE TEST === Lock the phone and leave it nearby."); schedule(60)
    }
    private func schedule(_ s: Double) { wakeTimer = Timer.scheduledTimer(withTimeInterval: s, repeats: false) { [weak self] _ in self?.tryWake() } }
    private func tryWake() {
        wakeTry += 1; wakeStart = Date(); status = "Waking the phone, \(wakeTry) of 10"; advertise(WAKE)
        wakeTimer = Timer.scheduledTimer(withTimeInterval: 60, repeats: false) { [weak self] _ in self?.log("Wake \(self?.wakeTry ?? 0)/10: no answer in 60s"); self?.next() }
    }
    private func woke(screen: Bool) {
        guard let t = wakeStart else { tell(["ev": "ok", "round": false]); return }
        let s = Date().timeIntervalSince(t); wakeOK += 1; wakeDelays.append(s)
        log(String(format: "Wake %d/10: %.1fs, screen %@", wakeTry, s, screen ? "on" : "off"))
        tell(["ev": "ok", "round": wakeTry == 10]); wakeTimer?.invalidate(); next()
    }
    private func next() {
        wakeStart = nil; advertise(SERVICE)
        if wakeTry >= 10 { endWake("finished") } else { status = "Wake test, \(wakeTry) of 10 done"; schedule(.random(in: 180...360)) }
    }
    private func endWake(_ why: String) {
        wakeTimer?.invalidate(); if wakeStart != nil { wakeStart = nil; advertise(SERVICE) }
        wakeRunning = false; if let a = activity { ProcessInfo.processInfo.endActivity(a); activity = nil }
        let d = wakeDelays.sorted()
        log("RESULT: wake test \(why), \(wakeOK)/\(wakeTry) answered, median " + (d.isEmpty ? "-" : String(format: "%.1fs", d[d.count / 2])))
        status = "Ready. Start the tests on your phone."
    }
}
