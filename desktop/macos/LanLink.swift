import SwiftUI
import AppKit
import UniformTypeIdentifiers
import VideoToolbox
import ServiceManagement
import Carbon

enum Palette {
    static func adaptive(_ light: UInt32, _ dark: UInt32) -> Color {
        Color(nsColor: NSColor(name: nil, dynamicProvider: { appearance in
            let value = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light
            return NSColor(srgbRed: CGFloat((value >> 16) & 255) / 255,
                           green: CGFloat((value >> 8) & 255) / 255,
                           blue: CGFloat(value & 255) / 255, alpha: 1)
        }))
    }
    static let ink = adaptive(0x202C43, 0xE4EAF4)
    static let muted = adaptive(0x65748B, 0xA8B5CA)
    static let accent = adaptive(0x5B6BD5, 0xA9B4F5)
    static let accentSoft = adaptive(0xECEEFC, 0x2E3456)
    static let accentLine = adaptive(0xC7CDF2, 0x4A5285)
    static let master = adaptive(0x7B70C5, 0xB3A8F0)
    static let success = adaptive(0x2F8566, 0x7AC6A6)
    static let warning = adaptive(0x9A6E1F, 0xE0B865)
    static let warningSoft = adaptive(0xFBF1DE, 0x3D3420)
    static let danger = adaptive(0xC04A5C, 0xEF96A5)
    static let surface = adaptive(0xF9FBFE, 0x171E2B)
    static let canvas = adaptive(0xF1F5FC, 0x111722)
    static let card = adaptive(0xFFFFFF, 0x222C3C)
    static let line = adaptive(0xDFE5EF, 0x3B4960)
}

struct FlatButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 13, weight: .medium)).padding(.horizontal, 15).padding(.vertical, 10)
            .foregroundStyle(Palette.accent)
            .background(configuration.isPressed ? Palette.accentSoft : Palette.card, in: RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(Palette.line, lineWidth: 1)).opacity(enabled ? 1 : 0.4)
    }
}
// The same 24-unit clipboard-and-arrow drawing as the SVG assets.
struct ClipboardSyncGlyph: Shape {
    var upload: Bool
    func path(in rect: CGRect) -> Path {
        var p=Path()
        p.move(to:CGPoint(x:8,y:5));p.addLine(to:CGPoint(x:5,y:5));p.addQuadCurve(to:CGPoint(x:3,y:7),control:CGPoint(x:3,y:5));p.addLine(to:CGPoint(x:3,y:20));p.addQuadCurve(to:CGPoint(x:5,y:22),control:CGPoint(x:3,y:22));p.addLine(to:CGPoint(x:14,y:22));p.addQuadCurve(to:CGPoint(x:16,y:20),control:CGPoint(x:16,y:22));p.addLine(to:CGPoint(x:16,y:18))
        p.move(to:CGPoint(x:7,y:2));p.addLine(to:CGPoint(x:12,y:2));p.addQuadCurve(to:CGPoint(x:13,y:3),control:CGPoint(x:13,y:2));p.addLine(to:CGPoint(x:13,y:6));p.addLine(to:CGPoint(x:6,y:6));p.addLine(to:CGPoint(x:6,y:3));p.addQuadCurve(to:CGPoint(x:7,y:2),control:CGPoint(x:6,y:2))
        p.move(to:CGPoint(x:6,y:11));p.addLine(to:CGPoint(x:11,y:11));p.move(to:CGPoint(x:6,y:15));p.addLine(to:CGPoint(x:10,y:15))
        p.move(to:CGPoint(x:19,y:4));p.addLine(to:CGPoint(x:19,y:15));let tip:CGFloat=upload ? 4:15,wing:CGFloat=upload ? 8:11
        p.move(to:CGPoint(x:15,y:wing));p.addLine(to:CGPoint(x:19,y:tip));p.addLine(to:CGPoint(x:23,y:wing))
        let s=min(rect.width,rect.height)/24
        return p.applying(CGAffineTransform(scaleX:s,y:s).concatenating(CGAffineTransform(translationX:rect.midX-12*s,y:rect.midY-12*s)))
    }
}
struct ClipboardQuickButton: View {
    var upload:Bool; var action:()->Void
    var body:some View { Button(action:action){ClipboardSyncGlyph(upload:upload).stroke(style:StrokeStyle(lineWidth:1.5,lineCap:.round,lineJoin:.round)).frame(width:22,height:22).foregroundStyle(Palette.accent).frame(width:42,height:42).background(Palette.card,in:Circle()).overlay(Circle().stroke(Palette.line,lineWidth:1))}.buttonStyle(.plain).help(L(upload ? "上传文字剪贴板":"下载文字剪贴板")).accessibilityLabel(L(upload ? "上传文字剪贴板":"下载文字剪贴板")) }
}
struct Device: Identifiable, Equatable {
    var id: String; var name: String; var platform: String; var online = false; var local = false; var transport = ""; var access:[String:Any] = [:]
    // A Bluetooth-only device names the group computer that holds its link.
    var external = false; var hostName = ""; var hostOnline = false
    var lastOnline: Double = 0
    var symbol: String { platform == "bluetooth" ? "dot.radiowaves.left.and.right" : platform == "android" ? "iphone" : "desktopcomputer" }
    static func == (left: Device, right: Device) -> Bool {
        left.id == right.id && left.name == right.name && left.platform == right.platform &&
        left.online == right.online && left.local == right.local && left.transport == right.transport &&
        left.lastOnline == right.lastOnline && left.external == right.external && left.hostName == right.hostName && left.hostOnline == right.hostOnline &&
        (left.access as NSDictionary).isEqual(to: right.access)
    }
}

// No WebView: AppKit windows, SwiftUI controls and inherited process pipes.
@MainActor final class Model: ObservableObject {
    weak var appDelegate: AppDelegate?
    // Each remote desktop window owns a window model that holds its session
    // state, so several devices can stay open together. Window models have no
    // service process of their own: requests go through the primary model.
    weak var primary: Model?
    private(set) var remoteModels: [String: Model] = [:]
    private var remoteClosing: [String: Task<Void, Never>] = [:]
    func remoteModel(id: String) -> Model? { remoteModels[id] }
    func remoteModel(for window: NSWindow) -> Model? { remoteModels.values.first { $0.remoteWindow === window } }
    /// Completes when every remote window that has been closed has released its session.
    func remoteWindowsClosed() async { for task in Array(remoteClosing.values) { await task.value } }
    private func remoteClosed(_ window: Model, id: String, teardown: Task<Void, Never>?) {
        if remoteModels[id] === window { remoteModels[id] = nil }
        guard let teardown else { return }
        remoteClosing[id] = teardown
        Task { @MainActor in await teardown.value; if remoteClosing[id] == teardown { remoteClosing[id] = nil } }
    }
    static let dockIconHiddenKey = "LanLink.HideDockIcon"
    private static let developerOptionsKey = "LanLink.DeveloperOptions"
    private var developerUnlockClicks = 0
    @Published private(set) var developerOptionsEnabled: Bool
    private let preferences: UserDefaults
    @Published private(set) var dockIconHidden: Bool
    init(preferences: UserDefaults = .standard) {
        self.preferences = preferences
        dockIconHidden = preferences.bool(forKey: Self.dockIconHiddenKey)
        developerOptionsEnabled = preferences.bool(forKey: Self.developerOptionsKey)
    }
    func registerMyDeviceClick() {
        guard !developerOptionsEnabled else { return }
        developerUnlockClicks += 1
        if developerUnlockClicks == 10 {
            setDeveloperOptionsEnabled(true)
            showSuccessToast("开发者选项已开启")
        }
    }
    func setDeveloperOptionsEnabled(_ enabled: Bool) {
        developerUnlockClicks = 0
        preferences.set(enabled, forKey: Self.developerOptionsKey)
        developerOptionsEnabled = enabled
        if enabled { toolsExpanded = true }
    }
    func setDockIconHidden(_ hidden: Bool) {
        guard appDelegate?.applyDockIconVisibility(hidden: hidden) == true else {
            notice = "无法更新 Dock 图标显示状态，请重试。"
            return
        }
        preferences.set(hidden, forKey: Self.dockIconHiddenKey)
        dockIconHidden = hidden
    }
    @Published var languageSaving = false
    var languagePreference: String { state["language"] as? String ?? LanLinkLocale.shared.preference }
    func initializeLanguage(dataDirectory: String) {
        LanLinkLocale.shared.configure(root: root, dataDirectory: dataDirectory)
    }
    func applyLanguage(_ preference: String? = nil) {
        guard LanLinkLocale.shared.setPreference(preference ?? languagePreference) else { return }
        appDelegate?.installMainMenu()
        updateStatusMenu()
        for (id, window) in remoteModels { if let device = devices.first(where: { $0.id == id }) { window.remoteWindow?.title = LF("桌面控制 · {0}", device.name) } }
        permissionWindow?.title = L("开启协作权限")
        accessController?.objectWillChange.send()
        accessController?.window.title = L("等待设备授权")
    }
    func setLanguage(_ preference: String) {
        guard !languageSaving else { return }
        languageSaving = true
        Task { defer { languageSaving = false }; do {
            let result = try await call("settings", ["language": preference])
            applyLanguage(preference)
            state["language"] = preference
            presentOperationResult(result, success: "语言设置已保存")
            await refresh()
        } catch { notice = error.localizedDescription } }
    }
    func updateStatusMenu() {
        guard let menu = statusMenu, menu.items.count == 4 else { return }
        menu.items[0].title = L("打开 LanLink")
        menu.items[1].title = L("返回本机键鼠")
        menu.items[3].title = L("退出 LanLink")
    }
    private var appliedTheme = ""
    func applyTheme() {
        let theme = state["theme"] as? String ?? "system"
        guard appliedTheme != theme else { return }
        appliedTheme = theme
        NSApp.appearance = theme == "dark" ? NSAppearance(named: .darkAqua) : theme == "light" ? NSAppearance(named: .aqua) : nil
    }
    @Published var state: [String: Any] = [:] { didSet { for window in remoteModels.values { window.state = state } } }
    @Published var devices: [Device] = []
    @Published var notice = "正在连接设备服务…" { didSet { noticeIsRemote = false } }
    private var noticeIsRemote = false
    @Published var remoteNotice = ""
    func showRemoteNotice(_ message: String) {
        if remoteNotice != message { remoteNotice = message }
        if notice != message { notice = message }
        noticeIsRemote = true
    }
    func updateStreamStatus(_ frame: [String: Any], streaming: Bool) {
        // @Published sends even when assigning the existing value. Keep the
        // status panel independent of the picture refresh rate.
        let codec = streaming ? (frame["codec"] as? String == "hevc" ? "HEVC" :
            frame["codec"] as? String == "h264" ? "H.264" : "JPEG") : "截图"
        let bitrate = frame["bitrate"] as? Double ?? 0
        if remoteCodec != codec { remoteCodec = codec }
        if remoteBitrate != bitrate { remoteBitrate = bitrate }
        if frame["audioStatus"] as? String == "permission-required" {
            showRemoteNotice("请在被控设备授权共享系统声音")
        } else if streaming {
            let label = codec == "HEVC" ? "HEVC" : codec == "H.264" ? "H.264 串流" : "兼容串流"
            showRemoteNotice("\(label) · \(frame["fps"] as? Int ?? 0) fps")
        } else {
            showRemoteNotice("截图兼容模式")
        }
    }
    func clearRemoteNotice() {
        remoteNotice = ""
        if noticeIsRemote { notice = "" }
    }
    @Published var shutdownNotice = ""
    @Published var serviceError = "" { didSet { for window in remoteModels.values { window.serviceError = serviceError } } }
    @Published var serviceWarning = ""
    var needsServiceRecovery: Bool { !serviceError.isEmpty || !serviceWarning.isEmpty }
    var globalMessage: String { !serviceError.isEmpty ? serviceError : !serviceWarning.isEmpty ? serviceWarning : !shutdownNotice.isEmpty ? shutdownNotice : notice }
    @Published var specificPermissionGuide = false
    @Published var hidGuidePresented = false
    var hidGuideRequest: [String:Any] = [:]
    private var hidGuideShownId = ""
    @Published var specificPermissionRequest: [String:Any] = [:]
    @Published var permissionTargetReminder = false
    @Published var permissionTargetName = ""
    var permissionGuideShownId = ""
    func openPermissionGuide(device:[String:Any],key:String) async {
        do { let result=try await call("permission-guide-open",["id":device["id"] ?? "","permission":key]);await refresh()
            if result["remote"] as? Bool == true { permissionTargetName=device["name"] as? String ?? L("设备");permissionTargetReminder=true }
        } catch { notice=error.localizedDescription }
    }
    @Published var serviceRestarting = false
    @Published var serviceReady = false
    @Published var managingDevice: Device?
    var serviceGeneration = 0
    static func readableMessage(_ text: String) -> String {
        text.replacingOccurrences(of: "^[A-Z][A-Z_0-9]+:\\s*", with: "", options: .regularExpression)
    }
    static func displayMessage(_ text: String) -> String { L(readableMessage(text)) }
    @Published var selected: String?
    @Published var layoutMasterSaving = false
    func chooseLayoutMaster(_ device: Device) async {
        guard !layoutMasterSaving, device.id != masterID,
              ["darwin", "win32"].contains(device.platform), devices.contains(where: { $0.id == device.id }) else { return }
        guard confirmMasterSwitch(device.id) else { return }
        layoutMasterSaving = true
        defer { layoutMasterSaving = false }
        do {
            let result = try await call("settings", ["masterId": device.id])
            presentOperationResult(result, success: "主控设备已切换", successAsToast: true)
            await refresh()
        } catch { notice = error.localizedDescription }
    }
    var masterDeviceSelection: Binding<String> {
        Binding(get: { self.masterID }, set: { id in
            guard let device = self.devices.first(where: { $0.id == id }) else { return }
            Task { await self.chooseLayoutMaster(device) }
        })
    }
    @Published var layoutDragID: String?
    @Published var offlineDevicesPresented = false
    @Published var externalAddPresented = false
    var externalAddRequest: [String: Any] = [:]
    var externalAddFinished = false
    @Published var layoutDragPoint: CGPoint = .zero
    var layoutCanvasFrame: CGRect = .zero
    var layoutContentFrame: CGRect = .zero
    var layoutGeometry: SharedLayoutGeometry?
    func finishLayoutDrag(_ point: CGPoint) {
        defer { layoutDragID = nil }
        guard let id = layoutDragID, layoutCanvasFrame.contains(point) else { return }
        guard let cell = layoutGeometry?.cell(CGPoint(x: point.x - layoutContentFrame.minX, y: point.y - layoutContentFrame.minY)) else { return }
        place(id, at: cell)
    }
    @Published var screen: NSImage?
    @Published var remoteID: String?
    let remoteDock = RemoteDock()
    @Published var remoteSidebarCollapsed=false

