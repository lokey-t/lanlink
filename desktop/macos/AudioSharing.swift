import SwiftUI
import AVFoundation

private struct AudioRow: Identifiable {
    let raw: [String: Any]
    var id: String { text("id") }
    var name: String { text("name") }
    func text(_ key: String) -> String { raw[key] as? String ?? "" }
    func flag(_ key: String) -> Bool { raw[key] as? Bool == true }
}

struct AudioSharingView: View {
    @ObservedObject var model: Model
    var microphone = false
    private var lane: String { microphone ? "mic" : "out" }
    private var testing: Bool { rows.contains { $0.flag("local") && $0.flag("microphoneTesting") } }
    @State private var dropID = ""
    @State private var dragToken = UUID().uuidString
    @State private var grantRequest: [String: Any]?
    private var rows: [AudioRow] {
        (model.state["audioRoutes"] as? [[String: Any]] ?? []).map { AudioRow(raw: $0) }
    }
    private func name(_ id: String) -> String {
        rows.first { $0.id == id }?.name ?? L("等待上线")
    }
    private func send(_ args: [String: Any], action: String = "audio-route") {
        Task {
            do {
                _ = try await model.call(action, args)
                await model.refresh()
            } catch { model.notice = error.localizedDescription }
        }
    }
    private func move(_ row: AudioRow, _ kind: String, _ target: String) {
        send(["owner":row.id, "kind":kind, "target":target, "rev":row.raw["rev"] ?? 0,
              "controller":row.text("controller")])
    }
    @ViewBuilder private func targets(_ row: AudioRow, _ kind: String) -> some View {
        if !row.text("controller").isEmpty {
            Button(L("跟随当前控制端")) { move(row, kind, "follow") }
        }
        ForEach(rows.filter { $0.flag("ready") }) { dest in
            Button(dest.name) { move(row, kind, dest.id) }
        }
    }
    private func grant(_ dest: AudioRow, _ key: String, _ title: String) -> some View {
        let on = dest.flag(key == "microphone" ? "microphoneGranted" : key)
        return Button((on ? "✓ " : "") + L(title)) {
            let args: [String: Any] = ["owner":model.state["id"] ?? "", "target":dest.id,
                                       "grant":key, "enabled":!on]
            if on { send(args) }
            else { grantRequest = args.merging(["label":dest.name + " · " + L(title)]) { a, _ in a } }
        }
    }
    private func chip(_ row: AudioRow, _ kind: String) -> some View {
        let mic = kind == "mic"
        let color = mic ? Palette.success : Palette.accent
        let status = row.text(kind + "Status")
        return Menu {
            targets(row, kind)
        } label: {
            HStack(spacing: 6) {
                Image(systemName: mic ? "mic" : "speaker.wave.2")
                VStack {
                    Text(row.name + " · " + L(mic ? "输入" : "输出")).lineLimit(1)
                    if !status.isEmpty { Text(L(status)).font(.caption2) }
                }
            }
            .foregroundStyle(color).frame(maxWidth: .infinity, minHeight: 42)
            .background(color.opacity(0.12), in: Capsule())
        }
        .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity)
        .draggable([dragToken, row.id, kind, String(row.raw["rev"] as? Int ?? 0), row.text("controller")].joined(separator: "|"))
        .help(L("拖动或点击选择设备"))
    }
    private func here(_ owner: AudioRow, _ dest: AudioRow, _ k: String) -> Bool {
        owner.text(k) == dest.id || (owner.id == dest.id && !rows.contains { $0.id == owner.text(k) })
    }
    private func card(_ dest: AudioRow) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 5) {
                Label(dest.name, systemImage: "desktopcomputer").font(.headline).lineLimit(1)
                if !dest.flag("ready") { Text(L("对端未支持")) }
                else {
                    Text(dest.text("controller").isEmpty ? L(dest.flag("local") ? "本机" : "在线") :
                         L("被控中") + " · " + name(dest.text("controller"))).foregroundStyle(Palette.accent)
                    if !microphone && dest.flag("speakerRequested") {
                        Text(L("对方申请接收本机扬声器声音")).foregroundStyle(Palette.warning)
                        grant(dest,"speaker","扬声器转发").buttonStyle(.bordered)
                    } else if !microphone, let editable = dest.raw["canForward"] as? Bool {
                        Text(L(editable ? "对方已允许扬声器转发" : "对方未允许扬声器转发")).foregroundStyle(Palette.muted)
                    }
                    if microphone && dest.flag("microphoneRequested") { grant(dest,"microphone","麦克风接管").buttonStyle(.bordered) }
                    if microphone && dest.flag("microphoneGranted") { Text(L(dest.flag("micSharing") ? "麦克风共享中" : "已允许对方接管本机麦克风")).foregroundStyle(Palette.success) }
                    if microphone && !dest.flag("microphoneTesting") { Text(L("对端未开启麦克风测试")) }
                    if dest.text(lane) != dest.id { Text(L(microphone ? "输入" : "输出") + " → " + name(dest.text(lane))) }
                }
            }.font(.caption).frame(width: 150, alignment: .leading)
            Divider()
            VStack(spacing: 8) {
                ForEach(rows.filter { $0.flag("ready") && here($0,dest,lane) }) { owner in chip(owner,lane) }
            }.frame(maxWidth: .infinity)
            Menu {
                if dest.flag("ready") { Menu(L("选择设备")) { targets(dest,lane) } }
                if !dest.flag("local") {
                    if !microphone { grant(dest,"speaker","扬声器转发") }
                    if microphone && !dest.flag("microphoneGranted") {
                        Button(L("仅本次连接允许麦克风接管")) {
                            send(["owner":model.state["id"] ?? "", "target":dest.id, "grant":"microphone", "enabled":true, "once":true])
                        }
                    }
                    if microphone { grant(dest,"microphone","麦克风接管") }
                    if !microphone && dest.flag("legacyPlaybackBlocked") { grant(dest,"restorePlayback","解除旧版播放限制") }
                }
            } label: { Image(systemName: "ellipsis") }.menuStyle(.borderlessButton).frame(width: 32)
        }
        .padding(16).frame(minHeight: 104)
        .background(Palette.card, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(dropID == dest.id ? Palette.accent : Palette.line))
        .dropDestination(for: String.self) { items, _ in
            guard let item = items.first, dest.flag("ready") else { return false }
            let fields = item.components(separatedBy: "|")
            guard fields.count == 5, fields[0] == dragToken, fields[2] == lane,
                  let row = rows.first(where: { $0.id == fields[1] }),
                  Int(fields[3]) == (row.raw["rev"] as? Int), fields[4] == row.text("controller") else { return false }
            move(row, fields[2], dest.id)
            return true
        } isTargeted: { over in dropID = over ? dest.id : "" }
    }
    @ViewBuilder private var testControls: some View {
        Text(L("请在两端开启测试。已有授权和路由会生效，重启应用后测试关闭。"))
        Button(L(testing ? "停止麦克风测试" : "开启本次麦克风测试")) {
            send(["enabled": !testing], action: "developer-microphone")
        }
        if testing {
            let allowed = model.permissions["microphone"] == true
            Button(L(allowed ? "禁止转发本机麦克风" : "允许转发本机麦克风")) {
                send(["id":model.state["id"] ?? "", "permission":"microphone", "enabled":!allowed], action:"permission-toggle")
            }
            if (model.state["capabilities"] as? [String:Any])?["microphone"] as? Bool == false {
                Button(L("请在系统设置中允许 LanLink 使用麦克风。")) {
                    Task { @MainActor in
                        if AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined {
                            _ = await AVCaptureDevice.requestAccess(for: .audio)
                        } else {
                            NSWorkspace.shared.open(URL(string:"x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone")!)
                        }
                        model.perform("media-status", ["key":"microphone"])
                    }
                }
            }
            if let package = Bundle.main.url(forResource: "LanLinkMic", withExtension: "pkg"),
               rows.contains(where: { $0.flag("local") && !$0.flag("virtual") }) {
                Button(L("安装 LanLink 虚拟麦克风")) { NSWorkspace.shared.open(package) }
                Text(L("安装完成后请重启 Mac。")).font(.caption).foregroundStyle(Palette.muted)
            }
        }
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(L(microphone ? "麦克风测试" : "音频共享")).font(.system(size: 26, weight: .semibold))
                if microphone { testControls }
                if !microphone || testing {
                    Text(L(microphone ? "拖动输入气泡选择麦克风来源。点击 ··· 管理麦克风授权。" : "拖动气泡选择播放设备。点击 ··· 管理扬声器转发授权。"))
                    ForEach(rows) { row in card(row) }
                    Text(L(microphone ? "接收远程麦克风时，请在会议软件中选择 LanLink Virtual Microphone。" : "转发时原设备静音，停止后恢复原状态。被控时单独保存设置。"))
                        .font(.caption).foregroundStyle(Palette.muted)
                }
            }.padding(24)
        }
        .alert(L("音频授权"), isPresented: Binding(get: { grantRequest != nil }, set: { if !$0 { grantRequest = nil } }), presenting: grantRequest) { request in
            Button(L("取消"), role: .cancel) {}
            Button(L("始终允许")) { send(request.filter { $0.key != "label" }) }
        } message: { request in Text(request["label"] as? String ?? "") }
    }
}
