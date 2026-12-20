import AppKit
import SwiftUI
import UniformTypeIdentifiers

@MainActor extension Model {
    func refreshStageReceive(_ rows:[[String:Any]]) {
        let signature=rows.compactMap{$0["id"] as? String}.sorted().joined(separator:"|")
        guard signature != stageReceiveSignature else { return }
        stageReceiveSignature=signature;stageReceivePanel?.close();stageReceivePanel=nil
        guard !rows.isEmpty else { return }
        let panel=NSPanel(contentRect:NSRect(x:0,y:0,width:370,height:190),styleMask:[.borderless,.nonactivatingPanel],backing:.buffered,defer:false)
        panel.level = .floating;panel.isFloatingPanel=true;panel.hidesOnDeactivate=false;panel.collectionBehavior=[.canJoinAllSpaces,.fullScreenAuxiliary];panel.isReleasedWhenClosed=false
        panel.isOpaque=false;panel.backgroundColor = .clear;panel.hasShadow=true
        let host=NSHostingView(rootView:StageReceiveNotice(model:self,rows:rows))
        host.wantsLayer=true;host.layer?.cornerRadius=20;host.layer?.masksToBounds=true
        panel.contentView=host
        if let frame=NSScreen.main?.visibleFrame { panel.setFrameOrigin(NSPoint(x:frame.maxX-388,y:frame.maxY-208)) }
        stageReceivePanel=panel;panel.orderFrontRegardless()
    }
    func decideStageReceive(_ rows:[[String:Any]],_ accepted:Bool) {
        Task { do { for token in Set(rows.compactMap{$0["token"] as? String}) { _=try await call("stage-preview-decide",["token":token,"accepted":accepted]) };await refresh() } catch { notice=error.localizedDescription } }
    }
    func refreshStaging() async {
        let generation = serviceGeneration
        do { let result = try await call("stage-list"); guard generation == serviceGeneration else { return }; stagedFiles = result["files"] as? [[String: Any]] ?? []; outgoingFiles = result["outgoing"] as? [[String: Any]] ?? [] }
        catch { if generation == serviceGeneration { notice = error.localizedDescription } }
    }
    func stageAction(_ method:String, _ id:String) {
        guard !stageBusy.contains(id) else { return }
        let version = (stageActionVersions[id] ?? 0) + 1; stageActionVersions[id] = version
        let blocks = method != "stage-start" && method != "stage-outgoing-retry"
        if blocks { stageBusy.insert(id) }
        Task { defer { if blocks { stageBusy.remove(id) } }; do {
            let result = try await call(method, ["id": id])
            guard stageActionVersions[id] == version else { return }
            let defaults = ["stage-cancel": "传输已取消，可重新传输", "stage-remove": "已删除暂存文件", "stage-start": "已开始接收文件", "stage-outgoing-cancel": "发送已取消", "stage-outgoing-retry": "已重新开始发送", "stage-outgoing-remove": "已清除发送记录"]
            showSuccessToast(result["message"] as? String ?? defaults[method] ?? "操作已完成",
                             symbol: method == "stage-start" ? "info.circle" : "checkmark.circle.fill")
            await refreshStaging()
        } catch { if stageActionVersions[id] == version { notice = error.localizedDescription } } }
    }
    func saveStaged(_ row: [String: Any], sending: Bool) {
        guard let id = row["id"] as? String, !stageBusy.contains(id) else { return }
        let panel = NSSavePanel(); panel.nameFieldStringValue = row["name"] as? String ?? "文件"
        panel.title = L("保存暂存文件"); panel.message = sending ? "" : L("选择新的名称和位置。保存成功后移出暂存区；同名文件不会被覆盖。"); panel.canCreateDirectories = true
        guard panel.runModal() == .OK, let destination = panel.url else { return }
        stageBusy.insert(id)
        Task { defer { stageBusy.remove(id) }; do {
            let result = try await call(sending ? "stage-copy-original" : "stage-save", ["id": id, "destination": destination.path])
            showSuccessToast(sending ? L("已保存到 ") + destination.path : "文件已保存到“" + destination.path + "”并移出暂存区")
            await refreshStaging()
            NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: result["path"] as? String ?? destination.path)])
        } catch { notice = "保存失败：" + Model.readableMessage(error.localizedDescription) + "。暂存原件已保留，可更换位置或名称后重试。" } }
    }
    func chooseShareDevice(_ urls:[URL]) {
        guard !urls.isEmpty else { return }
        appDelegate?.showMain()
        Task {
            await refresh()
            let online=devices.filter { $0.online && !$0.local }
            let alert=NSAlert(); alert.messageText=L("发送到设备"); alert.informativeText=LF("{0} 个文件或文件夹 · 接收到对方暂存区", String(urls.count))
            let choice=NSPopUpButton(frame:NSRect(x:0,y:0,width:300,height:32)); choice.addItems(withTitles:online.map(\.name)); alert.accessoryView=choice
            if online.isEmpty { alert.informativeText=L("暂无在线设备。请打开对方 LanLink，并保持同一网络。"); alert.addButton(withTitle:L("关闭")); alert.runModal(); return }
            alert.addButton(withTitle:L("发送")); alert.addButton(withTitle:L("取消"))
            if alert.runModal() == .alertFirstButtonReturn {
                let device=online[choice.indexOfSelectedItem]
                feature(device,["clipboard"]) { self.perform("stage-share",["id":device.id,"files":urls.map(\.path)],success:"已开始发送，文件将在对方暂存区排队接收") }
            }
        }
    }
}