    @Published var remoteCodec="--"
    @Published var remoteFPS=0.0
    var remoteFrameTimes:[Double]=[];var remoteMetrics:Task<Void,Never>?
    func remotePresented(){remoteFrameTimes.append(ProcessInfo.processInfo.systemUptime)}
    @Published var remoteBitrate=0.0
    @Published var firstDevicePermissionGuide = false
    @Published var upgradePermissionKeys: Set<String>?
    var remoteGeometryRestored=false
    @Published var controlling = false
    @Published var remotePlatform = ""
    var remotePhone: Bool { remotePlatform == "android" }
    var remotePC: Bool { remotePlatform == "win32" }
    var remoteFooterHeight: CGFloat { remotePC ? 0 : 48 }
    @Published var adbDevice: Device?
    @Published var permissionsVisible = false
    @Published var toolsExpanded = false
    @Published var sidebarPage = "devices" {
        didSet { if ["permissions","adb","quality","developer"].contains(sidebarPage) { toolsExpanded = true }; if sidebarPage != "information" { developerUnlockClicks = 0 } }
    }
    @Published var stageBusy: Set<String> = []
    var stageActionVersions: [String: Int] = [:]
    @Published var outgoingFiles: [[String: Any]] = []
    @Published var stagedFiles:[[String:Any]]=[];var stageHoverSessions:[String:String]=[:];var committedStageSessions=Set<String>();var stageReceivePanel:NSPanel?;var stageReceiveSignature="";var fileDragEdges:FileDragEdges?
    @Published var controlConflict = false
    var fallbackAccepted = false; var showingInputModeDialog = false; var handlingFallback = false
    var freshControl = true; var remoteOpenedAt = 0.0
    @Published var autoControl = false
    @Published var successToast = ""
    @Published var successToastSymbol = "checkmark.circle.fill"
    @Published var toastStartedAt: TimeInterval = 0
    @Published var toastDuration = 3.0
    var successToastTask: Task<Void, Never>?
    private static let startupAgent = SMAppService.agent(plistName: "com.lanlink.login.plist")
    private static var startupRegistered: Bool {
        [startupAgent.status, SMAppService.mainApp.status].contains {
            $0 == .enabled || $0 == .requiresApproval
        }
    }
    @Published var startupEnabled = Model.startupRegistered
    var pendingFeatureID:String?;var pendingFeature:(()->Void)?
    var accessController:AccessController?;var lastAccess="";var disclosure:ConsentDisclosure?;var adbGuide: AdbGuideController?; var lastAdbGuide = ""; var consentAlert: NSAlert?; var consentRequest = ""; var permissionWindow: NSWindow?
    var adbAuthorizedAlert: NSAlert?; var adbAuthorizedRequest = ""; var seenAdbAuthorizations: Set<String> = []
    var controlVersion = 0
    var root = Bundle.main.resourceURL!
    var process: Process?; var input = Pipe(); var output = Pipe(); var errors = Pipe()
    var pending: [String: CheckedContinuation<[String: Any], Error>] = [:]
    var sequence = 0; var closing = false; var poll: Task<Void, Never>?
    var startupFailure: String?
    var remoteTask: Task<Void, Never>?; var inputTail: Task<Void, Never>?
    var remoteControlTask: Task<Void, Never>?; var controlReleaseTask: Task<Void, Never>?
    var remoteTeardown: Task<Void, Never>?; var remoteOpenVersion = 0
    weak var remoteSurface: InputSurface?; var recoveringInput=false; var remoteRatio = 0.5; var remotePrepared = false; var preparingControl = false; var acquiredAt = Date.distantPast; var resumeRemote = false
    var stream = Data(); var statusItem: NSStatusItem?; var statusMenu: NSMenu?; var remoteWindow: NSWindow?
    var edges: [String: String] { state["edges"] as? [String: String] ?? [:] }
    var masterID: String { state["masterId"] as? String ?? (isMaster ? state["id"] as? String ?? "" : "") }
    var layoutPositions: [String: SharedLayoutCell] {
        if let layout = state["layout"] as? [String: Any] {
            var result: [String: SharedLayoutCell] = [:]
            for (id, value) in layout["positions"] as? [String: [String: Any]] ?? [:] {
                if let x = value["x"] as? Int, let y = value["y"] as? Int, (-32...32).contains(x), (-32...32).contains(y) { result[id] = SharedLayoutCell(x: x, y: y) }
            }
            return result
        }
        // Older service previews have only the original four neighbours.
        var result = [state["id"] as? String ?? "local": SharedLayoutCell(x: 0, y: 0)]
        for (edge, id) in edges where !id.isEmpty { result[id] = SharedLayoutCell(x: 0, y: 0).adjacent(edge) }
        return result
    }
    var dwell: Int { state["dwell"] as? Int ?? 100 }
    var lastEdgeGlow=""
    var isMaster: Bool { state["master"] as? Bool ?? false }
    var permissions: [String: Bool] { state["permissions"] as? [String: Bool] ?? [:] }
    func collaborationSystemReady(_ feature: String) -> Bool {
        guard feature == "input" || feature == "screen" else { return true }
        let capabilities = state["capabilities"] as? [String: Any] ?? [:]
        return capabilities["simulated"] as? Bool != true && capabilities[feature] as? Bool == true
    }
    func openScreenPermission() {
        // Only invoked by an explicit click on this Mac, never by a peer or timer.
        if !CGPreflightScreenCaptureAccess() { _ = CGRequestScreenCaptureAccess() }
        perform("media-status", ["key": "screen"])
        NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")!)
    }
    func collaborationBinding(_ feature: String) -> Binding<Bool> {
        Binding(get: { self.collaborationSystemReady(feature) && self.permissions[feature] == true }, set: { enabled in
            if enabled && !self.collaborationSystemReady(feature) {
                self.firstDevicePermissionGuide = true
                return
            }
            self.perform("settings", ["permissions": [feature: enabled]])
        })
    }
    func checkPermissionPageEntry(hasOtherDevices: Bool) {
        if hasOtherDevices && !collaborationSystemReady("input") { firstDevicePermissionGuide = true }
    }
    func showFirstDevicePermissionGuideIfNeeded(wasFirstDevice: Bool) {
        let capabilities = state["capabilities"] as? [String: Any] ?? [:]
        guard wasFirstDevice, capabilities["simulated"] as? Bool != true,
              capabilities["input"] as? Bool == false || capabilities["inputMonitoring"] as? Bool == false || capabilities["screen"] as? Bool == false else { return }
        let id = state["id"] as? String ?? "local"
        let key = "LanLink.systemPermissionGuide.v2.\(id)"
        guard !UserDefaults.standard.bool(forKey: key) else { return }
        UserDefaults.standard.set(true, forKey: key)
        firstDevicePermissionGuide = true
    }
    private func checkPermissionsAfterUpdate() {
        guard let build = state["buildInfo"] as? [String: Any],
              let fingerprint = build["sourceFingerprint"] as? String, !fingerprint.isEmpty,
              let capabilities = state["capabilities"] as? [String: Any],
              capabilities["simulated"] as? Bool != true,
              ["input", "inputMonitoring", "screen"].allSatisfy({ capabilities[$0] is Bool }) else { return }
        let preferences = UserDefaults.standard
        let key = "LanLink.lastPermissionBuild"
        let oldBuild = preferences.string(forKey: key)
        let grantsKey = "LanLink.lastPermissionGrants"
        let previous = preferences.dictionary(forKey: grantsKey) as? [String: Bool]
        let keys = ["input", "inputMonitoring", "screen"]
        let current = Dictionary(uniqueKeysWithValues: keys.map { ($0, capabilities[$0] as? Bool == true) })
        if current != previous { preferences.set(current, forKey: grantsKey) }
        guard oldBuild != fingerprint else { return }
        let id = state["id"] as? String ?? "local"
        let legacyInstall = previous == nil && (oldBuild != nil ||
            preferences.bool(forKey: "LanLink.systemPermissionGuide.v2.\(id)"))
        preferences.set(fingerprint, forKey: key)
        let missing = Set(keys.filter { current[$0] == false && (previous?[$0] == true || legacyInstall) })
        if !missing.isEmpty {
            upgradePermissionKeys = missing
            firstDevicePermissionGuide = true
        }
    }
    func launch() {
        guard !closing, process?.isRunning != true else { return }
        serviceGeneration += 1
        let generation = serviceGeneration
        input = Pipe(); output = Pipe(); errors = Pipe(); stream = Data()
        startupFailure = nil; serviceError = ""; serviceReady = false
        notice = "正在连接设备服务…"
        let p = Process(); p.executableURL = root.appendingPathComponent("runtime/node")
        let args = CommandLine.arguments
        let data = appDelegate?.instance?.directory ?? InstanceLease.defaultDirectory
        p.arguments = [root.appendingPathComponent("src/native-host.js").path, "--data", data]
        if args.contains("--simulate") { p.arguments!.append("--simulate") }
        if args.contains("--no-discovery") { p.arguments!.append("--no-discovery") }
        if let index = args.firstIndex(of: "--port"), index + 1 < args.count,
           let port = Int(args[index + 1]), (0...65535).contains(port) {
            p.arguments!.append(contentsOf: ["--port", String(port)])
        }
        p.standardInput = input; p.standardOutput = output; p.standardError = errors
        output.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            Task { @MainActor in guard self?.serviceGeneration == generation else { return }; self?.consume(data) }
        }
        errors.fileHandleForReading.readabilityHandler = { handle in _ = handle.availableData }
        p.terminationHandler = { [weak self] _ in Task { @MainActor in
            guard let self, self.serviceGeneration == generation else { return }
            self.failed(self.startupFailure ?? "设备服务已退出。点击“重启设备服务”恢复连接，未保存的设置草稿会保留。")
        } }
        process = p
        do { try p.run() } catch { failed("无法启动设备服务：" + error.localizedDescription) }
        installStatusItem()
    }
    func installStatusItem() {
        guard statusItem == nil else { return }
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        let brandIcon = Bundle.main.url(forResource: "MenuBarTemplate", withExtension: "png").flatMap { NSImage(contentsOf: $0) }
        brandIcon?.size = NSSize(width: 18, height: 18); brandIcon?.isTemplate = true
        item.button?.image = brandIcon ?? NSImage(systemSymbolName: "link", accessibilityDescription: "LanLink")
        item.button?.setAccessibilityLabel("LanLink")
        let menu = NSMenu(); menu.addItem(withTitle: L("打开 LanLink"), action: #selector(AppDelegate.showMain), keyEquivalent: "")
        menu.addItem(withTitle: L("返回本机键鼠"), action: #selector(AppDelegate.releaseControl), keyEquivalent: "")
        menu.addItem(.separator()); menu.addItem(withTitle: L("退出 LanLink"), action: #selector(AppDelegate.quitApp), keyEquivalent: "q")
        for entry in menu.items where !entry.isSeparatorItem { entry.target = appDelegate }
        // Left click opens the quick panel at the icon; right click keeps the classic menu.
        item.button?.target = appDelegate; item.button?.action = #selector(AppDelegate.statusItemClicked(_:))
        item.button?.sendAction(on: [.leftMouseUp, .rightMouseUp])
        statusMenu = menu; statusItem = item
    }
    func consume(_ bytes: Data) {
        if bytes.isEmpty { return }; stream.append(bytes)
        while let index = stream.firstIndex(of: 10) {
            let line = stream.prefix(upTo: index); stream.removeSubrange(...index)
            guard let msg = try? JSONSerialization.jsonObject(with: line) as? [String: Any] else { continue }
            if msg["ready"] as? Bool == true, !serviceReady {
                serviceReady = true; serviceError = ""; serviceWarning = ""; serviceRestarting = false
                notice = ""; showSuccessToast("设备服务已连接")
                poll?.cancel()
                poll = Task { while !Task.isCancelled { await refresh(); do { try await Task.sleep(nanoseconds: 1_500_000_000) } catch { break } } }
            }
            if msg["event"] as? String == "edge-feedback",let feedback=msg["feedback"] as? [String:Any]{EdgeGlowPanel.feedback(feedback);continue}
            if let error = msg["fatal"] as? String { startupFailure = error; failed(error) }
            guard let id = msg["id"] as? String, let continuation = pending.removeValue(forKey: id) else { continue }
            if let error = msg["error"] as? String { continuation.resume(throwing: failure(error)) }
            else { continuation.resume(returning: msg["result"] as? [String: Any] ?? [:]) }
        }
    }
    func failure(_ text: String) -> NSError { NSError(domain: "LanLink", code: 1, userInfo: [NSLocalizedDescriptionKey: text]) }
    func failed(_ message: String) {
        serviceGeneration += 1
        EdgeGlowPanel.feedback(["phase": "clear"])
        let waiting = Array(pending.values); pending.removeAll()
        for promise in waiting { promise.resume(throwing: failure(message)) }
        poll?.cancel(); poll = nil; serviceReady = false;stageReceivePanel?.close();stageReceivePanel=nil;stageReceiveSignature=""; fileDragEdges?.stop()
        var offlineState = state
        for key in ["active", "pendingControl", "owner", "accessNotice", "adbGuide", "fallbackNotice", "adbAuthorization", "shutdownAt", "stageIncoming"] { offlineState.removeValue(forKey: key) }
        offlineState["viewers"] = [String](); offlineState["consentRequests"] = [[String: Any]](); state = offlineState
        endAdbAuthorization()
        if !closing {
            serviceError = message; notice = message
            devices = devices.map { var d = $0; if !d.local { d.online = false }; return d }
            autoControl = false; controlling = false; remotePrepared = false; resumeRemote = false; controlVersion += 1
            accessController?.showEnded(message)
        }
    }
    func restartService() async {
        guard !closing, !serviceRestarting else { return }
        serviceRestarting = true; serviceGeneration += 1
        let previous = process
        previous?.terminationHandler = nil
        output.fileHandleForReading.readabilityHandler = nil
        errors.fileHandleForReading.readabilityHandler = nil
        failed("正在重启设备服务…")
        closeRemote(); await remoteWindowsClosed()
        accessController?.end(); adbGuide?.end(); pendingFeature = nil; pendingFeatureID = nil
        endAdbAuthorization()
        if let alert = consentAlert { alert.window.sheetParent?.endSheet(alert.window, returnCode: .cancel) }
        consentAlert = nil; consentRequest = ""; lastAccess = ""; lastAdbGuide = ""
        stageHoverSessions.removeAll();committedStageSessions.removeAll();stageReceivePanel?.close();stageReceivePanel=nil;stageReceiveSignature=""; fileDragEdges?.stop()
        try? input.fileHandleForWriting.close()
        // EOF lets the host release native input, video and transfer children first.
        for _ in 0..<100 { if previous?.isRunning != true { break }; try? await Task.sleep(nanoseconds: 100_000_000) }
        if previous?.isRunning == true { previous?.terminate() }
        for _ in 0..<30 { if previous?.isRunning != true { break }; try? await Task.sleep(nanoseconds: 100_000_000) }
        guard previous?.isRunning != true else {
            serviceRestarting = false
            failed("设备服务尚未退出。请稍后重试，或从菜单完全退出 LanLink 后重新打开。")
            return
        }
        guard !closing else { serviceRestarting = false; return }
        process = nil; serviceRestarting = false; launch()
    }
    func call(_ method: String, _ args: [String: Any] = [:]) async throws -> [String: Any] {
        if let primary { return try await primary.call(method, args) }
        guard let p = process, p.isRunning, !serviceRestarting, serviceError.isEmpty else { throw failure("设备服务不可用，请点击“重启设备服务”后重试") }
        sequence += 1; let id = String(sequence)
        var line = try JSONSerialization.data(withJSONObject: ["id": id, "method": method, "args": args]); line.append(10)
        // stream-next runs once per frame. Retiring the timer on every exit
        // avoids keeping 130 seconds of completed requests on the main actor.
        let timeout = Task {
            do { try await Task.sleep(nanoseconds: 130_000_000_000) } catch { return }
            pending.removeValue(forKey: id)?.resume(throwing: failure("操作超时"))
        }
        defer { timeout.cancel() }
        return try await withCheckedThrowingContinuation { continuation in
            pending[id] = continuation
            do { try input.fileHandleForWriting.write(contentsOf: line) } catch { pending.removeValue(forKey: id)?.resume(throwing: error) }
        }
    }
    var sharingMicrophone: Bool {
        (state["audioRoutes"] as? [[String:Any]] ?? []).contains { $0["micSharing"] as? Bool == true }
    }
    var clipboardSettings:[String:Any]{state["clipboardSettings"] as? [String:Any] ?? [:]}
    func clipboardAction(_ method: String, _ args: [String: Any] = [:]) {
        Task {
            do {
                let result = try await call(method, args)
                showSuccessToast(result["message"] as? String ?? "剪贴板已同步")
                await refresh()
            } catch { notice = error.localizedDescription }
        }
    }
    func showSuccessToast(_ message: String, symbol: String = "checkmark.circle.fill") {
        if let primary { primary.showSuccessToast(message, symbol: symbol); return }
        successToastTask?.cancel()
        successToastSymbol = symbol
        let duration = symbol == "exclamationmark.triangle.fill" ? 4.0 : 3.0
        toastDuration = duration
        toastStartedAt = ProcessInfo.processInfo.systemUptime
        successToast = message
        successToastTask = Task { @MainActor in
            do {
                try await Task.sleep(for: .seconds(duration))
                guard !Task.isCancelled else { return }
                successToast = ""
            } catch {}
        }
    }
    @discardableResult func presentOperationResult(_ result: [String: Any], success: String = "", successAsToast: Bool = true) -> String {
        let supplied = result["message"] as? String ?? ""
        var message = supplied.isEmpty ? success : supplied
        let warning = result["warning"] as? String ?? ""
        if !warning.isEmpty {
            if message.isEmpty { message = "更改已保存，部分运行状态未能恢复，请重启设备服务。" }
            message += "\n原因：" + Model.readableMessage(warning)
            // A later unrelated success does not resolve the incomplete cleanup.
            serviceWarning = message
        }
        if !message.isEmpty {
            if successAsToast && warning.isEmpty { showSuccessToast(message) }
            else { notice = message }
        }
        return message
    }
    func perform(_ method: String, _ args: [String: Any] = [:], success: String = "", successAsToast: Bool = true, remoteSession: Bool = false) {
        let generation = serviceGeneration
        let remoteVersion = remoteOpenVersion
        let remoteControlVersion = controlVersion
        Task { do {
            let result = try await call(method, args)
            guard generation == serviceGeneration, !remoteSession || (remoteVersion == remoteOpenVersion && remoteControlVersion == controlVersion) else { return }
            if remoteSession && (result["warning"] as? String ?? "").isEmpty {
                if let message = result["message"] as? String, !message.isEmpty { showRemoteNotice(message) }
            } else { presentOperationResult(result, success: success, successAsToast: successAsToast) }
            await refresh()
        } catch {
            guard generation == serviceGeneration, !remoteSession || (remoteVersion == remoteOpenVersion && remoteControlVersion == controlVersion) else { return }
            if error.localizedDescription.contains("HOST_INPUT_PERMISSION:") {
                await refresh()
                let caps = state["capabilities"] as? [String:Any] ?? [:]
                let missing = Set(["input","inputMonitoring"].filter { caps[$0] as? Bool == false })
                if !missing.isEmpty {
                    upgradePermissionKeys = missing
                    firstDevicePermissionGuide = true
                }
            }
            if remoteSession { showRemoteNotice(error.localizedDescription) }
            else { notice = error.localizedDescription }
        } }
    }
    private var updateAlert: NSAlert?
    private var updateOfferKey = ""
    private var respondingToUpdate = false
    private var shownUpdateResult: Double = 0
    func performUpdate(_ method: String) {
        Task {
            do { _ = try await call(method); await refresh() }
            catch { notice = error.localizedDescription }
        }
    }
    private func refreshUpdateOffer() {
        guard !respondingToUpdate, !closing else { return }
        let update = state["update"] as? [String: Any] ?? [:]
        let channel = update["updateChannel"] as? String ?? "stable"
        let version = update["version"] as? String ?? ""
        let key = channel + "/" + version
        let prompt = update["prompt"] as? Bool == true
        if let alert = updateAlert {
            if prompt && updateOfferKey == key { return }
            updateOfferKey = ""
            alert.window.sheetParent?.endSheet(alert.window, returnCode: .cancel)
            return
        }
        guard prompt, let main = appDelegate?.mainWindow, main.isVisible, !main.isMiniaturized, main.attachedSheet == nil else { return }
        let alert = NSAlert()
        alert.messageText = L("发现新版本") + " " + version + " · " + L(channel == "beta" ? "测试版" : "正式版")
        let available = update["phase"] as? String == "available"
        let pageHint = available ? "" : L("点击现在更新可打开此版本发布页。")
        if let notes = update["notes"] as? String, !notes.isEmpty {
            alert.informativeText = pageHint
            let scroll = NSTextView.scrollableTextView()
            scroll.frame = NSRect(x: 0, y: 0, width: 440, height: 210)
            scroll.borderType = .bezelBorder
            if let text = scroll.documentView as? NSTextView {
                text.isEditable = false
                text.font = .systemFont(ofSize: NSFont.systemFontSize)
                text.textContainerInset = NSSize(width: 6, height: 6)
                text.string = notes
            }
            alert.accessoryView = scroll
        } else {
            alert.informativeText = [L("此版本暂无更新说明"), pageHint].filter { !$0.isEmpty }.joined(separator: "\n")
        }
        alert.addButton(withTitle: L("现在更新"))
        alert.addButton(withTitle: L("稍后提醒我")).keyEquivalent = "\u{1b}"
        alert.addButton(withTitle: L("本版本不再提示"))
        updateAlert = alert
        updateOfferKey = key
        alert.beginSheetModal(for: main) { [weak self] response in Task { @MainActor in
            guard let self else { return }
            self.updateAlert = nil
            guard self.updateOfferKey == key, !self.closing else { return }
            self.respondingToUpdate = true
            defer { self.respondingToUpdate = false }
            do {
                if response == .alertFirstButtonReturn, available {
                    self.adbDevice = nil
                    self.permissionsVisible = false
                    self.sidebarPage = "settings"
                    _ = try await self.call("update-install", ["channel": channel, "version": version])
                } else {
                    let choice = response == .alertThirdButtonReturn ? "skip" : "later"
                    _ = try await self.call("update-reminder", ["channel": channel, "version": version, "choice": choice])
                    if response == .alertFirstButtonReturn, let page = update["downloadPage"] as? String,
                       let url = URL(string: page), url.scheme == "https", url.host == "github.com" || url.host == "gitee.com" {
                        NSWorkspace.shared.open(url)
                    }
                }
                await self.refresh()
            } catch { self.notice = error.localizedDescription }
        } }
    }
    func refresh() async {
        if let primary { await primary.refresh(); return }
        let generation = serviceGeneration
        do {
            let next = try await call("state")
            guard generation == serviceGeneration, !Task.isCancelled else { return }
            if let update = next["update"] as? [String: Any], let result = update["result"] as? [String: Any],
               let at = result["at"] as? Double, at > 0, at != shownUpdateResult,
               let message = result["message"] as? String {
                shownUpdateResult = at
                if result["phase"] as? String == "failed" { notice = message }
                else { showSuccessToast(L(message) + " " + (result["version"] as? String ?? "")) }
            }
            if !(state as NSDictionary).isEqual(to: next) { state = next }
            applyTheme(); applyLanguage(); var all = [Device(id: state["id"] as? String ?? "local", name: state["name"] as? String ?? "本机", platform: "darwin", online: true, local: true)]
            checkPermissionsAfterUpdate()
            showFirstDevicePermissionGuideIfNeeded(wasFirstDevice: (state["groupMemberCount"] as? Int ?? 1) > 1 || !(state["knownDevices"] as? [String: Any] ?? [:]).isEmpty)
            refreshRequests()
            refreshUpdateOffer()
            let registered = Self.startupRegistered
            if startupEnabled != registered { startupEnabled = registered }
            for (id, info) in state["knownDevices"] as? [String: [String: Any]] ?? [:] { all.append(Device(id: id, name: info["name"] as? String ?? "已配对设备", platform: info["platform"] as? String ?? "", lastOnline: info["lastOnline"] as? Double ?? 0)) }
            for info in state["peers"] as? [[String: Any]] ?? [] {
                guard let id = info["id"] as? String else { continue }; all.removeAll { $0.id == id }
                all.append(Device(id: id, name: info["name"] as? String ?? "已配对设备", platform: info["platform"] as? String ?? "", online: true, transport: info["transport"] as? String ?? "", access:info["access"] as? [String:Any] ?? [:]))
            }
            if let members = state["layoutDevices"] as? [[String: Any]] {
                all = members.compactMap { member in
                    guard let id = member["id"] as? String else { return nil }
                    var device = all.first { $0.id == id } ?? Device(id: id, name: "已配对设备", platform: "")
                    device.name = member["name"] as? String ?? device.name; device.platform = member["platform"] as? String ?? device.platform
                    device.local = id == state["id"] as? String; device.online = device.local || member["online"] as? Bool == true
                    if member["external"] as? Bool == true {
                        let info = (state["externalDevices"] as? [[String: Any]] ?? []).first { $0["id"] as? String == id } ?? [:]
                        device.lastOnline = info["lastOnline"] as? Double ?? 0
                        device.external = true; device.hostName = info["hostName"] as? String ?? ""
                        device.hostOnline = info["hostOnline"] as? Bool == true; device.online = info["online"] as? Bool == true
                    }
                    return device
                }
            } else {
                for id in layoutPositions.keys where !all.contains(where: { $0.id == id }) { all.append(Device(id: id, name: "已设置设备", platform: "")) }
            }
            refreshStageReceive(state["stageIncoming"] as? [[String:Any]] ?? []);if sidebarPage=="staging" { await refreshStaging() };if fileDragEdges==nil { fileDragEdges=FileDragEdges(self) };fileDragEdges?.update()
            guard generation == serviceGeneration, !Task.isCancelled else { return }
            all.sort { if $0.local != $1.local { return $0.local }; return $0.name < $1.name }
            if devices != all { devices = all }
            var shutdownMessage = ""
            if let at = state["shutdownAt"] as? Double, at > 0 { shutdownMessage = "收到关机请求，\(max(0, Int((at / 1000 - Date().timeIntervalSince1970).rounded(.up)))) 秒后执行；点击本机设备可取消" }
            if shutdownNotice != shutdownMessage { shutdownNotice = shutdownMessage }
            if controlling, let remoteID, state["active"] as? String != remoteID { controlling = false }
        } catch { if generation == serviceGeneration { notice = error.localizedDescription } }
    }
    func place(_ id: String, at cell: SharedLayoutCell) {
        guard devices.contains(where: { $0.id == id }) else { return }
        perform("layout-place", ["id": id, "x": cell.x, "y": cell.y], success: "布局已保存", successAsToast: true)
    }
    func place(_ id: String, _ edge: String, relativeTo anchor: String) {
        guard let cell = layoutPositions[anchor]?.adjacent(edge) else { return }
        place(id, at: cell)
    }
    func removeLayout(_ id: String) { perform("layout-remove", ["id": id], success: "布局已保存", successAsToast: true) }
    func sendFiles(_ d: Device) {
        let dialog = NSOpenPanel(); dialog.canChooseDirectories = true; dialog.allowsMultipleSelection = true
        dialog.message = "文件将传输到接收设备的暂存区。"
        if dialog.runModal() == .OK { perform("stage-share", ["id": d.id, "files": dialog.urls.map(\.path)], success: "已开始发送，文件将在对方暂存区排队接收") }
    }
    func shutdown(_ d: Device) { let alert = NSAlert(); alert.messageText = LF("请求 {0} 在 30 秒后关机？", d.name); alert.informativeText = L("请先保存目标设备中的工作。"); alert.addButton(withTitle: L("关机")); alert.addButton(withTitle: L("取消")); if alert.runModal() == .alertFirstButtonReturn { perform("shutdown", ["id": d.id], success: "已发送关机请求，可在设备菜单中取消") } }
    func openRemote(_ d: Device) {
        if let w = remoteModels[d.id]?.remoteWindow { remoteModels[d.id]?.remoteDock.reveal(); w.deminiaturize(nil); w.makeKeyAndOrderFront(nil); return }
        // One window per device. A window for this device that is still closing
        // releases its stream and control first; other devices are left open.
        let closingSession = remoteClosing[d.id]
        Task { @MainActor in
            await closingSession?.value
            guard remoteModels[d.id] == nil, !closing else { return }
            let window = Model(preferences: preferences)
            window.primary = self; window.appDelegate = appDelegate; window.state = state; window.serviceError = serviceError
            remoteModels[d.id] = window
            window.createRemoteWindow(d, offset: remoteModels.count - 1)
        }
    }
    private func createRemoteWindow(_ d: Device, offset: Int) {
        clearRemoteNotice()
        remoteID = d.id; remotePrepared = false; controlling = false; screen = nil; remotePlatform = d.platform; autoControl = true; freshControl = true; fallbackAccepted = false; controlConflict = false; remoteOpenedAt = Date().timeIntervalSince1970*1000
        remoteGeometryRestored=false;remoteCodec="--";remoteFPS=0;remoteBitrate=0;remoteSidebarCollapsed=true
        remoteFrameTimes=[];remoteMetrics?.cancel();remoteMetrics=Task{while !Task.isCancelled&&remoteID==d.id{let now=ProcessInfo.processInfo.systemUptime;remoteFrameTimes.removeAll{$0<=now-1};remoteFPS=Double(remoteFrameTimes.count);try? await Task.sleep(nanoseconds:250_000_000)}}
        let w = MainAppWindow(contentRect: NSRect(x: 0, y: 0, width: 800, height: 560), styleMask: [.borderless, .closable, .resizable, .miniaturizable], backing: .buffered, defer: false)
        w.appearance=NSAppearance(named:.darkAqua);w.backgroundColor = .clear;w.isOpaque=false;w.hasShadow=true;w.acceptsMouseMovedEvents=true
        w.title = LF("桌面控制 · {0}", d.name); w.contentViewController = NSHostingController(rootView: RemoteView(model: self)); w.isReleasedWhenClosed = false; w.delegate = appDelegate; w.center(); remoteWindow = w; w.makeKeyAndOrderFront(nil)
        let peer = (state["peers"] as? [[String: Any]] ?? []).first { $0["id"] as? String == d.id }
        let caps = peer?["capabilities"] as? [String: Any] ?? [:]
        fitRemote(width: caps["width"] as? Double ?? 1280, height: caps["height"] as? Double ?? 720)
        w.center();if offset > 0 { w.setFrameOrigin(NSPoint(x: w.frame.minX + 28 * Double(offset), y: w.frame.minY - 28 * Double(offset))) };let frameName="LanLink.Remote."+d.id;_ = w.setFrameUsingName(frameName);w.setFrameAutosaveName(frameName);remoteGeometryRestored=true;fitRemote(width:remoteRatio*1000,height:1000)
        remoteTask = Task { var retry = Date.distantPast; var streaming = false; var legacy = false; var jpegOnly = false; var h264Only = false; var pictureFitted = false
            // Decoded pixels arrive through a shared mapping when the video runtime
            // supports it; otherwise each picture is a JPEG inside the reply.
            let surface = RemoteVideoSurface(); var useSurface = surface != nil
            var useMetal = useSurface && ProcessInfo.processInfo.environment["LANLINK_VIDEO_ENGINE"] == "metal"
                && VTIsHardwareDecodeSupported(kCMVideoCodecType_H264)
            var decoder: MacVideoDecoder?
            var decodeUs = 0
            while !Task.isCancelled && remoteID == d.id {
            if let ended = state["controlEnded"] as? [String: Any], ended["id"] as? String == d.id, (ended["at"] as? Double ?? 0) >= remoteOpenedAt { closeRemote(); showSuccessToast("对方已结束控制", symbol: "info.circle"); break }
            if controlling && Date().timeIntervalSince(acquiredAt)>2 && state["active"] as? String != d.id { controlling=false }
            // The target accepts one input source and this Mac drives one target
            // at a time. With several remote windows open, only the key window
            // takes control; the others keep their picture and resume when selected.
            if autoControl && !controlling && (primary?.remoteModels.count ?? 1) > 1 && remoteWindow?.isKeyWindow != true && !showingInputModeDialog { if remotePrepared && !preparingControl { autoControl = false; resumeRemote = true } }
            else if autoControl && !controlling && Date() >= retry { retry = Date().addingTimeInterval(0.5); await beginRemoteControl() }
            if Task.isCancelled || remoteID != d.id { break }
            if controlConflict || !remotePrepared || (autoControl && !controlling) { try? await Task.sleep(nanoseconds: 500_000_000); continue }
            do {
                if !legacy && !streaming {
                    var options: [String: Any] = ["id": d.id, "jpegOnly": jpegOnly, "audio": true]
                    if useSurface, let surface {
                        options["surface"] = surface.path
                        options["localCursor"] = controlling && remotePlatform == "darwin"
                        if useMetal && !jpegOnly {
                            options["metal"] = true
                            options["hevc"] = VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC)
                            let hz = remoteWindow?.screen?.maximumFramesPerSecond ?? 60
                            options["hz"] = hz >= 120 ? 120 : hz >= 90 ? 90 : 60
                        }
                    }
                    let opened = try await call("stream-open", options)
                    h264Only = opened["h264Only"] as? Bool ?? false
                    streaming = true
                }
                if Task.isCancelled || remoteID != d.id { _ = try? await call("stream-close", ["id": d.id]); break }
                var request: [String:Any] = ["id":d.id]
                if decodeUs > 0 { request["decodeUs"] = decodeUs; decodeUs = 0 }
                let frame = try await call(streaming ? "stream-next" : "screen", request)
                guard !Task.isCancelled, remoteID == d.id else { break }
                var received = false
                if frame["surface"] as? Bool == true, let surface {
                    received = true
                    if frame["unchanged"] as? Bool != true {
                        let width = (frame["width"] as? NSNumber)?.intValue ?? 0
                        let height = (frame["height"] as? NSNumber)?.intValue ?? 0
                        if let count = frame["encoded"] as? Int {
                            do {
                                guard useMetal, let view = remoteSurface else { throw MacVideoError.unavailable }
                                let worker = decoder ?? MacVideoDecoder()
                                decoder = worker
                                let (pixels, us) = try await worker.decode(surface.compressed(count),
                                    hevc: frame["codec"] as? String == "hevc", key: frame["key"] as? Bool == true,
                                    width: width, height: height)
                                guard !Task.isCancelled, remoteID == d.id else { break }
                                let size = NSSize(width: width, height: height)
                                if screen?.size != size { screen = NSImage(size: size) }
                                view.picture = screen
                                try view.present(pixels)
                                decodeUs = us
                            } catch { throw failure("VIDEO_METAL_FAILED: 硬件解码或显示不可用") }
                        } else {
                            remoteSurface?.stopMetal()
                            guard let picture = surface.image(width: width, height: height) else { throw failure("VIDEO_SURFACE_FAILED: 无法读取共享画面") }
                            screen = picture
                        }
                    }
                } else if let text = frame["data"] as? String, let data = Data(base64Encoded: text) { received = true; if frame["unchanged"] as? Bool != true { remoteSurface?.stopMetal(); decoder = nil; screen = NSImage(data: data) } }
                if received {
                    remoteSurface?.updatePointer(frame)
                    if let pixels = screen?.representations.first {
                        screen?.size = NSSize(width: pixels.pixelsWide, height: pixels.pixelsHigh)
                    }
                    if remotePhone || remotePC, let picture = screen {
                        let changed = abs(remoteRatio - picture.size.width / picture.size.height) > 0.0001
                        if (!pictureFitted && !remoteGeometryRestored) || changed {
                            fitRemote(width: picture.size.width, height: picture.size.height)
                        }
                        pictureFitted = true
                    }
                    updateStreamStatus(frame, streaming: streaming)
                } else if frame["audioStatus"] as? String == "permission-required" {
                    showRemoteNotice("请在被控设备授权共享系统声音")
                }
                if legacy { try? await Task.sleep(nanoseconds: 50_000_000) }
            } catch {
                if Task.isCancelled || remoteID != d.id { break }
                let message = error.localizedDescription
                if message.hasPrefix("CONTROL_ENDED:") { closeRemote(); showSuccessToast("对方已结束控制", symbol: "info.circle"); break }
                decoder = nil
                remoteSurface?.stopMetal()
                remoteSurface?.updatePointer([:])
                if useMetal && message.hasPrefix("VIDEO_METAL_FAILED:") {
                    useMetal = false
                    if streaming { _ = try? await call("stream-close", ["id": d.id]); streaming = false }
                    continue
                }
                if useSurface && message.hasPrefix("VIDEO_SURFACE_FAILED:") {
                    // Only the picture path changes; control stays as it is.
                    useSurface = false
                    if streaming { _ = try? await call("stream-close", ["id": d.id]); streaming = false }
                    continue
                }
                if handleStreamFailure(message) {
                    if streaming { _ = try? await call("stream-close", ["id": d.id]); streaming = false }
                    continue
                }
                if message.hasPrefix("VIDEO_H264_REQUIRED:") || message.contains("Root 投屏需要 H.264") { h264Only=true; jpegOnly=false; legacy=false }
                else if !h264Only && (message.contains("不支持") || message.contains("接口不存在")) { legacy = true }
                else if !h264Only && message.contains("解码") { jpegOnly = true }
                if streaming { _ = try? await call("stream-close", ["id": d.id]); streaming = false }
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }
        } }
    }
    // A media watchdog timeout says nothing about the input lease. Reopen
    // only video, leaving control changes to the normal state/input checks.
    func handleStreamFailure(_ message: String) -> Bool {
        showRemoteNotice(message)
        if message.hasPrefix("VIDEO_STALLED:") { return true }
        controlling = false
        if autoControl { remotePrepared = false }
        if terminalControlError(message) { controlConflict = true; autoControl = false }
        return false
    }

    func fitRemote(width: Double, height: Double) {
        guard width.isFinite, height.isFinite, width > 0, height > 0, let w = remoteWindow,
              let area = (w.screen ?? NSScreen.main)?.visibleFrame else { return }
        let rotating = remotePhone && remoteGeometryRestored && (remoteRatio > 1) != (width > height)
        remoteRatio = width/height
        var available = area.insetBy(dx: 8, dy: 8)
        available.size.height -= 38 + remoteFooterHeight
        available.origin.y += remoteFooterHeight
        if !remoteSidebarCollapsed { available.size.width -= 64 }
        let previous = w.frame
        let extent = min(available.width, available.height) * 0.80
        var size = previous.size
        if remotePC {
            let proposed = remoteGeometryRestored ? previous.size : CGSize(width: extent, height: extent)
            size = PCViewport.size(ratio: remoteRatio, proposed: proposed, limit: available.size)
        } else if remotePhone || !remoteGeometryRestored {
            let preferred = rotating ? previous.width : (remoteGeometryRestored ? max(previous.height, 270 / remoteRatio) : extent)
            let maxWidth = remoteGeometryRestored ? available.width : extent
            let h = min(preferred, available.height, maxWidth / remoteRatio)
            size = NSSize(width: h * remoteRatio, height: h)
        }
        size.width = min(available.width, max(260, size.width))
        size.height = min(available.height, max(158, size.height))
        let x = max(available.minX, min(available.maxX - size.width, previous.midX - size.width/2))
        let y = max(available.minY, min(available.maxY - size.height, previous.midY - size.height/2))
        w.setFrame(NSRect(origin: NSPoint(x:x,y:y), size:size), display:true)
        remoteDock.align()
    }
    func beginRemoteControl() async {
        guard let id = remoteID, autoControl, !controlling, !(primary ?? self).handlingFallback, !preparingControl, !recoveringInput else { return }
        if remotePhone, inputMode(id) == "accessibility-limited", !fallbackAccepted { fallbackAccepted = confirmFallback(); if !fallbackAccepted { autoControl = false; clearRemoteNotice(); showSuccessToast("备用控制未启用，可从 ADB 开启增强控制", symbol: "info.circle"); return } }
        preparingControl=true; let version = controlVersion; let fresh = freshControl; let priorRelease = controlReleaseTask
        let attempt = Task { @MainActor in
            defer { preparingControl = false }
            await priorRelease?.value
            guard remoteID == id, autoControl, version == controlVersion else { return }
            do { _ = try await call("control", ["id": id, "capture": false, "screen": true, "newSession": fresh, "fallbackAccepted": fallbackAccepted]); guard remoteID == id, autoControl, version == controlVersion else { _ = try? await call("release", ["id": id]); return }; freshControl=false; controlling = true; remotePrepared=true; acquiredAt=Date(); showRemoteNotice("正在控制") }
            catch { guard remoteID == id, version == controlVersion else { return }; remotePrepared=false; let message = error.localizedDescription; if message.hasPrefix("CONTROL_ENDED:") { closeRemote(); showSuccessToast("对方已结束控制", symbol: "info.circle"); return }; showRemoteNotice(message); if message.hasPrefix("CONSENT_") || message.hasPrefix("PERMISSION_") { freshControl=false }; if terminalControlError(message) { controlConflict=true; autoControl=false } }
        }
        remoteControlTask = attempt
        await attempt.value
    }
    func terminalControlError(_ error: String) -> Bool { error.hasPrefix("CONSENT_DENIED:") || error.hasPrefix("CONTROL_ENDED:") || (error.hasPrefix("CONTROL_CONFLICT:") && !error.contains("正在切换控制") && !error.contains("正在连接该设备的画面")) }
    func release() { queueControlRelease(remoteID) }
    func releaseAll() { for window in remoteModels.values { window.release() }; queueControlRelease(nil) }
    private func queueControlRelease(_ id: String?) {
        resumeRemote=false; autoControl = false; fallbackAccepted = false; controlVersion += 1; controlling = false
        controlConflict = false; clearRemoteNotice()
        let prior = controlReleaseTask
        controlReleaseTask = Task { @MainActor in await prior?.value; _ = try? await call("release", id.map { ["id": $0] } ?? [:]) }
    }
    func inputMode(_ id: String) -> String { ((state["peers"] as? [[String: Any]] ?? []).first { $0["id"] as? String == id }?["capabilities"] as? [String: Any])?["inputMode"] as? String ?? "" }
    func confirmFallback() -> Bool {
        showingInputModeDialog = true; defer { showingInputModeDialog = false }
        let alert = NSAlert(); alert.messageText = L("使用无障碍备用控制？")
        alert.informativeText = L("此手机尚未启用 Root / ADB 增强控制。备用模式支持点击、长按和滑动；拖动会在松开鼠标后执行，悬停、游戏和复杂快捷键受限。此旧版手机请升级到 0.3.9 并启用 ADB / Root 输入助手。\n\n可在设备菜单选择「ADB 键鼠授权」开启增强控制。")
        alert.addButton(withTitle: L("使用备用模式")); alert.addButton(withTitle: L("取消")); return alert.runModal() == .alertFirstButtonReturn
    }
    func inputTarget(_ id: String) -> [String:Any]? {
        let transport = state["inputTransport"] as? [String:Any]
        return (transport?["targets"] as? [[String:Any]])?.first { $0["id"] as? String == id }
    }
    func bluetoothPreferred(_ id: String) -> Bool {
        let target = inputTarget(id)
        let readiness = target?["readiness"] as? [String:String]
        return target?["preference"] as? String != "network_only" && readiness?["bluetooth"] == "ready"
    }
    var inputTargetTitle: String {
        guard let id = state["active"] as? String, !id.isEmpty else { return L("本机") }
        let target = inputTarget(id)
        let name = target?["name"] as? String ?? devices.first { $0.id == id }?.name ?? L("远端设备")
        let channel = target?["active"] as? String == "bluetooth" ? "蓝牙" : "网络"
        return name + " · " + L(channel)
    }
    func switchControl(_ device: Device) {
        let fallback = device.platform == "android" && inputMode(device.id) == "accessibility-limited" && !bluetoothPreferred(device.id)
        if fallback && !confirmFallback() { return }
        perform("control", ["id": device.id, "capture": true, "newSession": true, "fallbackAccepted": fallback])
    }
    func showAdb(_ device: Device) { sidebarPage = "adb"; permissionsVisible = false; adbDevice = device; (appDelegate)?.showMain() }
    func removeDevice(_ device: Device) {
        let alert=NSAlert(); alert.messageText=L("移出设备？"); alert.informativeText=LF("将 {0} 移出组。该设备需要重新配对，其他离线成员会保留身份。", device.name); alert.addButton(withTitle:L("移出")); alert.addButton(withTitle:L("取消"))
        if alert.runModal() == .alertFirstButtonReturn { perform("device-remove",["id":device.id],success:"设备已移出组") }; selected=nil
    }
    var controlledBy: String? {
        let owner = state["owner"] as? String ?? ""
        guard let id = owner.isEmpty ? (state["viewers"] as? [String])?.first : owner, !id.isEmpty else { return nil }; return devices.first { $0.id==id }?.name ?? "其他设备"
    }
    func migrateStartup() {
        if SMAppService.mainApp.status == .enabled { setStartup(true, openSettings: false) }
    }
    func setStartup(_ enabled: Bool, openSettings: Bool = true) {
        let agent = Self.startupAgent
        let legacy = SMAppService.mainApp
        defer { startupEnabled = Self.startupRegistered }
        do {
            if enabled && agent.status != .enabled && agent.status != .requiresApproval {
                try agent.register()
            }
            if legacy.status == .enabled || legacy.status == .requiresApproval { try legacy.unregister() }
            if !enabled && (agent.status == .enabled || agent.status == .requiresApproval) { try agent.unregister() }
            if enabled && agent.status == .requiresApproval {
                if openSettings { SMAppService.openSystemSettingsLoginItems() }
                notice = "请在系统登录项中允许 LanLink"
            }
        } catch { notice = error.localizedDescription }
    }
    func refreshRequests() {
        if appDelegate?.waitingForFirstOpen == true { return }
        let access=state["accessNotice"] as? [String:Any]
        if let current=accessController, !current.ended, !current.completing, current.requestID != access?["requestId"] as? String { current.showEnded("授权请求已结束，请重新请求或返回设备列表。") }
        if let access, let id = access["requestId"] as? String {
            if let current = accessController, current.ended, current.requestID != id { current.end() }
            if accessController == nil, lastAccess != id { lastAccess = id; accessController = AccessController(model: self, request: access) }
        }
        let guide = state["adbGuide"] as? [String:Any]
        if let current = adbGuide, current.requestID != guide?["requestId"] as? String { current.end() }
        if let guide, let id = guide["requestId"] as? String, adbGuide == nil, lastAdbGuide != id { lastAdbGuide=id; adbGuide=AdbGuideController(model:self,request:guide) }
        if let fallback = state["fallbackNotice"] as? [String: Any], !handlingFallback {
            handlingFallback = true
            Task {
                let accepted = confirmFallback()
                do {
                    _ = try await call("fallback-dismiss")
                    if let id = fallback["id"] as? String, let window = remoteModels[id] { window.controlling = false; window.fallbackAccepted = accepted; window.autoControl = accepted; window.freshControl = true; if accepted { window.remoteWindow?.makeKeyAndOrderFront(nil) } }
                    else if accepted { _ = try await call("control", ["id": fallback["id"] ?? "", "edge": fallback["edge"] ?? "", "capture": fallback["capture"] ?? false, "newSession": true, "fallbackAccepted": true]) }
                } catch { notice = error.localizedDescription }
                handlingFallback = false
            }
        }
        refreshAdbAuthorization()
        let requests = state["consentRequests"] as? [[String: Any]] ?? []
        if let alert = consentAlert, !requests.contains(where: { $0["requestId"] as? String == consentRequest }) { alert.window.sheetParent?.endSheet(alert.window, returnCode: .cancel); consentAlert = nil }
        if consentAlert == nil, let request = requests.first, let main = (appDelegate)?.mainWindow, main.attachedSheet == nil {
            let alert = NSAlert(); alert.messageText = L("设备权限请求"); alert.informativeText = LF("{0} 请求恢复这台 Mac 上受限的功能，可在高级选项中调整。", request["name"] as? String ?? L("设备"))
            alert.addButton(withTitle: L("同意并记住")); alert.addButton(withTitle: L("暂不允许"))
            let keys = request["permissions"] as? [String] ?? ["input", "screen", "clipboard", "shutdown"]
            let names = keys.map { permissionTitles[$0] ?? $0 }
            let stack = NSStackView(); stack.orientation = .vertical; stack.alignment = .leading; stack.spacing = 12
            let checks = names.map { name -> NSButton in let b = NSButton(checkboxWithTitle: L(name), target: nil, action: nil); b.state = .on; b.isHidden=false; stack.addArrangedSubview(b); return b }
            let disclosure=ConsentDisclosure(alert:alert,stack:stack,checks:checks);self.disclosure=disclosure;let advanced=NSButton(title:L("高级选项"),target:disclosure,action:#selector(ConsentDisclosure.toggle));stack.insertArrangedSubview(advanced,at:0);
            stack.frame = NSRect(x: 0, y: 0, width: 340, height: CGFloat(32 + 32 * keys.count)); alert.accessoryView = stack; consentAlert = alert; consentRequest = request["requestId"] as? String ?? ""
            main.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps: true)
            alert.beginSheetModal(for: main) { [weak self] response in Task { @MainActor in
                guard let self else { return }
                let permissions = Dictionary(uniqueKeysWithValues: zip(keys, checks.map { $0.state == .on }))
                do { _ = try await self.call("consent-decide", ["id": request["id"] ?? "", "requestId": request["requestId"] ?? "", "accepted": response == .alertFirstButtonReturn, "permissions": permissions]) } catch { self.notice = error.localizedDescription }
                self.consentAlert = nil
            } }
        }
        if let request=state["permissionNotice"] as? [String:Any], request["explicit"] as? Bool == true {
            let id=request["requestId"] as? String ?? ""
            if id != permissionGuideShownId { firstDevicePermissionGuide=false;permissionGuideShownId=id;specificPermissionRequest=request;appDelegate?.showMain();specificPermissionGuide=true }
        } else if state["permissionNotice"] is [String: Any], !firstDevicePermissionGuide { appDelegate?.showMain(); firstDevicePermissionGuide = true }
        else if state["permissionNotice"] == nil { specificPermissionGuide=false }
        let hidGuide = (state["inputTransport"] as? [String:Any])?["guide"] as? [String:Any]
        if let request = hidGuide, let id = request["requestId"] as? String, id != hidGuideShownId {
            hidGuideShownId = id
            hidGuideRequest = request
            appDelegate?.showMain()
            hidGuidePresented = true
        } else if hidGuide == nil { hidGuidePresented = false }

    }
    func endAdbAuthorization() {
        let alert = adbAuthorizedAlert; adbAuthorizedAlert = nil; adbAuthorizedRequest = ""
        if let alert { alert.window.sheetParent?.endSheet(alert.window, returnCode: .cancel) }
    }
    func refreshAdbAuthorization() {
        let request = state["adbAuthorization"] as? [String: Any], id = (state["adbAuthorization"] as? [String: Any])?["requestId"] as? String ?? ""
        if adbAuthorizedAlert != nil, adbAuthorizedRequest != id { endAdbAuthorization() }
        guard let request, !id.isEmpty, adbAuthorizedAlert == nil, !seenAdbAuthorizations.contains(id), let main = appDelegate?.mainWindow, main.attachedSheet == nil else { return }
        let alert = NSAlert(); alert.alertStyle = .informational; alert.messageText = L("设备已授权")
        alert.informativeText = (request["name"] as? String ?? L("设备")) + "\n\n" + L("设备已授权，已经可以正常使用。")
        alert.addButton(withTitle: L("确认")); adbAuthorizedAlert = alert; adbAuthorizedRequest = id; seenAdbAuthorizations.insert(id)
        appDelegate?.showMain(); NSApp.activate(ignoringOtherApps: true)
        alert.beginSheetModal(for: main) { [weak self, weak alert] _ in Task { @MainActor in
            guard let self, let alert, self.adbAuthorizedAlert === alert else { return }
            self.adbAuthorizedAlert = nil; self.adbAuthorizedRequest = ""
            do { _ = try await self.call("adb-authorization-dismiss", ["requestId": id]) } catch { self.notice = error.localizedDescription }
        } }
    }
    func closeRemote() {
        guard let primary else { for window in Array(remoteModels.values) { window.closeRemote() }; return }
        let id = remoteID; remoteOpenVersion += 1; let teardown = tearDownRemote()
        if let id { primary.remoteClosed(self, id: id, teardown: teardown) }
    }
    @discardableResult private func tearDownRemote() -> Task<Void, Never>? {
        clearRemoteNotice()
        guard let id = remoteID else { return remoteTeardown }
        remoteDock.stop()
        let oldWindow = remoteWindow, oldStream = remoteTask, oldInput = inputTail, oldControl = remoteControlTask, oldRelease = controlReleaseTask, prior = remoteTeardown
        remoteMetrics?.cancel(); remoteMetrics=nil; remoteFrameTimes=[]; remoteFPS=0
        oldWindow?.saveFrame(usingName:"LanLink.Remote."+id)
        resumeRemote=false; autoControl=false; fallbackAccepted=false; controlVersion += 1; controlling=false; remotePrepared=false
        remoteSurface?.stopMetal()
        remoteSurface?.latestMove=nil; remoteSurface?.held=false; remoteSurface=nil
        oldStream?.cancel(); remoteTask=nil; remoteID=nil; remoteWindow=nil; screen=nil; inputTail=nil
        oldWindow?.orderOut(nil); oldWindow?.close()
        let teardown = Task { @MainActor in
            await prior?.value
            _ = try? await call("adb-guide-cancel", ["id": id])
            _ = try? await call("access-cancel", ["id": id])
            _ = try? await call("stream-close", ["id": id])
            await oldControl?.value; await oldInput?.value; await oldStream?.value; await oldRelease?.value
            _ = try? await call("release", ["id": id])
        }
        remoteTeardown = teardown
        return teardown
    }
    func sendInput(_ event: [String: Any]) {
        remoteDock.used()
        guard controlling, let id = remoteID else { return }; let prior = inputTail; let version = controlVersion
        inputTail = Task { await prior?.value; guard controlling, remoteID == id, version == controlVersion else { return }; do { _ = try await call("input", ["id": id, "input": event]) } catch { guard remoteID == id, version == controlVersion else { return }; let message = error.localizedDescription; if message.hasPrefix("CONTROL_ENDED:") { closeRemote(); showSuccessToast("对方已结束控制", symbol: "info.circle"); return }; showRemoteNotice(message); recoveringInput=true; controlling=false; remotePrepared=false; if terminalControlError(message) { autoControl=false; controlConflict=true }; _ = try? await call("release", ["id": id]); recoveringInput=false } }
    }
    func quit() {
        guard !closing else { return }; closing = true; poll?.cancel(); for window in remoteModels.values { window.remoteTask?.cancel() }; successToastTask?.cancel(); try? input.fileHandleForWriting.close()
        Task { for _ in 0..<150 { if process?.isRunning != true { NSApp.reply(toApplicationShouldTerminate: true); return }; try? await Task.sleep(nanoseconds: 100_000_000) }; process?.terminate(); NSApp.reply(toApplicationShouldTerminate: true) }
    }
}

enum PairingCode {
    static func normalized(_ text: String) -> String { text.filter { !$0.isWhitespace } }
    static func valid(_ text: String) -> Bool { text.count == 8 && text.allSatisfy { $0 >= "0" && $0 <= "9" } }
}

struct GlobalNoticeView: View {
    @ObservedObject var model: Model
    var body: some View {
        let text = model.globalMessage
        if !text.isEmpty {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: model.needsServiceRecovery ? "exclamationmark.triangle.fill" : "info.circle")
                Text(Model.displayMessage(text)).font(.callout).fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading).accessibilityIdentifier("globalStatus")
                if model.needsServiceRecovery {
                    Button(L(model.serviceRestarting ? "正在重启…" : "重启设备服务")) { Task { await model.restartService() } }.disabled(model.serviceRestarting)
                } else if model.shutdownNotice.isEmpty {
                    Button { model.notice = "" } label: { Image(systemName: "xmark") }.buttonStyle(.plain).accessibilityLabel(L("关闭提示"))
                }
            }.padding(12).background(model.needsServiceRecovery ? Palette.warning.opacity(0.12) : Palette.canvas, in: RoundedRectangle(cornerRadius: 12))
        }
    }
}

