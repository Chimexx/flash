import AppKit
import SwiftUI

final class Delegate: NSObject, NSApplicationDelegate {
    static var engine: Engine?
    func applicationShouldTerminateAfterLastWindowClosed(_ a: NSApplication) -> Bool { true }
    func applicationWillTerminate(_ n: Notification) { Delegate.engine?.quitting() }
}

@main struct ProofApp: App {
    @NSApplicationDelegateAdaptor(Delegate.self) var delegate
    @StateObject private var engine = Engine()
    var body: some Scene {
        Window("Flash proof", id: "main") { Main(engine: engine).onAppear { Delegate.engine = engine } }
    }
}

struct Main: View {
    @ObservedObject var engine: Engine
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(engine.status).font(.title3.weight(.semibold))
            ScrollView {
                Text(engine.lines.joined(separator: "\n")).font(.system(.callout, design: .monospaced))
                    .textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding(10)
            }
            .defaultScrollAnchor(.bottom)
            .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
            HStack {
                Button(engine.wakeRunning ? "Stop wake test" : "Wake test (about 50 minutes)") { engine.toggleWake() }
                Spacer()
                Button("Copy report") {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(engine.lines.joined(separator: "\n"), forType: .string)
                }
            }
        }
        .padding(16).frame(minWidth: 620, minHeight: 420)
    }
}
