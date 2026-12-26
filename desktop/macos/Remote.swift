import SwiftUI
import AppKit
import VideoToolbox
import CoreImage
import Metal
import QuartzCore

// Use the same rectangle for drawing and input, including during live resize.
enum PCViewport {
    static let inset: CGFloat = 10

    static func size(ratio: CGFloat, proposed: CGSize, limit: CGSize) -> CGSize {
        let padding = 2 * inset
        let minimum = max(158 - padding, (260 - padding) / ratio)
        let maximum = min(limit.height - padding, (limit.width - padding) / ratio)
        let preferred = min(proposed.height - padding, (proposed.width - padding) / ratio)
        let height = min(maximum, max(minimum, preferred))
        return CGSize(width: height * ratio + padding, height: height + padding)
    }

    static func picture(in bounds: CGRect) -> CGRect {
        guard bounds.width > 2 * inset, bounds.height > 2 * inset else { return .zero }
        return bounds.insetBy(dx: inset, dy: inset)
    }
}

struct PhoneDisplayState: Equatable {
    let tools: Bool
    let panelSupported: Bool
    let shakeSupported: Bool
    func allows(_ operation: String) -> Bool {
        guard tools else { return false }
        switch operation {
        case "panel", "keep-bright": return panelSupported
        case "shake": return shakeSupported
        case "lock", "volume-up", "volume-down": return true
        default: return false
        }
    }
    let keepBright: Bool
    let interactive: Bool
    let locked: Bool
    init?(_ info: [String: Any]) {
        guard info["supported"] as? Bool == true else { return nil }
        tools = info["canControl"] as? Bool == true && info["tools"] as? Bool == true
        panelSupported = info["panelSupported"] as? Bool == true
        shakeSupported = info["shakeSupported"] as? Bool == true
        keepBright = info["keepBright"] as? Bool ?? false
        interactive = info["interactive"] as? Bool ?? false
        locked = info["locked"] as? Bool ?? false
    }
}

/// Shared pixel buffer for decoded frames. The service writes BGRA pixels into
/// this private file mapping, so pictures skip JPEG and Base64 conversion.
final class RemoteVideoSurface {
    static let capacity = 4096 * 2048 * 4
    let path: String
    private let memory: UnsafeMutableRawPointer
    init?() {
        let name = "LanLinkVideo-" + UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() + ".surface"
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(name).path
        let descriptor = open(file, O_RDWR | O_CREAT | O_EXCL, 0o600)
        guard descriptor >= 0 else { return nil }
        defer { close(descriptor) }
        guard ftruncate(descriptor, off_t(Self.capacity)) == 0,
              let address = mmap(nil, Self.capacity, PROT_READ, MAP_SHARED, descriptor, 0), address != MAP_FAILED
        else { unlink(file); return nil }
        path = file; memory = address
    }
    // Only one stream-next is outstanding. Copy the compressed access unit
    // before yielding to the decoder so the next RPC cannot reuse this mapping.
    func compressed(_ count: Int) throws -> Data {
        guard count > 0 && count <= 4 * 1024 * 1024 else { throw MacVideoError.invalid }
        return Data(bytes: memory, count: count)
    }
    /// Copies the current frame, so the next write cannot tear the displayed picture.
    func image(width: Int, height: Int) -> NSImage? {
        guard width > 0, height > 0, width <= 4096, height <= 4096, width * height * 4 <= Self.capacity else { return nil }
        let pixels = Data(bytes: memory, count: width * height * 4)
        let layout = CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue)
        guard let provider = CGDataProvider(data: pixels as CFData),
              let picture = CGImage(width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
                                    space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(), bitmapInfo: layout,
                                    provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
        else { return nil }
        return NSImage(cgImage: picture, size: NSSize(width: width, height: height))
    }
    deinit { munmap(memory, Self.capacity); unlink(path) }
}

// The video window stays stationary. Only the clipped contents of its child panel move.
@MainActor
private final class RemotePanelWindow: NSPanel {
    // Child panels travel with the picture, even across a screen boundary.
    override func constrainFrameRect(_ frameRect: NSRect, to screen: NSScreen?) -> NSRect { frameRect }

    convenience init(_ rect: NSRect) {
        self.init(contentRect:rect, styleMask:[.borderless,.nonactivatingPanel], backing:.buffered, defer:false)
        isOpaque = false
        backgroundColor = .clear
        hasShadow = false
        isReleasedWhenClosed = false
        hidesOnDeactivate = true
    }
}

@MainActor
final class RemoteDock {
    private enum Edge { case left, right, top, bottom }
    private let token = UUID().uuidString
    private weak var model: Model?
    private var timer: Timer?
    private var marker: NSPanel?
    private var edge: Edge?
    private var dragStart: NSPoint?
    private var zone = NSRect.zero, trigger = NSRect.zero
    private var point = NSPoint.zero
    private var armAt = 0.0, usedAt = 0.0, renewAt = 0.0
    private var armed = false, folded = false, near = false
    private var now: Double { ProcessInfo.processInfo.systemUptime }
    private var side: CGFloat { model?.remoteSidebarCollapsed == false ? 64 : 0 }
    private var bottom: CGFloat { model?.remoteFooterHeight ?? 0 }