@MainActor private struct StageReceiveNotice:View {
    var model:Model;var rows:[[String:Any]]
    var body:some View {
        VStack(alignment:.leading,spacing:14) {
            Label(L("收到文件"),systemImage:"tray.and.arrow.down.fill").font(.system(size:19,weight:.semibold))
            Text((rows.first?["sourceName"] as? String ?? "")+" · "+rows.compactMap{$0["name"] as? String}.joined(separator:"、")).font(.system(size:13)).foregroundColor(.secondary).lineLimit(3)
            HStack { Button(L("接受")){model.decideStageReceive(rows,true)};Button(L("拒绝")){model.decideStageReceive(rows,false)} }.buttonStyle(FlatButtonStyle())
        }.padding(22).frame(width:326,height:146,alignment:.topLeading)
        .foregroundStyle(Palette.ink)
        .background(Palette.surface,in:RoundedRectangle(cornerRadius:20,style:.continuous))
        .overlay(RoundedRectangle(cornerRadius:20,style:.continuous).strokeBorder(Palette.line))
        .clipShape(RoundedRectangle(cornerRadius:20,style:.continuous))
    }
}

private struct ReceiveBackground: View {
    let fraction: Double
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var sweep = false

    var body: some View {
        GeometryReader { box in
            let width = box.size.width * CGFloat(fraction)
            ZStack(alignment: .leading) {
                Palette.accentSoft
                Palette.accentLine.opacity(0.32)
                if !reduceMotion {
                    LinearGradient(colors: [.clear, Color.white.opacity(0.46), .clear],
                                   startPoint: .leading, endPoint: .trailing)
                        .frame(width: box.size.width * 0.32)
                        .offset(x: sweep ? width : -box.size.width * 0.32)
                        .animation(.linear(duration: 1.65).repeatForever(autoreverses: false), value: sweep)
                        .onAppear { sweep = true }
                }
            }
            .frame(width: width, alignment: .leading).clipped()
            .animation(.linear(duration: 0.26), value: fraction)
        }.allowsHitTesting(false)
    }
}

struct ChatBubble<Content: View>: View {
    let mine: Bool
    let phone: Bool
    let name: String
    let timestamp: Double
    var receiveFraction: Double? = nil
    @ViewBuilder var content: () -> Content

    private var avatar: some View {
        Image(systemName: phone ? "iphone" : "desktopcomputer")
            .font(.system(size: 17)).foregroundStyle(Palette.muted)
            .frame(width: 36, height: 36).background(Palette.accentSoft, in: Circle()).padding(.top, 21)
    }
    var body: some View {
        let shape = UnevenRoundedRectangle(topLeadingRadius: mine ? 16 : 5, bottomLeadingRadius: 16,
                                           bottomTrailingRadius: 16, topTrailingRadius: mine ? 5 : 16)
        let date = Date(timeIntervalSince1970: timestamp / 1000)
        HStack(alignment: .top, spacing: 10) {
            if mine { Spacer(minLength: 24) } else { avatar }
            VStack(alignment: mine ? .trailing : .leading, spacing: 5) {
                HStack(spacing: 10) {
                    Text(name).lineLimit(1)
                    if !Calendar.current.isDateInToday(date) { Text(date, style: .date) }
                    Text(date, style: .time)
                }.font(.caption).foregroundStyle(Palette.muted).padding(.horizontal, 4)
                content().frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 16).padding(.vertical, 12)
                    .background {
                        ZStack {
                            mine ? Palette.accentSoft : Palette.card
                            if let receiveFraction { ReceiveBackground(fraction: receiveFraction) }
                        }.clipShape(shape)
                    }
                    .overlay(shape.strokeBorder(mine ? Palette.accentLine : Palette.line))
            }.frame(maxWidth: 500, alignment: mine ? .trailing : .leading)
            if mine { avatar } else { Spacer(minLength: 24) }
        }.frame(maxWidth: .infinity)
    }
}

struct ChatDeviceMenu: View {
    let names: [String]
    @Binding var selected: String
    var body: some View {
        Menu {
            Button(L("全部设备")) { selected = "" }
            ForEach(Array(Set(names)).sorted(), id: \.self) { name in
                Button(name) { selected = name }
            }
        } label: {
            Text(selected.isEmpty ? L("全部设备") : selected).lineLimit(1)
        }.frame(width: 144)
        .onChange(of: names, initial: true) { _, values in
            if !values.contains(selected) { selected = "" }
        }
    }
}