struct MemberPermissionsView: View {
    @ObservedObject var model: Model
    let device: Device
    @Environment(\.dismiss) private var dismiss
    @State private var grants: [String: Bool] = [:]
    @State private var busy = false
    @State private var message = "修改后点击保存，仅影响此设备访问本机。"
    private let keys = permissionOrder
    @State private var initial: [String: Bool] = [:]
    private let names = ["input": "控制本机键盘与鼠标", "screen": "查看本机屏幕", "clipboard": "共享本机剪贴板与文件", "shutdown": "请求本机关机", "audio":"扬声器转发 · 将本机播放的声音发给对方"]
    func load() {
        let saved = (model.state["deviceGrants"] as? [String: [String: Bool]])?[device.id]
        grants = Dictionary(uniqueKeysWithValues: keys.map { ($0, saved?[$0] ?? (saved == nil || $0 == "audio")) })
        initial = grants
    }
    func save(revoke: Bool = false) async {
        guard !busy else { return }; busy = true; defer { busy = false }
        do {
            let result: [String: Any]
            if revoke { result = try await model.call("consent-revoke", ["id": device.id]); grants = Dictionary(uniqueKeysWithValues: keys.map { ($0, false) }) }
            else {
                let changes = grants.filter { initial[$0.key] != $0.value }
                guard !changes.isEmpty else { message = "权限未更改"; return }
                result = try await model.call("consent-set", ["id": device.id, "permissions": changes])
            }
            initial = grants
            let fallback = revoke ? "已撤销此设备对本机的全部权限，重连后仍保持撤销。" : "权限已保存，仅对“" + device.name + "”生效。"
            message = model.presentOperationResult(result, success: fallback)
            await model.refresh()
        } catch { message = Model.readableMessage(error.localizedDescription) }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(L("管理此设备对本机的权限")).font(.title2)
            Text(LF("“{0}” → 这台 Mac", device.name)).font(.headline)
            Text(L("这些开关决定对方能对本机做什么。恢复权限需在本机保存；本机系统权限和全局功能开关仍需开启。离线设备同样可以管理。")).font(.callout).foregroundStyle(.secondary)
            ForEach(keys, id: \.self) { key in
                Toggle(L(names[key] ?? key), isOn: Binding(get: { grants[key] == true }, set: { grants[key] = $0; message = "有未保存的权限修改" })).disabled(busy)
            }
            Text(Model.displayMessage(message)).font(.callout).fixedSize(horizontal: false, vertical: true).accessibilityIdentifier("memberPermissionStatus")
            if model.needsServiceRecovery {
                Button(L(model.serviceRestarting ? "正在重启…" : "重启设备服务")) { Task { await model.restartService() } }.disabled(model.serviceRestarting || busy)
            }
            HStack {
                Button(L("全部撤销")) { Task { await save(revoke: true) } }.disabled(busy)
                Button(L("允许所列权限")) { for key in keys { grants[key] = true }; message = "点击保存，允许此设备访问本机所选功能。" }.disabled(busy)
                Spacer(); Button(L("关闭")) { dismiss() }.disabled(busy)
                Button(L(busy ? "正在保存…" : "保存权限")) { Task { await save() } }.disabled(busy)
            }
        }.padding(28).frame(width: 560).background(Palette.surface).buttonStyle(FlatButtonStyle()).toggleStyle(.switch)
            .interactiveDismissDisabled(busy).onAppear { load() }
    }
}

struct SidebarItem: View {
    let title: String; let icon: String; let selected: Bool
    var expanded: Bool? = nil
    let action: () -> Void
    private static let arrow = AdbSvg(asset: "sidebar-chevron.svg").paths.first?.0
    @State private var hovering = false
    var body: some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Label(L(title), systemImage: icon)
                if let expanded, let arrow = Self.arrow {
                    Spacer(minLength: 0)
                    arrow.stroke(style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round))
                        .frame(width: 16, height: 16)
                        .rotationEffect(.degrees(expanded ? 90 : 0))
                }
            }.padding(.horizontal, 12).padding(.vertical, 11)
                .frame(maxWidth: .infinity, alignment: .leading)
                .foregroundStyle(selected ? Palette.accent : hovering ? Palette.ink : Palette.muted)
                .background(selected ? Palette.accent.opacity(0.14) : hovering ? Palette.card.opacity(0.78) : Color.clear, in: RoundedRectangle(cornerRadius: 12))
                .contentShape(RoundedRectangle(cornerRadius: 12))
        }.buttonStyle(.plain).onHover { hovering = $0 }
    }
}