    func begin(_ model: Model) {
        guard let window = model.remoteWindow else { return }
        self.model = model
        dragStart = window.frame.origin
        reserve()
        if timer == nil {
            let clock = Timer(timeInterval:0.09,repeats:true) { [weak self] _ in
                Task { @MainActor in self?.tick() }
            }
            timer = clock
            RunLoop.main.add(clock,forMode:.common)
        }
    }
    private func reserve() {
        guard let model else { return }
        renewAt = now + 2
        var args: [String:Any] = ["id":token]
        if dragStart != nil { args["dragging"] = true }
        else if edge != nil, let main = NSScreen.screens.first {
            args["rect"] = ["left":trigger.minX,"right":trigger.maxX,
                            "top":main.frame.maxY-trigger.maxY,"bottom":main.frame.maxY-trigger.minY]
        }
        Task { _ = try? await model.call("remote-dock",args) }
    }
    func stop() {
        timer?.invalidate()
        timer = nil
        marker?.orderOut(nil)
        marker = nil
        edge = nil
        dragStart = nil
        reserve()
        model = nil
    }
    func used() { usedAt = max(armAt,now) }
    private func finish(_ window: NSWindow) {
        let moved = dragStart != window.frame.origin
        dragStart = nil
        guard moved, let area = window.screen?.visibleFrame else {
            if edge == nil { stop() } else { used(); reserve() }
            return
        }
        let f = window.frame
        let gaps: [(Edge,CGFloat)] = [(.left,f.minX-area.minX),(.right,area.maxX-f.maxX-side),
                                      (.top,area.maxY-f.maxY-38),(.bottom,f.minY-area.minY-bottom)]
        guard let closest = gaps.min(by:{$0.1 < $1.1}), closest.1 <= 14 else { stop(); return }
        marker?.orderOut(nil)
        edge = closest.0
        armed = false
        armAt = now + 2
        used()
        align()
    }
    func align() {
        guard dragStart == nil, let edge, let window = model?.remoteWindow,
              let area = (window.screen ?? NSScreen.main)?.visibleFrame else { return }
        var frame = window.frame
        switch edge {
        case .left: frame.origin.x = area.minX
        case .right: frame.origin.x = area.maxX-frame.width-side
        case .top: frame.origin.y = area.maxY-frame.height-38
        case .bottom: frame.origin.y = area.minY+bottom
        }
        frame.origin.x = max(area.minX,min(frame.minX,area.maxX-frame.width-side))
        frame.origin.y = max(area.minY+bottom,min(frame.minY,area.maxY-frame.height-38))
        if window.frame.origin != frame.origin { window.setFrameOrigin(frame.origin) }
        if edge == .left || edge == .right {
            zone = NSRect(x:edge == .left ? area.minX : area.maxX-14,y:frame.minY,width:14,height:frame.height)
        } else {
            zone = NSRect(x:frame.minX,y:edge == .bottom ? area.minY : area.maxY-14,width:frame.width,height:14)
        }
        trigger = zone
        // The Dock or menu bar can sit between the usable edge and the physical edge.
        if let bounds = (window.screen ?? NSScreen.main)?.frame {
            switch edge {
            case .left: trigger.origin.x = bounds.minX; trigger.size.width = zone.maxX-bounds.minX
            case .right: trigger.size.width = bounds.maxX-zone.minX
            case .bottom: trigger.origin.y = bounds.minY; trigger.size.height = zone.maxY-bounds.minY
            case .top: trigger.size.height = bounds.maxY-zone.minY
            }
        }
        reserve()
        if folded { indicator(sweep:false) }
    }
    private func indicator(sweep: Bool) {
        guard let edge else { return }
        marker?.orderOut(nil)
        var rect = zone
        let vertical = edge == .left || edge == .right
        if vertical {
            rect.size.width = 4
            if edge == .right { rect.origin.x = zone.maxX-4 }
            if !sweep { rect.origin.y = zone.midY-32; rect.size.height = 64 }
        } else {
            rect.size.height = 4
            if edge == .top { rect.origin.y = zone.maxY-4 }
            if !sweep { rect.origin.x = zone.midX-32; rect.size.width = 64 }
        }
        let bar = RemotePanelWindow(rect)
        bar.hidesOnDeactivate = false
        bar.level = .floating
        bar.ignoresMouseEvents = true
        let view = NSView(frame:NSRect(origin:.zero,size:rect.size))
        let layer = CAGradientLayer()
        let blue = NSColor(Palette.accent).cgColor
        layer.cornerRadius = 2
        layer.backgroundColor = blue
        view.wantsLayer = true
        view.layer = layer
        bar.contentView = view
        marker = bar
        bar.orderFrontRegardless()
        if sweep {
            layer.colors = [blue,NSColor.white.cgColor,blue]
            layer.startPoint = .zero
            layer.endPoint = vertical ? CGPoint(x:0,y:1) : CGPoint(x:1,y:0)
            let motion = CABasicAnimation(keyPath:"locations")
            motion.fromValue = [-0.6,-0.3,0.0]
            motion.toValue = [1.0,1.3,1.6]
            motion.duration = 0.85
            motion.repeatCount = 2
            layer.add(motion,forKey:"sweep")
            DispatchQueue.main.asyncAfter(deadline:.now()+1.7) { [weak bar] in bar?.orderOut(nil) }
        }
    }
    func reveal() {
        guard folded, let window = model?.remoteWindow else { return }
        folded = false
        used()
        marker?.orderOut(nil)
        window.alphaValue = 0
        window.orderFrontRegardless()
        NSAnimationContext.runAnimationGroup { context in
            context.duration = 0.16
            window.animator().alphaValue = 1
        }
    }
    private func tick() {
        guard let window = model?.remoteWindow else { stop(); return }
        if window.isMiniaturized { stop(); return }
        if now >= renewAt { reserve() }
        if dragStart != nil {
            if NSEvent.pressedMouseButtons == 0 { finish(window) }
            return
        }
        guard edge != nil, !window.isMiniaturized, !NSApp.isHidden else { return }
        let cursor = NSEvent.mouseLocation
        let inside = trigger.contains(cursor)
        defer { near = inside; point = cursor }
        if folded {
            if inside && !near { reveal() }
            return
        }
        if !armed && now >= armAt { armed = true; indicator(sweep:true) }
        if window.inLiveResize || window.attachedSheet != nil || NSEvent.pressedMouseButtons != 0 ||
            (cursor != point && (window.frame.contains(cursor) || window.childWindows?.contains(where:{$0.frame.contains(cursor)}) == true)) { used() }
        if armed && now-usedAt >= 8 {
            folded = true
            NSAnimationContext.runAnimationGroup { context in
                context.duration = NSWorkspace.shared.accessibilityDisplayShouldReduceMotion ? 0 : 0.18
                window.animator().alphaValue = 0
            } completionHandler: { [weak self,weak window] in
                Task { @MainActor in
                    guard let self, self.folded else { return }
                    window?.orderOut(nil)
                    self.indicator(sweep:false)
                }
            }
        }
    }
}

@MainActor
private final class RemoteSideBar {
    private var panel: RemotePanelWindow?
    func update(on owner: NSWindow?, content: AnyView) {
        guard let owner else { dismiss(); return }
        let bar = panel ?? RemotePanelWindow(NSRect(x:0,y:0,width:64,height:278))
        if let host = bar.contentView as? NSHostingView<AnyView> {
            host.rootView = content
        } else {
            let host = NSHostingView(rootView:content)
            host.sizingOptions = []
            bar.contentView = host
        }
        if panel == nil {
            panel = bar
            owner.addChildWindow(bar, ordered:.above)
            align()
            bar.alphaValue = 0
            bar.orderFront(nil)
            NSAnimationContext.runAnimationGroup { context in
                context.duration = NSWorkspace.shared.accessibilityDisplayShouldReduceMotion ? 0 : 0.16
                bar.animator().alphaValue = 1
            }
        }
        align()
    }
    func align() {
        guard let panel, let frame = panel.parent?.frame else { return }
        let rect = NSRect(x:frame.maxX,y:frame.minY,width:64,height:min(frame.height,278))
        if panel.frame != rect { panel.setFrame(rect, display:true) }
    }
    func dismiss() {
        guard let panel else { return }
        panel.parent?.removeChildWindow(panel)
        panel.orderOut(nil)
        panel.contentView = nil
        self.panel = nil
    }
}