private struct Transfer: Identifiable {
    let row: [String:Any]
    let sending: Bool
    var id: String { (sending ? "out:" : "in:") + row.masterChoiceID }
    var peer: String { row[sending ? "targetName" : "sourceName"] as? String ?? L("设备") }
    var created: Double { row["created"] as? Double ?? 0 }
    var name: String { row["name"] as? String ?? L("文件") }
    var state: String { row["state"] as? String ?? "" }
    var receiveFraction: Double? {
        guard state == "receiving" else { return nil }
        let total = row["size"] as? Double ?? 0
        return total > 0 ? min(1, max(0, (row["received"] as? Double ?? 0) / total)) : 0
    }
    var removable: Bool { !["queued","receiving","sending"].contains(state) }
    var available: Bool { sending || state == "ready" }
    var parameters: [String:Any] { ["id": row.masterChoiceID, "sending": sending, "expected": state] }
}

struct ChatMarquee: View {
    let text: String
    @State private var width: CGFloat = 0
    @State private var shift: CGFloat = 0
    var body: some View {
        Text(" ").hidden().frame(maxWidth: .infinity)
            .overlay {
                GeometryReader { box in
                    let distance = max(0, width - box.size.width)
                    Text(text.replacingOccurrences(of: "\n", with: " ")).lineLimit(1).fixedSize()
                        .background(GeometryReader { size in
                            Color.clear.onChange(of: size.size.width, initial: true) { _, w in width = w }
                        })
                        .offset(x: -shift)
                        .task(id: distance) {
                            shift = 0
                            guard distance > 1 else { return }
                            try? await Task.sleep(for: .seconds(1))
                            guard !Task.isCancelled else { return }
                            withAnimation(.linear(duration: max(2, Double(distance)/40)).repeatForever(autoreverses: true)) { shift = distance }
                        }
                }.clipped()
            }.help(text)
    }
}

