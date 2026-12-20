import SwiftUI

private struct AudioRow: Identifiable {
    let raw: [String: Any]
    var id: String { text("id") }
    var name: String { text("name") }
    func text(_ key: String) -> String { raw[key] as? String ?? "" }
    func flag(_ key: String) -> Bool { raw[key] as? Bool == true }
}

struct AudioSharingView: View {
    @ObservedObject var model: Model
    @State private var dropID = ""
    @State private var dragToken = UUID().uuidString
    @State private var grantRequest: [String: Any]?
    private var rows: [AudioRow] {
        (model.state["audioRoutes"] as? [[String: Any]] ?? []).map { AudioRow(raw: $0) }
    }
    private func name(_ id: String) -> String {
        rows.first { $0.id == id }?.name ?? L("等待上线")
    }
    private func send(_ args: [String: Any]) {
        Task {
            do {
                _ = try await model.call("audio-route", args)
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
        let on = dest.flag(key)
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
        let both = kind == "both"
        return Menu {
            targets(row, kind)
        } label: {
            HStack(spacing: 6) {
                Image(systemName: both ? "circle.grid.2x2.fill" : (mic ? "mic" : "speaker.wave.2"))
                if !both {
                    VStack {
                        Text(row.name + " · " + L(mic ? "输入" : "输出")).lineLimit(1)
                        if !status.isEmpty { Text(L(status)).font(.caption2) }
                    }
                }
            }
            .foregroundStyle(color).frame(maxWidth: both ? 28 : .infinity, minHeight: 42)
            .background(both ? Color.clear : color.opacity(0.12), in: Capsule())
        }
        .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: both ? 28 : .infinity)
        .draggable([dragToken, row.id, kind, String(row.raw["rev"] as? Int ?? 0), row.text("controller")].joined(separator: "|"))
        .help(L(both ? "一起移动输入和输出" : "拖动或点击选择设备"))
    }
    private func here(_ owner: AudioRow, _ dest: AudioRow, _ k: String) -> Bool {
        owner.text(k) == dest.id || (owner.id == dest.id && !rows.contains { $0.id == owner.text(k) })
    }
    @ViewBuilder private func pair(_ owner: AudioRow, _ dest: AudioRow) -> some View {
        let mic = here(owner,dest,"mic"), out = here(owner,dest,"out")
        if mic || out {
            HStack(spacing: 3) {
                if mic { chip(owner,"mic") } else { Color.clear.frame(maxWidth: .infinity, maxHeight: 42) }
                if mic && out { chip(owner,"both") } else { Color.clear.frame(width: 28, height: 42) }
                if out { chip(owner,"out") } else { Color.clear.frame(maxWidth: .infinity, maxHeight: 42) }
            }
        }
    }
    private func card(_ dest: AudioRow) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 5) {
                Label(dest.name, systemImage: "desktopcomputer").font(.headline).lineLimit(1)
                if !dest.flag("ready") { Text(L("对端未支持")) }
                else {
                    Text(dest.text("controller").isEmpty ? L(dest.flag("local") ? "本机" : "在线") :
                         L("被控中") + " · " + name(dest.text("controller"))).foregroundStyle(Palette.accent)
                    if dest.flag("manageRequested") {
                        Text(L("对方申请管理本机音频")).foregroundStyle(Palette.warning)
                        grant(dest,"manage","允许管理本机音频").buttonStyle(.bordered)
                    } else if let editable = dest.raw["canManage"] as? Bool {
                        Text(L(editable ? "可管理对方音频" : "管理对方音频需对方授权")).foregroundStyle(Palette.muted)
                    }
                    if dest.flag("microphone") { Text(L(dest.flag("micSharing") ? "麦克风共享中" : "已授权本机麦克风")).foregroundStyle(Palette.success) }
                    if dest.text("mic") != dest.id { Text(L("输入") + " → " + name(dest.text("mic"))) }
                    if dest.text("out") != dest.id { Text(L("输出") + " → " + name(dest.text("out"))) }
                }
            }.font(.caption).frame(width: 150, alignment: .leading)
            Divider()
            VStack(spacing: 8) {
                ForEach(rows.filter { $0.flag("ready") }) { owner in pair(owner,dest) }
            }.frame(maxWidth: .infinity)
            Menu {
                if dest.flag("ready") { Menu(L("一起移动输入和输出")) { targets(dest,"both") } }
                if !dest.flag("local") {
                    grant(dest,"manage","允许管理本机音频")
                    grant(dest,"listen","允许在本机播放")
                    if !dest.flag("microphone") {
                        Button(L("仅本次连接允许使用麦克风")) {
                            send(["owner":model.state["id"] ?? "", "target":dest.id, "grant":"microphone", "enabled":true, "once":true])
                        }
                    }
                    grant(dest,"microphone","允许使用本机麦克风")
                }
            } label: { Image(systemName: "ellipsis") }.menuStyle(.borderlessButton).frame(width: 32)
        }
        .padding(16).frame(minHeight: 104)
        .background(Palette.card, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(dropID == dest.id ? Palette.accent : Palette.line))
        .dropDestination(for: String.self) { items, _ in
            guard let item = items.first, dest.flag("ready") else { return false }
            let fields = item.components(separatedBy: "|")
            guard fields.count == 5, fields[0] == dragToken,
                  let row = rows.first(where: { $0.id == fields[1] }),
                  Int(fields[3]) == (row.raw["rev"] as? Int), fields[4] == row.text("controller") else { return false }
            move(row, fields[2], dest.id)
            return true
        } isTargeted: { over in dropID = over ? dest.id : "" }
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(L("音频共享")).font(.system(size: 26, weight: .semibold))
                Text(L("拖动气泡切换设备，拖动中间手柄一起移动。点击 ··· 管理授权。"))
                Text(L("移动其他设备的气泡时，请在那台设备的音频共享页确认申请，再重新移动。")).font(.caption).foregroundStyle(Palette.muted)
                ForEach(rows) { row in card(row) }
                Text(L("被控时独立记忆，退出后恢复日常设置。系统声音为同步播放。接收麦克风需安装 BlackHole 2ch 并在应用中选为输入。"))
                    .font(.caption).foregroundStyle(Palette.muted)
            }.padding(24)
        }
        .alert(L("音频授权"), isPresented: Binding(get: { grantRequest != nil }, set: { if !$0 { grantRequest = nil } }), presenting: grantRequest) { request in
            Button(L("取消"), role: .cancel) {}
            Button(L("始终允许")) { send(request.filter { $0.key != "label" }) }
        } message: { request in Text(request["label"] as? String ?? "") }
    }
}
