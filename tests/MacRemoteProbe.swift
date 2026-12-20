import Foundation
import AppKit

@main struct MacRemoteProbe {
    @MainActor static func main() async {
        var status = ["supported":true, "tools":true, "canControl":false, "panelSupported":false]
        require(PhoneDisplayState(status)?.allows("lock") == false, "view-only must hide controls")
        status["canControl"] = true
        let basic = PhoneDisplayState(status)!
        require(basic.allows("lock") && !basic.allows("panel") && !basic.allows("keep-bright") && !basic.allows("shake"), "filter unsupported phone tools")
        status["panelSupported"] = true
        status["shakeSupported"] = true
        let full = PhoneDisplayState(status)!
        require(full.allows("panel") && full.allows("keep-bright") && full.allows("shake"), "show negotiated phone tools")
        let application = NSApplication.shared
        application.setActivationPolicy(.prohibited)
        let model = Model(), process = Process()
        process.executableURL = URL(fileURLWithPath: CommandLine.arguments[1])
        process.arguments = Array(CommandLine.arguments.dropFirst(2))
        process.standardInput = model.input; process.standardOutput = model.output; process.standardError = model.errors
        model.output.fileHandleForReading.readabilityHandler = { handle in
            let bytes = handle.availableData
            Task { @MainActor in model.consume(bytes) }
        }
        do {
            try process.run(); model.process = process
            let a = Device(id: "A", name: "Android A", platform: "android")
            let b = Device(id: "B", name: "Desktop B", platform: "win32")
            let c = Device(id: "C", name: "Android C", platform: "android")
            let d = Device(id: "D", name: "Desktop D", platform: "darwin")
            func wait(_ message: String, _ ready: () -> Bool) async throws {
                for _ in 0..<400 { if ready() { return }; try await Task.sleep(nanoseconds: 10_000_000) }
                require(false, message)
            }
            // The application polls the service state; windows learn from it which device is controlled.
            let poll = Task { @MainActor in while !Task.isCancelled { await model.refresh(); try? await Task.sleep(nanoseconds: 100_000_000) } }
            defer { poll.cancel() }
            model.openRemote(a)
            try await wait("first control request was not started") { model.remoteModel(id: "A")?.preparingControl == true }
            model.openRemote(b); model.openRemote(c)
            try await wait("every selected device must get its own window") { ["A", "B", "C"].allSatisfy { model.remoteModel(id: $0)?.remoteWindow != nil } }
            let first = model.remoteModel(id: "A")!, third = model.remoteModel(id: "C")!
            require(first.remoteWindow !== third.remoteWindow, "devices must not share a window")
            require(first.remoteWindow?.title == "桌面控制 · Android A" && third.remoteWindow?.title == "桌面控制 · Android C", "each window must show its own device")
            try await wait("the first window must finish its delayed acquire") { first.controlling }
            try await wait("the first window must stream") { first.remoteNotice.contains("串流") }
            require(first.notice == first.remoteNotice, "stream status must belong to its own remote session")
            // The fixture writes red pixels into the surface this window offered.
            let shown = first.screen?.cgImage(forProposedRect: nil, context: nil, hints: nil)
            let bytes = shown?.dataProvider?.data.map { [UInt8]($0 as Data) } ?? []
            require(shown?.width == 2 && shown?.height == 2 && bytes.count >= 4 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 255, "shared surface pixels must reach the window without JPEG conversion")
            let window = third.remoteWindow
            model.openRemote(c)
            require(model.remoteModel(id: "C") === third && third.remoteWindow === window, "same target must reuse its window")
            // Selecting another window moves control there; the first keeps its picture.
            await third.beginRemoteControl()
            require(third.controlling, "the selected window must take control")
            try await wait("a window in the background must give up control but stay open") { !first.controlling && !first.autoControl && first.resumeRemote }
            require(third.controlling && model.remoteModel(id: "A") === first && first.remoteNotice.contains("串流"), "losing control must not close the other window or its stream")
            try await wait("the selected window must stream") { third.remoteNotice.contains("串流") }
            // The fixture ends the session on input: only that device's window closes.
            third.sendInput(["kind": "move", "x": 0.5, "y": 0.5])
            try await wait("an ended session must close its own window") { model.remoteModel(id: "C") == nil }
            require(model.remoteModel(id: "A") === first && model.remoteModel(id: "B") != nil, "an ended session must not close other devices")
            require(!first.controlConflict && !first.notice.contains("previous device disconnected"), "another device's error must not reach this window")
            model.openRemote(d)
            try await wait("a new device must open beside the others") { model.remoteModel(id: "D")?.remoteWindow != nil }
            let fourth = model.remoteModel(id: "D")!
            await fourth.beginRemoteControl()
            require(fourth.controlling, "a new window must be able to take control")
            fourth.perform("paste", ["id": "D"], remoteSession: true)
            try await Task.sleep(nanoseconds: 40_000_000)
            fourth.release(); await fourth.controlReleaseTask?.value
            try await Task.sleep(nanoseconds: 250_000_000)
            require(!fourth.notice.contains("previous device disconnected"), "late paste errors must not revive control notices after returning to view mode")
            fourth.autoControl = true; await fourth.beginRemoteControl()
            require(fourth.controlling, "view mode must still allow a new control session")
            fourth.perform("paste", ["id": "D"], remoteSession: true)
            try await Task.sleep(nanoseconds: 40_000_000)
            model.closeRemote()
            require(fourth.notice.isEmpty && fourth.remoteNotice.isEmpty, "closing must immediately dismiss the remote status")
            await model.remoteWindowsClosed()
            try await Task.sleep(nanoseconds: 250_000_000)
            require(fourth.notice.isEmpty && fourth.remoteNotice.isEmpty, "late stream, input, and paste replies must not revive a dismissed notice")
            require(["A", "B", "D"].allSatisfy { model.remoteModel(id: $0) == nil } && first.remoteID == nil && first.remoteWindow == nil, "closing must clear every target")
            try model.input.fileHandleForWriting.close()
            for _ in 0..<100 { if !process.isRunning { break }; try await Task.sleep(nanoseconds: 10_000_000) }
            if process.isRunning { process.terminate() }
            model.output.fileHandleForReading.readabilityHandler = nil
            print("MAC_REMOTE_PROBE_OK")
            exit(0)
        } catch { fputs(error.localizedDescription + "\n", stderr); if process.isRunning { process.terminate() }; exit(1) }
    }
    static func require(_ condition: Bool, _ message: String) {
        if !condition { fputs(message + "\n", stderr); exit(1) }
    }
}