private struct StageButton: View {
    let key: String
    let title: String
    let action: () -> Void
    @State private var hovering = false
    @State private var hint: NSPanel?
    init(_ key: String, _ title: String, action: @escaping () -> Void) {
        self.key=key; self.title=title; self.action=action
    }
    private static let images: [String:NSImage] = {
        var result = [String:NSImage]()
        let url = Bundle.main.resourceURL!.appendingPathComponent("src/assets/stage-actions.svg")
        guard let doc = try? XMLDocument(contentsOf:url, options:[.nodeLoadExternalEntitiesNever]) else { return result }
        for case let symbol as XMLElement in doc.rootElement()?.children ?? [] {
            guard let id=symbol.attribute(forName:"id")?.stringValue else { continue }
            let paths=(symbol.children ?? []).map(\.xmlString).joined()
            let svg="<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\">\(paths)</svg>"
            result[id]=NSImage(data:Data(svg.utf8))
        }
        return result
    }()
    private func dismiss(){hint?.orderOut(nil);hint=nil}
    private func showHint(){
        let p=NSEvent.mouseLocation
        guard let screen=NSScreen.screens.first(where:{$0.frame.contains(p)}) else{return}
        let view=NSHostingView(rootView:Text(L(title)).font(.caption).fixedSize().padding(8)
            .background(Palette.card,in:RoundedRectangle(cornerRadius:10)))
        let size=view.fittingSize, area=screen.visibleFrame
        let rect=NSRect(x:min(p.x+10,area.maxX-size.width),y:max(area.minY,p.y-18-size.height),width:size.width,height:size.height)
        let panel=NSPanel(contentRect:rect,styleMask:[.borderless,.nonactivatingPanel],backing:.buffered,defer:false)
        panel.isOpaque=false;panel.backgroundColor = .clear;panel.ignoresMouseEvents=true;panel.level = .popUpMenu
        panel.contentView=view;hint=panel;panel.orderFront(nil)
    }
    var body: some View {
        Button { dismiss();action() } label: {
            Group {
                if let icon=Self.images[key] {
                    Image(nsImage:icon).renderingMode(.template).resizable().scaledToFit().frame(width:20,height:20)
                } else { Text(L(title)).font(.caption) }
            }.foregroundStyle(key=="delete" || key=="clear" ? Palette.danger : key=="cancel" ? Palette.muted : Palette.accent)
                .frame(width:34,height:34).background(hovering ? Palette.accentSoft : Color.clear,in:RoundedRectangle(cornerRadius:10))
                .contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityLabel(L(title))
            .onHover { hovering=$0 }
            .task(id:hovering ? key : "") {
                dismiss()
                guard hovering else {return}
                do { try await Task.sleep(for:.seconds(5)) } catch { return }
                if hovering && !Task.isCancelled {showHint()}
            }.onDisappear {dismiss()}
    }
}

struct ChatHistory<Rows: View>: View {
    let latest: String?
    @ViewBuilder let rows: () -> Rows
    @State private var reading = false
    @Namespace private var space
    var body: some View {
        GeometryReader { viewport in
            ScrollViewReader { reader in
                ScrollView {
                    VStack(spacing:0) {
                        LazyVStack(spacing:16) { rows() }.padding(.trailing,8)
                        Color.clear.frame(height:1).id(space)
                    }.background(GeometryReader { content in
                        Color.clear.onChange(of:content.frame(in:.named(space)).maxY - viewport.size.height,initial:true) { _, distance in
                            reading = distance > 36
                        }
                    })
                }.coordinateSpace(name:space)
                .onChange(of:latest,initial:true) { old, _ in
                    if old == nil || !reading { reader.scrollTo(space,anchor:.bottom) }
                }
                .overlay(alignment:.bottomTrailing) {
                    if reading {
                        StageButton("down","回到底部") { withAnimation(.easeOut(duration:0.2)) { reader.scrollTo(space,anchor:.bottom) } }
                            .padding(3).background(Palette.card,in:Circle()).overlay(Circle().stroke(Palette.accentLine))
                            .shadow(color:.black.opacity(0.14),radius:5,y:2).padding(14)
                    }
                }
            }
        }
    }
}

private struct FileSymbol: View {
    let item: Transfer
    static let images: [String:NSImage] = {
        var result = [String:NSImage]()
        let url = Bundle.main.resourceURL!.appendingPathComponent("src/assets/file-icons.svg")
        guard let doc = try? XMLDocument(contentsOf: url, options: [.nodeLoadExternalEntitiesNever]) else { return result }
        for case let symbol as XMLElement in doc.rootElement()?.children ?? [] {
            let paths = (symbol.children ?? []).map(\.xmlString).joined()
            let svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"48\" height=\"48\" viewBox=\"0 0 48 48\">\(paths)</svg>"
            if let image = NSImage(data: Data(svg.utf8)) {
                for key in (symbol.attribute(forName: "data-ext")?.stringValue ?? "").split(separator: " ") { result[String(key)] = image }
            }
        }
        return result
    }()
    var body: some View {
        let key = item.row["type"] as? String == "folder" ? "folder" : (item.name as NSString).pathExtension.lowercased()
        if let icon = Self.images[key] ?? Self.images["default"] {
            Image(nsImage: icon).resizable().scaledToFit()
        } else { Image(systemName: "doc.fill").resizable().scaledToFit().foregroundStyle(Palette.accent) }
    }
}

struct StagingView: View {
    @ObservedObject var model: Model
    @State private var filter = ""
    @State private var local = false
    @State private var selected = Set<String>()
    private var transfers: [Transfer] {
        let incoming = model.stagedFiles.map { Transfer(row: $0, sending: false) }
        if local { return incoming.filter(\.available) }
        let outgoing = model.outgoingFiles.map { Transfer(row: $0, sending: true) }
        return (incoming.filter { $0.row["hidden"] as? Bool != true } + outgoing).sorted { $0.created < $1.created }
    }
    private func toggle(_ item: Transfer) {
        if item.removable && !selected.insert(item.id).inserted { selected.remove(item.id) }
    }
    private func delete(_ items: [Transfer]) {
        guard !items.isEmpty else { return }
        let alert = NSAlert()
        alert.messageText = L("删除") + " (\(items.count))"
        let choice = !local && items.contains { !$0.sending && $0.available }
        alert.informativeText = L(local ? "永久删除所选本机暂存文件？此操作无法撤销。" : choice ? "是否同时删除本机暂存文件？" : "删除所选记录？发送方原件不受影响。")
        alert.addButton(withTitle: L("取消"))
        alert.addButton(withTitle: L(choice ? "仅删除记录" : "删除"))
        if choice { alert.addButton(withTitle: L("同时删除文件")) }
        let answer = alert.runModal()
        guard answer == .alertSecondButtonReturn || answer == .alertThirdButtonReturn else { return }
        let erase = local || answer == .alertThirdButtonReturn
        selected.removeAll()
        Task {
            do {
                for item in items {
                    let action = item.sending ? "stage-outgoing-remove" : !erase && item.available ? "stage-hide" : "stage-remove"
                    _ = try await model.call(action, item.parameters)
                }
            } catch { model.notice = error.localizedDescription }
            await model.refreshStaging()
        }
    }
    private func interaction(_ item: Transfer) -> some View {
        FileInteraction(model: model, item: item, local: local, selecting: !selected.isEmpty,
                        select: { toggle(item) }, remove: { delete([item]) })
    }
    private func pickFiles() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        if panel.runModal() == .OK { model.chooseShareDevice(panel.urls) }
    }
    var body: some View {
        let items = transfers
        let visible = items.filter { local || filter.isEmpty || $0.peer == filter }
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Text(L(local ? "本机暂存文件" : "暂存文件")).font(.system(size: 26, weight: .semibold))
                Spacer()
                if local {
                    StageButton("clear","移除全部") { delete(items) }.disabled(items.isEmpty)
                } else {
                    ChatDeviceMenu(names: items.map(\.peer), selected: $filter)
                    if !selected.isEmpty {
                        StageButton("delete","删除") { delete(visible.filter { selected.contains($0.id) && $0.removable }) }
                    } else { StageButton("refresh","刷新") { Task { await model.refreshStaging() } } }
                }
                StageButton(local ? "back":"folder",local ? "返回":"本机暂存文件") { selected.removeAll(); local.toggle() }
            }
            if visible.isEmpty { Text(L("暂存区是空的，其他设备发送的文件会出现在这里。")).foregroundStyle(Palette.muted) }
            if local {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 132, maximum: 170))], spacing: 12) {
                        ForEach(items) { item in
                            VStack(spacing: 6) {
                                FileSymbol(item: item).frame(width: 56, height: 56)
                                ViewThatFits(in: .horizontal) { Text(item.name).fixedSize(); ChatMarquee(text: item.name) }
                                Text(Date(timeIntervalSince1970: item.created / 1000), style: .date).font(.caption).foregroundStyle(Palette.muted)
                            }.padding(12).frame(maxWidth: .infinity).background(Palette.card, in: RoundedRectangle(cornerRadius: 16))
                                .overlay { interaction(item) }
                        }
                    }
                }
            } else {
                ChatHistory(latest:visible.last?.id) {
                    ForEach(visible) { item in bubble(item) }
                }.id(filter)
            HStack {
                Label(L("拖入文件或文件夹"), systemImage: "tray.and.arrow.down").foregroundStyle(Palette.muted)
                Spacer()
                StageButton("send","发送文件",action:pickFiles)
            }.padding(12).background(Palette.card, in: RoundedRectangle(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(Palette.accentLine, style: StrokeStyle(dash: [5,4])))
            .dropDestination(for: URL.self) { urls, _ in
                let files = urls.filter(\.isFileURL)
                guard !files.isEmpty else { return false }
                model.chooseShareDevice(files)
                return true
            }
            }
        }.buttonStyle(FlatButtonStyle()).task { await model.refreshStaging() }
        .onChange(of: filter) { _, _ in selected.removeAll() }
        .onChange(of: visible.map(\.id)) { _, ids in selected.formIntersection(ids) }
    }
    private func bubble(_ item: Transfer) -> some View {
        let source = item.row["source"] as? String
        let phone = !item.sending && model.devices.contains { $0.id == source && $0.platform == "android" }
        return ChatBubble(mine: item.sending, phone: phone,
                          name: item.sending ? L("本机") + " → " + item.peer : item.peer, timestamp: item.created, receiveFraction: item.receiveFraction) {
            HStack {
                if selected.contains(item.id) { Image(systemName: "checkmark.circle.fill").foregroundStyle(Palette.accent) }
                VStack(alignment: .leading, spacing: 8) {
                    let status = item.sending ? OutgoingStagingCard(row: item.row).status : StagingCard(row: item.row).status
                    TransferHeader(row: item.row, sending: item.sending, status: status)
                        .overlay { interaction(item) }
                    if item.state != "failed", let error = item.row["error"] as? String, !error.isEmpty {
                        Text(Model.displayMessage(error)).font(.caption).foregroundStyle(Palette.danger)
                    }
                }
                if !["ready","complete","completed"].contains(item.state) { actions(item).fixedSize() }
            }
        }
    }
    @ViewBuilder private func actions(_ item: Transfer) -> some View {
        let state = item.state
        let id = item.row.masterChoiceID
        HStack(spacing: 2) {
            if item.sending {
                if ["failed","cancelled","canceled"].contains(state) { StageButton("retry","重新发送") { model.stageAction("stage-outgoing-retry", id) } }
                if !["ready","completed","complete","cancelled","canceled"].contains(state) { StageButton("cancel","取消发送") { model.stageAction("stage-outgoing-cancel", id) } }
            } else if state == "queued" || state == "receiving" {
                StageButton("cancel","取消传输") { model.stageAction("stage-cancel", id) }
            } else if state != "ready" {
                StageButton(state=="pending" ? "start":"retry",state == "pending" ? "开始传输" : "重新传输") { model.stageAction("stage-start",id) }
            }
        }.buttonStyle(.borderless).disabled(model.stageBusy.contains(id))
    }
}