struct Glass: NSViewRepresentable {
    var material: NSVisualEffectView.Material = .sidebar
    var mode: NSVisualEffectView.BlendingMode = .behindWindow
    func makeNSView(context: Context) -> NSVisualEffectView { let view = NSVisualEffectView(); view.material = material; view.blendingMode = mode; view.state = .active; return view }
    func updateNSView(_ view: NSVisualEffectView, context: Context) { }
}
extension Device {
    var layoutDeviceType: String { platform == "win32" ? "Windows" : platform == "darwin" ? "Mac" : platform == "android" ? "Android" : platform == "bluetooth" ? L("蓝牙设备") : L("未知") }
    var layoutOnlineStatus: String {
        if !online { return "离线" }
        if local || external { return "在线" }
        switch access["status"] as? String { case "在线": return "在线"; case "未授权", "有限授权": return "未授权"; default: return "未就绪" }
    }
}
struct DeviceTile: View {
    @ObservedObject var model: Model; let device: Device; var compact = false; var canvasSize: CGSize?
    @State private var actionsVisible = false
    @GestureState private var draggingTile = false
    @State private var stripFrame = CGRect.null
    var isLayoutMaster: Bool { device.id == model.masterID }
    var detail: String { device.external ? model.externalStatus(device) : device.id == model.masterID ? (device.local ? "本机 · 主设备" : (device.online ? "主设备" : "主设备 · 离线")) : device.local ? "本机" : model.state["active"] as? String == device.id ? (device.transport=="USB + 局域网" ? "融合控制中":"正在控制") : device.online ? (device.access["status"] as? String ?? "未就绪") : "离线" }
    var mouseHere: Bool { (model.state["active"] as? String ?? "").isEmpty ? device.local : model.state["active"] as? String == device.id }
    var borderColor: Color { isLayoutMaster ? Palette.master.opacity(0.65) : model.selected == device.id ? Palette.accent.opacity(0.45) : Palette.line }
    var cardSurface: some View {
        Group { if compact { HStack(spacing: 14) { icon; labels } } else { VStack(spacing: canvasSize == nil ? 8 : 4) { badges; icon; labels } } }
            .padding(canvasSize == nil ? (compact ? 16 : 14) : 10)
            .frame(width: canvasSize?.width ?? (compact ? 212 : device.platform == "android" ? 164 : 248),
                   height: canvasSize?.height ?? (compact ? 78 : device.platform == "android" ? 170 : 148))
            .background(device.local ? Palette.accent.opacity(0.075) : Palette.card, in: RoundedRectangle(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 16).stroke(borderColor))
    }
    var badges: some View {
        HStack(spacing: 4) {
            if isLayoutMaster {
                Text(L("主设备")).foregroundStyle(Palette.master).padding(.horizontal, 6).padding(.vertical, 3)
                    .background(Palette.master.opacity(0.08), in: Capsule()).accessibilityIdentifier("layoutMasterBadge")
            }
            if mouseHere {
                Label(L("鼠标在此"), systemImage: "cursorarrow").foregroundStyle(Palette.accent).padding(.horizontal, 6).padding(.vertical, 3)
                    .background(Palette.accent.opacity(0.08), in: Capsule()).accessibilityIdentifier("layoutMouseBadge")
            }
        }.font(.system(size: 10)).lineLimit(1).minimumScaleFactor(0.75).frame(minHeight: 20).allowsHitTesting(false)
    }
    var body: some View {
        cardSurface.contentShape(RoundedRectangle(cornerRadius: 16)).onTapGesture {
                model.selected = device.id; actionsVisible = true
            }
            .background {
                if compact {
                    GeometryReader { geo in
                        Color.clear.onChange(of:geo.frame(in:.named("deviceLayout")),initial:true) { _, frame in stripFrame=frame }
                    }
                }
            }
            .accessibilityIdentifier("layoutDevice-" + device.id)
            .accessibilityHint(L("点击设备查看操作"))
            .popover(isPresented: Binding(get: { actionsVisible && model.selected == device.id }, set: { actionsVisible = $0; if !$0 { model.selected = nil } })) { DeviceQuickActions(model: model, device: device).padding(16).frame(width: 280).background(Glass(material: .popover, mode: .withinWindow)) }
            .contextMenu { DeviceActions(model: model, device: device) }
            .simultaneousGesture(DragGesture(minimumDistance: 6, coordinateSpace: .named("deviceLayout"))
                .updating($draggingTile) { _, active, _ in active = true }
                .onChanged { value in
                    actionsVisible = false; model.selected = nil
                    if compact && model.layoutDragID != device.id && (stripFrame.isNull || stripFrame.contains(value.location)) { return }
                    model.layoutDragPoint = value.location
                    if model.layoutDragID != device.id { model.layoutDragID = device.id }
                }
                .onEnded { value in model.finishLayoutDrag(value.location) })
            .onChange(of: draggingTile) { _, active in
                if !active && model.layoutDragID == device.id { model.layoutDragID = nil }
            }
            .onDrop(of:[UTType.fileURL],delegate:DeviceFileDrop(model:model,device:device))
    }
    var icon: some View { Image(systemName: device.symbol).font(.system(size: canvasSize != nil ? 20 : compact ? 24 : 30, weight: .light)).foregroundStyle(Palette.accent).frame(width: 36, height: canvasSize != nil ? 22 : 32) }
    var statusColor:Color {if device.external { return model.state["active"] as? String == device.id ? Palette.accent : device.online ? Palette.success : Palette.muted };switch detail {case "在线":return Palette.success;case "未就绪":return Palette.warning;case "未授权":return Palette.danger;case "有限授权":return Palette.master;case "正在控制","融合控制中":return Palette.accent;default:return Palette.muted}}
    var labels: some View {
        VStack(alignment: compact ? .leading : .center, spacing: canvasSize == nil ? 6 : 4) {
            Text(device.name).font(.system(size: canvasSize == nil ? 14 : 13, weight: .medium))
                .lineLimit(1).minimumScaleFactor(0.85)
            HStack(spacing: 5) {
                if !device.local { Circle().fill(statusColor).frame(width: 6, height: 6) }
                Text(L(detail)).font(.system(size: canvasSize == nil ? 12 : 11)).foregroundStyle(statusColor)
                    .lineLimit(1).minimumScaleFactor(0.85)
            }.fixedSize(horizontal: false, vertical: true)
        }
    }
}
struct DeviceActions: View {
    @ObservedObject var model: Model; let device: Device
    @State private var relativeID = ""
    var anchors: [Device] { model.devices.filter { $0.id != device.id && model.layoutPositions[$0.id] != nil } }
    var anchorID: String { anchors.contains(where: { $0.id == relativeID }) ? relativeID : anchors.first(where: { $0.id == model.masterID })?.id ?? anchors.first?.id ?? "" }
    var deviceType: String { device.layoutDeviceType }
    var onlineStatus: String { device.layoutOnlineStatus }
    func feature(_ title:String,_ keys:[String],_ action:@escaping ()->Void)->some View { Button(L(title)){model.feature(device,keys,action)}.foregroundStyle(model.restricted(device,keys) ? Color.gray : Color.primary) }
    var body: some View { VStack(alignment: .leading, spacing: 12) {
        Text(device.name).font(.headline)
        if !device.local && device.online && device.access["status"] as? String == "未就绪" {
            Text(L("已连接到组，部分功能仍需准备。请在对方设备检查应用开关和系统权限。"))
                .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            Button(L("查看未就绪原因")) { model.selected = nil; model.sidebarPage = "permissions"; model.permissionsVisible = true }
        }
        Divider()
        if ["darwin", "win32"].contains(device.platform) {
            Button(L(device.id == model.masterID ? "主控电脑" : "设为主控电脑")) {
                model.selected = nil; Task { await model.chooseLayoutMaster(device) }
            }.disabled(device.id == model.masterID || model.layoutMasterSaving)
        }
        if device.external {
            Text(model.externalStatus(device)).font(.caption).foregroundStyle(.secondary)
            Button(L("切换键鼠到此设备")) { model.switchControl(device); model.selected = nil }.disabled(!device.online)
            Divider()
            Button(L("移除蓝牙设备…")) { model.removeExternal(device) }
        } else if device.local {
            Button(L("返回本机键鼠")) { model.releaseAll(); model.selected = nil }
            Button(L("取消关机")) { model.perform("cancel-shutdown"); model.selected = nil }.disabled(model.state["shutdownAt"] == nil || model.state["shutdownAt"] is NSNull)
        } else {
            Group {
                Button(L("设备详情与权限")) { model.selected = nil; model.sidebarPage = "permissions"; model.permissionsVisible = true }
                feature("切换键鼠到此设备",["input"]) { model.switchControl(device); model.selected = nil }

                feature("粘贴共享内容",["input","clipboard"]) { model.perform("device-paste", ["id": device.id]); model.selected = nil }
                feature("发送文件…",["clipboard"]) { model.selected = nil; model.sendFiles(device) }
            }.disabled(!device.online)
            Divider()
            Button(L("移出设备…")) { model.removeDevice(device) }
            if device.platform != "android" { Divider(); feature("关机…",["shutdown"]) { model.selected = nil; model.shutdown(device) }.disabled(!device.online); Button(L("取消关机")) { model.perform("cancel-shutdown", ["id": device.id]) }.disabled(!device.online) }
        }
        Divider()
        DisclosureGroup(L("调整方位")) {
            VStack(spacing: 8) {
                if anchors.isEmpty {
                    Button(L("放到中心")) { model.place(device.id, at: SharedLayoutCell(x: 0, y: 0)); model.selected = nil }
                } else {
                    Picker(L("相对设备"), selection: Binding(get: { anchorID }, set: { relativeID = $0 })) { ForEach(anchors) { Text($0.name).tag($0.id) } }
                    direction("top", "↑ 上方")
                    HStack { direction("left", "← 左侧"); Spacer(); direction("right", "右侧 →") }
                    direction("bottom", "↓ 下方")
                }
            }.padding(.vertical, 8)
        }
        Button(L("移出布局")) { model.removeLayout(device.id); model.selected = nil }.disabled(model.layoutPositions[device.id] == nil)
    }.buttonStyle(.plain) }
    func direction(_ edge: String, _ title: String) -> some View {
        Button(L(title)) { model.place(device.id, edge, relativeTo: anchorID); model.selected = nil }
            .disabled(model.layoutPositions[anchorID]?.adjacent(edge) == nil)
            .padding(8).background(Color.gray.opacity(0.05), in: RoundedRectangle(cornerRadius: 10))
    }
}
struct DeviceQuickActions: View {
    @ObservedObject var model: Model; let device: Device
    var statusColor: Color { switch device.layoutOnlineStatus { case "在线": return Palette.success; case "未授权": return Palette.danger; case "未就绪": return Palette.warning; default: return Palette.muted } }
    func action(_ title: String, subtitle: String = "", icon: String, primary: Bool = false, _ perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            HStack(spacing: 10) {
                Image(systemName: icon).font(.system(size: 17, weight: .medium)).foregroundStyle(Palette.accent)
                    .frame(width: 36, height: 36).background(Palette.accent.opacity(0.08), in: RoundedRectangle(cornerRadius: 9))
                VStack(alignment: .leading, spacing: 3) {
                    Text(L(title)).font(.system(size: 13, weight: .semibold)).foregroundStyle(primary ? Palette.accent : Color.primary)
                    if !subtitle.isEmpty { Text(L(subtitle)).font(.caption).foregroundStyle(.secondary) }
                }.frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: "chevron.right").font(.system(size: 10, weight: .semibold)).foregroundStyle(.secondary)
            }.padding(10).background(primary ? Palette.accent.opacity(0.10) : Palette.card, in: RoundedRectangle(cornerRadius: 11))
             .overlay(RoundedRectangle(cornerRadius: 11).stroke(Palette.line))
        }.buttonStyle(.plain)
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(L("设备类型：")).font(.system(size: 10)).foregroundStyle(.secondary)
                    Label(device.layoutDeviceType, systemImage: device.symbol).font(.system(size: 14, weight: .semibold)).accessibilityIdentifier("layoutDeviceType")
                }
                Spacer()
                VStack(alignment: .leading, spacing: 6) {
                    Text(L("在线状态：")).font(.system(size: 10)).foregroundStyle(.secondary)
                    HStack(spacing: 6) { Circle().fill(statusColor).frame(width: 6, height: 6); Text(L(device.layoutOnlineStatus)).font(.system(size: 13)) }
                        .foregroundStyle(statusColor).accessibilityIdentifier("layoutDeviceStatus")
                }
            }.padding(.horizontal, 2)
            Divider()
            VStack(spacing: 8) {
                action("控制鼠标：", subtitle: device.local ? "设备鼠标" : device.external ? "蓝牙键鼠控制" : "远程鼠标控制", icon: "cursorarrow") {
                    model.selected = nil
                    if device.local { model.releaseAll() } else if device.external { model.switchControl(device) } else { model.feature(device, ["input"]) { model.switchControl(device) } }
                }.disabled(!device.local && !device.online).accessibilityIdentifier("layoutMouseAction")
                if device.external {
                    Text(model.externalStatus(device)).font(.caption).foregroundStyle(.secondary).frame(maxWidth: .infinity, alignment: .leading)
                    action("移除蓝牙设备…", icon: "trash") {
                        model.selected = nil; model.removeExternal(device)
                    }.accessibilityIdentifier("layoutExternalRemove")
                }
                if !device.local && !device.external {
                    action("桌面控制", icon: "display") {
                        model.selected = nil
                        model.feature(device, ["input","screen"]) { model.openRemote(device) }
                    }.disabled(!device.online).accessibilityIdentifier("layoutRemoteAction")
                }
                if !device.external {
                    action("发送文件…", icon: "paperplane") {
                        model.selected = nil; model.feature(device, ["clipboard"]) { model.sendFiles(device) }
                    }.disabled(device.local || !device.online).help(device.local ? L("请选择远程设备发送文件") : L("发送文件…")).accessibilityIdentifier("layoutFileAction")
                }
                if device.id != model.masterID && !device.external {
                    action("设置此设备为键鼠主设备", icon: "keyboard", primary: true) {
                        model.selected = nil; Task { await model.chooseLayoutMaster(device) }
                    }.disabled(!["darwin", "win32"].contains(device.platform) || model.layoutMasterSaving)
                     .help(device.platform == "android" ? L("Android 暂不支持作为键鼠主设备") : L("设置此设备为键鼠主设备")).accessibilityIdentifier("layoutMasterAction")
                }
            }
        }
    }
}
// The marker spans the canvas, so its point stays in canvas coordinates even
// after scrolling. Native clip-view bounds also handle devices at grid limits.
struct LayoutScrollCenter: NSViewRepresentable {
    let point: CGPoint?; let request: Int
    final class CenteringView: NSView {
        override var isFlipped: Bool { true }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }
        var point: CGPoint?; var request = 0; var completedRequest: Int?
        override func viewDidMoveToWindow() { super.viewDidMoveToWindow(); centerIfNeeded() }
        override func layout() { super.layout(); centerIfNeeded() }
        func centerIfNeeded() {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.window != nil, self.completedRequest != self.request,
                      let point = self.point, let scroll = self.enclosingScrollView, let document = scroll.documentView else { return }
                let clip = scroll.contentView
                guard self.bounds.width > 0, self.bounds.height > 0, clip.bounds.width > 0, clip.bounds.height > 0 else { return }
                let target = self.convert(point, to: document)
                let bounds = clip.constrainBoundsRect(NSRect(x: target.x - clip.bounds.width / 2, y: target.y - clip.bounds.height / 2, width: clip.bounds.width, height: clip.bounds.height))
                self.completedRequest = self.request
                clip.scroll(to: bounds.origin); scroll.reflectScrolledClipView(clip)
            }
        }
    }
    func makeNSView(context: Context) -> CenteringView { CenteringView() }
    func updateNSView(_ view: CenteringView, context: Context) { view.point = point; view.request = request; view.centerIfNeeded() }
}
struct LayoutCanvas: View {
    @ObservedObject var model: Model
    @Environment(\.accessibilityReduceMotion) var reduceMotion
    @State private var centerRequest = 0
    var body: some View { GeometryReader { viewport in
        let positions = model.layoutPositions
        let layout = SharedLayoutGeometry(size: viewport.size, cells: Array(positions.values))
        let viewportFrame = viewport.frame(in: .named("deviceLayout"))
        let local = model.devices.first { $0.local }
        let localCell = local.flatMap { positions[$0.id] }
        ScrollView([.horizontal, .vertical]) {
            ZStack {
                // Dragging empty canvas moves the viewport; device tiles sit above it.
                LayoutPanSurface()
                Canvas { ctx, _ in
                    for x in layout.minX...layout.maxX { for y in layout.minY...layout.maxY {
                        let point = layout.point(SharedLayoutCell(x: x, y: y))
                        let rect = CGRect(x: point.x - layout.step.width / 2 + 4, y: point.y - layout.step.height / 2 + 4, width: layout.step.width - 8, height: layout.step.height - 8)
                        ctx.stroke(Path(roundedRect: rect, cornerRadius: 12), with: .color(Palette.accent.opacity(0.10)), style: StrokeStyle(lineWidth: 1, dash: [3, 5]))
                    } }
                }.allowsHitTesting(false)
                TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduceMotion || (model.state["active"] as? String ?? "").isEmpty)) { timeline in
                  Canvas { ctx, _ in
                    let ids = positions.keys.sorted()
                    for (index, id) in ids.enumerated() {
                        guard let cell = positions[id], id != model.layoutDragID else { continue }
                        for otherID in ids.dropFirst(index + 1) {
                            guard let other = positions[otherID], otherID != model.layoutDragID, abs(cell.x - other.x) + abs(cell.y - other.y) == 1 else { continue }
                            let first = model.devices.first { $0.id == id }, second = model.devices.first { $0.id == otherID }
                            let fusion = first?.transport == "USB + 局域网" || second?.transport == "USB + 局域网"
                            let active = model.state["active"] as? String == id || model.state["active"] as? String == otherID
                            for offset in fusion ? [CGFloat(-3), CGFloat(3)] : [CGFloat(0)] {
                                let endpoints = layout.connection(cell, other, offset: offset)
                                var line = Path(); line.move(to: endpoints.start); line.addLine(to: endpoints.end)
                                ctx.stroke(line, with: .color(Palette.accent.opacity(first?.online == true && second?.online == true ? 0.35 : 0.15)), lineWidth: 1.5)
                                if active { let phase = reduceMotion ? 0 : timeline.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 0.9) / 0.9; ctx.stroke(line, with: .color(Palette.accent.opacity(0.7)), style: StrokeStyle(lineWidth: 2, dash: [6, 16], dashPhase: -22 * phase)) }
                            }
                        }
                    }
                  }
                }.allowsHitTesting(false)
                ForEach(model.devices) { device in
                    if let cell = positions[device.id] {
                        let origin = layout.point(cell)
                        DeviceTile(model: model, device: device, canvasSize: CGSize(width: 180, height: 112))
                            .scaleEffect(layout.card.width / 180).frame(width: layout.card.width, height: layout.card.height)
                            .position(origin).opacity(model.layoutDragID == device.id ? 0.35 : 1)
                            .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: origin)
                    }
                }
                if positions.isEmpty { Text(L("将上方设备拖入网格，或点击设备调整方位")).font(.caption).foregroundStyle(.secondary) }
            }.frame(width: layout.contentSize.width, height: layout.contentSize.height)
             .background(LayoutScrollCenter(point: localCell.map { layout.point($0) }, request: centerRequest))
             .background(GeometryReader { content in
                 Color.clear.onAppear { model.layoutContentFrame = content.frame(in: .named("deviceLayout")) }
                    .onChange(of: content.frame(in: .named("deviceLayout"))) { _, frame in model.layoutContentFrame = frame }
             })
        }.onAppear { model.layoutCanvasFrame = viewportFrame; model.layoutGeometry = layout }
         .onChange(of: viewportFrame) { _, frame in model.layoutCanvasFrame = frame }
         .onChange(of: layout) { _, value in model.layoutGeometry = value }
         .overlay(alignment: .topTrailing) {
             HStack(spacing: 6) {
                 Button(L("居中")) { centerRequest += 1 }.disabled(localCell == nil).accessibilityIdentifier("layoutCenter")
                 if let local, local.id != model.masterID {
                     Button(L("设置本机为键鼠主设备")) { model.selected = nil; Task { await model.chooseLayoutMaster(local) } }
                         .disabled(model.layoutMasterSaving || !model.serviceReady).accessibilityIdentifier("layoutMakeLocalMaster")
                 }
             }.buttonStyle(.bordered).font(.caption).padding(8)
         }
    } }
}

final class MainAppWindow: NSWindow {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

struct WindowDragArea: NSViewRepresentable {
    var beginDrag: (() -> Void)? = nil
    final class DragView: NSView {
        var beginDrag: (() -> Void)?
        override func mouseDown(with event: NSEvent) {
            let target = window?.parent ?? window
            if event.clickCount == 2 { target?.zoom(nil) }
            else { beginDrag?(); target?.performDrag(with: event) }
        }
    }
    func makeNSView(context: Context) -> DragView { DragView() }
    func updateNSView(_ view: DragView, context: Context) { view.beginDrag = beginDrag }
}

struct WindowControl: View {
    let title: String; let symbol: String; let color: Color; let action: () -> Void
    @State private var hovering = false
    var body: some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: 8, weight: .bold))
                .foregroundStyle(Color.black.opacity(hovering ? 0.7 : 0))
                .frame(width: 13, height: 13).background(color, in: Circle())
                .frame(width: 24, height: 30).contentShape(Rectangle())
        }.buttonStyle(.plain).onHover { hovering = $0 }.help(L(title)).accessibilityLabel(L(title))
    }
}

struct AppTitleBar: View {
    @ObservedObject var model: Model
    var body: some View {
        HStack(spacing: 0) {
            WindowControl(title: L("关闭窗口"), symbol: "xmark", color: Color(red: 1, green: 0.37, blue: 0.34)) { model.appDelegate?.closeMainWindow() }
            WindowControl(title: L("最小化"), symbol: "minus", color: Color(red: 1, green: 0.74, blue: 0.18)) { model.appDelegate?.mainWindow.miniaturize(nil) }
            WindowControl(title: L("切换全屏"), symbol: "arrow.up.left.and.arrow.down.right", color: Color(red: 0.16, green: 0.79, blue: 0.26)) { model.appDelegate?.mainWindow.toggleFullScreen(nil) }
            WindowDragArea().overlay(Text("LanLink").font(.system(size: 12, weight: .medium)).foregroundStyle(Palette.muted).allowsHitTesting(false))
        }.padding(.horizontal, 14).frame(height: 38)
    }
}

struct HomeSidebar: View {
    @ObservedObject var model: Model
    let navigate: (String) -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var toolsAnimation: Animation? { reduceMotion ? nil : .easeInOut(duration: 0.18) }
    private func revealSettings(_ proxy: ScrollViewProxy) {
        // Scroll only after SwiftUI has measured the expanded menu and footer.
        DispatchQueue.main.async {
            guard model.toolsExpanded else { return }
            withAnimation(toolsAnimation) { proxy.scrollTo("sidebar-settings", anchor: .bottom) }
        }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label("LanLink", systemImage: "square.on.square").font(.title2).padding(.bottom, 18)
            // Reserve the footer's measured height before sizing the navigation viewport.
            ScrollViewReader { proxy in
            ScrollView(.vertical) {
                VStack(alignment:.leading,spacing:14) {
                    SidebarItem(title: L("设备"), icon: "desktopcomputer", selected: model.sidebarPage == "devices" || model.sidebarPage == "pairing") { navigate("devices") }
                    SidebarItem(title: L("暂存文件"), icon: "folder", selected: model.sidebarPage == "staging") { navigate("staging") }
                    SidebarItem(title: L("剪贴板"), icon: "doc.on.clipboard", selected: model.sidebarPage == "clipboard") { navigate("clipboard") }
                    SidebarItem(title: L("音频共享"), icon: "waveform", selected: model.sidebarPage == "audio") { navigate("audio") }
                    VStack(spacing: 0) {
                        SidebarItem(title: L("工具"), icon: "wrench", selected: false, expanded: model.toolsExpanded) { model.toolsExpanded.toggle() }
                        if model.toolsExpanded {
                            VStack(spacing: 6) {
                                SidebarItem(title: L("本组设备权限"), icon: "checkmark.shield", selected: model.sidebarPage == "permissions") { navigate("permissions") }
                                SidebarItem(title: L("安卓授权"), icon: "iphone.gen3.radiowaves.left.and.right", selected: model.sidebarPage == "adb") { navigate("adb") }
                                SidebarItem(title: L("连接质量分析"), icon: "chart.xyaxis.line", selected: model.sidebarPage == "quality") { navigate("quality") }
                                if model.developerOptionsEnabled {
                                    SidebarItem(title: L(model.sharingMicrophone ? "麦克风共享中" : "开发者选项"), icon: "hammer", selected: model.sidebarPage == "developer") { navigate("developer") }
                                }
                            }
                            .padding(.leading, 14).padding(.top, 14)
                            .transition(.offset(y: -6).combined(with: .opacity))
                        }
                    }
                    .clipped()
                    SidebarItem(title: L("设置"), icon: "gearshape", selected: model.sidebarPage == "settings") { navigate("settings") }
                        .id("sidebar-settings")
                }
                .frame(maxWidth:.infinity, alignment:.leading)
                .padding(.bottom, 6)
                .animation(toolsAnimation, value: model.toolsExpanded)
            }
            .scrollIndicators(.visible)
            .onChange(of: model.toolsExpanded) { _, expanded in
                if expanded { revealSettings(proxy) }
            }
            .onChange(of: model.controlledBy) { _, _ in
                if model.toolsExpanded { revealSettings(proxy) }
            }
            .onAppear { if model.toolsExpanded { revealSettings(proxy) } }
            }
            .frame(maxHeight: .infinity)
            if let name = model.controlledBy {
                VStack(alignment: .leading, spacing: 10) {
                    Label(L("正在被控制"), systemImage: "dot.radiowaves.left.and.right").font(.caption.weight(.semibold))
                    Text(LF("{0} 正在操作或查看本机", name)).font(.caption).fixedSize(horizontal: false, vertical: true)
                    Button(L("取消桌面控制")) { model.perform("stop-inbound") }.buttonStyle(FlatButtonStyle())
                }.padding(12).frame(maxWidth: .infinity, alignment: .leading)
                    .fixedSize(horizontal:false, vertical:true)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
                    .overlay(RoundedRectangle(cornerRadius: 16).stroke(Palette.success.opacity(0.20)))
            }
            SidebarItem(title: L("我的设备"), icon: "person.crop.circle", selected: model.sidebarPage == "information") {
                navigate("information")
                model.registerMyDeviceClick()
            }.fixedSize(horizontal:false, vertical:true)
        }.buttonStyle(.plain).padding(16).frame(width: 190).frame(maxHeight: .infinity, alignment: .topLeading)
    }
}

struct Home: View {
    @ObservedObject var model: Model
    var settings: Bool { model.sidebarPage == "settings" }
    func navigate(_ page: String) { model.layoutDragID = nil; model.adbDevice = nil; model.permissionsVisible = page == "permissions"; model.sidebarPage = page }
    var body: some View { ZStack {
        Glass(material: .sidebar)
        VStack(spacing: 0) {
        AppTitleBar(model: model)
        GeometryReader { layout in
        let contentWidth = max(0, layout.size.width - 190 - 16 - 52)
        let contentHeight = max(0, layout.size.height - 16 - 52)
        HStack(spacing: 0) {
        HomeSidebar(model: model, navigate: navigate)
        VStack(alignment: .leading, spacing: 12) {
        ZStack {
            VStack(alignment: .leading, spacing: 18) {
                HStack(spacing:12) { Text(L("设备与布局")).font(.system(size: 26, weight: .semibold)); Spacer();if model.clipboardSettings["showShortcuts"] as? Bool ?? false{HStack(spacing:8){ClipboardQuickButton(upload:true){model.clipboardAction("clipboard-upload")};ClipboardQuickButton(upload:false){model.clipboardAction("clipboard-download")}}}; Button(L("＋ 添加设备")) { navigate("pairing") }.buttonStyle(FlatButtonStyle()) }
                ScrollView(.horizontal) { HStack(spacing: 10) { ForEach(model.devices.filter { $0.local || $0.online }) { d in DeviceTile(model: model, device: d, compact: true).opacity(model.layoutDragID == d.id ? 0.35 : 1) }; if model.devices.contains(where: { !$0.local && !$0.online }) { OfflineDevicesTile(model: model) } }.padding(1) }.frame(height: 82)
                Text(L("同组布局与主设备标识自动同步。点击设备查看操作，拖动设备调整位置，拖动空白处移动画布。")).font(.caption).foregroundStyle(.secondary)
                LayoutCanvas(model: model).padding(10).frame(maxHeight: .infinity).layoutPriority(1).background(Palette.canvas, in: RoundedRectangle(cornerRadius: 20))
                Divider(); HStack { Text(L("键鼠控制：") + model.inputTargetTitle).font(.caption); Spacer(); Button(L("返回本机 · Control + Option + F12")) { model.releaseAll() }.buttonStyle(.plain).font(.caption) }
            }.overlay(alignment: .topLeading) {
                if let id = model.layoutDragID, let device = model.devices.first(where: { $0.id == id }),
                   let layout=model.layoutGeometry {
                    DeviceTile(model:model,device:device,canvasSize:CGSize(width:180,height:112)).cardSurface
                        .scaleEffect(layout.card.width / 180).frame(width:layout.card.width,height:layout.card.height)
                        .position(model.layoutDragPoint)
                        .allowsHitTesting(false).accessibilityHidden(true).transaction { $0.animation = nil }
                }
            }.coordinateSpace(name: "deviceLayout").opacity(settings || model.adbDevice != nil || model.sidebarPage != "devices" ? 0 : 1).allowsHitTesting(!settings && model.adbDevice == nil && model.sidebarPage == "devices").accessibilityHidden(settings || model.adbDevice != nil || model.sidebarPage != "devices")
            SettingsView(model: model, active: settings).opacity(settings && model.adbDevice == nil && !model.permissionsVisible ? 1 : 0).allowsHitTesting(settings && model.adbDevice == nil && !model.permissionsVisible).accessibilityHidden(!settings || model.adbDevice != nil || model.permissionsVisible)
            if model.permissionsVisible { DevicePermissionsView(model: model) }
            if model.sidebarPage == "adb", model.adbDevice == nil { AdbHubView(model: model) }
            if model.sidebarPage=="quality"{ConnectionQualityView(model:model)}
            if model.sidebarPage=="staging"{StagingView(model:model)}
            if model.sidebarPage=="clipboard"{ClipboardHistoryView(model:model)}
            if model.sidebarPage=="audio"{AudioSharingView(model:model)}
            if model.sidebarPage == "information" { InformationView(model: model) }
            if model.sidebarPage == "developer", model.developerOptionsEnabled {
                DeveloperOptionsView(model:model) {
                    Task {
                        do {
                            _ = try await model.call("developer-microphone", ["enabled": false])
                            model.setDeveloperOptionsEnabled(false)
                            navigate("information")
                        } catch { model.notice = error.localizedDescription }
                    }
                }
            }
            if model.sidebarPage == "pairing" { PairingView(model: model) { navigate("devices") } }
            if let device = model.adbDevice { Group { if device.id.isEmpty { LocalAdbAuthorizationView(model:model) } else { AdbAuthorizationView(model:model,device:device) } }.id(device.id) }
        }.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        GlobalNoticeView(model: model)
        }.frame(width: contentWidth, height: contentHeight, alignment: .topLeading).clipped().overlay(alignment: .topTrailing) {
            if !model.successToast.isEmpty {
                let tint = model.successToastSymbol == "exclamationmark.triangle.fill" ? Palette.warning : Palette.accent
                Label(Model.displayMessage(model.successToast), systemImage: model.successToastSymbol)
                    .font(.caption).fixedSize(horizontal: false, vertical: true)
                    .frame(minWidth: 116, maxWidth: 246, alignment: .leading)
                    .padding(.bottom, 8)
                    .overlay(alignment: .bottom) {
                    TimelineView(.animation(minimumInterval: 1.0 / 30)) { _ in
                        GeometryReader { track in
                            let elapsed = ProcessInfo.processInfo.systemUptime - model.toastStartedAt
                            let left = max(0, min(1, 1 - elapsed / model.toastDuration))
                            Capsule().fill(tint.opacity(0.16))
                                .overlay(alignment: .leading) { Capsule().fill(tint).frame(width: track.size.width * left) }
                        }.frame(height: 2)
                    }.accessibilityHidden(true)
                    }
                .padding(.horizontal, 10).padding(.vertical, 7)
                .background(Palette.card, in: RoundedRectangle(cornerRadius: 10))
                .overlay { RoundedRectangle(cornerRadius: 10).strokeBorder(Palette.line.opacity(0.9), lineWidth: 1) }
                .shadow(color: .black.opacity(0.08), radius: 4, y: 2)
                .fixedSize(horizontal: true, vertical: true)
                .padding(.trailing, 10).padding(.top, 46).allowsHitTesting(false)
                .accessibilityIdentifier("successToast")
            }
        }.padding(26).background(Palette.surface.opacity(0.78), in: RoundedRectangle(cornerRadius: 22)).overlay(RoundedRectangle(cornerRadius: 22).stroke(Palette.line.opacity(0.82), lineWidth: 1)).padding(.trailing, 16).padding(.bottom, 16)
    }.frame(width: layout.size.width, height: layout.size.height)
        .sheet(isPresented:$model.specificPermissionGuide) { TargetPermissionGuide(model:model,request:model.specificPermissionRequest).id(model.specificPermissionRequest["requestId"] as? String ?? "") }
        .sheet(isPresented:$model.hidGuidePresented) { HidTargetGuide(model:model, request:model.hidGuideRequest) }
        .sheet(isPresented:$model.offlineDevicesPresented) { OfflineDevicesView(model:model) }
        .sheet(isPresented:$model.externalAddPresented, onDismiss: { model.cancelExternalAdd() }) { ExternalAddGuide(model:model, request:model.externalAddRequest) }
        .sheet(isPresented:$model.permissionTargetReminder) { SwitchDeviceGuideView(name:model.permissionTargetName) }
        .sheet(item: $model.managingDevice) { device in MemberPermissionsView(model: model, device: device) }
        .sheet(isPresented: $model.firstDevicePermissionGuide, onDismiss: {
            model.upgradePermissionKeys = nil
            if let request=model.state["permissionNotice"] as? [String:Any],request["explicit"] as? Bool != true { model.perform("permission-dismiss",["requestId":request["requestId"] ?? ""]) }
        }) { FirstDevicePermissionGuide(model: model) }
        }
        }
    }
    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
    .frame(minWidth: 900, minHeight: 678)
    }
}
struct ClipboardHistoryView: View {
    @ObservedObject var model: Model
    @State private var filter = ""
    var records: [[String:Any]] { (model.clipboardSettings["history"] as? [[String:Any]] ?? []).sorted { ($0["at"] as? Double ?? 0) < ($1["at"] as? Double ?? 0) } }
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(L("剪贴板")).font(.system(size: 26,weight: .semibold))
                Spacer()
                ChatDeviceMenu(names: records.compactMap { $0["name"] as? String }, selected: $filter)
                Button(L("刷新")) { Task { await model.refresh() } }
            }
            Text(L("最近 10 分钟 · 最多 30 条文字记录")).font(.caption).foregroundStyle(Palette.muted)
            let visible = records.filter { filter.isEmpty || ($0["name"] as? String) == filter }
            ChatHistory(latest:visible.last?.masterChoiceID) {
                if records.isEmpty {
                    Text(L("暂无同步记录，复制文字后将在这里出现。")).foregroundStyle(Palette.muted)
                }
                ForEach(visible, id: \.masterChoiceID) { record in clipboardBubble(record) }
            }.id(filter)
        }.buttonStyle(FlatButtonStyle())
    }

    private func clipboardBubble(_ record: [String:Any]) -> some View {
        let source = record["source"] as? String ?? ""
        let mine = !source.isEmpty && source == (model.state["id"] as? String)
        let phone = !mine && model.devices.contains { $0.id == source && $0.platform == "android" }
        let name = mine ? L("本机") : (record["name"] as? String ?? L("设备"))
        let text = record["text"] as? String ?? ""
        return ChatBubble(mine: mine, phone: phone, name: name, timestamp: record["at"] as? Double ?? 0) {
            HStack(spacing: 18) {
                VStack(alignment: .leading,spacing: 6) {
                    ChatMarquee(text: text).textSelection(.enabled)
                        .foregroundStyle(text.hasPrefix("https://") || text.hasPrefix("http://") ? Palette.accent : Palette.ink)
                    if (record["length"] as? Int ?? 0) > 2000 {
                        Text(L("长文本预览 · 复制可获取完整内容")).font(.caption).foregroundStyle(Palette.muted)
                    }
                }
                Button { model.clipboardAction("clipboard-copy",["id":record.masterChoiceID]) }
                    label: { Label(L("复制"),systemImage:"doc.on.doc") }
                    .buttonStyle(.plain).foregroundStyle(Palette.accent).fixedSize()
            }
        }
    }
}
struct BuildInformationView: View {
    let build: [String: Any]
    var version: String { build["version"] as? String ?? "—" }
    var revision: String { build["revision"] as? String ?? "开发版本" }
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(LF("版本：{0} · 构建：{1}", version, revision))
            if let fingerprint = build["sourceFingerprint"] as? String { Text(L("源码指纹：") + fingerprint) }
            if let builtAt = build["builtAt"] as? String { Text(L("构建时间：") + builtAt) }
        }.font(.caption).textSelection(.enabled)
    }
}
struct DeveloperOptionsView: View {
    @ObservedObject var model: Model
    @State private var showingInputTransport = false
    @State private var showingMicrophone = false
    let disable: () -> Void
    var body: some View {
        VStack(alignment:.leading,spacing:24) {
            Text(L("开发者选项")).font(.title2)
            ScrollView {
                VStack(alignment:.leading,spacing:16) {
                    Button(L("键鼠通道")) { showingInputTransport = true }
                    Button(L("麦克风测试")) { showingMicrophone = true }
                    Button(L("关闭开发者选项"), action:disable)
                }.padding(24).frame(maxWidth:.infinity,alignment:.leading)
                    .background(Palette.card,in:RoundedRectangle(cornerRadius:20))
            }
        }.frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.topLeading)
            .buttonStyle(FlatButtonStyle())
            .sheet(isPresented:$showingInputTransport) { InputTransportView(model:model) }
            .sheet(isPresented:$showingMicrophone) {
                VStack {
                    AudioSharingView(model:model, microphone:true)
                    Button(L("返回开发者选项")) { showingMicrophone = false }.padding(.bottom, 16)
                }.frame(width: 660, height: 520)
            }
    }
}
struct InformationView: View {
    @ObservedObject var model: Model
    var body: some View { ScrollView { VStack(alignment: .leading, spacing: 24) {
        Text(L("我的设备")).font(.title2)
        VStack(alignment: .leading, spacing: 18) {
            Text(model.state["name"] as? String ?? "本机").font(.title3)
            Text(L("设备标识：") + (model.state["id"] as? String ?? "")).textSelection(.enabled)
            Text(L("所属组：") + (model.state["groupId"] as? String ?? "")).textSelection(.enabled)
            BuildInformationView(build: model.state["buildInfo"] as? [String: Any] ?? [:])
        }.padding(24).frame(maxWidth: .infinity, alignment: .leading).background(Palette.card, in: RoundedRectangle(cornerRadius: 20))
        Button(L("添加设备")) { model.sidebarPage = "pairing" }
    }.frame(maxWidth: .infinity, alignment: .leading) }.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).buttonStyle(FlatButtonStyle()) }
}
struct AdbHubView: View {
    @ObservedObject var model: Model
    @State private var devices: [[String: Any]] = []
    @State private var message = "正在读取授权状态…"
    @State private var showingManualGuide = false
    func refresh() async {
        do { let result = try await model.call("adb-group"); devices = result["devices"] as? [[String: Any]] ?? []; message = devices.isEmpty ? "本组暂无安卓设备，请在我的设备中添加手机。" : "已授权的手机会自动恢复输入连接。" }
        catch { message = error.localizedDescription }
    }
    var body: some View { VStack(alignment: .leading, spacing: 24) {
        Text(L("安卓授权")).font(.title2)
        Text(Model.displayMessage(message)).foregroundStyle(.secondary)
        ScrollView { VStack(spacing: 16) { ForEach(devices.indices, id: \.self) { index in
            let item = devices[index]
            HStack {
                VStack(alignment: .leading, spacing: 8) { Text(item["name"] as? String ?? "手机"); Text(L(item["status"] as? String ?? "状态暂不可用")).font(.caption).foregroundStyle(.secondary);if let reason=item["message"] as? String,!reason.isEmpty{Text(Model.displayMessage(reason)).font(.caption).foregroundStyle(.secondary)} }
                Spacer()
                if item["ready"] as? Bool != true { Button(L("连接授权")) { model.perform("adb-guide-open",["id":item["id"] ?? ""]) }.disabled(item["online"] as? Bool != true) }
            }.padding(24).background(Palette.card, in: RoundedRectangle(cornerRadius: 20))
        } } }
        HStack {
            Button(L("刷新状态")) { Task { await refresh() } }
            Spacer()
            Button { model.showAdb(Device(id:"",name:"其他设备",platform:"android",online:true)) } label: {
                Text(L("帮助其他组的设备ADB授权")).font(.caption).underline()
            }.buttonStyle(.plain)
            Button { showingManualGuide = true } label: {
                Text(L("无法连接")).font(.caption).underline()
            }.buttonStyle(.plain)
        }
    }.frame(maxWidth: .infinity,maxHeight: .infinity,alignment: .topLeading).buttonStyle(FlatButtonStyle())
        .sheet(isPresented: $showingManualGuide) { ManualAdbGuideView() }
        .task { await refresh() }
    }
}

