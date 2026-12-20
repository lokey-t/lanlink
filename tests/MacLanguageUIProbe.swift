import AppKit
import SwiftUI

@MainActor final class LanguageProbeDelegate: NSObject, NSApplicationDelegate {
    func applicationDidFinishLaunching(_ notification: Notification) { Task { await MacLanguageUIProbe.run() } }
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
}
@main struct MacLanguageUIProbe {
    @MainActor static func main() {
        let app = NSApplication.shared; app.setActivationPolicy(.prohibited)
        let delegate = LanguageProbeDelegate(); app.delegate = delegate
        withExtendedLifetime(delegate) { app.run() }
    }
    @MainActor static func run() async {
        fputs("LANGUAGE_PROBE_STARTED\n", stderr)
        let model = Model()
        do {
            let root = URL(fileURLWithPath: CommandLine.arguments[1]); model.root = root
            model.initializeLanguage(dataDirectory: root.path)
            try require(L("设置") == "Settings", "Persisted language must apply before the first view is created")
            model.launch(); try await eventually { model.serviceReady && model.state["id"] != nil }
            let host = NSHostingView(rootView: SettingsView(model: model, active: true))
            host.frame = NSRect(x: 0, y: 0, width: 960, height: 720)
            let window = NSWindow(contentRect: host.frame, styleMask: [.titled], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.contentView = host
            defer { window.close() }
            func fields(_ view: NSView) -> [NSTextField] { (view as? NSTextField).map { [$0] } ?? view.subviews.flatMap(fields) }
            host.layoutSubtreeIfNeeded()
            try await eventually { host.layoutSubtreeIfNeeded(); return fields(host).contains { $0.stringValue == "Saved device" } }
            guard let field = fields(host).first(where: { $0.stringValue == "Saved device" }) else { throw failure("Settings device name field was not rendered") }
            field.stringValue = "My 设置 draft {1}"
            field.delegate?.controlTextDidChange?(Notification(name: NSControl.textDidChangeNotification, object: field))
            model.setLanguage("ja")
            try await eventually { !model.languageSaving && model.languagePreference == "ja" }
            try require(L("设置") == "設定", "Saved language should update visible UI labels")
            // This reload trigger must not discard a dirty name draft.
            model.state["groupId"] = "changed-group"
            try await Task.sleep(nanoseconds: 100_000_000); host.layoutSubtreeIfNeeded()
            try require(fields(host).contains { $0.stringValue == "My 设置 draft {1}" }, "Language switching must preserve the settings draft and user text")
            try require(model.state["name"] as? String == "Saved device", "Language saving must not save the name draft")
            model.setLanguage("fr") // The fixture rejects this save.
            try await eventually { !model.languageSaving }
            try require(model.languagePreference == "ja" && LanLinkLocale.shared.resolved == "ja", "A failed language save must leave the applied language unchanged")
            try await checkSidebar()
            model.closing = true; model.poll?.cancel(); try model.input.fileHandleForWriting.close()
            try await eventually { model.process?.isRunning != true }
            print("MAC_LANGUAGE_UI_PROBE_OK"); exit(0)
        } catch { model.closing = true; model.process?.terminate(); fputs(error.localizedDescription + "\n", stderr); exit(1) }
    }
    @MainActor static func checkSidebar() async throws {
        let suite = "sidebar-probe-" + UUID().uuidString
        let preferences = UserDefaults(suiteName: suite)!
        defer { preferences.removePersistentDomain(forName: suite) }
        let model = Model(preferences: preferences)
        let host = NSHostingView(rootView: HomeSidebar(model: model, navigate: { _ in }))
        host.frame = NSRect(x: 0, y: 0, width: 190, height: 490)
        let window = NSWindow(contentRect: host.frame, styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = host
        defer { window.close() }
        func scroll(_ view: NSView) -> NSScrollView? {
            if let s = view as? NSScrollView { return s }
            for child in view.subviews { if let s = scroll(child) { return s } }
            return nil
        }
        try await eventually { host.layoutSubtreeIfNeeded(); return scroll(host) != nil }
        let normal = scroll(host)!.contentSize.height
        model.state["owner"] = "controller"
        try await eventually {
            host.layoutSubtreeIfNeeded()
            return (scroll(host)?.contentSize.height ?? normal) < normal - 50
        }
        let collapsedHeight = scroll(host)!.documentView!.bounds.height
        func settingsVisible() -> Bool {
            host.layoutSubtreeIfNeeded()
            guard let viewport = scroll(host), let doc = viewport.documentView else { return false }
            let visible = viewport.documentVisibleRect
            let gap = doc.isFlipped ? doc.bounds.maxY - visible.maxY : visible.minY - doc.bounds.minY
            return doc.bounds.height > visible.height + 60 && gap < 12
        }
        model.setDeveloperOptionsEnabled(true)
        try await eventually { settingsVisible() }
        model.toolsExpanded = false
        try await eventually {
            host.layoutSubtreeIfNeeded()
            guard let doc = scroll(host)?.documentView else { return false }
            return abs(doc.bounds.height - collapsedHeight) < 1
        }
        // Reverse an in-flight disclosure, then navigate directly to a tool.
        model.toolsExpanded = true
        try await Task.sleep(nanoseconds: 60_000_000)
        model.toolsExpanded = false
        try await Task.sleep(nanoseconds: 60_000_000)
        model.sidebarPage = "quality"
        try await Task.sleep(nanoseconds: 350_000_000)
        try require(model.toolsExpanded && settingsVisible(), "Tools must reopen with Settings visible after rapid toggles")
        print("MAC_SIDEBAR_SCROLL_OK")
    }
    static func failure(_ message: String) -> NSError { NSError(domain: "locale-probe", code: 1, userInfo: [NSLocalizedDescriptionKey: message]) }
    static func require(_ value: Bool, _ message: String) throws { if !value { throw failure(message) } }
    @MainActor static func eventually(_ condition: () -> Bool) async throws {
        for _ in 0..<200 { if condition() { return }; try await Task.sleep(nanoseconds: 25_000_000) }
        throw failure("Timed out waiting for language UI state")
    }
}