private struct TransferHeader: View {
    let row: [String:Any]
    let sending: Bool
    let status: String
    private var name: String { row["name"] as? String ?? L("文件") }
    private var state: String { row["state"] as? String ?? "" }
    private func bytes(_ n: Double) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(n), countStyle: .file)
    }
    var body: some View {
        let size = row["size"] as? Double ?? 0
        let done = row["received"] as? Double ?? 0
        let rate = row["bytesPerSecond"] as? Double ?? 0
        let complete = ["ready","completed","complete"].contains(state)
        let active = state == "receiving" || state == "sending"
        HStack(spacing: 12) {
            FileSymbol(item: Transfer(row: row, sending: sending)).frame(width: 46, height: 46)
            VStack(alignment: .leading, spacing: 4) {
                ChatMarquee(text: name).font(.headline)
                if state == "receiving" {
                    let amount = bytes(done) + " / " + bytes(size)
                    let speed = rate > 0 && done < size ? "  ·  " + bytes(rate) + "/s  ·  " + LF("剩余 {0} 秒", String(Int(ceil((size-done)/rate)))) : ""
                    let detail = (size > 0 ? status : L("正在接收文件…")) + "  ·  " + amount + speed
                    Text(detail).font(.caption).monospacedDigit().foregroundStyle(Palette.ink)
                        .lineLimit(1).help(detail)
                } else {
                    let error = state=="failed" ? Model.displayMessage(row["error"] as? String ?? "") : ""
                    let detail = (active ? "" : bytes(size) + "  ·  ") + L(status) + (error.isEmpty ? "" : "  ·  "+error)
                    Text(detail).font(.caption).lineLimit(1).help(detail)
                        .foregroundStyle(complete ? Palette.success : state == "failed" ? Palette.danger : Palette.accent)
                }
            }
        }
        if state == "sending" {
            if size <= 0 || done == 0 {
                ProgressView().progressViewStyle(.linear).tint(Palette.accent)
            } else {
                ProgressView(value: min(size, max(0,done)), total: size).tint(Palette.accent)
                HStack {
                    Text(bytes(done) + " / " + bytes(size))
                    Spacer()
                    if rate > 0 && done < size {
                        Text(bytes(rate) + "/s · " + LF("剩余 {0} 秒", String(Int(ceil((size-done)/rate)))))
                    }
                }.font(.caption).foregroundStyle(Palette.muted)
            }
        }
    }
}
private struct StagingCard {
    let row:[String:Any]
    var state:String { row["state"] as? String ?? "pending" }
    var status:String { if state=="ready" { return "已接收" }; if state=="receiving" { let received=row["received"] as? Double ?? 0,size=max(1,row["size"] as? Double ?? 0); return LF("传输中 · {0}%", String(Int(received*100/size))) }; return state=="pending" ? "待传输":state=="queued" ? "等待传输":state=="cancelled" ? "已取消":"传输失败" }
}