struct ManualAdbGuideView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false
    private let detect = "adb devices -l"

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(L("手动 ADB 授权")).font(.title2)
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    step("1. 准备 USB 调试", "在电脑安装 Android SDK Platform-Tools，并将其目录加入 PATH。在手机开发者选项中开启 USB 调试，用数据线连接电脑，并在手机上允许 USB 调试。")
                    step("2. 检查连接", "打开电脑终端并运行下方命令。状态为 device 时可继续，显示 unauthorized 时请解锁手机并确认调试授权。若列表为空，请检查数据线是否支持数据传输。")
                    HStack {
                        command(detect)
                        Button(L(copied ? "已复制到本机剪贴板" : "复制命令")) {
                            NSPasteboard.general.clearContents()
                            copied = NSPasteboard.general.setString(detect, forType: .string)
                        }
                    }
                    step("3. 启动 LanLink 助手", "在手机 LanLink 打开「设置 → 使用说明 → 连接与故障排查 → 显示 ADB 启动命令」，将手机生成的完整 adb shell 命令粘贴到电脑终端执行。若连接了多台调试设备，请先断开其他设备。下方是命令格式，参数以手机显示为准。")
                    command("adb shell \"CLASSPATH='APK_PATH' app_process /system/bin com.lanlink.app.ShellAgent PORT SECRET\"")
                    step("4. 确认授权", "让命令保持运行，回到「安卓授权」点击「刷新状态」。手机服务重启后，请在手机上重新获取命令。若曾解除 ADB 授权，请先在手机 LanLink 的「ADB 授权」中重新允许。")
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.frame(height: 415)
            HStack {
                Spacer()
                Button(L("关闭")) { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }.padding(24).frame(width: 560).background(Palette.surface).buttonStyle(FlatButtonStyle())
    }

    private func step(_ title: String, _ instructions: String) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(L(title)).font(.headline)
            Text(L(instructions)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
    }

    private func command(_ text: String) -> some View {
        Text(text).font(.system(.body, design: .monospaced))
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading).padding(10)
            .background(Palette.canvas, in: RoundedRectangle(cornerRadius: 10))
    }
}
// Vector paths use the same 24-unit coordinate system as assets/icons/permissions/*.svg.
struct PermissionGlyph: Shape {
    var key: String
    func path(in rect: CGRect) -> Path {
        var p = Path()
        func line(_ points: [CGPoint]) { guard let first = points.first else { return }; p.move(to: first); for point in points.dropFirst() { p.addLine(to: point) } }
        switch key {
        case "input":
            p.addRect(CGRect(x:2,y:6,width:20,height:13))
            for y in [CGFloat(9),12] { for x in [CGFloat(5),9,13,17] { line([CGPoint(x:x,y:y),CGPoint(x:x+1,y:y)]) } }
            line([CGPoint(x:7,y:16),CGPoint(x:17,y:16)])
        case "screen":
            p.addRect(CGRect(x:3,y:4,width:18,height:13)); line([CGPoint(x:12,y:17),CGPoint(x:12,y:21)]); line([CGPoint(x:7,y:21),CGPoint(x:17,y:21)])
        case "audio":
            line([CGPoint(x:3,y:9),CGPoint(x:7,y:9),CGPoint(x:12,y:4),CGPoint(x:12,y:20),CGPoint(x:7,y:15),CGPoint(x:3,y:15),CGPoint(x:3,y:9)])
            p.move(to:CGPoint(x:16,y:8));p.addQuadCurve(to:CGPoint(x:16,y:16),control:CGPoint(x:20,y:12))
            p.move(to:CGPoint(x:19,y:5));p.addQuadCurve(to:CGPoint(x:19,y:19),control:CGPoint(x:25,y:12))
        case "clipboard":
            line([CGPoint(x:8,y:6),CGPoint(x:5,y:6),CGPoint(x:5,y:21),CGPoint(x:19,y:21),CGPoint(x:19,y:6),CGPoint(x:16,y:6)])
            p.addRect(CGRect(x:9,y:3,width:6,height:5));line([CGPoint(x:8,y:12),CGPoint(x:16,y:12)]);line([CGPoint(x:8,y:16),CGPoint(x:14,y:16)])
        default:
            line([CGPoint(x:12,y:2),CGPoint(x:12,y:12)]);p.move(to:CGPoint(x:7,y:5));p.addCurve(to:CGPoint(x:12,y:21),control1:CGPoint(x:-1,y:11),control2:CGPoint(x:3,y:21));p.addCurve(to:CGPoint(x:17,y:5),control1:CGPoint(x:21,y:21),control2:CGPoint(x:25,y:11))
        }
        let scale = min(rect.width,rect.height)/24
        return p.applying(CGAffineTransform(scaleX:scale,y:scale).concatenating(CGAffineTransform(translationX:rect.midX-12*scale,y:rect.midY-12*scale)))
    }
}
let permissionTitles = ["input":"键鼠控制", "screen":"屏幕查看", "clipboard":"剪贴板与文件", "shutdown":"远程关机", "audio":"扬声器转发"]
let permissionOrder = ["input", "screen", "clipboard", "shutdown", "audio"]
func permissionVisualState(_ row: [String:Any]) -> String {
    if let value = row["state"] as? String { return value }
    if row["status"] as? String == "不支持" { return "unsupported" }
    if row["app"] as? String == "未开启" || row["consent"] as? String == "未允许" { return "disabled" }
    if row["status"] as? String == "已就绪" { return "ready" }
    return row["system"] as? String == "未就绪" ? "unready" : "unknown"
}
func permissionColor(_ state: String) -> Color { state == "ready" ? .green : state == "unready" ? .red : Palette.muted }
func permissionStateTitle(_ state: String) -> String { ["ready":"已就绪","unready":"未就绪","disabled":"已禁用","unsupported":"不支持","unknown":"状态未知"][state] ?? "状态未知" }
struct DevicePermissionsView: View {
    @ObservedObject var model: Model
    @State private var devices: [[String: Any]] = []
    @State private var message = "正在读取组内权限…"
    @State private var showingHid = false
    @State private var expanded = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private let deviceWidth: CGFloat = 180
    private let permissionWidth: CGFloat = 88
    private let inset: CGFloat = 18
    private var rowWidth: CGFloat { deviceWidth + CGFloat(permissionOrder.count) * permissionWidth + 2 * inset }
    private func isOnline(_ device: [String:Any]) -> Bool {
        device["local"] as? Bool == true || device["online"] as? Bool == true
    }
    private func rows(_ group: [[String:Any]]) -> some View {
        ForEach(group,id: \.masterChoiceID) { device in
            HStack(spacing:0) {
                VStack(alignment:.leading,spacing:7) {
                    if device["master"] as? Bool == true {
                        Text(L("主设备")).font(.caption).foregroundStyle(Palette.master)
                            .padding(.horizontal,7).padding(.vertical,3)
                            .background(Palette.master.opacity(0.08), in:Capsule())
                    }
                    Text(device["name"] as? String ?? L("设备")).font(.headline)
                    Text(L(device["local"] as? Bool == true ? "本机" : device["online"] as? Bool == true ? "在线" : "离线"))
                        .font(.caption).foregroundStyle(Palette.muted)
                    if let keepAlive=device["keepAlive"] as? [String:Any], let status=keepAlive["status"] as? String {
                        Text(L(status)).font(.caption).foregroundStyle(Palette.muted)
                    }
                    if let message=device["message"] as? String,!message.isEmpty {
                        Text(Model.displayMessage(message)).font(.caption).foregroundStyle(Palette.muted)
                    }
                }.frame(width:deviceWidth,alignment:.leading)
                ForEach(permissionOrder,id: \.self) { key in
                    PermissionCellView(model:model,device:device,row:(device["permissions"] as? [[String:Any]] ?? []).first { $0["key"] as? String == key } ?? ["key":key],refresh:refreshDevices).frame(width:permissionWidth)
                }
            }.padding(inset).frame(width:rowWidth).background(Palette.card,in:RoundedRectangle(cornerRadius:16)).overlay(RoundedRectangle(cornerRadius:16).stroke(Palette.line))
        }
    }
    func refreshDevices() async {
        do { let result = try await model.call("group-permissions"); guard !Task.isCancelled else { return }; devices = result["devices"] as? [[String:Any]] ?? []; message = "悬停查看含义 · 左键或右键打开菜单" }
        catch { message = error.localizedDescription }
    }
    var body: some View {
        VStack(alignment:.leading,spacing:18) {
            HStack {
                Text(L("本组设备权限")).font(.title2)
                Spacer()
                Button(L("HID通道")) { showingHid = true }
                Button(L("刷新")) { Task {
                    do { _ = try await model.call("media-status", ["key": "screen"]) }
                    catch { message = error.localizedDescription; return }
                    await refreshDevices()
                } }
            }
            Text(Model.displayMessage(message)).font(.caption).foregroundStyle(Palette.muted)
            HStack(spacing:18) { ForEach(["ready","unready","disabled"],id: \.self) { state in Label(L(permissionStateTitle(state)),systemImage:"circle.fill").font(.caption).foregroundStyle(permissionColor(state)) } }
            ScrollView([.horizontal,.vertical]) {
                VStack(alignment:.leading,spacing:10) {
                    HStack(spacing:0) { Text(L("设备")).frame(width:deviceWidth,alignment:.leading); ForEach(permissionOrder,id: \.self) { key in Text(L(permissionTitles[key]!)).frame(width:permissionWidth) } }.font(.caption).foregroundStyle(Palette.muted).padding(.horizontal,inset)
                    rows(devices.filter(isOnline))
                    let offline = devices.filter { !isOnline($0) }
                    if !offline.isEmpty {
                        Button {
                            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.18)) { expanded.toggle() }
                        } label: {
                            HStack {
                                Text(L("不在线设备")).fontWeight(.medium)
                                Text(String(offline.count)).foregroundStyle(Palette.muted).monospacedDigit()
                                Spacer()
                                Image(systemName:"chevron.right").rotationEffect(.degrees(expanded ? 90 : 0))
                            }.padding(.horizontal,inset).frame(width:rowWidth,height:44).background(Palette.card,in:RoundedRectangle(cornerRadius:16)).overlay(RoundedRectangle(cornerRadius:16).stroke(Palette.line))
                        }.buttonStyle(.plain)
                        if expanded { rows(offline) }
                    }
                }.padding(1)
            }
            Text(L("本机行：功能总开关；其他设备行：本机使用该设备的权限。")).font(.caption).foregroundStyle(Palette.muted)
        }
        .frame(maxWidth:.infinity,maxHeight:.infinity).buttonStyle(FlatButtonStyle()).task { while !Task.isCancelled { await refreshDevices(); do { try await Task.sleep(nanoseconds:4_000_000_000) } catch { break } } }
        .sheet(isPresented:$showingHid) { HidChannelsView(model:model) }
    }
}

private struct HidBluetoothGlyph: Shape {
    func path(in rect: CGRect) -> Path {
        let points = [(0.16,0.2),(0.84,0.74),(0.5,0.98),(0.5,0.02),(0.84,0.26),(0.16,0.8)]
        var path = Path()
        for (index, point) in points.enumerated() {
            let position = CGPoint(x:rect.minX + point.0 * rect.width, y:rect.minY + point.1 * rect.height)
            if index == 0 { path.move(to:position) } else { path.addLine(to:position) }
        }
        return path
    }
}

private func openHidBluetoothSettings(privacy: Bool = false) {
    let pane = privacy ? "com.apple.preference.security?Privacy_Bluetooth" : "com.apple.BluetoothSettings"
    if let url = URL(string:"x-apple.systempreferences:" + pane) { NSWorkspace.shared.open(url) }
}

struct HidChannelsView: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    @State private var master: [String:Any] = [:]
    @State private var targets: [[String:Any]] = []
    @State private var message = ""
    @State private var busy = false
    @State private var loading = false
    @State private var showingMasterGuide = false

    private var localMaster: Bool { master["local"] as? Bool == true }
    private var enabled: Bool { master["enabled"] as? Bool == true }

    private func refresh() async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        do {
            let state = try await model.call("group-hid-status")
            guard !Task.isCancelled else { return }
            master = state["master"] as? [String:Any] ?? [:]
            targets = state["targets"] as? [[String:Any]] ?? []
        } catch { if !Task.isCancelled { message = Model.displayMessage(error.localizedDescription) } }
    }

    private func perform(_ action: @escaping () async throws -> Void) {
        guard !busy && !loading else { return }
        busy = true
        message = ""
        Task {
            defer { busy = false }
            do { try await action(); await refresh() }
            catch { message = Model.displayMessage(error.localizedDescription) }
        }
    }

    private func row(_ device: [String:Any], ready: Bool, status: String, action: @escaping () -> Void) -> some View {
        Button(action:action) {
            HStack {
                HidBluetoothGlyph().stroke(style:StrokeStyle(lineWidth:1.4,lineCap:.round,lineJoin:.round))
                    .frame(width:14,height:17).foregroundStyle(ready ? Palette.success : Palette.muted)
                Text(device["name"] as? String ?? L("设备"))
                Spacer()
                Text(L(status)).font(.caption).foregroundStyle(ready ? Palette.success : Palette.muted)
            }.padding(.horizontal,12).padding(.vertical,9)
                .background(Palette.card,in:RoundedRectangle(cornerRadius:10))
                .overlay(RoundedRectangle(cornerRadius:10).stroke(Palette.line))
                .contentShape(Rectangle())
        }
    }

    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            HStack { Text(L("HID通道")).font(.title2); Spacer(); Button(L("完成")) { dismiss() } }
            VStack(spacing:0) {
                AdbMotion(asset:"hid-channel.svg")
                Text(L("HID 通过蓝牙传送键盘和鼠标输入。连接就绪时优先使用蓝牙。"))
                    .font(.callout).foregroundStyle(Palette.muted).multilineTextAlignment(.center)
            }.padding(.horizontal,14).padding(.bottom,14).frame(maxWidth:.infinity)
                .background(Palette.accent.opacity(0.07),in:RoundedRectangle(cornerRadius:14))
            Toggle(L("启用 HID 通道"),isOn:Binding(get:{ enabled },set:{ value in
                perform { _ = try await model.call("group-hid-enable",["enabled":value]) }
            })).toggleStyle(.switch).disabled(!localMaster || busy || loading)
                .padding(.horizontal,12).padding(.vertical,9)
                .background(Palette.card,in:RoundedRectangle(cornerRadius:10))
            Text(L("主设备")).font(.headline)
            if master.isEmpty { Text(L("请先选择组内主控设备")).foregroundStyle(Palette.muted) }
            else {
                let ready = master["ready"] as? Bool == true
                row(master,ready:ready,status:ready ? "已就绪" : "蓝牙未就绪") {
                    if localMaster { showingMasterGuide = true }
                    else { message = L("请在主设备设置 HID 通道") }
                }
            }
            Text(L("被控设备")).font(.headline)
            if targets.isEmpty { Text(L("暂无组内设备")).foregroundStyle(Palette.muted) }
            ScrollView {
                VStack(spacing:6) {
                    ForEach(targets,id:\.masterChoiceID) { device in
                        let ready = device["connected"] as? Bool == true
                        row(device,ready:ready,status:ready ? "已连接" : device["online"] as? Bool == true ? "未连接" : "离线") {
                            guard !ready else { return }
                            guard localMaster else { message = L("请在主设备设置 HID 通道"); return }
                            perform {
                                _ = try await model.call("group-hid-guide-open",["id":device.masterChoiceID])
                                message = LF("{0} 已收到连接引导",device["name"] as? String ?? L("设备"))
                            }
                        }
                    }
                }
            }.frame(maxHeight:190)
            if !message.isEmpty { Text(message).font(.caption).foregroundStyle(Palette.muted) }
        }.padding(22).frame(width:460).buttonStyle(FlatButtonStyle())
        .alert(L("开启蓝牙权限"),isPresented:$showingMasterGuide) {
            Button(L("取消"),role:.cancel) {}
            Button(L("打开蓝牙设置")) {
                perform {
                    let state = try await model.call("group-hid-master-open")
                    if state["ready"] as? Bool != true { openHidBluetoothSettings(privacy:state["reason"] as? String == "unauthorized") }
                }
            }
        } message: { Text(L("请开启蓝牙，并在系统设置中允许 LanLink 使用蓝牙。")) }
        .task {
            while !Task.isCancelled {
                if !busy { await refresh() }
                do { try await Task.sleep(for:.seconds(2)) } catch { break }
            }
        }
    }
}

