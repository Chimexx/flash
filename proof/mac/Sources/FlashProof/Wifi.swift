import CoreLocation
import CoreWLAN
import Foundation

struct Oops: Error { let why: String }

/// Joins the phone's network and gets the Mac back to its own. Call from a worker thread.
final class Wifi: NSObject, CLLocationManagerDelegate {
    private let loc = CLLocationManager()   // created on the main thread
    var iface: CWInterface? { CWWiFiClient.shared().interface() }
    var name: String { iface?.interfaceName ?? "none" }

    override init() { super.init(); loc.delegate = self }
    func locationManagerDidChangeAuthorization(_ m: CLLocationManager) {}

    var location: String {
        switch loc.authorizationStatus {
        case .authorizedAlways, .authorized: return "allowed"
        case .denied, .restricted: return "denied"
        default: return "not asked"
        }
    }

    /// Asks once and waits for the answer.
    private func askLocation() -> Bool {
        guard location == "not asked" else { return false }
        DispatchQueue.main.async { self.loc.requestWhenInUseAuthorization(); self.loc.startUpdatingLocation() }
        let end = Date().addingTimeInterval(60)
        while location == "not asked" && Date() < end { usleep(200_000) }
        DispatchQueue.main.async { self.loc.stopUpdatingLocation() }
        return location == "allowed"
    }

    static func ips(of only: String? = nil) -> [String] {
        var list: UnsafeMutablePointer<ifaddrs>?; var out: [String] = []
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var p = list
        while let i = p {
            defer { p = i.pointee.ifa_next }
            guard let a = i.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET) else { continue }
            let n = String(cString: i.pointee.ifa_name)
            guard n.hasPrefix("en"), only == nil || only == n else { continue }
            var h = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(a, socklen_t(a.pointee.sa_len), &h, socklen_t(h.count), nil, 0, NI_NUMERICHOST) == 0 {
                let s = String(cString: h); if !s.hasPrefix("169.254.") { out.append(s) }
            }
        }
        return out
    }
    static func onPhone(_ ip: String) -> Bool { ip.hasPrefix("192.168.49.") }
    var ownIP: String? { Wifi.ips(of: name).first { !Wifi.onPhone($0) } }

    @discardableResult private func tool(_ args: [String]) -> String {
        let p = Process(); p.executableURL = URL(fileURLWithPath: "/usr/sbin/networksetup"); p.arguments = args
        let o = Pipe(); p.standardOutput = o; p.standardError = o
        do { try p.run() } catch { return "\(error)" }
        let d = o.fileHandleForReading.readDataToEndOfFile(); p.waitUntilExit()
        return String(decoding: d, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Returns the Mac's address on the phone's network and a note on how it got there.
    func join(_ ssid: String, _ pass: String, log: (String) -> Void) throws -> (ip: String, note: String) {
        guard let w = iface else { throw Oops(why: "this Mac has no Wi-Fi") }
        guard w.powerOn() else { throw Oops(why: "Wi-Fi is off on the Mac") }
        var problems: [String] = []
        var asked = false
        var n = 0
        while n < 4 {
            n += 1
            let t = Date()
            do {
                let found = try w.scanForNetworks(withName: ssid)
                let scan = Date().timeIntervalSince(t)
                // Without Location permission macOS hides names, but the scan was for this name only.
                guard let net = (found.first { $0.ssid == ssid } ?? found.first { $0.ssid == nil }) else {
                    throw Oops(why: String(format: "not seen in a %.1fs scan", scan))
                }
                try w.associate(to: net, password: pass)
                if let ip = waitForPhoneIP(12) {
                    return (ip, String(format: "joined on try %d, scan %.1fs, total %.1fs, location %@", n, scan, Date().timeIntervalSince(t), location))
                }
                throw Oops(why: "joined but got no address")
            } catch {
                let why = (error as? Oops)?.why ?? "\((error as NSError).domain) \((error as NSError).code)"
                problems.append("try \(n): \(why)"); log("Join try \(n) failed: \(why), location \(location)")
            }
            if !asked && location == "not asked" {
                asked = true; log("Asking for Location permission. Please allow it.")
                if askLocation() { continue }
            }
            if n == 3 {
                let o = tool(["-setairportnetwork", name, ssid, pass])
                if let ip = waitForPhoneIP(12) { return (ip, "joined with networksetup after 3 failed tries, location \(location)") }
                problems.append("networksetup: \(o.replacingOccurrences(of: pass, with: "***"))"); log(problems.last!)
            }
            Thread.sleep(forTimeInterval: 0.5)
        }
        throw Oops(why: String(problems.joined(separator: "; ").prefix(300)))
    }

    private func waitForPhoneIP(_ s: Double) -> String? {
        let end = Date().addingTimeInterval(s)
        while Date() < end {
            if let ip = Wifi.ips(of: name).first(where: Wifi.onPhone) { return ip }
            usleep(100_000)
        }
        return nil
    }
    private func waitForOwnIP(_ s: Double) -> Bool {
        let end = Date().addingTimeInterval(s)
        while Date() < end { if ownIP != nil { return true }; usleep(200_000) }
        return false
    }

    /// Lets macOS rejoin its usual network; apps cannot do that themselves on macOS 26 and later.
    func comeBack(from ssid: String, had: Bool) -> (ok: Bool, seconds: Double, how: String) {
        let t = Date()
        defer { let o = tool(["-removepreferredwirelessnetwork", name, ssid]); NSLog("forget: %@", o) }
        guard had else { return (true, 0, "Mac was not on Wi-Fi before") }
        var how = "by itself"
        if !waitForOwnIP(6) {
            how = "Wi-Fi off and on"
            do { try iface?.setPower(false); Thread.sleep(forTimeInterval: 1); try iface?.setPower(true) }
            catch { tool(["-setairportpower", name, "off"]); Thread.sleep(forTimeInterval: 1); tool(["-setairportpower", name, "on"]) }
            guard waitForOwnIP(45) else { return (false, Date().timeIntervalSince(t), "not back after 50s") }
        }
        return (true, Date().timeIntervalSince(t), how)
    }

    /// Last resort when quitting mid-test.
    func bail() { try? iface?.setPower(false); usleep(500_000); try? iface?.setPower(true) }
}