private struct OutgoingStagingCard {
    let row: [String: Any]
    var state: String { row["state"] as? String ?? "queued" }
    var status: String {
        switch state {
        case "ready", "completed", "complete": return "对方已完整接收"
        case "sending", "receiving": return "对方正在接收"
        case "failed": return "发送失败"
        case "cancelled": return "已取消"
        case "pending": return "等待对方开始接收"
        default: return "已排队，等待对方接收"
        }
    }
}

private struct FileInteraction: NSViewRepresentable {
    let model: Model
    let item: Transfer
    let local: Bool
    let selecting: Bool
    let select: () -> Void
    let remove: () -> Void
    func makeNSView(context: Context) -> StagedDragView { StagedDragView() }
    func updateNSView(_ view: StagedDragView, context: Context) {
        view.config = self
        view.toolTip = (item.row["error"] as? String).map { Model.displayMessage($0) }
    }
}

@MainActor private final class StagedDragView: NSView, NSDraggingSource {
    var config: FileInteraction!
    private var down: NSEvent?
    private var hold: DispatchWorkItem?
    override func mouseDown(with event: NSEvent) {
        down = event
        guard !config.local && config.item.removable else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self, down != nil else { return }
            down = nil
            config.select()
        }
        hold = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.55, execute: work)
    }
    override func mouseUp(with event: NSEvent) {
        hold?.cancel()
        guard down != nil else { return }
        down = nil
        if config.selecting { config.select() }
        else if event.clickCount == 1 && config.item.available { performFileAction("打开") }
    }
    override func rightMouseDown(with event: NSEvent) {
        let menu = NSMenu()
        menu.autoenablesItems = false
        for key in ["打开","另存为","删除","在文件夹中显示","属性"] {
            let entry = menu.addItem(withTitle: L(key), action: #selector(command(_:)), keyEquivalent: "")
            entry.target = self
            entry.representedObject = key
            entry.isEnabled = key == "删除" ? config.item.removable : config.item.available
        }
        NSMenu.popUpContextMenu(menu, with: event, for: self)
    }
    @objc private func command(_ sender: NSMenuItem) {
        if let key = sender.representedObject as? String { performFileAction(key) }
    }
    private func performFileAction(_ key: String) {
        let item = config.item, model = config.model
        if key == "删除" { config.remove(); return }
        if key == "另存为" { model.saveStaged(item.row, sending: item.sending); return }
        Task {
            do {
                let result = try await model.call("stage-path", item.parameters)
                guard let path = result["path"] as? String else { return }
                let url = URL(fileURLWithPath: path)
                if key == "在文件夹中显示" { NSWorkspace.shared.activateFileViewerSelecting([url]) }
                else if key == "属性" {
                    let alert = NSAlert()
                    alert.messageText = item.name
                    alert.informativeText = ByteCountFormatter.string(fromByteCount: item.row["size"] as? Int64 ?? 0, countStyle: .file) + "\n" + path
                    alert.runModal()
                } else {
                    if (!url.hasDirectoryPath && FileManager.default.isExecutableFile(atPath: path)) || ["app","command","scpt","pkg","workflow","webloc","url"].contains(url.pathExtension.lowercased()) {
                        let alert = NSAlert()
                        alert.messageText = L("仅打开来自可信来源的文件。")
                        alert.informativeText = item.name
                        alert.addButton(withTitle: L("取消"))
                        alert.addButton(withTitle: L("打开"))
                        guard alert.runModal() == .alertSecondButtonReturn else { return }
                    }
                    if !NSWorkspace.shared.open(url) { model.notice = L("无法打开文件，请使用“保存到…”后选择其他应用打开。") }
                }
            } catch { model.notice = error.localizedDescription }
        }
    }
    override func mouseDragged(with event: NSEvent) {
        guard let start = down?.locationInWindow,
              hypot(event.locationInWindow.x-start.x, event.locationInWindow.y-start.y) > 5 else { return }
        down = nil
        hold?.cancel()
        guard config.item.available && !config.selecting else { return }
        let model = config.model, transfer = config.item
        Task {
            do {
                let result = try await model.call("stage-path", transfer.parameters)
                guard window != nil, NSEvent.pressedMouseButtons & 1 != 0, let path = result["path"] as? String else { return }
                let item = NSDraggingItem(pasteboardWriter: URL(fileURLWithPath: path) as NSURL)
                let point = convert(event.locationInWindow, from: nil)
                item.setDraggingFrame(NSRect(x: point.x-24, y: point.y-24, width: 48, height: 48), contents: NSWorkspace.shared.icon(forFile: path))
                beginDraggingSession(with: [item], event: event, source: self)
            } catch { model.notice = error.localizedDescription }
        }
    }
    func draggingSession(_ session: NSDraggingSession, sourceOperationMaskFor context: NSDraggingContext) -> NSDragOperation {
        config.local ? .move : .copy
    }
    func ignoreModifierKeys(for session: NSDraggingSession) -> Bool { true }
    func draggingSession(_ session: NSDraggingSession, endedAt point: NSPoint, operation: NSDragOperation) {
        if config.local && operation.contains(.move) { config.model.stageAction("stage-finish-move", config.item.row.masterChoiceID) }
    }
}