struct HidTargetGuide: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    let request: [String:Any]
    @State private var message = ""
    @State private var busy = false

    private func finish(cancel: Bool) {
        busy = true
        Task {
            defer { busy = false }
            do {
                _ = try await model.call("group-hid-guide-finish",["requestId":request["requestId"] ?? "", "cancel":cancel])
                dismiss()
            } catch { message = Model.displayMessage(error.localizedDescription) }
        }
    }

    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            Text(L("连接 HID 通道")).font(.title2)
            Text(LF("请在本机的系统蓝牙设置中连接 {0}。",request["name"] as? String ?? L("设备")))
            if !message.isEmpty { Text(message).font(.caption).foregroundStyle(Palette.danger) }
            HStack {
                Button(L("取消")) { finish(cancel:true) }
                Spacer()
                Button(L("打开蓝牙设置")) { openHidBluetoothSettings() }
                Button(L("已连接，确认")) { finish(cancel:false) }
            }.disabled(busy)
        }.padding(22).frame(width:460).buttonStyle(FlatButtonStyle())
    }
}
struct InputTransportView: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    @State private var status: [String:Any] = [:]
    @State private var target = ""
    @State private var host = ""
    @State private var name = ""
    @State private var preference = "auto_bt_first"
    @State private var confirmed = false
    @State private var busy = false
    @State private var error = ""
    private let modes = [("auto_bt_first", "自动（蓝牙优先）"), ("bluetooth_only", "仅蓝牙"), ("network_only", "仅网络")]
    private var targets: [[String:Any]] { status["targets"] as? [[String:Any]] ?? [] }
    private var hosts: [[String:Any]] { (status["hosts"] as? [[String:Any]] ?? []).filter { $0["reportSubscribed"] as? Bool == true } }
    private var selected: [String:Any]? { targets.first { $0["id"] as? String == target } }

    private func update(_ method: String, _ args: [String:Any] = [:]) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { status = try await model.call(method, args); error = "" }
            catch { self.error = error.localizedDescription }
        }
    }
    private func loadSelection() {
        host = selected?["host"] as? String ?? ""
        name = selected?["external"] as? Bool == true ? selected?["name"] as? String ?? "" : ""
        preference = selected?["preference"] as? String ?? "auto_bt_first"
        confirmed = false
    }
    private func readinessTitle(_ value: String) -> String {
        ["ready":"已就绪", "pairing_required":"需配对", "connecting":"等待连接", "degraded":"尚未确认"][value] ?? "未就绪"
    }
    private var isExternal: Bool { selected?["external"] as? Bool == true }
    private var automaticGroup: Bool { selected?["automaticGroup"] as? Bool == true }
    private var savedHost: String { selected?["host"] as? String ?? "" }
    private func save() {
        var args: [String:Any] = ["preference":preference,"name":name,"confirmed":confirmed]
        if target == "external" { args["external"] = true } else { args["id"] = target }
        if !automaticGroup && host != savedHost { args["host"] = host }
        update("input-transport-save",args)
    }
    private var targetPicker: some View {
        Picker(L("设备"),selection:$target) {
            Text(L("请选择设备")).tag("")
            ForEach(targets,id: \.masterChoiceID) { row in
                Text(row["name"] as? String ?? L("设备")).tag(row["id"] as? String ?? "")
            }
            Text(L("添加本机外部设备")).tag("external")
        }.onChange(of:target) { _,_ in loadSelection() }
    }
    private var hostPicker: some View {
        Picker(L("蓝牙目标"),selection:$host) {
            Text(L("未绑定")).tag("")
            ForEach(hosts,id: \.masterChoiceID) { row in
                let id = row["id"] as? String ?? ""
                Text(L("已订阅设备") + " · " + String(id.prefix(8))).tag(id)
            }
            if !host.isEmpty && !hosts.contains(where: { $0["id"] as? String == host }) {
                Text(L("已绑定 · 当前离线")).tag(host)
            }
        }.onChange(of:host) { _,_ in confirmed = false }
    }
    @ViewBuilder private var targetStatus: some View {
        let runtime = model.inputTarget(target) ?? selected
        if let readiness = runtime?["readiness"] as? [String:String] {
            let standby = (runtime?["bluetooth"] as? [String:Any])?["standby"] as? Bool == true
            let bluetooth = L(standby ? "已连接 · 待命" : readinessTitle(readiness["bluetooth"] ?? ""))
            let network = L(readinessTitle(readiness["network"] ?? ""))
            let active = runtime?["active"] as? String
            let channel = active == "bluetooth" ? "蓝牙" : active == "network" ? "网络" : "无"
            Text("\(L("蓝牙")) · \(bluetooth)     \(L("网络")) · \(network)").font(.caption)
            Text("\(L("当前通道")) · \(L(channel))").font(.caption)
            if runtime?["authorization"] as? String == "denied" {
                Text(L("目标设备未允许键鼠控制")).font(.caption)
            }
        }
    }
    @ViewBuilder private var targetSettings: some View {
        if target == "external" || isExternal { TextField(L("外部设备名称"),text:$name) }
        if !target.isEmpty {
            Picker(L("偏好"),selection:$preference) {
                ForEach(modes,id: \.0) { mode in Text(L(mode.1)).tag(mode.0) }
            }
            if automaticGroup {
                Text(L("组内蓝牙跟随当前主设备。首次连接时请按系统提示确认配对。")).font(.caption)
            } else {
                hostPicker
                if !host.isEmpty && host != savedHost {
                    Toggle(L("我已确认配对的设备就是所选目标"),isOn:$confirmed)
                }
            }
            targetStatus
            HStack {
                Button(L("保存"),action:save)
                if isExternal {
                    Button(L("开始控制")) {
                        model.perform("control", ["id":target,"capture":true,"newSession":true]); dismiss()
                    }
                    Button(L("解除绑定")) {
                        update("input-transport-save",["id":target,"remove":true]); target = ""
                    }
                }
            }
        }
    }
    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            HStack { Text(L("键鼠通道")).font(.title2); Spacer(); Button(L("完成")) { dismiss() } }
            Text(L("打开蓝牙配对后，在目标设备的系统设置中连接 LanLink。一次只配对一台设备，再刷新列表。")).font(.callout)
            HStack {
                if !automaticGroup { Button(L("开启蓝牙配对")) { update("input-transport-start") } }
                Button(L("刷新")) { update("input-transport-status") }
            }
            if let adapter = status["adapter"] as? [String:Any] {
                let detail = adapter["reason"] as? String ?? ""
                Text(L(adapter["hidServiceReady"] as? Bool == true ? "蓝牙服务已启动" : "蓝牙服务未就绪") + (detail.isEmpty ? "" : " · " + detail)).font(.caption)
            }
            targetPicker
            targetSettings
            Text(L("蓝牙控制时按 Control + Option + F12 返回本机。")).font(.caption)
            if !error.isEmpty { Text(Model.displayMessage(error)).foregroundStyle(Palette.danger).font(.caption) }
        }.padding(22).frame(width:490).disabled(busy)
        .onAppear { update("input-transport-status") }
    }
}
struct PermissionCellView: View {
    @ObservedObject var model: Model
    let device: [String:Any]; let row: [String:Any]; let refresh: () async -> Void
    @State private var menu = false
    @State private var busy = false
    var key: String { row["key"] as? String ?? "input" }
    var state: String { permissionVisualState(row) }
    var local: Bool { device["local"] as? Bool == true }
    var online: Bool { local || device["online"] as? Bool == true }
    var canToggle: Bool { online && row["system"] as? String == "已就绪" && state != "unsupported" }
    var enabled: Bool { row["app"] as? String == "已开启" && (local || row["consent"] as? String == "已允许") }
    func guide() { menu=false; Task { await model.openPermissionGuide(device:device,key:key) } }
    func change(_ value:Bool) {
        guard !busy else { return }; busy=true
        Task { defer { busy=false }; do {
            let result=try await model.call("permission-toggle",["id":device["id"] ?? "","permission":key,"enabled":value]);menu=false
            if result["guideRequired"] as? Bool == true { model.permissionTargetName=device["name"] as? String ?? L("设备");model.permissionTargetReminder=true }
            else { model.presentOperationResult(result,success:"权限已保存") }
            await model.refresh();await refresh()
        } catch { model.notice=error.localizedDescription } }
    }
    private var toggleTitle: String {
        if key == "audio" { return L(local ? "允许向其他设备转发本机声音" : "允许将此设备的声音转发到本机") }
        return L(local ? "允许本组设备使用" : "允许本机使用此设备")
    }
    @ViewBuilder var commands: some View {
        Text(L(permissionTitles[key] ?? key)); Text(L(permissionStateTitle(state)))
        if canToggle { Toggle(toggleTitle,isOn:Binding(get:{enabled},set:change)).disabled(busy) }
        if online && (state=="unready" || row["app"] as? String == "未开启" || row["consent"] as? String == "未允许" && row["system"] as? String != "已就绪") { Button(L("一键开启"),action:guide) }
        if !local { Button(L("管理此设备使用本机的权限")) { menu=false;model.managingDevice=Device(id:device["id"] as? String ?? "",name:device["name"] as? String ?? "设备",platform:device["platform"] as? String ?? "",online:online) } }
    }
    private var statusSymbol: String {
        switch state {
        case "ready": return "checkmark.circle.fill"
        case "unready": return "exclamationmark.circle.fill"
        case "unknown": return "questionmark.circle.fill"
        default: return "minus.circle.fill"
        }
    }
    private var permissionIcon: some View {
        let color = permissionColor(state)
        return PermissionGlyph(key: key)
            .stroke(style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round))
            .frame(width: 26, height: 26).foregroundStyle(color)
            .frame(width: 48, height: 48)
            .background(color.opacity(0.10), in: RoundedRectangle(cornerRadius: 12))
            .overlay(alignment: .topTrailing) {
                Image(systemName: statusSymbol).font(.system(size: 12)).foregroundStyle(color).padding(3)
            }
            .overlay(alignment:.bottomTrailing) {
                if channel == "bluetooth" || channel == "network" {
                    Group {
                        if channel == "bluetooth" {
                            HidBluetoothGlyph().stroke(style:StrokeStyle(lineWidth:1.1,lineCap:.round,lineJoin:.round))
                                .frame(width:8,height:11)
                        } else {
                            Image(systemName:"wifi").font(.system(size:10,weight:.medium))
                        }
                    }.foregroundStyle(color).frame(width:16,height:16)
                        .background(Palette.card,in:Circle()).padding(3)
                }
            }
    }
    private var channel: String {
        guard key == "input", device["master"] as? Bool != true else { return "" }
        return (device["inputTransport"] as? [String:Any])?["selected"] as? String ?? ""
    }
    private var title: String { L(permissionTitles[key] ?? key) }
    private var statusTitle: String { L(permissionStateTitle(state)) }
    private var helpText: String { title + " · " + statusTitle + (channel == "bluetooth" ? " · " + L("蓝牙") : channel == "network" ? " · Wi-Fi" : "") }
    private var accessibleName: String { (device["name"] as? String ?? "") + " · " + helpText }
    private var applicationState: String {
        let app = L(row["app"] as? String ?? "未知")
        let system = L(row["system"] as? String ?? "未知")
        return L("应用：") + app + " · " + L("系统：") + system
    }
    private var needsGuide: Bool {
        online && (state == "unready" || row["app"] as? String == "未开启" || (row["consent"] as? String == "未允许" && row["system"] as? String != "已就绪"))
    }
    private var unavailableHint: String {
        if !online { return L("设备离线，请等待设备重新连接") }
        if state == "unsupported" { return L("此设备不支持该功能") }
        return L("请刷新状态，或升级目标设备后重试")
    }
    private func manage() {
        menu = false
        model.managingDevice = Device(id: device["id"] as? String ?? "", name: device["name"] as? String ?? "设备", platform: device["platform"] as? String ?? "", online: online)
    }
    private var permissionPopover: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label(title, systemImage: "checkmark.shield").font(.headline)
            Text(device["name"] as? String ?? "").font(.caption).foregroundStyle(Palette.muted)
            Label(statusTitle, systemImage: "circle.fill").foregroundStyle(permissionColor(state))
            Divider()
            Text(applicationState).font(.caption).foregroundStyle(Palette.muted)
            permissionOptions
        }.padding(20).frame(width: 280).buttonStyle(FlatButtonStyle())
    }
    @ViewBuilder private var permissionOptions: some View {
        if canToggle {
            Toggle(toggleTitle, isOn: Binding(get: { enabled }, set: change)).toggleStyle(.switch).disabled(busy)
        }
        if needsGuide {
            Button(L("一键开启"), action: guide)
            Text(L(local ? "在本机打开权限引导" : "在目标设备打开权限引导")).font(.caption).foregroundStyle(Palette.muted)
        }
        if !online || state == "unknown" || state == "unsupported" {
            Text(unavailableHint).font(.caption).foregroundStyle(Palette.muted)
        }
        if !local { Button(L("管理此设备使用本机的权限"), action: manage) }
    }
    var body: some View {
        Button { menu.toggle() } label: { permissionIcon }
            .buttonStyle(.plain).help(helpText).accessibilityLabel(accessibleName)
            .contextMenu { commands }
            .popover(isPresented: $menu, arrowEdge: .bottom) { permissionPopover }
    }
}
struct SwitchDeviceGuideView: View {
    let name: String
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reducedMotion
    @State private var moving = false
    var body: some View {
        VStack(spacing:20) {
            Text(L("请到目标设备操作")).font(.title2);Text(name).font(.headline)
            HStack(spacing:34) { PermissionGlyph(key:"screen").stroke(lineWidth:1.5).frame(width:54,height:54);Image(systemName:"arrow.right").offset(x:moving ? 10 : -10).opacity(moving ? 1 : 0.4).foregroundStyle(Palette.accent);PermissionGlyph(key:"screen").stroke(lineWidth:1.5).frame(width:54,height:54).foregroundStyle(Palette.accent) }.padding(18)
            Text(L("权限引导已在该设备打开，请切换观看设备并按提示完成授权。")).foregroundStyle(Palette.muted).multilineTextAlignment(.center)
            Button(L("我知道了")){dismiss()}
        }.padding(28).frame(width:420).buttonStyle(FlatButtonStyle()).onAppear { if !reducedMotion { withAnimation(.easeInOut(duration:1.2).repeatForever(autoreverses:false)){moving=true} } }
    }
}
struct TargetPermissionGuide: View {
    @ObservedObject var model: Model
    let request:[String:Any]
    @Environment(\.dismiss) private var dismiss
    @State private var busy=false
    @State private var error=""
    var key:String {request["permission"] as? String ?? "input"}
    var body:some View {
        VStack(alignment:.leading,spacing:20) {
            Text(L("开启")+L(permissionTitles[key] ?? key)).font(.title2)
            PermissionGlyph(key:key).stroke(lineWidth:1.6).frame(width:44,height:44).foregroundStyle(Palette.accent)
            Text(request["id"] as? String == model.state["id"] as? String ? L("请在本机完成权限设置") : L("来自 ")+(request["name"] as? String ?? L("设备"))+L(" 的权限设置请求"))
            Text(L(request["source"] as? String == "mouse-feel" ? "调整鼠标手感只需系统权限，不会授予其他设备控制权。" : "开启后允许请求设备使用此功能。系统权限仍需在本机完成授权。")).font(.callout).foregroundStyle(Palette.muted)
            if key == "input" || key == "screen" { MacPermissionRecoveryHint(model:model, keys:[key]) }
            if !error.isEmpty { Text(Model.displayMessage(error)).foregroundStyle(Palette.danger) }
            HStack {
                Button(L(key=="input" || key=="screen" ? "打开系统设置":"开启权限")) {
                    busy=true;Task { defer {busy=false};do {
                        let result=try await model.call("permission-guide-enable",["requestId":request["requestId"] ?? ""]);await model.refresh()
                        if !(result["warning"] as? String ?? "").isEmpty { error=model.presentOperationResult(result);return }
                        if key=="screen" { model.openScreenPermission() }
                        else if key=="input" { NSWorkspace.shared.open(URL(string:"x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!) }
                        else { dismiss() }
                    } catch {self.error=error.localizedDescription} }
                }.disabled(busy)
                Button(L("完成设置")){if key=="screen" { model.perform("media-status", ["key":"screen"]) }; dismiss()};Button(L("稍后")){dismiss()}
            }
        }.padding(28).frame(width:440).buttonStyle(FlatButtonStyle()).onDisappear { model.perform("permission-dismiss",["requestId":request["requestId"] ?? ""]) }
    }
}

struct MacPermissionRecoveryHint: View {
    @ObservedObject var model: Model
    var keys: Set<String> = ["input", "inputMonitoring", "screen"]
    var body: some View {
        let caps = model.state["capabilities"] as? [String: Any] ?? [:]
        if caps["simulated"] as? Bool != true && keys.contains(where: { caps[$0] as? Bool == false }) {
            Text(L("如果系统设置已开启权限，LanLink 仍显示未授权，可能是更新后签名发生了变化。请在“系统设置 → 隐私与安全性”的对应权限列表中移除旧的 LanLink，再添加当前的 LanLink.app，开启权限后完全退出并重新打开应用。"))
                .font(.caption).foregroundStyle(Palette.warning).fixedSize(horizontal:false, vertical:true)
                .padding(12).frame(maxWidth:.infinity, alignment:.leading)
                .background(Palette.warningSoft, in:RoundedRectangle(cornerRadius:10))
        }
    }
}

struct MacSystemPermissionsView: View {
    @ObservedObject var model: Model
    var capabilities: [String: Any] { model.state["capabilities"] as? [String: Any] ?? [:] }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(L("加入组成功不代表系统已允许控制。系统权限与本组设备授权分别管理。"))
                .font(.caption).foregroundStyle(.secondary)
            if capabilities["simulated"] as? Bool == true {
                Text(L("当前为模拟模式，系统键鼠和录屏能力未启用。")).font(.caption)
            } else {
                permission("辅助功能 · 接收键鼠控制", key: "input", pane: "Privacy_Accessibility")
                permission("输入监控 · 使用本机键鼠控制其他设备", key: "inputMonitoring", pane: "Privacy_ListenEvent")
                permission("屏幕录制 · 向其他设备分享画面", key: "screen", pane: "Privacy_ScreenCapture")
                Text(L("在系统设置中允许 LanLink；授权后完全退出并重新打开应用，再刷新状态。"))
                    .font(.caption).foregroundStyle(.secondary)
                MacPermissionRecoveryHint(model:model)
            }
        }
    }
    func permission(_ title: String, key: String, pane: String) -> some View {
        HStack {
            Text(L(title)).font(.callout)
            Spacer()
            Text(L(capabilities[key] == nil ? "尚未检测" : capabilities[key] as? Bool == true ? "已就绪" : "未就绪")).font(.caption)
            Button(L("系统设置")) {
                if key == "screen" { model.openScreenPermission() }
                else { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?" + pane)!) }
            }
        }
    }
}

struct PermissionHelpView: View {
    @ObservedObject var model: Model
    var body: some View { VStack(alignment: .leading, spacing: 18) {
        Text(L("开启协作权限")).font(.title2)
        Text(L("完成授权后，等待中的远程窗口会自动重试。")).font(.caption).foregroundStyle(.secondary)
        MacSystemPermissionsView(model: model)
        ForEach(["input", "screen", "clipboard", "shutdown"], id: \.self) { key in
            let allowed = model.permissions[key] == true
            let system = (model.state["capabilities"] as? [String: Any])?[key] as? Bool == true
            HStack {
                Text(L(["input": "键鼠操作", "screen": "屏幕录制", "clipboard": "剪贴板与文件", "shutdown": "远程关机"][key]!))
                Spacer()
                Button(L(allowed && system ? "已授权" : "开启权限")) {
                    if !allowed { model.perform("settings", ["permissions": [key: true]]) }
                    if !system && key == "screen" { model.openScreenPermission() }
                    if !system && key == "input" { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!) }
                }.disabled(allowed && system)
            }
        }
        Text(L("若 macOS 要求重启应用，请完成授权后重新打开 LanLink。")).font(.caption).foregroundStyle(.secondary)
    }.padding(24).buttonStyle(FlatButtonStyle()).background(Palette.surface) }
}

struct FirstDevicePermissionGuide: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    var capabilities: [String: Any] { model.state["capabilities"] as? [String: Any] ?? [:] }
    func status(_ key: String) -> String {
        guard let granted = capabilities[key] as? Bool else { return "尚未检测" }
        return granted ? "已就绪" : "待开启"
    }
    func showPermission(_ key: String) -> Bool { model.upgradePermissionKeys?.contains(key) ?? true }
    func open(_ pane: String) { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?" + pane)!) }
    var body: some View {
        ScrollView { VStack(alignment: .leading, spacing: 22) {
            HStack(alignment: .top, spacing: 14) {
                Image(systemName: "checkmark.shield.fill").font(.system(size: 32)).foregroundStyle(Palette.accent)
                    .frame(width: 54, height: 54).background(Palette.accent.opacity(0.12), in: RoundedRectangle(cornerRadius: 16))
                VStack(alignment: .leading, spacing: 6) {
                    Text(L(model.upgradePermissionKeys == nil ? "完成 Mac 协作权限设置" : "更新后检查 Mac 权限")).font(.title2.weight(.semibold))
                    Text(L("系统权限决定键鼠、屏幕共享等功能是否可用。现在开启，之后可以随时在“本组设备权限”中调整。"))
                        .font(.callout).foregroundStyle(Palette.muted).fixedSize(horizontal: false, vertical: true)
                }
            }
            VStack(spacing: 10) {
                if showPermission("input") {
                    permissionRow(icon: "accessibility", title: L("辅助功能"), detail: "允许其他已授权设备控制这台 Mac", status: status("input"), action: { open("Privacy_Accessibility") })
                }
                if showPermission("inputMonitoring") {
                    permissionRow(icon: "cursorarrow.rays", title: L("输入监控"), detail: "允许本机键鼠在设备间切换", status: status("inputMonitoring"), action: { open("Privacy_ListenEvent") })
                }
                if showPermission("screen") {
                    permissionRow(icon: "rectangle.inset.filled", title: L("屏幕录制"), detail: "允许向已授权设备分享屏幕", status: status("screen"), action: model.openScreenPermission)
                }
                if capabilities["input"] as? Bool == true, capabilities["inputMonitoring"] as? Bool == true,
                   capabilities["host"] as? Bool == false {
                    Text(L("键鼠监听尚未就绪，请退出并重新打开 LanLink。")).font(.caption).foregroundStyle(Palette.muted)
                }
            }
            MacPermissionRecoveryHint(model:model, keys:model.upgradePermissionKeys ?? ["input","inputMonitoring","screen"])
            if showPermission("input"), status("input") == "待开启" {
                Text(L("如果“辅助功能”列表中没有 LanLink，请在 Finder 的“应用程序”中找到 LanLink.app，将它拖入列表，再打开对应开关。"))
                    .font(.caption).foregroundStyle(Palette.muted).padding(14).frame(maxWidth: .infinity, alignment: .leading)
                    .background(Palette.canvas, in: RoundedRectangle(cornerRadius: 14))
            }
            VStack(alignment: .leading, spacing: 12) {
                Text(L("本机功能开关")).font(.headline)
                Toggle(L("允许键鼠控制"), isOn: model.collaborationBinding("input"))
                Toggle(L("允许屏幕共享"), isOn: model.collaborationBinding("screen"))
                Toggle(L("共享剪贴板与文件"), isOn: model.collaborationBinding("clipboard"))
            }.padding(18).background(Palette.card, in: RoundedRectangle(cornerRadius: 16)).overlay(RoundedRectangle(cornerRadius: 16).stroke(Palette.line))
            Text(L("完成系统授权后，请完全退出并重新打开 LanLink，再查看权限状态。"))
                .font(.caption).foregroundStyle(Palette.muted)
            HStack { Spacer(); Button(L("稍后设置")) { dismiss() }; Button(L("查看权限状态")) { model.perform("media-status", ["key":"screen"]); dismiss(); model.sidebarPage = "permissions"; model.permissionsVisible = true } }
        }.padding(28) }.frame(width: 600, height: min(660, (NSScreen.main?.visibleFrame.height ?? 800) - 100)).background(Palette.surface).buttonStyle(FlatButtonStyle()).toggleStyle(.switch)
    }
    func permissionRow(icon: String, title: String, detail: String, status: String, action: @escaping () -> Void) -> some View {
        HStack(spacing: 14) {
            Image(systemName: icon).font(.system(size: 18)).foregroundStyle(Palette.accent).frame(width: 38, height: 38).background(Palette.canvas, in: RoundedRectangle(cornerRadius: 11))
            VStack(alignment: .leading, spacing: 3) { Text(L(title)).font(.headline); Text(L(detail)).font(.caption).foregroundStyle(Palette.muted) }
            Spacer()
            if status == "已就绪" {
                Label(L("已授予"), systemImage: "checkmark.circle.fill").font(.caption.weight(.medium)).foregroundStyle(Palette.success)
            } else {
                Button(L("授予权限"), action: action)
            }
        }.padding(16).background(Palette.card, in: RoundedRectangle(cornerRadius: 16)).overlay(RoundedRectangle(cornerRadius: 16).stroke(Palette.line))
    }
}
extension Dictionary where Key == String, Value == Any { var masterChoiceID:String { self["id"] as? String ?? "" } }
struct MouseFeelView: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    @State private var selected = ""
    @State private var drafts: [String: [String: Any]] = [:]
    @State private var changed = Set<String>()
    @State private var saving = false
    @State private var message = "更改后点击保存"
    private var devices: [[String: Any]] { model.state["mouseDevices"] as? [[String: Any]] ?? [] }
    private var device: [String: Any] { devices.first { $0["id"] as? String == selected } ?? [:] }
    private func guide() {
        let id = selected
        Task {
            do {
                let result = try await model.call("mouse-feel-check", ["id": id])
                guard id == selected else { return }
                if result["guideRequired"] as? Bool == true { message = "请到该设备完成键鼠权限授权，授权后设置生效" }
                else if result["needsMonitoring"] as? Bool == true { message = "调整本机鼠标需要在对应 Mac 上开启输入监控。" }
                else { message = "有未保存的更改" }
            } catch { if id == selected { message = error.localizedDescription } }
        }
    }
    private func toggle(_ key: String) -> Binding<Bool> {
        Binding(get: { drafts[selected]?[key] as? Bool ?? false }, set: { value in
            drafts[selected]?[key] = value; changed.insert(selected)
            message = "有未保存的更改"; if value { guide() }
        })
    }
    private func option(_ title: String, _ key: String) -> some View {
        HStack { Text(L(title)); Spacer(); Toggle(L(title), isOn: toggle(key)).labelsHidden() }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack { VStack(alignment: .leading, spacing: 5) { Text(L("鼠标手感")).font(.title2); Text(L("选择设备，单独调整它的鼠标体验")).font(.caption).foregroundStyle(.secondary) }; Spacer(); Button { dismiss() } label: { Image(systemName: "xmark") }.accessibilityLabel(L("关闭")).disabled(saving) }.padding(24)
            Divider()
            HStack(alignment: .top, spacing: 0) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(L("本组设备")).font(.caption).foregroundStyle(.secondary).padding(8)
                    ForEach(devices.compactMap { $0["id"] as? String }, id: \.self) { id in
                        if let d = devices.first(where: { $0["id"] as? String == id }) {
                            Button { selected = id } label: {
                                HStack { Image(systemName: d["platform"] as? String == "darwin" ? "laptopcomputer" : "desktopcomputer"); VStack(alignment: .leading, spacing: 4) {
                                    Text((d["name"] as? String ?? "") + (d["master"] as? Bool == true ? L(" · 主设备") : ""))
                                    Text((d["platform"] as? String == "darwin" ? "macOS" : d["platform"] as? String == "win32" ? "Windows" : d["platform"] as? String ?? "") + L(d["online"] as? Bool == true ? " · 在线" : " · 离线")).font(.caption).foregroundStyle(.secondary)
                                }; Spacer() }.padding(12).frame(maxWidth: .infinity, alignment: .leading).background(selected == id ? Palette.accent.opacity(0.12) : Color.clear, in: RoundedRectangle(cornerRadius: 10))
                            }.buttonStyle(.plain)
                        }
                    }
                    Spacer()
                }.padding(12).frame(width: 245).background(Palette.card)
                Divider()
                VStack(alignment: .leading, spacing: 20) {
                    Text(device["name"] as? String ?? "").font(.headline)
                    if device["supported"] as? Bool == true {
                        option("平滑滚动", "smooth")
                        Divider()
                        option("反向鼠标滚轮", "reverse")
                        Divider()
                        HStack { Text(L("指针灵敏度")); Spacer(); Text(String(format: "%.1f×", drafts[selected]?["sensitivity"] as? Double ?? 1)).monospacedDigit().foregroundStyle(Palette.accent) }
                        Slider(value: Binding(get: { drafts[selected]?["sensitivity"] as? Double ?? 1 }, set: { drafts[selected]?["sensitivity"] = ($0 * 10).rounded() / 10; changed.insert(selected) }), in: 0.2...3, onEditingChanged: { editing in if !editing { guide() } })
                        HStack { Text("0.2×"); Spacer(); Text("3.0×") }.font(.caption).foregroundStyle(.secondary)
                        if device["platform"] as? String == "darwin" { Divider(); option("关闭鼠标加速度", "disableAcceleration") }
                        Text(L(device["online"] as? Bool != true ? "设备当前离线，保存后将在上线时同步应用" : device["needsPermission"] as? Bool == true ? "请到该设备完成键鼠权限授权，授权后设置生效" : device["needsUpgrade"] as? Bool == true ? "请升级目标设备以应用鼠标手感设置" : "仅调整所选设备，不影响组内其他设备")).font(.caption).foregroundStyle(.secondary)
                    } else { Text(L("此设备暂不支持鼠标手感设置")).foregroundStyle(.secondary) }
                    Spacer(minLength: 0)
                }.padding(26).frame(maxWidth: .infinity)
            }.disabled(saving)
            Divider()
            HStack { Text(Model.displayMessage(message)).font(.caption).foregroundStyle(.secondary); Spacer(); Button(L("取消")) { dismiss() }; Button(L("保存设置")) {
                guard !saving else { return }; if changed.isEmpty { dismiss(); return }; saving = true
                let edits = changed.compactMap { id -> [String: Any]? in guard let settings = drafts[id] else { return nil }; return ["id": id, "settings": settings] }
                Task { do { _ = try await model.call("mouse-feel-save", ["devices": edits]); dismiss() } catch { message = error.localizedDescription }; saving = false }
            }.keyboardShortcut(.defaultAction) }.padding(20).disabled(saving)
        }.frame(width: 800, height: 570).background(Palette.card).toggleStyle(.switch).interactiveDismissDisabled(saving)
        .onAppear { for d in devices { if let id = d["id"] as? String { drafts[id] = d["settings"] as? [String: Any] ?? [:] } }; selected = devices.first?["id"] as? String ?? "" }
    }
}
struct SettingsView: View {
    @ObservedObject var model: Model; let active: Bool
    @State var name = ""; @State var permissions: [String: Bool] = [:]
    @State var dirty = false; @State var saving = false; @State var status = "修改后点击保存；切换页面会保留草稿"
    @State var logs = false;@State var switchMode="dwell";@State var edgeHotkey="ctrl-alt";@State var dwell=100.0
    @State private var exportingLogs = false
    @State private var mouseFeel = false