@MainActor
private final class RemoteEdgeBar {
    private var deadline: TimeInterval = 0
    private var lastPoint = NSPoint.zero
    private func touch() {
        deadline = ProcessInfo.processInfo.systemUptime + 5
        lastPoint = NSEvent.mouseLocation
    }
    private var panel: NSPanel?
    private var timer: Timer?
    private var shown = false
    private var revision = 0

    func show(on owner: NSWindow?, above: Bool, footer: CGFloat, content: @autoclosure () -> AnyView) {
        guard let owner, owner.isVisible, let area = owner.screen?.visibleFrame else { return }
        touch()
        if let panel {
            if !shown { slide(panel, above: above, open: true) }
            return
        }
        let height: CGFloat = above ? 38 : 48
        var frame = owner.frame
        let limit = area.height - 38 - footer
        if frame.height > limit {
            let padding = footer == 0 ? 2 * PCViewport.inset : 0
            frame.size.width = max(260, (frame.width - padding) * (limit - padding) / (frame.height - padding) + padding)
            frame.size.height = limit
        }
        frame.origin.y = max(area.minY + footer,
                             min(area.maxY - 38 - frame.height, frame.minY))
        if frame != owner.frame { owner.setFrame(frame, display: true) }
        let rect = NSRect(x:frame.minX, y:above ? frame.maxY : frame.minY-height, width:frame.width, height:height)
        let bar = RemotePanelWindow(rect)
        let crop = NSView(frame:NSRect(origin:.zero, size:rect.size))
        crop.wantsLayer = true
        crop.layer?.masksToBounds = true
        let host = NSHostingView(rootView:content().preferredColorScheme(.dark))
        host.sizingOptions = []
        host.autoresizingMask = [.width]
        host.frame = crop.bounds.offsetBy(dx:0,dy:above ? -height : height)
        crop.addSubview(host)
        bar.contentView = crop
        panel = bar
        owner.addChildWindow(bar, ordered:.above)
        bar.orderFront(nil)
        crop.layoutSubtreeIfNeeded()
        slide(bar, above:above, open:true)
        timer = Timer.scheduledTimer(withTimeInterval:0.08, repeats:true) { [weak self] _ in
            Task { @MainActor in self?.checkPointer(above:above) }
        }
    }

    private func checkPointer(above: Bool) {
        guard let panel, let owner = panel.parent, owner.isVisible, !owner.isMiniaturized,
              NSApp.isActive else { dismiss(); return }
        guard shown else { return }
        let frame = owner.frame
        let rect = NSRect(x:frame.minX,y:above ? frame.maxY : frame.minY-panel.frame.height,
                          width:frame.width,height:panel.frame.height)
        if panel.frame != rect && NSEvent.pressedMouseButtons == 0 { panel.setFrame(rect, display:true) }
        let point = NSEvent.mouseLocation
        if panel.frame.contains(point) && (point != lastPoint || NSEvent.pressedMouseButtons != 0) { touch() }
        lastPoint = point
        if ProcessInfo.processInfo.systemUptime >= deadline { slide(panel, above:above, open:false) }
    }

    private func slide(_ bar: NSPanel, above: Bool, open: Bool) {
        guard let host = bar.contentView?.subviews.first else { return }
        shown = open
        revision += 1
        let token = revision
        NSAnimationContext.runAnimationGroup { context in
            context.duration = NSWorkspace.shared.accessibilityDisplayShouldReduceMotion ? 0 : 0.185
            context.timingFunction = CAMediaTimingFunction(name:.easeInEaseOut)
            host.animator().setFrameOrigin(NSPoint(x:0,y:open ? 0 : (above ? -bar.frame.height : bar.frame.height)))
        } completionHandler: { [weak self] in
            Task { @MainActor in
                if !open, self?.revision == token { self?.dismiss() }
            }
        }
    }

    func dismiss() {
        revision += 1
        timer?.invalidate()
        timer = nil
        guard let panel else { return }
        panel.parent?.removeChildWindow(panel)
        panel.orderOut(nil)
        panel.contentView = nil
        self.panel = nil
        shown = false
    }
}

@MainActor
struct RemoteView: View {
    @ObservedObject var model:Model;@State var text="";@State var textPopover=false; @State var sendingText=false; @State var textError=""
    @State private var phoneDisplay: PhoneDisplayState?
    @State private var displayBusy = false
    @State private var displayRevision = 0
    @State private var displayError = ""

    private func wakePhone() {
        guard let id = model.remoteID, !displayBusy else { return }
        displayBusy = true
        displayRevision += 1
        displayError = ""
        Task {
            defer { displayBusy = false }
            do {
                if !model.controlling, !model.controlConflict {
                    model.resumeRemote = false
                    model.autoControl = true
                    if model.preparingControl { await model.remoteControlTask?.value }
                    else { await model.beginRemoteControl() }
                }
                guard model.remoteID == id else { return }
                let info = try await model.call("remote-display", ["id": id, "operation": "wake"])
                if model.remoteID == id {
                    phoneDisplay = PhoneDisplayState(info)
                    if phoneDisplay?.interactive == false {
                        try await Task.sleep(nanoseconds: 2_000_000_000)
                        guard model.remoteID == id else { return }
                        let current = try await model.call("remote-display", ["id": id, "operation": "status"])
                        if model.remoteID == id { phoneDisplay = PhoneDisplayState(current) }
                    }
                }
            } catch {
                if model.remoteID == id { displayError = Model.readableMessage(error.localizedDescription) }
            }
        }
    }

    private func pollPhoneDisplay() async {
        guard model.remotePhone, let id = model.remoteID else { return }
        while !Task.isCancelled && model.remoteID == id {
            if !displayBusy {
                let revision = displayRevision
                let info = try? await model.call("remote-display", ["id": id, "operation": "status"])
                if !Task.isCancelled && model.remoteID == id && revision == displayRevision {
                    phoneDisplay = info.flatMap(PhoneDisplayState.init)
                    if phoneDisplay?.interactive == true { displayError = "" }
                }
            }
            try? await Task.sleep(nanoseconds: 750_000_000)
        }
    }