@MainActor struct DeviceFileDrop:DropDelegate {
    var model:Model;var device:Device
    func validateDrop(info:DropInfo)->Bool { device.online && !device.local && !device.external && info.hasItemsConforming(to:[UTType.fileURL]) }
    func dropEntered(info:DropInfo) {
        guard validateDrop(info:info),model.stageHoverSessions[device.id]==nil else { return }
        let session=UUID().uuidString;model.stageHoverSessions[device.id]=session
        let providers=info.itemProviders(for:[UTType.fileURL])
        Task { @MainActor in
            var paths:[String]=[]
            for provider in providers {
                let url:URL?=await withCheckedContinuation { continuation in provider.loadItem(forTypeIdentifier:UTType.fileURL.identifier,options:nil) { item,_ in
                    if let url=item as? URL { continuation.resume(returning:url) } else if let data=item as? Data { continuation.resume(returning:URL(dataRepresentation:data,relativeTo:nil)) } else { continuation.resume(returning:nil) }
                } }
                if let url,url.isFileURL { paths.append(url.path) }
            }
            guard (model.stageHoverSessions[device.id]==session || model.committedStageSessions.contains(session)),!paths.isEmpty else { return }
            do { _=try await model.call("stage-share",["id":device.id,"files":paths,"start":false,"session":session]);model.showSuccessToast("待传输文件已添加到对方暂存区") } catch { model.notice=error.localizedDescription }
            if model.stageHoverSessions[device.id] != session && model.committedStageSessions.remove(session)==nil { _=try? await model.call("stage-drag-end",["session":session]) }
        }
    }
    func dropUpdated(info:DropInfo)->DropProposal? { DropProposal(operation:.copy) }
    func dropExited(info:DropInfo) { end() }
    func performDrop(info:DropInfo)->Bool { guard let session=model.stageHoverSessions.removeValue(forKey:device.id) else { return false };model.committedStageSessions.insert(session);return true }
    func end() { if let session=model.stageHoverSessions.removeValue(forKey:device.id) { model.perform("stage-drag-end",["session":session]) } }
}

@MainActor extension AppDelegate {
    @objc func shareFiles(_ pasteboard:NSPasteboard,userData:String?,error:AutoreleasingUnsafeMutablePointer<NSString?>) {
        var urls=pasteboard.readObjects(forClasses:[NSURL.self],options:[.urlReadingFileURLsOnly:true]) as? [URL] ?? []
        if urls.isEmpty,let paths=pasteboard.propertyList(forType:NSPasteboard.PasteboardType("NSFilenamesPboardType")) as? [String] { urls=paths.map { URL(fileURLWithPath:$0) } }
        if urls.isEmpty { error.pointee="请选择文件或文件夹";return };model.chooseShareDevice(urls)
    }
}