    @MainActor private func exportLogs() async {
        exportingLogs = true
        defer { exportingLogs = false }
        do {
            let result = try await model.call("logs-export")
            guard let name = result["name"] as? String, let text = result["text"] as? String else {
                throw model.failure(L("操作失败"))
            }
            let panel = NSSavePanel()
            panel.title = L("导出日志")
            panel.allowedContentTypes = [.plainText]
            panel.nameFieldStringValue = name
            guard panel.runModal() == .OK, let url = panel.url else { return }
            try text.write(to: url, atomically: true, encoding: .utf8)
            if result["incomplete"] as? Bool == true {
                model.showSuccessToast("日志已保存，部分设备的日志未能收集", symbol: "exclamationmark.triangle.fill")
            } else { model.showSuccessToast("日志已保存") }
        } catch { model.notice = error.localizedDescription }
    }
    func mark() { dirty = true; status = "有未保存的更改 · 切换页面会保留草稿" }
    func load() { name = model.state["name"] as? String ?? ""; permissions = model.permissions;switchMode=model.state["switchMode"] as? String ?? "dwell";edgeHotkey=model.state["edgeHotkey"] as? String ?? "ctrl-alt";dwell=model.state["dwell"] as? Double ?? 100; dirty = false }
    var settingsValues: [String: Any] { ["name": name, "switchMode": switchMode, "edgeHotkey": edgeHotkey, "dwell": Int(dwell)] }
    func save() {
        guard !saving else { return }
        saving = true; status = "正在保存…保存期间暂时不能修改设置"
        let values = settingsValues
        Task { do {
            let result = try await model.call("settings", values)
            name = name.trimmingCharacters(in: .whitespacesAndNewlines); dirty = false
            status = model.presentOperationResult(result, success: "本机设置已保存")
            await model.refresh()
        } catch { status = Model.readableMessage(error.localizedDescription) }; saving = false }
    }
    @ViewBuilder private var updateControls: some View {
        let update = model.state["update"] as? [String: Any] ?? [:]
        let phase = update["phase"] as? String ?? "idle"
        let version = update["version"] as? String ?? ""
        let result = update["result"] as? [String: Any] ?? [:]
        let fallback = update["downloadPage"] as? String ??
            (result["phase"] as? String == "failed" ? result["page"] as? String : nil)
        let working = ["checking", "preparing", "downloading", "verifying"].contains(phase)
        Picker(L("更新通道"), selection: Binding(
            get: { model.state["updateChannel"] as? String ?? "stable" },
            set: { model.perform("settings", ["updateChannel": $0]) }
        )) {
            Text(L("正式版")).tag("stable")
            Text(L("测试版")).tag("beta")
        }.disabled(working || phase == "ready" || !model.serviceReady)
        HStack {
            Button(L("检查更新")) { model.performUpdate("update-check") }
            if phase == "available" || (phase == "error" && !version.isEmpty) {
                Button(L(phase == "error" ? "重试" : "下载并准备更新")) { model.performUpdate("update-install") }
            }
        }.disabled(working || phase == "ready" || !model.serviceReady)
        if phase == "downloading" || phase == "verifying" {
            let received = update["received"] as? Double ?? 0
            let total = update["total"] as? Double ?? 0
            let speed = update["speed"] as? Double ?? 0
            let alternate = (update["attempt"] as? Int ?? 0) > 1
            let label = phase == "verifying" ? "正在校验" :
                (update["kind"] as? String == "full" ? "正在下载全量包" : "正在下载增量包")
            ProgressView(value: received, total: max(1, total))
            let percent = total > 0 ? min(100, (received * 100 / total).rounded(.down)) : 0
            let detail = String(format: "%.0f%% · %.1f / %.1f MiB", percent, received / 1048576, total / 1048576)
            let rate = phase == "downloading" ? String(format: " · %.2f MiB/s", speed / 1048576) : ""
            Text(L(label) + (alternate && phase == "downloading" ? " · " + L("备用下载源") : "") + " · " + detail + rate).font(.caption)
        } else if phase == "checking" || phase == "preparing" {
            ProgressView(L(phase == "checking" ? "正在检查更新" : "正在准备更新"))
        } else if phase == "available" {
            Text(L("发现新版本") + " " + version).font(.caption)
        } else if let message = update["message"] as? String, !message.isEmpty {
            Text((version.isEmpty ? "" : version + " · ") + Model.displayMessage(message)).font(.caption)
        }
        if phase == "ready" {
            Button(L("安装并重启")) { NSApp.terminate(nil) }
        }
        if let message = result["message"] as? String, !message.isEmpty {
            Text(L(message) + " · " + (result["version"] as? String ?? "")).font(.caption)
        }
        if !working, let fallback, let url = URL(string: fallback), url.scheme == "https",
           url.host == "lanlink.sites.show" || (["github.com", "gitee.com"].contains(url.host ?? "") && url.path.hasPrefix("/lokey-t/lanlink/releases/tag/")) {
            Link(L(url.host == "lanlink.sites.show" ? "打开官网下载区" : "查看此版本发布页"), destination: url)
        }
    }
    var body: some View { VStack(alignment: .leading, spacing: 20) {
        HStack(alignment: .top) { VStack(alignment: .leading, spacing: 8) { Text(L("设置")).font(.system(size: 26, weight: .semibold)); Text(L("管理设备名称、主设备与启动选项")).font(.caption).foregroundStyle(.secondary) }; Spacer(); Button(L("保存设置"), action: save).disabled(saving || model.state["id"] == nil) }
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                VStack(alignment: .leading, spacing: 16) {
                    Text(L("通用")).font(.headline)
                    Toggle(L("自动检测更新"),isOn:Binding(get:{model.state["autoCheckUpdates"] as? Bool ?? true},set:{model.perform("settings",["autoCheckUpdates":$0])}))
                    updateControls

                    Text(L("名称需点击保存；语言、外观和登录启动立即保存。")).font(.caption).foregroundStyle(.secondary)
                    Picker(L("语言"), selection: Binding(get: { model.languagePreference }, set: { model.setLanguage($0) })) {
                        ForEach(LanLinkLocale.shared.languages) { language in
                            Text(language.id == "system" ? L("跟随系统") : language.name).tag(language.id)
                        }
                    }.disabled(model.languageSaving || !model.serviceReady)
                    Text(L("首次使用跟随系统语言；也可以为本设备单独选择语言。" )).font(.caption).foregroundStyle(.secondary)
                    Picker(L("外观"), selection: Binding(get: { model.state["theme"] as? String ?? "system" }, set: { model.perform("settings", ["theme": $0]) })) {
                        Text(L("跟随系统")).tag("system")
                        Text(L("深色")).tag("dark")
                        Text(L("浅色")).tag("light")
                    }
                    Text(L("仅对本设备生效，切换后立即应用。")).font(.caption).foregroundStyle(.secondary)
                    TextField(L("设备名称"), text: Binding(get: { name }, set: { name = $0; mark() })).textFieldStyle(.roundedBorder).frame(maxWidth: 420)
                    Toggle(L("登录 Mac 后自动启动 LanLink"), isOn: Binding(get: { model.startupEnabled }, set: { model.setStartup($0) }))
                    Toggle(L("隐藏 Dock 图标"), isOn: Binding(get: { model.dockIconHidden }, set: { model.setDockIconHidden($0) }))
                    Text(L("立即保存。隐藏后，可点击屏幕右上角菜单栏中的 LanLink 图标，选择“打开 LanLink”返回主界面。")).font(.caption).foregroundStyle(.secondary)
                }.padding(22).background(Palette.card, in: RoundedRectangle(cornerRadius: 18))
                VStack(alignment: .leading, spacing: 16) {
                    Text(L("无界鼠标")).font(.headline)
                    HStack { VStack(alignment: .leading) { Text(L("鼠标手感")); Text(L("为组内每台设备分别调整滚动与指针体验")).font(.caption).foregroundStyle(.secondary) }; Spacer(); Button(L("调整鼠标手感")) { mouseFeel = true } }
                    Picker(L("键鼠主设备"),selection:model.masterDeviceSelection){
                        if model.masterID.isEmpty { Text(L("尚未选择")).tag("") }
                        ForEach(model.devices.filter { ["darwin","win32"].contains($0.platform) }) { device in
                            Text(device.name+(device.online ? "":L(" · 离线"))).tag(device.id)
                        }
                    }.disabled(model.layoutMasterSaving || !model.serviceReady)
                    Toggle(L("键鼠切换时显示边缘光效"),isOn:Binding(get:{model.state["edgeGlowEnabled"] as? Bool ?? true},set:{model.perform("settings",["edgeGlow":$0])}))
                    Toggle(L("鼠标移走后隐藏光效"),isOn:Binding(get:{model.state["edgeGlowHideAway"] as? Bool ?? false},set:{model.perform("settings",["edgeGlowHideAway":$0])}))
                    Toggle(isOn:Binding(get:{model.state["gameMode"] as? Bool ?? false},set:{model.perform("settings",["gameMode":$0])})) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(L("游戏模式"))
                            Text(L("检测到本机或当前控制的设备正在运行前台游戏时，自动暂停屏幕边缘切换。按 Control + Option + F12 返回本机。")).font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    Text(L("主设备与设备布局保持一致，选择后立即同步；以下切换设置需点击保存。")).font(.caption).foregroundStyle(.secondary)
                    Picker(L("键鼠切换设备方式"),selection:Binding(get:{switchMode},set:{switchMode=$0;mark()})){Text(L("边缘停留")).tag("dwell");Text(L("快捷键 + 边缘")).tag("hotkey")}.pickerStyle(.segmented)
                    if switchMode=="dwell"{Text(LF("边缘停留时间 · {0} 毫秒", String(Int(dwell))));Slider(value:Binding(get:{dwell},set:{dwell=$0;mark()}),in:0...3000,step:50);if dwell==0{Text(L("即使停留时间为零，创建连接仍需要少量等待时间。")).font(.caption).foregroundStyle(.secondary)}}else{Picker(L("按住组合键到达边缘"),selection:Binding(get:{edgeHotkey},set:{edgeHotkey=$0;mark()})){Text("Control + Option").tag("ctrl-alt");Text("Control + Shift").tag("ctrl-shift");Text("Option + Shift").tag("alt-shift");Text("Command + Shift").tag("meta-shift")}}
                }.padding(22).background(Palette.card,in:RoundedRectangle(cornerRadius:18))
                VStack(alignment:.leading,spacing:16){
                    Text(L("共享剪贴板")).font(.headline)
                    HStack{Toggle(L("允许自动上传剪贴板信息到组"),isOn:Binding(get:{model.clipboardSettings["upload"] as? Bool ?? true},set:{model.perform("settings",["clipboardUpload":$0])}));if !(model.clipboardSettings["upload"] as? Bool ?? true){Button(L("上传剪贴板")){model.clipboardAction("clipboard-upload")}}}
                    HStack{Toggle(L("允许自动获取组剪贴板到本机"),isOn:Binding(get:{model.clipboardSettings["download"] as? Bool ?? true},set:{model.perform("settings",["clipboardDownload":$0])}));if !(model.clipboardSettings["download"] as? Bool ?? true){Button(L("下载剪贴板")){model.clipboardAction("clipboard-download")}}}
                    if !(model.clipboardSettings["upload"] as? Bool ?? true) || !(model.clipboardSettings["download"] as? Bool ?? true){Toggle(L("在首页显示快捷同步剪贴板按钮"),isOn:Binding(get:{model.clipboardSettings["shortcuts"] as? Bool ?? false},set:{model.perform("settings",["clipboardShortcuts":$0])}))}
                    Text(L("开关立即保存，成功后生效。关闭上传后停止后续自动上传；已经共享的内容仍按有效期保留。同步保留单独设置的设备授权限制。")).font(.caption).foregroundStyle(.secondary)
                }.padding(22).background(Palette.card,in:RoundedRectangle(cornerRadius:18))
                VStack(alignment:.leading,spacing:16){
                    Text(L("其他")).font(.headline)

                    HStack { Button(L("运行日志")) { logs.toggle() }; Button(L("重启设备服务")) { Task { await model.restartService() } }.disabled(model.serviceRestarting); Button(L("退出应用")) { NSApp.terminate(nil) } }
                    Button(L("导出日志")) { Task { await exportLogs() } }.disabled(exportingLogs)
                    if logs { ForEach(Array((model.state["logs"] as? [[String: Any]] ?? []).enumerated()), id: \.offset) { item in Text(Model.displayMessage(item.element["message"] as? String ?? "")).font(.caption).foregroundStyle(.secondary) } }
                }.padding(22).background(Palette.card, in: RoundedRectangle(cornerRadius: 18))
            }.frame(maxWidth: 820).frame(maxWidth: .infinity).disabled(saving)
        }
        Text(Model.displayMessage(status)).font(.caption).foregroundStyle(.secondary)
    }.buttonStyle(FlatButtonStyle()).toggleStyle(.switch)
        .sheet(isPresented: $mouseFeel) { MouseFeelView(model: model) }
        .onAppear { load() }.onChange(of: active) { _, shown in if shown && !dirty && !saving { load() } }
        .onChange(of: model.state["groupId"] as? String) { _, _ in if !dirty && !saving { load() } }
    }
}
struct PairingView: View {
    @ObservedObject var model: Model
    let back: () -> Void
    @Environment(\.colorScheme) private var colorScheme
    @State private var code = ""; @State private var input = ""; @State private var qr: NSImage?
    @State private var showing = true; @State private var busy = false
    @State private var loading = false; @State private var alive = true; @State private var error = ""
    @State private var deadline = Date.distantPast; @State private var now = Date(); @State private var duration = 60.0
    @State private var directPairing = false
    @State private var pairingHost = ""
    @State private var directCode = ""
    @State private var directError = ""
    @State private var host = ""
    @State private var connecting = false
    @State private var connectionMessage = ""
    @State private var copiedCode = false
    @State private var groupEstablished = false
    @State private var initialPeers: Set<String>?
    @State private var waitingConnection = false
    private let timer = Timer.publish(every: 1, on: .main, in: .common).autoconnect()
    private var remaining: Double { max(0, deadline.timeIntervalSince(now)) }
    private var formatted: String { code.count == 8 && remaining > 0 ? String(code.prefix(4)) + " " + String(code.suffix(4)) : "···· ····" }
    private var darkQRCode: Bool { (model.state["theme"] as? String == "dark") || (model.state["theme"] as? String != "light" && colorScheme == .dark) }
    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack {
                Text(L("添加设备")).font(.system(size: 26, weight: .semibold)).accessibilityAddTraits(.isHeader)
                Spacer()
                Button(action: back) { Label(L("返回设备"), systemImage: "chevron.left") }.disabled(busy)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(L("让两台设备连接同一局域网，并打开 LanLink。")).font(.callout).foregroundStyle(.secondary)
                    pairingStatus
                    HStack(alignment: .top, spacing: 16) {
                        shareCard
                        joinCard
                    }
                    manualConnection
                    otherDeviceCard
                }.frame(maxWidth: 900, alignment: .leading).frame(maxWidth: .infinity, alignment: .leading)
            }
        }.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .buttonStyle(FlatButtonStyle())
        .sheet(isPresented: $directPairing) {
            VStack(alignment: .leading, spacing: 14) {
                Text(L("通过 IP 配对")).font(.headline)
                Text(L("请让对方打开添加设备页面")).foregroundStyle(.secondary)
                TextField(L("对方 IPv4 地址"), text: $pairingHost)
                TextField(L("八位数字配对码"), text: $directCode)
                if !directError.isEmpty { Text(L(directError)).foregroundStyle(Palette.danger) }
                HStack {
                    Button(L("取消")) { directPairing = false }
                    Spacer()
                    Button(L("申请配对")) {
                        let address = pairingHost.trimmingCharacters(in: .whitespacesAndNewlines)
                        let parts = address.split(separator: ".", omittingEmptySubsequences: false)
                        guard parts.count == 4, parts.allSatisfy({ part in
                            !part.isEmpty && part.count <= 3 && part.utf8.allSatisfy { (48...57).contains($0) }
                                && (Int(part) ?? 256) <= 255
                        }) else { directError = "请输入有效的 IPv4 地址"; return }
                        let code = PairingCode.normalized(directCode)
                        guard PairingCode.valid(code) else { directError = "请输入完整的八位数字配对码。"; return }
                        input = code
                        directPairing = false
                        Task { await join(address: address) }
                    }.buttonStyle(.borderedProminent).tint(Palette.accent)
                }
            }.padding(24).frame(width: 360)
        }
        .task { alive = true; await refresh() }
        .onReceive(timer) { value in now = value; if remaining <= 0 { qr = nil }; Task { await refresh() } }
        .onDisappear { alive = false; qr = nil; Task { _ = try? await model.call("pairing-stop") } }
    }
    private func cardHeading(_ title: String, icon: String, hint: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(L(title), systemImage: icon).font(.headline).foregroundStyle(Palette.ink)
                .accessibilityAddTraits(.isHeader)
            Text(L(hint)).font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
    }
    private func card<Content: View>(_ background: Color, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 12, content: content)
            .padding(20).frame(maxWidth: .infinity, alignment: .leading)
            .background(background, in: RoundedRectangle(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(Palette.line))
    }
    private var otherDeviceCard: some View {
        card(Palette.card) {
            cardHeading("其他设备", icon: "dot.radiowaves.left.and.right", hint: "没有安装 LanLink 的平板、手机或电脑，可以把主设备当作蓝牙键盘和鼠标连接。添加后会显示在设备列表和布局中。")
            Button(L("添加其他设备")) { Task { await model.startExternalAdd() } }.accessibilityIdentifier("addOtherDevice")
        }
    }
    private var shareCard: some View {
        card(Palette.canvas) {
            cardHeading("分享本机配对码", icon: "qrcode", hint: "让对方在 LanLink 扫码，或输入下方配对码。")
            Text(formatted).font(.system(size: 36, weight: .semibold, design: .monospaced))
                .foregroundStyle(Palette.accent).textSelection(.enabled)
            ProgressView(value: min(remaining / duration, 1)).tint(Palette.accent)
            Text(remaining > 0 ? LF("{0} 秒后刷新 · 每分钟自动更换", String(Int(ceil(remaining)))) : L("正在刷新配对码…"))
                .font(.caption).foregroundStyle(.secondary)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { copyButton; qrButton }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 8) { copyButton; qrButton }
            }
            if showing, remaining > 0, let qr {
                let image = Image(nsImage: qr).resizable().interpolation(.none).scaledToFit()
                Group {
                    if darkQRCode { image.colorInvert() } else { image }
                }
                    .frame(width: 168, height: 168).padding(10)
                    .background(darkQRCode ? Color.black : Color.white, in: RoundedRectangle(cornerRadius: 12))
                    .accessibilityLabel(L("二维码"))
            }
        }
    }
    private var copyButton: some View {
        Button(L(copiedCode ? "配对码已复制" : "复制配对码")) {
            NSPasteboard.general.clearContents(); NSPasteboard.general.setString(code, forType: .string); copiedCode = true
        }.disabled(code.count != 8 || remaining <= 0)
    }
    private var qrButton: some View {
        Button(L(showing ? "隐藏二维码" : "点击查看二维码")) { showing.toggle(); qr = nil; Task { await refresh() } }.disabled(loading || busy)
    }
    private var joinCard: some View {
        card(Palette.card) {
            cardHeading("输入对方配对码", icon: "keyboard", hint: "输入对方「添加设备」页面的八位数字")
            Text(L("八位数字配对码")).font(.caption).foregroundStyle(.secondary)
            TextField(L("其他设备的八位数字配对码"), text: $input, prompt: Text("0000 0000"))
                .font(.system(size: 24, design: .monospaced))
                .textFieldStyle(.plain).padding(12)
                .background(Palette.canvas, in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Palette.line))
                .disabled(busy || waitingConnection)
                .onSubmit { Task { await join() } }
                .onChange(of: input) { _, value in
                    let normalized = PairingCode.normalized(value)
                    if normalized != value { input = normalized }
                    guard !waitingConnection else { return }
                    if normalized.count > 8 || !normalized.utf8.allSatisfy({ (48...57).contains($0) }) {
                        error = "配对码应为八位数字，可粘贴带空格或换行的分组码。"
                    } else {
                        error = ""
                    }
                }
            Button(L(busy ? "正在配对…" : groupEstablished ? "配对并合并设备组" : "配对并加入")) { Task { await join() } }
                .buttonStyle(.borderedProminent).tint(Palette.accent).controlSize(.large).disabled(busy || waitingConnection)
            Text(L("双方已有分组会一并合并。")).font(.caption).foregroundStyle(.secondary)
            Button(L("无法连接？")) { directError = ""; directPairing = true }
                .font(.caption).buttonStyle(.plain).foregroundStyle(.secondary)
                .disabled(busy || waitingConnection)
        }
    }
    @ViewBuilder private var pairingStatus: some View {
        if !error.isEmpty {
            Text(Model.displayMessage(error)).font(.callout).foregroundStyle(Palette.ink)
                .fixedSize(horizontal: false, vertical: true).padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Palette.canvas, in: RoundedRectangle(cornerRadius: 10))
        }
    }
    private var manualConnection: some View {
        DisclosureGroup(L("已配对设备无法自动连接？")) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    TextField(L("已配对设备的局域网 IP"), text: $host).textFieldStyle(.roundedBorder).disabled(connecting)
                    Button(L(connecting ? "正在连接…" : "手动连接")) { Task { await connect() } }.disabled(connecting)
                }
                if !connectionMessage.isEmpty { Text(Model.displayMessage(connectionMessage)).fixedSize(horizontal: false, vertical: true).accessibilityIdentifier("manualConnectionStatus") }
            }.padding(.top, 8)
        }.font(.caption).foregroundStyle(.secondary)
    }
    private func refresh() async {
        guard alive, !loading, !busy else { return }; loading = true; defer { loading = false }
        do {
            let state = try await model.call("state"); guard alive else { return }
            let online = Set((state["peers"] as? [[String: Any]] ?? []).compactMap { $0["id"] as? String })
            if let initialPeers, waitingConnection ? !online.isEmpty : !online.isSubset(of: initialPeers) {
                alive = false; model.sidebarPage = "devices"; model.showSuccessToast("设备已连接"); return
            }
            if initialPeers == nil { initialPeers = online }
            let result = try await model.call("pairing", ["reveal": showing]); guard alive else { return }
            groupEstablished = result["groupEstablished"] as? Bool ?? false
            let nextCode = result["code"] as? String ?? ""; if nextCode != code { copiedCode = false }; code = nextCode; now = Date(); deadline = now.addingTimeInterval((result["remainingMs"] as? Double ?? 0) / 1000)
            duration = (result["durationMs"] as? Double ?? 60000) / 1000
            if showing, let data = result["qr"] as? String, let suffix = data.split(separator: ",").last, let bytes = Data(base64Encoded: String(suffix)) { qr = NSImage(data: bytes) }
        } catch { code = ""; qr = nil; deadline = .distantPast; self.error = error.localizedDescription }
    }
    private func connect() async {
        guard !connecting else { return }; connecting = true; defer { connecting = false }
        connectionMessage = "正在连接“" + host.trimmingCharacters(in: .whitespacesAndNewlines) + "”…"
        do {
            let result = try await model.call("connect", ["host": host.trimmingCharacters(in: .whitespacesAndNewlines), "port": 45831])
            connectionMessage = result["message"] as? String ?? "设备已连接"
            await model.refresh()
        } catch { connectionMessage = Model.readableMessage(error.localizedDescription) + "。请检查地址、同组状态及对方是否在线，再重试。" }
    }
    private func join(address: String? = nil) async {
        input = PairingCode.normalized(input)
        guard PairingCode.valid(input) else { error = "请输入完整的八位数字配对码。"; return }
        guard !busy, !waitingConnection else { return }
        busy = true; error = "正在准备加入…"; defer { busy = false }
        do {
            let state = try await model.call("state")
            groupEstablished = state["groupEstablished"] as? Bool ?? false
            let wasFirstDevice = (state["knownDevices"] as? [String: [String: Any]] ?? [:]).isEmpty && (state["groupMemberCount"] as? Int ?? 1) <= 1
            let alert = NSAlert(); alert.messageText = L(groupEstablished ? "配对并合并设备组？" : "加入其他组？")
            alert.informativeText = L(groupEstablished ? "配对成功后，双方组内的所有设备将合并为一组，保留已有设备授权。离线设备重新上线后自动同步，无需逐台配对。" : "本机将加入对方的组，在同一局域网内自动连接。")
            alert.addButton(withTitle: L("加入")); alert.addButton(withTitle: L("取消"))
            guard let window = model.appDelegate?.mainWindow else {
                error = "无法显示加入确认，请重新打开主窗口。"; return
            }
            window.makeKeyAndOrderFront(nil)
            let response: NSApplication.ModalResponse = await withCheckedContinuation { continuation in
                alert.beginSheetModal(for: window) { continuation.resume(returning: $0) }
            }
            guard response == .alertFirstButtonReturn else { error = "已取消加入。"; return }
            error = "正在查找设备并配对…"
            var arguments: [String: Any] = ["code": input, "expectedGroup": state["groupId"] as? String ?? ""]
            if let address { arguments["host"] = address }
            _ = try await model.call("join", arguments)
            await model.refresh(); model.showFirstDevicePermissionGuideIfNeeded(wasFirstDevice: wasFirstDevice); waitingConnection = true; initialPeers = []; input = ""; showing = false; qr = nil; error = "已配对，正在同步组内设备…"
        } catch { self.error = error.localizedDescription }
    }
}