    private var lockIcon: some View {
        Path { path in
            path.move(to: CGPoint(x: 7, y: 10))
            path.addLine(to: CGPoint(x: 7, y: 7))
            path.addCurve(to: CGPoint(x: 17, y: 7), control1: CGPoint(x: 7, y: 1), control2: CGPoint(x: 17, y: 1))
            path.addLine(to: CGPoint(x: 17, y: 10))
            path.addRoundedRect(in: CGRect(x: 4, y: 10, width: 16, height: 12), cornerSize: CGSize(width: 2, height: 2))
            path.move(to: CGPoint(x: 12, y: 15))
            path.addLine(to: CGPoint(x: 12, y: 17))
        }.stroke(style: StrokeStyle(lineWidth: 1.55, lineCap: .round, lineJoin: .round))
            .frame(width: 24, height: 24).accessibilityHidden(true)
    }
    func start(){model.autoControl=true;model.freshControl=true;model.fallbackAccepted=false;model.controlConflict=false;Task{await model.beginRemoteControl()}}
    func paste(){if let id=model.remoteID{model.perform("paste",["id":id], remoteSession: true)}}
    func sendText() {
        guard let id = model.remoteID, !sendingText else { return }; sendingText = true; textError = ""
        Task { defer { sendingText = false }; do { _ = try await model.call("text", ["id": id, "text": text]); text = ""; textPopover = false }
            catch { textError = Model.readableMessage(error.localizedDescription) } }
    }
    var metrics:some View{VStack(alignment:.trailing,spacing:4){Text(L(model.controlling ? "正在控制":"仅查看"));Text(model.remoteCodec);Text(String(format:"%.0f fps",model.remoteFPS));Text(model.remoteBitrate>0 ? String(format:"%.1f Mbps",model.remoteBitrate/1_000_000):"-- Mbps")}.font(.system(size:10)).foregroundStyle(.gray).lineLimit(1).truncationMode(.tail).frame(width:58,alignment:.trailing).clipped().help(Model.displayMessage(model.remoteNotice))}
    @State private var upperBar = RemoteEdgeBar()
    @State private var lowerBar = RemoteEdgeBar()
    @State private var sideBar = RemoteSideBar()
    @State private var toolError = ""
    private var availableTools: [PhoneToolbarItem] {
        guard model.controlling, let display = phoneDisplay else { return [] }
        return PhoneToolbarItem.allCases.filter { display.allows($0.rawValue) }
    }
    private func updateTools() {
        guard !model.remotePC else { return }
        if model.remotePhone && availableTools.isEmpty {
            sideBar.dismiss()
            if !model.remoteSidebarCollapsed { model.remoteSidebarCollapsed = true }
            return
        }
        if model.remoteSidebarCollapsed { sideBar.dismiss(); return }
        sideBar.update(on:model.remoteWindow, content:AnyView(rightBar.preferredColorScheme(.dark)))
    }
    private func tool(_ operation: String) {
        guard let id = model.remoteID, model.controlling, phoneDisplay?.allows(operation) == true else { return }
        Task {
            do {
                var args: [String:Any] = ["id":id, "operation":operation]
                if operation == "keep-bright" { args["enabled"] = phoneDisplay?.keepBright != true }
                let result = try await model.call("remote-display", args)
                if operation == "keep-bright", model.remoteID == id {
                    phoneDisplay = PhoneDisplayState(result)
                }
            }
            catch { toolError = Model.readableMessage(error.localizedDescription) }
        }
    }
    private var titleBar: some View {
        HStack(spacing: 3) {
            WindowControl(title:"关闭",symbol:"xmark",color:.red) { model.closeRemote() }
            WindowControl(title:"最小化",symbol:"minus",color:.yellow) { model.remoteWindow?.miniaturize(nil) }
            WindowControl(title:"最大化 / 还原",symbol:"plus",color:.green) { model.remoteWindow?.zoom(nil) }
            Text(model.remoteWindow?.title ?? "").font(.caption).lineLimit(1).allowsHitTesting(false)
            Spacer(minLength: 0)
            Menu {
                Button(L("重新控制"), action:start)
                Button(L("停止键鼠控制"), action:model.release)
                Button(L("粘贴"), action:paste).disabled(!model.controlling)
                Button(L("输入文字")) { textPopover=true }.disabled(!model.controlling)
                if model.remotePhone {
                    Button(L("ADB 授权")) { if let id=model.remoteID { model.perform("adb-guide-open",["id":id], remoteSession:true) } }
                }
            } label: { Image(systemName:"ellipsis") }.menuStyle(.borderlessButton).fixedSize()
        }.padding(.horizontal,8).frame(height:38).background(WindowDragArea(beginDrag:{ model.remoteDock.begin(model) })).background(.black.opacity(0.84))
        .foregroundStyle(.white)
    }
    private var navigation: some View {
        RemoteNavigationBar(phoneDisplay:$phoneDisplay, model:model)
    }
    private var rightBar: some View {
        ScrollView(.vertical, showsIndicators:false) {
            VStack(spacing: 4) {
                if model.remotePhone {
                    ForEach(availableTools,id:\.rawValue){ item in
                        Button { tool(item.rawValue) } label: {
                            item.icon.stroke(Color.white, style:StrokeStyle(lineWidth:1.8,lineCap:.round,lineJoin:.round))
                                .frame(width:24,height:24).frame(width:44,height:40).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                        .background(item == .keepBright && phoneDisplay?.keepBright == true ? Palette.accent : Color.clear, in:RoundedRectangle(cornerRadius:10))
                        .help(L(item.title)).accessibilityLabel(L(item.title))
                    }
                } else {
                    RemoteTool(symbol:"play",title:L("开始控制"),action:start)
                    RemoteTool(symbol:"pause",title:L("停止键鼠控制"),action:model.release)
                    RemoteTool(symbol:"doc.on.clipboard",title:L("粘贴"),action:paste)
                    RemoteTool(symbol:"keyboard",title:L("输入文字")){ textPopover=true }
                    metrics
                }
            }.padding(.vertical,8).frame(width:60)
        }.frame(width:60).frame(maxHeight:model.remotePhone ? 276:278)
            .background(.black.opacity(0.84),in:RoundedRectangle(cornerRadius:14)).padding(.leading,4)
    }
    var body: some View {
        GeometryReader { geo in
            RemoteSurface(model:model).frame(maxWidth:.infinity,maxHeight:.infinity).background(.black).clipped()
                .overlay { if (model.screen == nil && model.autoControl) || model.controlConflict || !model.serviceError.isEmpty { VStack(spacing: 14) { if !model.controlConflict && model.serviceError.isEmpty { ProgressView() }; Text(L(model.controlConflict || !model.serviceError.isEmpty ? "控制连接已中断" : "正在连接设备画面")).font(.headline); Text(Model.displayMessage(model.serviceError.isEmpty ? model.remoteNotice : model.serviceError)).font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true); if model.controlConflict { Button(L("重新请求"), action: start) }; if !model.serviceError.isEmpty { Button(L("重启设备服务")) { Task { await model.restartService() } }.disabled(model.serviceRestarting) } }.padding(24).frame(maxWidth: 300).background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 14)) } }
                .overlay {
                    if let display = phoneDisplay, !display.interactive, !displayBusy {
                        VStack(spacing: 10) {
                            lockIcon
                            Text(L(display.locked ? "设备已锁屏" : "手机屏幕已关闭")).font(.headline)
                            Button(L("点击亮屏"), action: wakePhone)
                            Text(L("可在设置中开启控制期间禁止自动锁定"))
                                .font(.caption2).foregroundStyle(.secondary).multilineTextAlignment(.center)
                            if !displayError.isEmpty { Text(displayError).font(.caption).foregroundStyle(Palette.warning) }
                        }.padding(18).frame(maxWidth: 250).background(.black.opacity(0.92), in: RoundedRectangle(cornerRadius: 14))
                    }
                }
                .onContinuousHover { phase in
                    guard NSEvent.pressedMouseButtons == 0 else { return }
                    switch phase {
                    case .active(let p):
                        if p.y < 24 {
                            upperBar.show(on:model.remoteWindow, above:true, footer:model.remoteFooterHeight, content:AnyView(titleBar.clipShape(UnevenRoundedRectangle(topLeadingRadius:14,topTrailingRadius:14))))
                        } else if !model.remotePC && p.y > geo.size.height - 22 {
                            lowerBar.show(on:model.remoteWindow, above:false, footer:model.remoteFooterHeight, content:AnyView(navigation.clipShape(UnevenRoundedRectangle(bottomLeadingRadius:14,bottomTrailingRadius:14))))
                        }
                    case .ended: break
                    }
                }
        }.onDisappear { upperBar.dismiss(); lowerBar.dismiss(); sideBar.dismiss() }
        .onChange(of:model.remoteSidebarCollapsed) { _, collapsed in
            if !collapsed { model.fitRemote(width:model.remoteRatio,height:1) }
            model.remoteDock.align()
            model.remoteDock.used()
            updateTools()
        }
        .onChange(of:phoneDisplay) { _,_ in updateTools() }
        .onChange(of:model.controlling) { _,controlling in
            if !controlling { phoneDisplay = nil }
            updateTools()
        }
        .onChange(of:model.remoteFPS) { _,_ in if !model.remotePhone && !model.remotePC { updateTools() } }
        .onReceive(NotificationCenter.default.publisher(for:NSWindow.didMoveNotification)) { note in
            guard let window = note.object as? NSWindow, window === model.remoteWindow,
                  !model.remoteSidebarCollapsed, let area = window.screen?.visibleFrame else { return }
            if window.frame.maxX + 64 > area.maxX && NSEvent.pressedMouseButtons == 0 && window.frame.width + 64 <= area.width {
                window.setFrameOrigin(NSPoint(x:area.maxX - window.frame.width - 64,y:window.frame.minY))
            }
            sideBar.align()
        }
        .onReceive(NotificationCenter.default.publisher(for:NSWindow.didResizeNotification)) { note in
            if let window = note.object as? NSWindow, window === model.remoteWindow { sideBar.align() }
        }
        .frame(minWidth:260,minHeight:158).background(.black).clipShape(RoundedRectangle(cornerRadius:16)).preferredColorScheme(.dark)
        .popover(isPresented:$textPopover){
            VStack(alignment:.leading,spacing:12){
                Text(L("发送文字")).font(.headline)
                TextField(L("输入文本"),text:$text).disabled(sendingText)
                if !textError.isEmpty { Text(Model.displayMessage(textError)).foregroundStyle(Palette.danger) }
                Button(L(sendingText ? "正在发送…" : "发送"),action:sendText).disabled(sendingText || text.isEmpty)
            }.padding(18).frame(width:260)
        }
        .alert(toolError,isPresented:Binding(get:{ !toolError.isEmpty },set:{ if !$0 {toolError=""} })){Button(L("确定")){toolError=""}}
        .task(id: model.remoteID) { await pollPhoneDisplay() }
    }
}