// A narrow destination shields configured device edges only during file drags.
@MainActor final class FileDragEdges {
    weak var model:Model?;var panels:[NSPanel]=[];var signature="";var visibility:Timer?
    static var fileDragActive:Bool {
        NSEvent.pressedMouseButtons&1 != 0 && FileEdgeTarget.fileURLs(in:NSPasteboard(name:.drag)).isEmpty == false
    }
    init(_ model:Model) {
        self.model=model
        visibility=Timer(timeInterval:0.02,repeats:true) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                let active=Self.fileDragActive
                for panel in self.panels {
                    panel.ignoresMouseEvents = !active
                    if active { panel.orderFrontRegardless() }
                }
            }
        }
        RunLoop.main.add(visibility!,forMode:.common)
    }
    func stop() { signature="";for panel in panels { panel.close() };panels=[] }
    func update() {
        guard let model else { return }
        let screens=NSScreen.screens.map { NSStringFromRect($0.frame) }.joined(separator:"|")
        let reachableEdges = model.state["reachableEdges"] as? [String:String] ?? model.edges
        let edges = reachableEdges.filter { _, id in !id.isEmpty && model.devices.contains { $0.id == id && $0.online } }
        let enabled=model.serviceReady && model.isMaster && (model.state["active"] as? String ?? "").isEmpty
        let next=enabled && !edges.isEmpty ? screens+edges.sorted { $0.key<$1.key }.map { $0.key+":"+$0.value }.joined(separator:"|"):""
        guard next != signature else { return }
        stop();signature=next;guard !next.isEmpty else { return }
        for screen in NSScreen.screens { for (edge,id) in edges {
            var frame=screen.frame
            let thickness:CGFloat=3
            switch edge {
            case "left":frame.size.width=thickness
            case "right":frame.origin.x=frame.maxX-thickness;frame.size.width=thickness
            case "top":frame.origin.y=frame.maxY-thickness;frame.size.height=thickness
            case "bottom":frame.size.height=thickness
            default:continue
            }
            let panel=NSPanel(contentRect:frame,styleMask:[.borderless,.nonactivatingPanel],backing:.buffered,defer:false)
            panel.level = .statusBar;panel.isOpaque=false
            panel.backgroundColor=NSColor.controlAccentColor.withAlphaComponent(0.02)
            panel.hasShadow=false;panel.ignoresMouseEvents = !Self.fileDragActive
            panel.collectionBehavior=[.canJoinAllSpaces,.fullScreenAuxiliary]
            let view=FileEdgeTarget();view.model=model;view.edge=edge;view.id=id
            panel.contentView=view;panel.orderFrontRegardless();panels.append(panel)
        } }
    }
}
@MainActor final class FileEdgeTarget:NSView {
    weak var model:Model?;var edge="",id="";var hover=false;var triggered=false;var waiting:Task<Void,Never>?
    var sequence:Int?;var paths:[String]=[]
    static func fileURLs(in pasteboard:NSPasteboard)->[URL] {
        let urls=pasteboard.readObjects(forClasses:[NSURL.self],options:[.urlReadingFileURLsOnly:true]) as? [URL] ?? []
        if !urls.isEmpty { return urls }
        return (pasteboard.propertyList(forType:NSPasteboard.PasteboardType("NSFilenamesPboardType")) as? [String] ?? []).map { URL(fileURLWithPath:$0) }
    }
    override init(frame:NSRect) { super.init(frame:frame);registerForDraggedTypes([.fileURL,NSPasteboard.PasteboardType("NSFilenamesPboardType")]) }
    required init?(coder:NSCoder) { fatalError("init(coder:) has not been implemented") }
    var shortcutHeld:Bool {
        guard let model else { return false }
        guard model.state["switchMode"] as? String=="hotkey" else { return true }
        let required:[String:NSEvent.ModifierFlags] = ["ctrl-alt":[.control,.option],"ctrl-shift":[.control,.shift],"alt-shift":[.option,.shift],"meta-shift":[.command,.shift]]
        return NSEvent.modifierFlags.isSuperset(of:required[model.state["edgeHotkey"] as? String ?? "ctrl-alt"] ?? [.control,.option])
    }
    override func draggingEntered(_ sender:NSDraggingInfo)->NSDragOperation {
        waiting?.cancel()
        if sequence != sender.draggingSequenceNumber { sequence=sender.draggingSequenceNumber;triggered=false }
        paths=Self.fileURLs(in:sender.draggingPasteboard).map(\.path)
        hover = !paths.isEmpty && !triggered
        guard hover,let model else { return [] }
        // Complete the AppKit drop before capture starts; Escape would animate the file back.
        waiting=Task { [weak self] in
            try? await Task.sleep(nanoseconds:UInt64(max(0,model.dwell))*1_000_000)
            guard let self,!Task.isCancelled,self.hover,!self.triggered,self.shortcutHeld,
                  NSEvent.pressedMouseButtons&1 != 0 else { return }
            let point=CGEvent(source:nil)?.location ?? .zero
            CGEvent(mouseEventSource:nil,mouseType:.leftMouseUp,mouseCursorPosition:point,mouseButton:.left)?.post(tap:.cghidEventTap)
        }
        return .copy
    }
    override func draggingUpdated(_ sender:NSDraggingInfo)->NSDragOperation { hover ? .copy:[] }
    override func draggingExited(_ sender:NSDraggingInfo?) { hover=false;waiting?.cancel() }
    override func prepareForDragOperation(_ sender:NSDraggingInfo)->Bool { hover && !paths.isEmpty && !triggered && shortcutHeld }
    override func performDragOperation(_ sender:NSDraggingInfo)->Bool {
        guard hover,!triggered,!paths.isEmpty,shortcutHeld,let model else { return false }
        waiting?.cancel();triggered=true;hover=false
        // Defer switching until AppKit has acknowledged the successful copy destination.
        let files=paths,target=id,side=edge
        Task { @MainActor in
            await Task.yield()
            model.perform("stage-edge",["id":target,"edge":side,"files":files,"dragCompleted":true])
        }
        return true
    }
    override func concludeDragOperation(_ sender:NSDraggingInfo?) { waiting?.cancel();hover=false;paths=[] }
}