@MainActor final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    let model: Model; var mainWindow: NSWindow!
    init(preferences: UserDefaults = .standard) {
        model = Model(preferences: preferences)
        super.init()
    }
    private(set) var instance: InstanceLease?
    private var launchedInBackground = CommandLine.arguments.contains("--background")
    private func captureLoginEvent() {
        if NSAppleEventManager.shared().currentAppleEvent?.paramDescriptor(forKeyword: keyAEPropData)?.enumCodeValue == keyAELaunchedAsLogInItem {
            launchedInBackground = true
        }
    }
    private var redirecting = false
    var waitingForFirstOpen: Bool { launchedInBackground && !openedMain }
    private var openedMain = false
    func applicationWillFinishLaunching(_ notification: Notification) {
        captureLoginEvent()
        let args = CommandLine.arguments
        let data = args.firstIndex(of: "--data").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil } ?? InstanceLease.defaultDirectory
        model.initializeLanguage(dataDirectory: data)
        let lease = InstanceLease(dataDirectory: data); instance = lease
        do {
            guard try lease.acquire() else { if launchedInBackground { redirecting = true; NSApp.terminate(nil) } else { redirectToExistingInstance() }; return }
            // Older released bundles have no lease implementation. Prefer their
            // existing default-profile window instead of starting a rival host.
            let defaultDirectory = InstanceLease(dataDirectory: InstanceLease.defaultDirectory).directory
            if lease.directory == defaultDirectory,
               let legacy = NSRunningApplication.runningApplications(withBundleIdentifier: "com.lanlink.native")
                .filter({ app in
                    guard app.processIdentifier != ProcessInfo.processInfo.processIdentifier, !app.isTerminated,
                          let url = app.bundleURL else { return false }
                    return Bundle(url: url)?.object(forInfoDictionaryKey: "LanLinkInstanceProtocol") as? Int != 1
                }).sorted(by: { ($0.launchDate ?? .distantPast) < ($1.launchDate ?? .distantPast) }).first {
                if launchedInBackground { redirecting = true; NSApp.terminate(nil) }
                else { redirectToExistingInstance(legacy) }
                return
            }
            DistributedNotificationCenter.default().addObserver(self, selector: #selector(receiveReopen(_:)), name: InstanceLease.reopenNotification, object: lease.directory)
        } catch {
            redirecting = true
            if launchedInBackground { NSLog("%@", error.localizedDescription) }
            else {
                let alert = NSAlert(); alert.messageText = L("无法启动 LanLink"); alert.informativeText = error.localizedDescription
                alert.runModal()
            }
            NSApp.terminate(nil)
        }
    }
    private func redirectToExistingInstance(_ legacy: NSRunningApplication? = nil) {
        redirecting = true
        Task { @MainActor in
            // A simultaneous launch may find the lease before its owner has
            // written the PID or installed the reopen observer.
            for _ in 0..<20 {
                guard let lease = instance else { break }
                DistributedNotificationCenter.default().postNotificationName(InstanceLease.reopenNotification, object: lease.directory, userInfo: nil, deliverImmediately: true)
                let app = legacy ?? lease.ownerPID().flatMap { NSRunningApplication(processIdentifier: $0) }
                if let app, !app.isTerminated, app.bundleIdentifier == "com.lanlink.native", let url = app.bundleURL {
                    app.activate(options: [.activateAllWindows])
                    let configuration = NSWorkspace.OpenConfiguration(); configuration.activates = true; configuration.createsNewApplicationInstance = false
                    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                        NSWorkspace.shared.openApplication(at: url, configuration: configuration) { _, _ in continuation.resume() }
                    }
                    break
                }
                if legacy == nil, (try? lease.acquire()) == true {
                    // The owner may exit while a second launch is handing over.
                    // Recover ownership instead of leaving the user with no app.
                    redirecting = false
                    DistributedNotificationCenter.default().addObserver(self, selector: #selector(receiveReopen(_:)), name: InstanceLease.reopenNotification, object: lease.directory)
                    startMainInterface()
                    return
                }
                try? await Task.sleep(nanoseconds: 100_000_000)
            }
            NSApp.terminate(nil)
        }
    }
    @objc private func receiveReopen(_ notification: Notification) { if instance?.isOwner == true && !redirecting { showMain() } }
    func applicationDidFinishLaunching(_ notification: Notification) {
        captureLoginEvent()
        startMainInterface()
        if instance?.isOwner == true, !redirecting { model.migrateStartup() }
    }
    private func startMainInterface() {
        guard instance?.isOwner == true, !redirecting, mainWindow == nil else { return }
        model.appDelegate = self
        applyDockIconVisibility(hidden: model.dockIconHidden)
        mainWindow = MainAppWindow(contentRect: NSRect(x: 0, y: 0, width: 1024, height: 720), styleMask: [.borderless, .closable, .resizable, .miniaturizable], backing: .buffered, defer: false)
        mainWindow.collectionBehavior.insert(.fullScreenPrimary)
        mainWindow.title = "LanLink"; mainWindow.titleVisibility = .hidden; mainWindow.titlebarAppearsTransparent = false; mainWindow.titlebarSeparatorStyle = .none; mainWindow.isOpaque = false; mainWindow.backgroundColor = .clear; mainWindow.isReleasedWhenClosed = false; mainWindow.delegate = self
        mainWindow.contentViewController = NSHostingController(rootView: Home(model: model).foregroundStyle(Palette.ink).font(.system(size: 14))); if !mainWindow.setFrameUsingName("LanLink.MainWindow") { mainWindow.center() }; mainWindow.setFrameAutosaveName("LanLink.MainWindow"); if !launchedInBackground { mainWindow.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps: true) }; model.launch();NSApp.servicesProvider=self;NSUpdateDynamicServices()
        installMainMenu()
    }
    func installMainMenu() {
        let menu = NSMenu()
        let appItem = NSMenuItem(title: "LanLink", action: nil, keyEquivalent: ""); menu.addItem(appItem)
        let appMenu = NSMenu(title: "LanLink"); appItem.submenu = appMenu
        let services = NSMenu(title: L("服务")); let servicesItem = NSMenuItem(title: L("服务"), action: nil, keyEquivalent: ""); servicesItem.submenu = services; appMenu.addItem(servicesItem); NSApp.servicesMenu = services
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: L("隐藏 LanLink"), action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        appMenu.addItem(withTitle: L("退出 LanLink"), action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        let editItem = NSMenuItem(title: L("编辑"), action: nil, keyEquivalent: ""); menu.addItem(editItem)
        let edit = NSMenu(title: L("编辑")); editItem.submenu = edit
        edit.addItem(withTitle: L("撤销"), action: Selector(("undo:")), keyEquivalent: "z")
        let redo = edit.addItem(withTitle: L("重做"), action: Selector(("redo:")), keyEquivalent: "z"); redo.keyEquivalentModifierMask = [.command, .shift]
        edit.addItem(.separator())
        edit.addItem(withTitle: L("剪切"), action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        edit.addItem(withTitle: L("复制"), action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        edit.addItem(withTitle: L("粘贴"), action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: L("全选"), action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        let windowItem = NSMenuItem(title: L("窗口"), action: nil, keyEquivalent: ""); menu.addItem(windowItem)
        let windows = NSMenu(title: L("窗口")); windowItem.submenu = windows; NSApp.windowsMenu = windows
        windows.addItem(withTitle: L("关闭窗口"), action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        windows.addItem(withTitle: L("最小化"), action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windows.addItem(withTitle: L("缩放"), action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        windows.addItem(.separator()); windows.addItem(withTitle: L("全部置于前面"), action: #selector(NSApplication.arrangeInFront(_:)), keyEquivalent: "")
        NSApp.mainMenu = menu
    }
    @discardableResult func applyDockIconVisibility(hidden: Bool) -> Bool {
        // Keep a way back to the app even when the device service is unavailable.
        model.installStatusItem()
        let policy: NSApplication.ActivationPolicy = hidden ? .accessory : .regular
        guard NSApp.activationPolicy() != policy else { return true }
        let keyWindow = NSApp.keyWindow
        guard NSApp.setActivationPolicy(policy) else { return false }
        // AppKit can hide/deactivate windows while changing the Dock policy.
        if let keyWindow {
            DispatchQueue.main.async { [weak self, weak keyWindow] in
                guard let self, !self.model.closing, let keyWindow else { return }
                NSApp.activate(ignoringOtherApps: true)
                keyWindow.makeKeyAndOrderFront(nil)
            }
        }
        return true
    }
    func closeMainWindow() {
        mainWindow.orderOut(nil)
        if model.remoteModels.isEmpty { model.releaseAll() }
    }
    @objc func showMain() { guard let mainWindow, !model.closing else { return }; openedMain = true; NSApp.unhide(nil); mainWindow.deminiaturize(nil); mainWindow.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps: true) }
    @objc func releaseControl() { model.releaseAll() }
    @objc func quitApp() { NSApp.terminate(nil) }
    private var quickPopover: NSPopover?
    @objc func statusItemClicked(_ sender: NSStatusBarButton) {
        if NSApp.currentEvent?.type == .rightMouseUp, let item = model.statusItem, let menu = model.statusMenu {
            quickPopover?.performClose(nil)
            item.menu = menu; sender.performClick(nil); item.menu = nil
            return
        }
        if let popover = quickPopover, popover.isShown { popover.performClose(nil); return }
        let popover = NSPopover(); popover.behavior = .transient; popover.animates = true
        popover.contentViewController = NSHostingController(rootView: QuickPanelView(model: model, close: { [weak popover] in popover?.performClose(nil) }, openMain: { [weak self] in self?.showMain() }))
        quickPopover = popover
        NSApp.activate(ignoringOtherApps: true)
        popover.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
    }
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool { showMain(); return true }
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply { if redirecting || mainWindow == nil { return .terminateNow }; model.quit(); return .terminateLater }
    func applicationWillTerminate(_ notification: Notification) { DistributedNotificationCenter.default().removeObserver(self); instance?.release() }
    func windowShouldClose(_ sender: NSWindow) -> Bool { if sender === mainWindow { closeMainWindow(); return false }; if let remote = model.remoteModel(for: sender) { remote.closeRemote() }; if sender === model.permissionWindow { model.permissionWindow = nil; model.perform("permission-dismiss") }; return true }
    func windowDidResignKey(_ notification: Notification) {
        guard let w = notification.object as? NSWindow, let remote = model.remoteModel(for:w) else { return }
        remote.remoteSurface?.releaseHeld()
        if !remote.remotePhone && remote.controlling && !remote.showingInputModeDialog {
            let resume=remote.autoControl; remote.release(); remote.resumeRemote=resume
        }
    }
    func windowDidBecomeKey(_ notification: Notification) {
        guard let w=notification.object as? NSWindow, let remote=model.remoteModel(for:w) else { return }
        for other in model.remoteModels.values where other !== remote && other.controlling && !other.showingInputModeDialog {
            let resume=other.autoControl; other.release(); other.resumeRemote=resume
        }
        if remote.resumeRemote {
            remote.resumeRemote=false; remote.autoControl=true
            Task { await remote.beginRemoteControl() }
        }
    }
    func windowDidEndLiveResize(_ notification: Notification) {
        guard let window = notification.object as? NSWindow, let remote = model.remoteModel(for:window) else { return }
        remote.remoteDock.align()
        remote.remoteDock.used()
    }
    func windowWillUseStandardFrame(_ window: NSWindow, defaultFrame: NSRect) -> NSRect {
        guard let remote = model.remoteModel(for: window), remote.remotePC,
              var area = window.screen?.visibleFrame else { return defaultFrame }
        area.size.height -= 38
        let size = PCViewport.size(ratio: remote.remoteRatio, proposed: area.size, limit: area.size)
        return NSRect(x: area.midX - size.width/2, y: area.midY - size.height/2, width: size.width, height: size.height)
    }
    func windowWillResize(_ sender: NSWindow, to size: NSSize) -> NSSize {
        guard let model = model.remoteModel(for: sender), let area = sender.screen?.visibleFrame else { return size }
        let ratio = model.remoteRatio
        if model.remotePC {
            let limit = NSSize(width: area.width, height: area.height - 38)
            var proposed = size
            // A single-edge drag changes only one dimension. Let it drive the other.
            if abs(size.width - sender.frame.width) < abs(size.height - sender.frame.height) * ratio {
                proposed.width = limit.width
            } else {
                proposed.height = limit.height
            }
            return PCViewport.size(ratio: ratio, proposed: proposed, limit: limit)
        }
        guard model.remotePhone else { return size }
        let width=min(area.width-(model.remoteSidebarCollapsed ? 0 : 64),(area.height-86)*ratio,max(260,158*ratio,size.width))
        return NSSize(width:width,height:width/ratio)
    }
}

#if !LANLINK_MODEL_TEST
// One AppKit lifecycle owns every window and menu. SwiftUI is hosted only as content,
// so it cannot replace the responder-chain editing menu after launch/reactivation.
@main enum LanLinkApp {
    @MainActor static func main() {
        if CommandLine.arguments.contains("--login-launcher") {
            // Start a separate app instance through Launch Services so the UI
            // process outlives the login agent and can be reopened normally.
            let opener = Process()
            opener.executableURL = URL(fileURLWithPath: "/usr/bin/open")
            opener.arguments = ["-g", "-n", "-a", Bundle.main.bundleURL.path, "--args", "--background"]
            do { try opener.run(); opener.waitUntilExit() }
            catch { NSLog("Could not start LanLink at login: %@", error.localizedDescription) }
            return
        }
        let application = NSApplication.shared
        let delegate = AppDelegate(); application.delegate = delegate
        application.setActivationPolicy(delegate.model.dockIconHidden ? .accessory : .regular)
        withExtendedLifetime(delegate) { application.run() }
    }
}
#endif

@MainActor final class EdgeGlowPanel:NSPanel{
    static var current:EdgeGlowPanel?;var counting=false
    private static var gameNotice: NSPanel?
    private static func showGameNotice() {
        guard let screen = NSScreen.screens.first(where: { $0.frame.contains(NSEvent.mouseLocation) }) ?? NSScreen.main else { return }
        gameNotice?.close()
        let view = NSHostingView(rootView: VStack(alignment:.leading,spacing:5) {
            Text(L("游戏模式已生效")).font(.headline).foregroundStyle(Palette.accent)
            Text(L("已暂停屏幕边缘切换，离开游戏后自动恢复")).foregroundStyle(Palette.ink)
        }.padding(.horizontal,18).padding(.vertical,14).background(Palette.card,in:RoundedRectangle(cornerRadius:16))
            .overlay(RoundedRectangle(cornerRadius:16).stroke(Palette.line)).fixedSize())
        let size = view.fittingSize
        let rect = NSRect(x:screen.visibleFrame.maxX-size.width-22,y:screen.visibleFrame.minY+22,width:size.width,height:size.height)
        let panel = EdgeGlowPanel(contentRect:rect,styleMask:[.borderless,.nonactivatingPanel],backing:.buffered,defer:false)
        panel.isReleasedWhenClosed=false;panel.isOpaque=false;panel.backgroundColor = .clear
        panel.ignoresMouseEvents=true;panel.level = .statusBar;panel.hidesOnDeactivate=false
        panel.collectionBehavior=[.canJoinAllSpaces,.fullScreenAuxiliary]
        panel.contentView=view;gameNotice=panel;panel.orderFrontRegardless()
        DispatchQueue.main.asyncAfter(deadline:.now()+5) { [weak panel] in
            guard let panel, gameNotice === panel else { return }
            panel.close();gameNotice=nil
        }
    }
    static func feedback(_ f:[String:Any]){
        let phase=f["phase"] as? String ?? "",edge=f["edge"] as? String ?? ""
        if phase=="game" { showGameNotice(); return }
        if phase=="clear" || phase=="cancel"{if phase=="clear" || current?.counting==true{current?.close();current=nil};return}
        guard ["left","right","top","bottom"].contains(edge) else{return}
        if phase=="countdown"{
            if current?.counting != true || (current?.contentView as? EdgeGlowDrawing)?.edge != edge{show(edge:edge,countdown:true)}
            let p=max(0,min(1,f["progress"] as? Double ?? 0));current?.alphaValue=0.5*p
            if let drawing=current?.contentView as? EdgeGlowDrawing{drawing.thickness=10+22*p;drawing.needsDisplay=true};return
        }
        guard ["depart","return","hold"].contains(phase) else{return}
        if phase != "depart" || current?.counting != true || (current?.contentView as? EdgeGlowDrawing)?.edge != edge{show(edge:edge)}
        guard let panel=current else{return};panel.counting=false
        let hide=f["hideAway"] as? Bool ?? false,back=phase=="return"
        let start:Double=back ? (hide ? 0:0.5):0.5,end:Double=(back || hide) ? 0:0.5,peak:Double=(back && hide) ? 0.5:1
        panel.alphaValue=start
        if phase=="hold"{panel.alphaValue=end;if end==0{panel.close();current=nil};return}
        Task{@MainActor in
            let began=Date(),duration=back ? 0.26:0.34
            while current === panel{
                let t=Date().timeIntervalSince(began)
                if t>=duration{panel.alphaValue=end;if end==0{panel.close();current=nil};break}
                panel.alphaValue=t<0.1 ? start+(peak-start)*t/0.1:peak+(end-peak)*(t-0.1)/(duration-0.1)
                try? await Task.sleep(nanoseconds:16_000_000)
            }
        }
    }
    static func show(edge:String,countdown:Bool=false){guard let screen=NSScreen.main else{return};current?.close();var r=screen.frame
        if edge=="left"{r.size.width=64};if edge=="right"{r.origin.x=r.maxX-64;r.size.width=64};if edge=="top"{r.origin.y=r.maxY-64;r.size.height=64};if edge=="bottom"{r.size.height=64}
        let panel=EdgeGlowPanel(contentRect:r,styleMask:[.borderless,.nonactivatingPanel],backing:.buffered,defer:false);current=panel;panel.counting=countdown;panel.isReleasedWhenClosed=false;panel.isOpaque=false;panel.backgroundColor = .clear;panel.hasShadow=false;panel.ignoresMouseEvents=true;panel.level = .floating;panel.collectionBehavior=[.canJoinAllSpaces,.fullScreenAuxiliary];panel.contentView=EdgeGlowDrawing(frame:NSRect(origin:.zero,size:r.size),edge:edge);panel.alphaValue=0;panel.orderFrontRegardless()
    }
    override var canBecomeKey:Bool{false}
}
final class EdgeGlowDrawing:NSView{
    let edge:String;var thickness=32.0
    init(frame:NSRect,edge:String){self.edge=edge;super.init(frame:frame)}
    required init?(coder:NSCoder){return nil}
    override func draw(_ dirtyRect:NSRect){var strip=bounds;if edge=="left"{strip.size.width=thickness};if edge=="right"{strip.origin.x=strip.maxX-thickness;strip.size.width=thickness};if edge=="top"{strip.origin.y=strip.maxY-thickness;strip.size.height=thickness};if edge=="bottom"{strip.size.height=thickness};NSGradient(starting:NSColor.systemPurple.withAlphaComponent(0.9),ending:.clear)?.draw(in:strip,angle:edge=="left" ? 0:edge=="right" ? 180:edge=="top" ? 270:90)}
}
// Menu bar quick panel: online devices with their common actions, shown at the status item.
struct QuickPanelView: View {
    @ObservedObject var model: Model
    let close: () -> Void
    let openMain: () -> Void
    var online: [Device] { model.devices.filter { !$0.local && $0.online && !$0.external } }
    var localName: String { model.state["name"] as? String ?? "" }
    var controllingElsewhere: Bool { !((model.state["active"] as? String) ?? "").isEmpty }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 32, height: 32)
                VStack(alignment: .leading, spacing: 2) {
                    Text("LanLink").font(.system(size: 14, weight: .semibold))
                    Text(localName.isEmpty ? L("本机") : localName + " · " + L("本机")).font(.caption).foregroundStyle(Palette.muted).lineLimit(1)
                }
                Spacer()
            }
            HStack(spacing: 6) {
                Text(L("在线设备")).font(.caption.weight(.semibold)); Text("\(online.count)").font(.caption)
            }.foregroundStyle(Palette.muted)
            if !model.serviceReady { empty(L("正在连接设备服务…")) }
            else if online.isEmpty { empty(L("暂无在线设备。请打开对方 LanLink，并保持同一网络。")) }
            else if online.count > 3 { ScrollView { cards }.frame(height: 390) }
            else { cards }
            Divider()
            HStack(spacing: 8) {
                Button { close(); openMain() } label: { Text(L("打开 LanLink")).frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent).tint(Palette.accent).controlSize(.large).keyboardShortcut(.defaultAction)
                iconButton("arrow.uturn.backward", "返回本机键鼠", Palette.accent) { close(); model.releaseAll() }.disabled(!controllingElsewhere)
                iconButton("power", "退出 LanLink", Palette.danger) { close(); NSApp.terminate(nil) }
            }
        }.padding(16).frame(width: 340)
    }
    var cards: some View { VStack(spacing: 8) { ForEach(online) { device in QuickPanelDeviceCard(model: model, device: device, close: close) } } }
    func empty(_ message: String) -> some View {
        VStack(spacing: 10) {
            Image(systemName: "desktopcomputer").font(.system(size: 20)).foregroundStyle(Palette.accent).frame(width: 46, height: 46).background(Palette.accentSoft, in: Circle())
            Text(message).font(.caption).foregroundStyle(Palette.muted).multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
        }.frame(maxWidth: .infinity).padding(.vertical, 10)
    }
    func iconButton(_ symbol: String, _ title: String, _ tint: Color, _ action: @escaping () -> Void) -> some View {
        Button(action: action) { Image(systemName: symbol).font(.system(size: 14, weight: .medium)).foregroundStyle(tint).frame(width: 34, height: 30) }
            .buttonStyle(.bordered).controlSize(.large).help(L(title)).accessibilityLabel(L(title))
    }
}
struct QuickPanelDeviceCard: View {
    @ObservedObject var model: Model
    let device: Device
    let close: () -> Void
    var mouseHere: Bool { model.state["active"] as? String == device.id }
    var statusColor: Color { switch device.layoutOnlineStatus { case "在线": return Palette.success; case "未授权": return Palette.danger; case "未就绪": return Palette.warning; default: return Palette.muted } }
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                Image(systemName: device.symbol).font(.system(size: 15)).foregroundStyle(Palette.accent).frame(width: 32, height: 32).background(Palette.accentSoft, in: RoundedRectangle(cornerRadius: 9))
                VStack(alignment: .leading, spacing: 2) {
                    Text(device.name).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                    Text(device.layoutDeviceType + (device.id == model.masterID ? L(" · 主设备") : "")).font(.caption2).foregroundStyle(Palette.muted)
                }
                Spacer()
                HStack(spacing: 5) { Circle().fill(statusColor).frame(width: 6, height: 6); Text(L(device.layoutOnlineStatus)).font(.caption2) }.foregroundStyle(statusColor)
            }
            Grid(horizontalSpacing: 6, verticalSpacing: 6) {
                GridRow {
                    action("桌面控制", "display", ["input", "screen"]) { NSApp.activate(ignoringOtherApps: true); model.openRemote(device) }
                    if mouseHere { action("返回本机键鼠", "arrow.uturn.backward", []) { model.releaseAll() } }
                    else { action("切换键鼠到此设备", "cursorarrow", ["input"]) { model.switchControl(device) } }
                }
                GridRow {
                    action("粘贴共享内容", "doc.on.clipboard", ["input", "clipboard"]) { model.perform("device-paste", ["id": device.id]) }
                    action("发送文件…", "paperplane", ["clipboard"]) { NSApp.activate(ignoringOtherApps: true); model.sendFiles(device) }
                }
            }
        }.padding(12).background(Palette.card, in: RoundedRectangle(cornerRadius: 12)).overlay(RoundedRectangle(cornerRadius: 12).stroke(Palette.line))
        .accessibilityElement(children: .contain).accessibilityLabel(device.name)
    }
    // Same permission and consent path as the device menu in the main window.
    func action(_ title: String, _ symbol: String, _ keys: [String], _ run: @escaping () -> Void) -> some View {
        let restricted = !keys.isEmpty && model.restricted(device, keys)
        return Button { close(); if keys.isEmpty { run() } else { model.feature(device, keys, run) } } label: {
            HStack(spacing: 6) {
                Image(systemName: symbol).font(.system(size: 11, weight: .medium)).foregroundStyle(restricted ? Palette.muted : Palette.accent).frame(width: 14)
                Text(L(title)).font(.system(size: 12)).foregroundStyle(restricted ? Palette.muted : Palette.ink).lineLimit(1)
                Spacer(minLength: 0)
            }.padding(.horizontal, 9).padding(.vertical, 7).frame(maxWidth: .infinity)
            .background(Palette.surface, in: RoundedRectangle(cornerRadius: 9)).overlay(RoundedRectangle(cornerRadius: 9).stroke(Palette.line))
            .contentShape(RoundedRectangle(cornerRadius: 9))
        }.buttonStyle(.plain).help(restricted ? L("尚未就绪或授权 · 点击查看") : L(title)).accessibilityLabel(L(title))
    }
}
// MARK: Bluetooth-only devices, the offline shelf and canvas panning
extension Model {
    // Names the group computer whose Bluetooth the device is paired with.
    func externalStatus(_ device: Device) -> String {
        if state["active"] as? String == device.id { return L("正在控制") + " · " + device.hostName }
        if device.online { return L("蓝牙已连接 · ") + device.hostName }
        return device.hostOnline ? L("蓝牙未连接 · ") + device.hostName : device.hostName + L(" 不在线")
    }
    func removeExternal(_ device: Device) {
        let alert = NSAlert(); alert.messageText = L("移除蓝牙设备")
        alert.informativeText = L("将「") + device.name + L("」从本组移除？移除后可在该设备的蓝牙设置中忽略这台电脑。")
        alert.addButton(withTitle: L("移除")); alert.addButton(withTitle: L("取消"))
        if alert.runModal() == .alertFirstButtonReturn { perform("external-remove", ["id": device.id], success: "蓝牙设备已移除") }
        selected = nil
    }
    // Other computers keep the Bluetooth links they paired; say so before the master moves.
    func confirmMasterSwitch(_ id: String) -> Bool {
        let hosts = (state["externalDevices"] as? [[String: Any]] ?? []).filter { $0["host"] as? String != id }.compactMap { $0["hostName"] as? String }
        let names = hosts.reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        guard !names.isEmpty, id != masterID else { return true }
        let alert = NSAlert(); alert.messageText = L("切换主设备")
        alert.informativeText = L("已有蓝牙设备连接在「") + names.joined(separator: "、") + L("」的蓝牙上。切换主设备后，它们仍连接在原来的电脑，新的主设备会通过局域网经由那台电脑控制它们；那台电脑不在线时将无法操控这些蓝牙设备。确定切换主设备吗？")
        alert.addButton(withTitle: L("确认")); alert.addButton(withTitle: L("取消"))
        return alert.runModal() == .alertFirstButtonReturn
    }
    func startExternalAdd() async {
        guard !externalAddPresented else { return }
        do {
            externalAddRequest = try await call("external-add-start")
            externalAddFinished = false; externalAddPresented = true
        } catch { notice = error.localizedDescription }
    }
    func cancelExternalAdd() {
        guard !externalAddFinished, let id = externalAddRequest["requestId"] as? String else { return }
        externalAddRequest = [:]
        perform("external-add-cancel", ["requestId": id])
    }
}
struct LayoutPanSurface: NSViewRepresentable {
    final class PanView: NSView {
        private var start = NSPoint.zero, origin = NSPoint.zero, panning = false
        override var mouseDownCanMoveWindow: Bool { false }
        override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
        override func mouseDown(with event: NSEvent) {
            guard let clip = enclosingScrollView?.contentView else { return }
            start = event.locationInWindow; origin = clip.bounds.origin; panning = true
            NSCursor.closedHand.push()
        }
        override func mouseDragged(with event: NSEvent) {
            guard panning, let scroll = enclosingScrollView else { return }
            let clip = scroll.contentView, now = event.locationInWindow
            let vertical = (clip.isFlipped ? 1 : -1) * (now.y - start.y)
            let wanted = NSRect(x: origin.x - (now.x - start.x), y: origin.y + vertical, width: clip.bounds.width, height: clip.bounds.height)
            clip.scroll(to: clip.constrainBoundsRect(wanted).origin); scroll.reflectScrolledClipView(clip)
        }
        override func mouseUp(with event: NSEvent) { if panning { panning = false; NSCursor.pop() } }
    }
    func makeNSView(context: Context) -> PanView { PanView() }
    func updateNSView(_ view: PanView, context: Context) {}
}
struct OfflineDevicesTile: View {
    @ObservedObject var model: Model
    var count: Int { model.devices.filter { !$0.local && !$0.online }.count }
    var body: some View {
        Button { model.offlineDevicesPresented = true } label: {
            HStack(spacing: 14) {
                Image(systemName: "rectangle.stack").font(.system(size: 22, weight: .light)).foregroundStyle(Palette.muted).frame(width: 36, height: 32)
                VStack(alignment: .leading, spacing: 6) {
                    Text(L("不在线设备")).font(.system(size: 14, weight: .medium)).foregroundStyle(Palette.ink)
                    Text(String(count) + L(" 台 · 点击管理")).font(.system(size: 12)).foregroundStyle(Palette.muted)
                }
                Image(systemName: "chevron.right").font(.system(size: 10, weight: .semibold)).foregroundStyle(Palette.muted)
            }.padding(16).frame(width: 212, height: 78)
             .background(Palette.surface, in: RoundedRectangle(cornerRadius: 18))
             .overlay(RoundedRectangle(cornerRadius: 16).stroke(Palette.line))
        }.buttonStyle(.plain).help(L("查看并管理不在线的设备")).accessibilityIdentifier("offlineDevices")
    }
}
struct OfflineDevicesView: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    var offline: [Device] {
        model.devices.filter { !$0.local && !$0.online }.sorted {
            if $0.lastOnline != $1.lastOnline { return $0.lastOnline > $1.lastOnline }
            return ($0.name, $0.id) < ($1.name, $1.id)
        }
    }
    func detail(_ device: Device) -> String {
        device.layoutDeviceType + " · " + (device.external ? model.externalStatus(device) : L("离线")) + (model.layoutPositions[device.id] != nil ? L(" · 已在布局中") : "")
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(L("不在线设备")).font(.title2)
            Text(L("不在线的设备收纳在这里，重新上线后会自动回到设备列表。")).font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            if offline.isEmpty { Text(L("当前没有不在线的设备")).foregroundStyle(.secondary).padding(.vertical, 12) }
            ScrollView {
                VStack(spacing: 8) {
                    ForEach(offline) { device in
                        HStack(spacing: 12) {
                            Image(systemName: device.symbol).font(.system(size: 18, weight: .light)).foregroundStyle(Palette.accent)
                                .frame(width: 38, height: 38).background(Palette.accentSoft, in: RoundedRectangle(cornerRadius: 10))
                            VStack(alignment: .leading, spacing: 4) {
                                Text(device.name).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                                Text(L("上次在线") + " " + (device.lastOnline > 0
                                    ? Date(timeIntervalSince1970: device.lastOnline / 1000).formatted(date: .numeric, time: .shortened)
                                    : L("暂无记录"))).font(.caption).foregroundStyle(.secondary)
                                Text(detail(device)).font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                            }.frame(maxWidth: .infinity, alignment: .leading)
                            if model.layoutPositions[device.id] != nil { Button(L("移出布局")) { model.removeLayout(device.id) } }
                            Button(L(device.external ? "移除…" : "移出设备…")) {
                                if device.external { model.removeExternal(device) } else { model.removeDevice(device) }
                            }.foregroundStyle(Palette.danger)
                        }.padding(12).background(Palette.card, in: RoundedRectangle(cornerRadius: 12))
                         .overlay(RoundedRectangle(cornerRadius: 12).stroke(Palette.line))
                    }
                }
            }.frame(maxHeight: 360)
            HStack { Spacer(); Button(L("完成")) { dismiss() } }
        }.padding(22).frame(width: 520).buttonStyle(FlatButtonStyle())
    }
}
// The device being added has no LanLink: the user pairs it with the master's
// Bluetooth keyboard and mouse from that device's own system settings.
struct ExternalAddGuide: View {
    @ObservedObject var model: Model
    @Environment(\.dismiss) private var dismiss
    let request: [String: Any]
    @State private var name = L("蓝牙设备")
    @State private var detected = false
    @State private var count = 0
    @State private var failure = ""
    @State private var busy = false
    @State private var checking = false
    private let timer = Timer.publish(every: 1.5, on: .main, in: .common).autoconnect()
    private var requestID: String { request["requestId"] as? String ?? "" }
    private var statusText: String {
        if !failure.isEmpty { return failure }
        if detected { return L("已检测到新的蓝牙连接，可以完成添加。") }
        if count > 1 { return L("检测到多个尚未绑定的蓝牙连接，请只保留要添加的设备。") }
        return count == 1 ? L("设备已连接，正在等待键鼠通道就绪…") : L("正在等待设备连接…")
    }
    private var statusColor: Color { !failure.isEmpty || count > 1 ? Palette.danger : detected ? Palette.success : Palette.warning }
    private func step<Content: View>(_ number: Int, @ViewBuilder _ content: () -> Content) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text(String(number)).font(.system(size: 12, weight: .semibold)).foregroundStyle(Palette.accent)
                .frame(width: 24, height: 24).background(Palette.accentSoft, in: Circle())
            VStack(alignment: .leading, spacing: 8, content: content).frame(maxWidth: .infinity, alignment: .leading)
        }
    }
    private func check() {
        guard !checking, !busy, !requestID.isEmpty else { return }
        checking = true
        Task {
            defer { checking = false }
            do {
                let result = try await model.call("external-add-status", ["requestId": requestID])
                detected = result["detected"] as? Bool == true; count = result["count"] as? Int ?? 0; failure = ""
            } catch { detected = false; failure = Model.displayMessage(error.localizedDescription) }
        }
    }
    private func finish() {
        busy = true
        Task {
            defer { busy = false }
            do {
                let result = try await model.call("external-add-finish", ["requestId": requestID, "name": name])
                model.externalAddFinished = true
                model.showSuccessToast(L("已添加蓝牙设备 ") + (result["name"] as? String ?? ""))
                await model.refresh(); model.sidebarPage = "devices"; dismiss()
            } catch { failure = Model.displayMessage(error.localizedDescription) }
        }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(L("添加其他设备")).font(.title2)
            Text(request["local"] as? Bool == true ? L("本机是主设备，已作为蓝牙键盘和鼠标等待连接。") : L("主设备「") + (request["hostName"] as? String ?? "") + L("」已作为蓝牙键盘和鼠标等待连接。"))
                .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            step(1) { Text(L("在要添加的设备上打开系统设置里的蓝牙。")) }
            step(2) {
                Text(L("在可连接的设备中选择下面这个名称并配对："))
                Label(request["name"] as? String ?? "LanLink", systemImage: "dot.radiowaves.left.and.right")
                    .font(.system(size: 17, weight: .semibold)).foregroundStyle(Palette.accent).textSelection(.enabled)
                    .padding(.horizontal, 14).padding(.vertical, 10).background(Palette.accentSoft, in: RoundedRectangle(cornerRadius: 10))
                    .accessibilityIdentifier("externalBluetoothName")
            }
            step(3) { Text(L("如果主设备或该设备弹出配对请求，请在两边都选择允许。")) }
            step(4) {
                Text(L("连接成功后给它起个名字，再点击完成添加。"))
                TextField(L("蓝牙设备名称"), text: $name).textFieldStyle(.roundedBorder).frame(maxWidth: 280)
            }
            HStack(spacing: 8) {
                Circle().fill(statusColor).frame(width: 8, height: 8)
                Text(statusText).font(.callout).foregroundStyle(statusColor).fixedSize(horizontal: false, vertical: true)
            }.padding(.horizontal, 12).padding(.vertical, 9).frame(maxWidth: .infinity, alignment: .leading)
             .background(statusColor.opacity(0.10), in: RoundedRectangle(cornerRadius: 10))
            HStack {
                Spacer()
                Button(L("取消")) { dismiss() }
                Button(L("完成添加")) { finish() }.disabled(!detected || busy)
            }
        }.padding(22).frame(width: 520).buttonStyle(FlatButtonStyle())
         .onReceive(timer) { _ in check() }
    }
}
