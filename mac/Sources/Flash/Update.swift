import AppKit
import Foundation

/// Finds new versions on GitHub. Updating pulls the code into the folder Flash was built from and builds it again, like doing it by hand.
final class Update: ObservableObject {
    static let shared = Update()
    enum Step: Equatable { case none, checking, current, ready, building, failed(String) }
    struct Info: Decodable { var version: String, build: Int, notes: String }
    @Published private(set) var step = Step.none
    @Published private(set) var info: Info?
    private var checked = Date.distantPast, timer: Timer?, task: Process?
    static let build = Int(Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "") ?? 1
    static let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "1.0"
    /// Where the code is on this Mac, written into the app by build.sh.
    static let source = Bundle.main.object(forInfoDictionaryKey: "FlashSource") as? String ?? ""
    static var log: URL { FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/Flash update.log") }
    static func isNewer(_ i: Info) -> Bool { i.build > build }

    func start() {
        check()
        timer = Timer.scheduledTimer(withTimeInterval: 3600, repeats: true) { [weak self] _ in self?.check() }
        let d = UserDefaults.standard, old = d.integer(forKey: "build"); d.set(Update.build, forKey: "build")
        if old > 0, Update.build > old { Engine.shared.notify("Flash is up to date", "Version \(Update.version) is installed.", [:]) }
    }
    func check(now: Bool = false) {
        if step == .building || step == .checking || (!now && Date().timeIntervalSince(checked) < 6 * 3600) { return }
        checked = Date(); let before = step; if now { step = .checking }
        var q = URLRequest(url: URL(string: "https://raw.githubusercontent.com/Chimexx/flash/master/version.json")!, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15); q.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        URLSession.shared.dataTask(with: q) { d, r, _ in DispatchQueue.main.async { [self] in
            guard (r as? HTTPURLResponse)?.statusCode == 200, let d, let i = try? JSONDecoder().decode(Info.self, from: d) else { checked = Date().addingTimeInterval(-5 * 3600); step = now ? .failed("Could not check. This Mac needs internet for that.") : before; return }
            if Update.isNewer(i) { info = i; step = .ready } else { info = nil; step = .current }
        } }.resume()
    }
    func install() {
        guard step != .building else { return }
        guard !Engine.shared.busy else { step = .failed("Wait for the transfer to finish, then try again."); return }
        guard FileManager.default.fileExists(atPath: Update.source + "/mac/build.sh") else { step = .failed("The flash folder has moved. In it, run git pull and ./mac/build.sh run once."); return }
        FileManager.default.createFile(atPath: Update.log.path, contents: nil)
        guard let out = try? FileHandle(forWritingTo: Update.log) else { step = .failed("The update log could not be written."); return }
        let p = Process(); p.executableURL = URL(fileURLWithPath: "/bin/bash"); p.currentDirectoryURL = URL(fileURLWithPath: Update.source)
        // The build ends by replacing and reopening Flash, so the script has to outlive this copy.
        p.arguments = ["-c", "trap '' HUP; git pull --ff-only || exit 3; exec ./mac/build.sh run"]
        p.environment = ["PATH": "/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:/usr/local/bin", "HOME": NSHomeDirectory(), "USER": NSUserName(), "TMPDIR": NSTemporaryDirectory(), "FLASH_UPDATE": "1", "GIT_TERMINAL_PROMPT": "0", "LANG": "en_US.UTF-8"]
        p.standardInput = FileHandle.nullDevice; p.standardOutput = out; p.standardError = out
        p.terminationHandler = { [weak self] x in DispatchQueue.main.async { guard let self else { return }; self.task = nil
            self.step = .failed(x.terminationStatus == 3 ? "The new code could not be fetched. Check your internet, or undo any changes you made in the flash folder." : "The build stopped. The details are in the log.") } }
        do { try p.run(); task = p; step = .building } catch { step = .failed(error.localizedDescription) }
    }
    func demo(_ s: Step, _ i: Info?) { step = s; info = i }
}