private struct RemoteNavigationBar: View {
    @Binding var phoneDisplay: PhoneDisplayState?
    @ObservedObject var model: Model
    var body: some View {
        ZStack(alignment:.trailing) {
            HStack(spacing:4) {
                if model.remotePhone {
                    ForEach(["back","home","recents"],id:\.self){ action in
                        RemoteNavigationTool(symbol:["back":"chevron.left","home":"circle","recents":"square"][action]!,title:["back":"返回","home":"主页","recents":"最近任务"][action]!){
                            model.sendInput(["kind":"navigation","action":action])
                        }.disabled(!model.controlling)
                    }
                }
            }.frame(maxWidth:.infinity)
            Button { model.remoteSidebarCollapsed.toggle() } label: {
                Image(systemName:model.remoteSidebarCollapsed ? "chevron.left" : "chevron.right").frame(width:28,height:34)
            }.buttonStyle(.plain).disabled(model.remotePhone && (!model.controlling || phoneDisplay?.tools != true)).help(L(model.remoteSidebarCollapsed ? "展开侧栏":"收起侧栏"))
        }.frame(maxWidth:.infinity).frame(height:48).background(.black.opacity(0.84))
    }
}

private enum PhoneToolbarItem: String, CaseIterable {
    case lock, up="volume-up", down="volume-down", panel, shake, keepBright="keep-bright"
    var title: String {
        switch self {
        case .lock:return "锁屏"
        case .up:return "音量+"
        case .down:return "音量-"
        case .panel:return "关闭屏幕亮度（触屏恢复）"
        case .shake:return "摇一摇"
        case .keepBright:return "点击不降低屏幕亮度"
        }
    }
    private static let paths = Dictionary(uniqueKeysWithValues: allCases.map { item in
        (item.rawValue, AdbSvg(asset:"remote-"+item.rawValue+".svg").paths.first?.0 ?? Path())
    })
    var icon: Path { Self.paths[rawValue] ?? Path() }
}
struct RemoteNavigationTool: View {
    let symbol: String; let title: String; let action: () -> Void
    var body: some View { Button(action: action) { Image(systemName: symbol).font(.system(size: 26)).frame(width: 64, height: 46).contentShape(RoundedRectangle(cornerRadius: 10)) }.buttonStyle(.plain).foregroundStyle(.secondary).help(L(title)).accessibilityLabel(L(title)) }
}
struct RemoteTool: View {
    let symbol: String; let title: String; let action: () -> Void
    var body: some View { Button(action: action) { Image(systemName: symbol).font(.system(size: 17)).frame(width: 40, height: 38).contentShape(RoundedRectangle(cornerRadius: 10)) }.buttonStyle(.plain).foregroundStyle(Color(red: 0.36, green: 0.44, blue: 0.57)).help(L(title)).accessibilityLabel(L(title)) }
}

