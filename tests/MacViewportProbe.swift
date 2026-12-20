import AppKit

@main enum MacViewportProbe {
    @MainActor static func main() {
        let model = Model()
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
