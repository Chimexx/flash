import CoreAudio
import CoreLocation
import CoreWLAN
import FlashCore
import Foundation

/// Joins the phone's network and lets macOS return to its own. Blocking calls run on a worker thread.
final class Wifi: NSObject, ObservableObject, CLLocationManagerDelegate {
    private let loc = CLLocationManager()
    @Published var allowed = false
    private var wasOff = false
    private var iface: CWInterface? { CWWiFiClient.shared().interface() }
    private var name: String { iface?.interfaceName ?? "none" }

    override init() { super.init(); loc.delegate = self; allowed = loc.authorizationStatus == .authorizedAlways }
    func locationManagerDidChangeAuthorization(_ m: CLLocationManager) { DispatchQueue.main.async { self.allowed = m.authorizationStatus == .authorizedAlways } }
    var refused: Bool { loc.authorizationStatus == .denied || loc.authorizationStatus == .restricted }
    var on: Bool? { iface?.powerOn() }
    /// Names the network without giving its name away. Empty when there is none, or macOS does not say.
    var mark: String { guard let s = iface?.ssid(), !s.hasPrefix("DIRECT-FL-") else { return "" }; return String(hex(FlashCrypto.hash(Data(s.utf8))).prefix(12)) }
    /// Leaving would cost the Mac its network.
    var online: Bool { ownIP }
    func turnOn() { try? iface?.setPower(true) }
    func askLocation() { loc.requestWhenInUseAuthorization(); loc.startUpdatingLocation(); DispatchQueue.main.asyncAfter(deadline: .now() + 30) { self.loc.stopUpdatingLocation() } }

    static func addresses(_ prefix: String, only: String? = nil) -> [String] {
        var list: UnsafeMutablePointer<ifaddrs>?, out: [String] = []
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var p = list
        while let i = p {
            defer { p = i.pointee.ifa_next }
            guard let a = i.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET) else { continue }
            let n = String(cString: i.pointee.ifa_name)
            guard n.hasPrefix(prefix), only == nil || only == n else { continue }
            var h = [CChar](repeating: 0, count: 64)
            if getnameinfo(a, socklen_t(a.pointee.sa_len), &h, 64, nil, 0, NI_NUMERICHOST) == 0 { let s = String(cString: h); if !s.hasPrefix("169.254.") { out.append(s) } }
        }
        return out
    }
    private static func onPhone(_ ip: String) -> Bool { ip.hasPrefix("192.168.49.") }
    private var ownIP: Bool { Wifi.addresses("en", only: name).contains { !Wifi.onPhone($0) } }

    /// Would leaving Wi-Fi interrupt something? Checks for an active microphone or a VPN.
    static var busy: Bool {
        if !addresses("utun").isEmpty || !addresses("ppp").isEmpty { return true }
        var a = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultInputDevice, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var dev = AudioDeviceID(0), n = UInt32(MemoryLayout<AudioDeviceID>.size)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, &n, &dev) == noErr, dev != 0 else { return false }
        a.mSelector = kAudioDevicePropertyDeviceIsRunningSomewhere; var on = UInt32(0); n = 4
        return AudioObjectGetPropertyData(dev, &a, 0, nil, &n, &on) == noErr && on != 0
    }

    @discardableResult private func tool(_ args: [String]) -> String {
        let p = Process(), o = Pipe(); p.executableURL = URL(fileURLWithPath: "/usr/sbin/networksetup"); p.arguments = args; p.standardOutput = o; p.standardError = o
        guard (try? p.run()) != nil else { return "" }
        let d = o.fileHandleForReading.readDataToEndOfFile(); p.waitUntilExit(); return String(decoding: d, as: UTF8.self)
    }

    private(set) var hadWifi = false
    /// Returns the Mac's address on the phone's network.
    func join(_ ssid: String, _ pass: String, stop: () -> Bool) throws -> String {
        guard let w = iface else { throw Problem("This Mac has no Wi-Fi") }
        wasOff = !w.powerOn()
        if wasOff { try w.setPower(true); Thread.sleep(forTimeInterval: 2) }
        hadWifi = !wasOff && ownIP
        UserDefaults.standard.set(ssid, forKey: "joined")
        var why = ""
        for n in 1...4 {
            if stop() { throw Cancelled() }
            do {
                let found = try w.scanForNetworks(withName: ssid)
                // Without Location permission macOS hides names, but this scan was for this name only.
                guard let net = found.first(where: { $0.ssid == ssid }) ?? found.first(where: { $0.ssid == nil }) else { throw Problem("network not seen") }
                try w.associate(to: net, password: pass)
                if let ip = waitPhone(12) { return ip }
                throw Problem("no address")
            } catch { why = (error as? Problem)?.description ?? "code \((error as NSError).code)"; NSLog("Flash: join try %d failed: %@", n, why) }
            if n == 3 { tool(["-setairportnetwork", name, ssid, pass]); if let ip = waitPhone(10) { return ip } }
            Thread.sleep(forTimeInterval: 0.4)
        }
        throw Problem(why)
    }
    private func waitPhone(_ s: Double) -> String? {
        let end = Date().addingTimeInterval(s)
        while Date() < end { if let ip = Wifi.addresses("en", only: name).first(where: Wifi.onPhone) { return ip }; usleep(80_000) }
        return nil
    }
    private func waitOwn(_ s: Double) -> Bool { let end = Date().addingTimeInterval(s); while Date() < end { if ownIP { return true }; usleep(200_000) }; return false }

    /// macOS rejoins its usual network by itself once the phone's is gone. If not, turning Wi-Fi off and on makes it.
    func comeBack() -> Bool {
        guard let ssid = UserDefaults.standard.string(forKey: "joined") else { return true }
        defer { tool(["-removepreferredwirelessnetwork", name, ssid]); UserDefaults.standard.removeObject(forKey: "joined") }
        if wasOff { try? iface?.setPower(false); wasOff = false; return true }
        guard hadWifi else { return true }
        if waitOwn(6) { return true }
        cycle(); return waitOwn(45)
    }
    private func cycle() { try? iface?.setPower(false); Thread.sleep(forTimeInterval: 1); try? iface?.setPower(true) }
    /// Flash or the Mac stopped in the middle last time.
    func recover() {
        guard UserDefaults.standard.string(forKey: "joined") != nil else { return }
        hadWifi = iface?.powerOn() ?? false; _ = comeBack()
    }
    func quitting() { if UserDefaults.standard.string(forKey: "joined") != nil { cycle() } }
}