// The app owns both the VT decoder and GPU surfaces. Only compressed access
// units cross the private per-window mapping. No global IOSurface handles.
enum MacVideoError: Error { case invalid, unavailable, decode }

final class MacVideoDecoder {
    private let queue = DispatchQueue(label: "lanlink.video.decode", qos: .userInteractive)
    private var session: VTDecompressionSession?
    private var format: CMVideoFormatDescription?
    private var parameters = [Int: Data]()
    private var codec: CMVideoCodecType = 0
    private var output: CVPixelBuffer?
    private var sequence: Int64 = 0
    deinit { if let session { VTDecompressionSessionInvalidate(session) } }

    func decode(_ data: Data, hevc: Bool, key: Bool, width: Int, height: Int) async throws -> (CVPixelBuffer, Int) {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                do {
                    let start = DispatchTime.now().uptimeNanoseconds
                    let image = try self.decodeSync(data, hevc: hevc, key: key, width: width, height: height)
                    let us = Int((DispatchTime.now().uptimeNanoseconds - start) / 1000)
                    continuation.resume(returning: (image, max(1,us)))
                } catch { continuation.resume(throwing: error) }
            }
        }
    }

    // Parse both three- and four-byte Annex B start codes. Keep the parameter
    // sets separate and submit a single length-prefixed access unit to VT.
    static func split(_ data: Data, hevc: Bool) throws -> ([Int: Data], Data) {
        var sets = [Int: Data]()
        var payload = Data(capacity: data.count)
        try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress, raw.count <= 4 * 1024 * 1024 else {
                throw MacVideoError.invalid
            }
            var begin = -1, zeros = 0, units = 0
            func append(_ end: Int) throws {
                guard begin >= 0, end > begin else { return }
                units += 1
                guard units <= 4096, !hevc || end - begin >= 2 else { throw MacVideoError.invalid }
                let type = hevc ? Int((base[begin] >> 1) & 63) : Int(base[begin] & 31)
                let length = end - begin
                if hevc ? (32...34).contains(type) : (type == 7 || type == 8) {
                    guard length <= 65535 else { throw MacVideoError.invalid }
                    sets[type] = Data(bytes: base + begin, count: length)
                } else if type != (hevc ? 35 : 9) {
                    withUnsafeBytes(of: UInt32(length).bigEndian) { payload.append(contentsOf: $0) }
                    payload.append(base + begin, count: length)
                }
            }
            for i in 0..<raw.count {
                let byte = base[i]
                if byte == 0 { zeros += 1; continue }
                if byte == 1 && zeros >= 2 {
                    try append(i - zeros)
                    begin = i + 1
                }
                zeros = 0
            }
            try append(raw.count)
        }
        guard !payload.isEmpty else { throw MacVideoError.invalid }
        return (sets, payload)
    }

    private func configure(_ sets: [Int: Data], hevc: Bool, width: Int, height: Int) throws {
        let ids = hevc ? [32,33,34] : [7,8]
        let blobs = ids.compactMap { sets[$0] as NSData? }
        guard blobs.count == ids.count else { throw MacVideoError.invalid }
        let ptrs = blobs.map { $0.bytes.assumingMemoryBound(to: UInt8.self) }
        let lengths = blobs.map { $0.length }
        var desc: CMVideoFormatDescription?
        let rc = withExtendedLifetime(blobs) {
            if hevc {
                return CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator: nil, parameterSetCount: ids.count,
                    parameterSetPointers: ptrs, parameterSetSizes: lengths, nalUnitHeaderLength: 4,
                    extensions: nil, formatDescriptionOut: &desc)
            }
            return CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: nil, parameterSetCount: ids.count,
                parameterSetPointers: ptrs, parameterSetSizes: lengths, nalUnitHeaderLength: 4, formatDescriptionOut: &desc)
        }
        guard rc == noErr, let desc else { throw MacVideoError.invalid }
        let size = CMVideoFormatDescriptionGetDimensions(desc)
        guard size.width == width, size.height == height, width > 0, height > 0,
              width <= 4096, height <= 4096, width * height <= 4096 * 2048 else { throw MacVideoError.invalid }
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
        let attributes: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any]
        ]
        let spec = [kVTVideoDecoderSpecification_RequireHardwareAcceleratedVideoDecoder as String: true]
        var callback = VTDecompressionOutputCallbackRecord(decompressionOutputCallback: {
            context, _, status, _, image, _, _ in
            guard status == noErr, let image, let context else { return }
            Unmanaged<MacVideoDecoder>.fromOpaque(context).takeUnretainedValue().output = image
        }, decompressionOutputRefCon: Unmanaged.passUnretained(self).toOpaque())
        guard VTDecompressionSessionCreate(allocator: nil, formatDescription: desc,
                    decoderSpecification: spec as CFDictionary, imageBufferAttributes: attributes as CFDictionary,
                    outputCallback: &callback, decompressionSessionOut: &session) == noErr, let session
        else { throw MacVideoError.unavailable }
        VTSessionSetProperty(session, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        format = desc
        parameters = sets
        codec = hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264
    }

    func decodeSync(_ data: Data, hevc: Bool, key: Bool, width: Int, height: Int) throws -> CVPixelBuffer {
        let (sets, payload) = try Self.split(data, hevc: hevc)
        let changed = codec != (hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264)
        if changed || session == nil || (!sets.isEmpty && sets != parameters) {
            guard key else { throw MacVideoError.invalid }
            try configure(sets, hevc: hevc, width: width, height: height)
        }
        guard let session, let format else { throw MacVideoError.unavailable }
        var buffer: CMBlockBuffer?
        var size = payload.count
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: size,
                   blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: size,
                   flags: 0, blockBufferOut: &buffer) == noErr, let buffer else { throw MacVideoError.invalid }
        let copied = payload.withUnsafeBytes { bytes in
            CMBlockBufferReplaceDataBytes(with: bytes.baseAddress!, blockBuffer: buffer,
                                          offsetIntoDestination: 0, dataLength: size)
        }
        sequence += 1
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: sequence, timescale: 120),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard copied == noErr, CMSampleBufferCreateReady(allocator: nil, dataBuffer: buffer, formatDescription: format,
                sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1,
                sampleSizeArray: &size, sampleBufferOut: &sample) == noErr, let sample else { throw MacVideoError.invalid }
        // No temporal processing or asynchronous flag. VT finishes the callback
        // before returning, on this serial decode path independent of the UI.
        output = nil
        guard VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: [],
                frameRefcon: nil, infoFlagsOut: nil) == noErr, let image = output,
              CVPixelBufferGetWidth(image) == width, CVPixelBufferGetHeight(image) == height
        else { throw MacVideoError.decode }
        output = nil
        return image
    }
}

