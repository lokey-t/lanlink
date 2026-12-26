import AppKit
import Combine

@main enum MacViewportProbe {
    // Echo request IDs over the usual pipes without launching the service.
    // A completed stream-next must not retain its owner until the 130 s timeout.
    @MainActor static func exerciseRequests() async throws -> Model {
        let model = Model(), echo = Process()
        echo.executableURL = URL(fileURLWithPath: "/bin/cat")
        echo.standardInput = model.input
        echo.standardOutput = model.output
        model.output.fileHandleForReading.readabilityHandler = { [weak model] handle in
            let bytes = handle.availableData
            if !bytes.isEmpty { Task { @MainActor in model?.consume(bytes) } }
        }
        try echo.run()
        model.process = echo
        defer {
            model.output.fileHandleForReading.readabilityHandler = nil
            try? model.input.fileHandleForWriting.close()
            if echo.isRunning { echo.terminate() }
        }
        for _ in 0..<512 { _ = try await model.call("stream-next", ["id":"probe"]) }
        precondition(model.pending.isEmpty)
        return model
    }

    @MainActor static func main() async throws {
        weak var completed: Model?
        do {
            let echo = try await exerciseRequests()
            completed = echo
        }
        for _ in 0..<50 where completed != nil { try await Task.sleep(nanoseconds: 5_000_000) }
        precondition(completed == nil, "completed RPC timers retained the model")
        let model = Model()
        var frame: [String: Any] = ["codec":"h264", "fps":60, "bitrate":12_000_000.0]
        model.updateStreamStatus(frame, streaming: true)
        precondition(model.remoteCodec == "H.264" && model.remoteBitrate == 12_000_000)
        var publishes = 0
        let observer = model.objectWillChange.sink { publishes += 1 }
        for _ in 0..<1000 { model.updateStreamStatus(frame, streaming: true) }
        precondition(publishes == 0)
        frame["audioStatus"] = "permission-required"
        model.updateStreamStatus(frame, streaming: true)
        let changed = publishes
        for _ in 0..<1000 { model.updateStreamStatus(frame, streaming: true) }
        precondition(changed > 0 && publishes == changed && model.remoteNotice.contains("授权"))
        observer.cancel()
        model.remotePrepared = true
        model.controlling = true
        model.autoControl = true
        precondition(model.handleStreamFailure("VIDEO_STALLED: probe"))
        precondition(model.remotePrepared && model.controlling && model.autoControl)
        precondition(!model.handleStreamFailure("CONSENT_DENIED: probe"))
        precondition(!model.remotePrepared && !model.controlling && !model.autoControl && model.controlConflict)
        model.remotePlatform = "win32"
        precondition(model.remotePC && !model.remotePhone && model.remoteFooterHeight == 0)
        let surface = InputSurface(frame: .zero)
        surface.model = model
        precondition(surface.coordinates(at: .zero) == nil)
        let limit = CGSize(width: 1440, height: 900)
        for image in [CGSize(width: 1920, height: 1080), CGSize(width: 1200, height: 1920),
                      CGSize(width: 3440, height: 1440)] {
            surface.picture = NSImage(size: image)
            let ratio = image.width / image.height
            for proposed in [CGSize(width: 640, height: 520), .zero, limit] {
                let size = PCViewport.size(ratio: ratio, proposed: proposed, limit: limit)
                surface.setFrameSize(size)
                let rect = surface.pictureRect
                precondition(size.width <= limit.width + 0.01 && size.height <= limit.height + 0.01)
                precondition(abs(rect.width / rect.height - ratio) < 0.0001)
                precondition(rect == surface.bounds.insetBy(dx: 10, dy: 10))
                for x: CGFloat in [0, 0.5, 1] {
                    for y: CGFloat in [0, 0.5, 1] {
                        let point = CGPoint(x: 7 + (size.width - 14) * x, y: 7 + (size.height - 14) * y)
                        let move = surface.coordinates(at: point)!
                        precondition(abs((move["x"] as! CGFloat) - x) < 0.0001)
                        precondition(abs((move["y"] as! CGFloat) - y) < 0.0001)
                    }
                }
            }
        }
        model.remotePlatform = "android"
        precondition(model.remotePhone && !model.remotePC && model.remoteFooterHeight == 48)
        surface.setFrameSize(CGSize(width: 400, height: 400))
        precondition(surface.coordinates(at: CGPoint(x: 200, y: 1)) == nil)
        print("MAC_VIEWPORT_OK")
    }
}