@MainActor final class MacVideoLayer {
    let layer = CAMetalLayer()
    private let context: CIContext
    private let queue: MTLCommandQueue
    private let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
    init?() {
        guard let device = MTLCreateSystemDefaultDevice(), let queue = device.makeCommandQueue() else { return nil }
        self.queue = queue
        context = CIContext(mtlDevice: device, options: [.cacheIntermediates: false])
        layer.device = device
        layer.isOpaque = true
        layer.framebufferOnly = false
        layer.pixelFormat = .bgra8Unorm
        layer.colorspace = colorSpace
        layer.maximumDrawableCount = 3
        layer.allowsNextDrawableTimeout = true
    }

    func resize(_ rect: CGRect) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        layer.frame = rect
        CATransaction.commit()
    }

    func encode(_ pixels: CVPixelBuffer, to texture: MTLTexture, on command: MTLCommandBuffer) {
        let source = CIImage(cvPixelBuffer: pixels)
        context.render(source, to: texture, commandBuffer: command, bounds: source.extent, colorSpace: colorSpace)
    }

    func present(_ pixels: CVPixelBuffer) throws {
        let size = CGSize(width: CVPixelBufferGetWidth(pixels), height: CVPixelBufferGetHeight(pixels))
        if layer.drawableSize != size { layer.drawableSize = size }
        guard let drawable = layer.nextDrawable(), let command = queue.makeCommandBuffer() else {
            throw MacVideoError.unavailable
        }
        encode(pixels, to: drawable.texture, on: command)
        command.present(drawable)
        command.commit()
    }
}

struct RemoteSurface: NSViewRepresentable {
    @ObservedObject var model: Model
    func makeNSView(context: Context) -> InputSurface { let view = InputSurface(); view.model = model; model.remoteSurface=view; return view }
    func updateNSView(_ view: InputSurface, context: Context) { view.picture = model.screen; view.needsDisplay = true }
}
@MainActor final class InputSurface: NSView {
    weak var model: Model?; var picture: NSImage?; var tracking: NSTrackingArea?
    private var video: MacVideoLayer?
    private var pointer: CALayer?
    private var predictedUntil = 0.0
    private var pointerPosition = CGPoint.zero
    private lazy var transparentCursor = NSCursor(image: NSImage(size: NSSize(width: 16, height: 16)), hotSpot: .zero)
    override func resetCursorRects() {
        super.resetCursorRects()
        if pointer != nil && model?.controlling == true { addCursorRect(pictureRect, cursor: transparentCursor) }
    }
    private func positionPointer() {
        guard let pointer else { return }
        let rect = pictureRect, hot = NSCursor.arrow.hotSpot
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        pointer.frame = CGRect(x: rect.minX + pointerPosition.x * rect.width - hot.x,
                               y: rect.minY + pointerPosition.y * rect.height - hot.y,
                               width: NSCursor.arrow.image.size.width, height: NSCursor.arrow.image.size.height)
        CATransaction.commit()
    }
    func updatePointer(_ frame: [String:Any]) {
        guard model?.controlling == true, let x = frame["cursorX"] as? Double,
              let y = frame["cursorY"] as? Double, (0...1).contains(x), (0...1).contains(y) else {
            if let pointer {
                pointer.removeFromSuperlayer()
                self.pointer = nil
                window?.invalidateCursorRects(for: self)
            }
            return
        }
        if pointer == nil {
            wantsLayer = true
            let arrow = CALayer()
            arrow.contents = NSCursor.arrow.image
            arrow.zPosition = 1
            layer?.addSublayer(arrow)
            pointer = arrow
            window?.invalidateCursorRects(for: self)
        }
        if ProcessInfo.processInfo.systemUptime >= predictedUntil {
            pointerPosition = CGPoint(x:x,y:y)
            positionPointer()
        }
    }
    override func layout() {
        super.layout()
        video?.resize(pictureRect)
        positionPointer()
    }
    func stopMetal() {
        video?.layer.removeFromSuperlayer()
        video = nil
    }
    func present(_ pixels: CVPixelBuffer) throws {
        if video == nil {
            wantsLayer = true
            guard let layer, let renderer = MacVideoLayer() else { throw MacVideoError.unavailable }
            video = renderer
            layer.addSublayer(renderer.layer)
        }
        video?.resize(pictureRect)
        try video?.present(pixels)
        model?.remotePresented()
    }
    var held = false; var latestMove: [String: Any]?; var moving = false
    override var acceptsFirstResponder: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    private var heldKeys = Set<String>()
    private var heldButtons = Set<Int>()
    private var pendingClick: Task<Void,Never>?
    func releaseHeld(){
        pendingClick?.cancel();pendingClick=nil;latestMove=nil;held=false
        for button in heldButtons { model?.sendInput(["kind":"button","button":button,"down":false]) }
        for code in heldKeys { model?.sendInput(["kind":"key","code":code,"down":false]) }
        heldKeys.removeAll();heldButtons.removeAll()
    }
    override var isFlipped: Bool { true }
    var pictureRect: NSRect {
        guard let image = picture, image.size.width > 0, image.size.height > 0 else { return .zero }
        if model?.remotePC == true { return PCViewport.picture(in: bounds) }
        let scale = min(bounds.width / image.size.width, bounds.height / image.size.height)
        let size = NSSize(width: image.size.width * scale, height: image.size.height * scale)
        return NSRect(x: (bounds.width - size.width) / 2, y: (bounds.height - size.height) / 2, width: size.width, height: size.height)
    }
    var countedPicture:NSImage?
    override func draw(_ dirtyRect: NSRect) { guard video == nil else { return }; picture?.draw(in: pictureRect, from: .zero, operation: .sourceOver, fraction: 1, respectFlipped: true, hints: nil);if picture !== countedPicture{countedPicture=picture;if picture != nil{model?.remotePresented()}} }
    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let tracking { removeTrackingArea(tracking) }
        let area = NSTrackingArea(rect: .zero, options: [.activeInKeyWindow, .mouseMoved, .mouseEnteredAndExited, .inVisibleRect], owner: self)
        addTrackingArea(area)
        tracking = area
    }
    override func mouseExited(with event: NSEvent) {
        // Fast mouse motion can skip the inset entirely.
        guard model?.remotePC == true, window?.isKeyWindow == true, !held,
              !pictureRect.contains(convert(event.locationInWindow, from: nil)) else { return }
        mouseMoved(with: event)
    }
    func coordinates(_ event: NSEvent) -> [String: Any]? {
        coordinates(at: convert(event.locationInWindow, from: nil))
    }
    func coordinates(at point: CGPoint) -> [String: Any]? {
        let rect = pictureRect
        guard rect.width > 0, rect.height > 0, held || model?.remotePC == true || rect.contains(point) else { return nil }
        return ["kind": "move", "x": max(0, min(1, (point.x - rect.minX) / rect.width)), "y": max(0, min(1, (point.y - rect.minY) / rect.height))]
    }
    override func mouseMoved(with event: NSEvent) {
        guard model?.controlling == true else { return }; latestMove = coordinates(event)
        if pointer != nil, let x = latestMove?["x"] as? CGFloat, let y = latestMove?["y"] as? CGFloat {
            predictedUntil = ProcessInfo.processInfo.systemUptime + 0.065
            pointerPosition = CGPoint(x:x,y:y)
            positionPointer()
        }
        if moving { return }; moving = true
        Task { while let move = latestMove, model?.controlling == true { latestMove = nil; model?.sendInput(move); await model?.inputTail?.value }; moving = false }
    }
    override func mouseDragged(with event: NSEvent) { mouseMoved(with: event) }
    override func rightMouseDragged(with event: NSEvent) { mouseMoved(with: event) }
    override func otherMouseDragged(with event: NSEvent) { mouseMoved(with: event) }
    func button(_ event: NSEvent, _ button: Int, _ down: Bool) {
        guard let model, let move=coordinates(event), model.controlling || (model.autoControl && model.remotePrepared) else { return }
        latestMove=nil;window?.makeFirstResponder(self);held=down
        let prior=pendingClick
        pendingClick=Task { @MainActor [weak self] in
            await prior?.value
            guard let self,!Task.isCancelled else {return}
            if !model.controlling && down {
                if model.preparingControl { await model.remoteControlTask?.value }
                else { await model.beginRemoteControl() }
            }
            guard !Task.isCancelled, model.controlling, self.window?.isKeyWindow==true else {return}
            if down { self.heldButtons.insert(button) } else if self.heldButtons.remove(button)==nil {return}
            model.sendInput(move);model.sendInput(["kind":"button","button":button,"down":down])
        }
    }
    override func mouseDown(with event: NSEvent) { button(event, 0, true) }
    override func mouseUp(with event: NSEvent) { button(event, 0, false) }
    override func rightMouseDown(with event: NSEvent) { button(event, 2, true) }
    override func rightMouseUp(with event: NSEvent) { button(event, 2, false) }
    override func otherMouseDown(with event: NSEvent) { button(event, 1, true) }
    override func otherMouseUp(with event: NSEvent) { button(event, 1, false) }
    override func scrollWheel(with event: NSEvent) { model?.sendInput(["kind": "wheel", "delta": max(-2400, min(2400, Int(event.scrollingDeltaY * 12)))]) }
    static let codes: [UInt16: String] = [0:"KeyA",1:"KeyS",2:"KeyD",3:"KeyF",4:"KeyH",5:"KeyG",6:"KeyZ",7:"KeyX",8:"KeyC",9:"KeyV",11:"KeyB",12:"KeyQ",13:"KeyW",14:"KeyE",15:"KeyR",16:"KeyY",17:"KeyT",18:"Digit1",19:"Digit2",20:"Digit3",21:"Digit4",22:"Digit6",23:"Digit5",24:"Equal",25:"Digit9",26:"Digit7",27:"Minus",28:"Digit8",29:"Digit0",30:"BracketRight",31:"KeyO",32:"KeyU",33:"BracketLeft",34:"KeyI",35:"KeyP",36:"Enter",37:"KeyL",38:"KeyJ",39:"Quote",40:"KeyK",41:"Semicolon",42:"Backslash",43:"Comma",44:"Slash",45:"KeyN",46:"KeyM",47:"Period",48:"Tab",49:"Space",50:"Backquote",51:"Backspace",53:"Escape",55:"MetaLeft",54:"MetaRight",56:"ShiftLeft",60:"ShiftRight",58:"AltLeft",61:"AltRight",59:"ControlLeft",62:"ControlRight",57:"CapsLock",123:"ArrowLeft",124:"ArrowRight",125:"ArrowDown",126:"ArrowUp",115:"Home",119:"End",116:"PageUp",121:"PageDown",117:"Delete",122:"F1",120:"F2",99:"F3",118:"F4",96:"F5",97:"F6",98:"F7",100:"F8",101:"F9",109:"F10",103:"F11",111:"F12",82:"Numpad0",83:"Numpad1",84:"Numpad2",85:"Numpad3",86:"Numpad4",87:"Numpad5",88:"Numpad6",89:"Numpad7",91:"Numpad8",92:"Numpad9"]
    override func keyDown(with event: NSEvent) {
        guard model?.controlling == true else { return }
        if event.keyCode == 9 && !event.modifierFlags.intersection([.command, .control]).isEmpty { if !event.isARepeat, let id = model?.remoteID { model?.perform("paste", ["id": id], remoteSession: true) }; return }
        if let code = Self.codes[event.keyCode] { heldKeys.insert(code);model?.sendInput(["kind": "key", "code": code, "down": true]) }
    }
    override func keyUp(with event: NSEvent) { if let code = Self.codes[event.keyCode],heldKeys.remove(code) != nil { model?.sendInput(["kind": "key", "code": code, "down": false]) } }
    override func flagsChanged(with event: NSEvent) {
        guard let code = Self.codes[event.keyCode] else { return }
        let flag: NSEvent.ModifierFlags = code.hasPrefix("Meta") ? .command : code.hasPrefix("Shift") ? .shift : code.hasPrefix("Alt") ? .option : code.hasPrefix("Control") ? .control : .capsLock
        if event.modifierFlags.contains(flag) { heldKeys.insert(code) } else { heldKeys.remove(code) }
        model?.sendInput(["kind": "key", "code": code, "down": event.modifierFlags.contains(flag)])
    }
}
