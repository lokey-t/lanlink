import AppKit
import ImageIO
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
    func openStaged(_ id:String) {
        Task { do { let result = try await call("stage-ready", ["id": id]); if let path = result["path"] as? String, !NSWorkspace.shared.open(URL(fileURLWithPath: path)) { notice = "无法打开文件，请使用“保存到…”后选择其他应用打开。" } } catch { notice = error.localizedDescription } }
    }
    func revealStaged(_ id: String) {
        Task { do { let result = try await call("stage-ready", ["id": id]); if let path = result["path"] as? String { NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: path)]) } } catch { notice = error.localizedDescription } }
    }
    func saveStaged(_ row: [String: Any]) {
        guard let id = row["id"] as? String, !stageBusy.contains(id) else { return }
        let panel = NSSavePanel(); panel.nameFieldStringValue = row["name"] as? String ?? "文件"
        panel.title = L("保存暂存文件"); panel.message = L("选择新的名称和位置。保存成功后移出暂存区；同名文件不会被覆盖。"); panel.canCreateDirectories = true
        guard panel.runModal() == .OK, let destination = panel.url else { return }
        stageBusy.insert(id)
        Task { defer { stageBusy.remove(id) }; do {
            let result = try await call("stage-save", ["id": id, "destination": destination.path])
            showSuccessToast("文件已保存到“" + destination.path + "”并移出暂存区")
            await refreshStaging()
            NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: result["path"] as? String ?? destination.path)])
        } catch { notice = "保存失败：" + Model.readableMessage(error.localizedDescription) + "。暂存原件已保留，可更换位置或名称后重试。" } }
    }
    func removeStaged(_ row: [String: Any]) {
        guard let id = row["id"] as? String, !stageBusy.contains(id) else { return }
        if row["state"] as? String == "ready" {
            let alert = NSAlert(); alert.messageText = L("删除尚未保存的暂存文件？")
            alert.informativeText = LF("“{0}”的暂存副本将被删除。请先使用“保存到…”保留文件。", row["name"] as? String ?? L("文件")); alert.addButton(withTitle: L("取消")); alert.addButton(withTitle: L("删除"))
            guard alert.runModal() == .alertSecondButtonReturn else { return }
        }
        stageAction("stage-remove", id)
    }
    func clearOutgoing(_ row: [String: Any]) {
        guard let id = row["id"] as? String, !stageBusy.contains(id) else { return }
        let alert = NSAlert(); alert.messageText = L("清除这条发送记录？")
        alert.informativeText = LF("本机原文件会保留。清除后，对方尚未接收完成的“{0}”需要重新发送。", row["name"] as? String ?? L("文件"))
        alert.addButton(withTitle: L("取消")); alert.addButton(withTitle: L("清除记录"))
        if alert.runModal() == .alertSecondButtonReturn { stageAction("stage-outgoing-remove", id) }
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

struct ChatBubble<Content: View>: View {
    let mine: Bool
    let phone: Bool
    let name: String
    let timestamp: Double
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
                content().padding(.horizontal, 16).padding(.vertical, 12)
                    .background(mine ? Palette.accentSoft : Palette.card, in: shape)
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
}

struct StagingView: View {
    @ObservedObject var model: Model
    @State private var filter = ""
    private var transfers: [Transfer] {
        let incoming = model.stagedFiles.map { Transfer(row: $0, sending: false) }
        let outgoing = model.outgoingFiles.map { Transfer(row: $0, sending: true) }
        return (incoming + outgoing).sorted { $0.created > $1.created }
    }
    private func pickFiles() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        if panel.runModal() == .OK { model.chooseShareDevice(panel.urls) }
    }
    var body: some View {
        let items = transfers
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Text(L("暂存文件")).font(.system(size: 26, weight: .semibold))
                Spacer()
                ChatDeviceMenu(names: items.map(\.peer), selected: $filter)
                Button(L("刷新")) { Task { await model.refreshStaging() } }
            }
            ScrollView {
                LazyVStack(spacing: 16) {
                    if items.isEmpty {
                        Text(L("暂存区是空的，其他设备发送的文件会出现在这里。")).foregroundStyle(Palette.muted).padding(20)
                    }
                    ForEach(items.filter { filter.isEmpty || $0.peer == filter }) { item in
                        let source = item.row["source"] as? String
                        let phone = !item.sending && model.devices.contains { $0.id == source && $0.platform == "android" }
                        ChatBubble(mine: item.sending, phone: phone,
                                   name: item.sending ? L("本机") + " → " + item.peer : item.peer, timestamp: item.created) {
                            if item.sending { OutgoingStagingCard(model: model, row: item.row) }
                            else { StagingCard(model: model, row: item.row) }
                        }
                    }
                }.padding(.trailing, 8)
            }
            HStack {
                Label(L("拖入文件或文件夹"), systemImage: "tray.and.arrow.down").foregroundStyle(Palette.muted)
                Spacer()
                Button(action: pickFiles) { Label(L("发送文件"), systemImage: "plus") }
                    .buttonStyle(.borderedProminent).tint(Palette.accent).controlSize(.large)
            }.padding(12).background(Palette.card, in: RoundedRectangle(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(Palette.accentLine, style: StrokeStyle(dash: [5,4])))
            .dropDestination(for: URL.self) { urls, _ in
                let files = urls.filter(\.isFileURL)
                guard !files.isEmpty else { return false }
                model.chooseShareDevice(files)
                return true
            }
        }.buttonStyle(FlatButtonStyle()).task { await model.refreshStaging() }
    }
}

private struct TransferHeader: View {
    @ObservedObject var model: Model
    let row: [String:Any]
    let sending: Bool
    let status: String
    @State private var thumbnail: NSImage?
    private var name: String { row["name"] as? String ?? L("文件") }
    private var ext: String { (name as NSString).pathExtension.uppercased() }
    private var state: String { row["state"] as? String ?? "" }
    private func bytes(_ n: Double) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(n), countStyle: .file)
    }
    private var badge: some View {
        ZStack {
            if let thumbnail {
                Image(nsImage: thumbnail).resizable().scaledToFill()
            } else if row["type"] as? String == "folder" {
                Image(systemName: "folder.fill").font(.title).foregroundStyle(Palette.warning)
            } else if ext.isEmpty || ext.count > 5 {
                Image(systemName: "doc").font(.title).foregroundStyle(Palette.accent)
            } else {
                Text(ext).font(.system(size: 12, weight: .bold)).minimumScaleFactor(0.7)
                    .foregroundStyle(ext == "PDF" ? Palette.danger : ext == "ZIP" ? Palette.warning : Palette.accent)
            }
        }.frame(width: 46, height: 46).background(sending ? Palette.card : Palette.accentSoft)
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .task(id: state) {
            guard thumbnail == nil, sending || state == "ready", ["PNG","JPG","JPEG","WEBP"].contains(ext),
                  (row["size"] as? Double ?? 0) <= 33554432,
                  let result = try? await model.call("stage-thumbnail", ["id": row.masterChoiceID, "sending": sending]),
                  let path = result["path"] as? String else { return }
            let image = await Task.detached(priority: .utility) { () -> CGImage? in
                guard let source = CGImageSourceCreateWithURL(URL(fileURLWithPath: path) as CFURL, nil) else { return nil }
                let opts = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                            kCGImageSourceThumbnailMaxPixelSize: 160] as CFDictionary
                return CGImageSourceCreateThumbnailAtIndex(source, 0, opts)
            }.value
            if let image, !Task.isCancelled { thumbnail = NSImage(cgImage: image, size: .zero) }
        }
    }
    var body: some View {
        let size = row["size"] as? Double ?? 0
        let done = row["received"] as? Double ?? 0
        let rate = row["bytesPerSecond"] as? Double ?? 0
        let complete = ["ready","completed","complete"].contains(state)
        let active = state == "receiving" || state == "sending"
        HStack(spacing: 12) {
            badge
            VStack(alignment: .leading, spacing: 4) {
                Text(name).font(.headline).lineLimit(3).truncationMode(.middle).help(name)
                Text((active ? "" : bytes(size) + "  ·  ") + L(status)).font(.caption)
                    .foregroundStyle(complete ? Palette.success : state == "failed" ? Palette.danger : Palette.accent)
            }
        }
        if active {
            if size <= 0 || (sending && done == 0) {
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
struct StagingCard:View {
    @ObservedObject var model:Model; let row:[String:Any]
    var id:String { row["id"] as? String ?? "" }
    var state:String { row["state"] as? String ?? "pending" }
    var status:String { if state=="ready" { return "已接收" }; if state=="receiving" { let received=row["received"] as? Double ?? 0,size=max(1,row["size"] as? Double ?? 0); return LF("传输中 · {0}%", String(Int(received*100/size))) }; return state=="pending" ? "待传输":state=="queued" ? "等待传输":state=="cancelled" ? "已取消":"传输失败" }
    var body:some View {
        VStack(alignment:.leading,spacing:10) {
            TransferHeader(model:model,row:row,sending:false,status:status)
            HStack(spacing:12) {
                if state=="ready" {
                    Button(L("保存到…")) { model.saveStaged(row) }
                    Button(L("查看文件")) { model.openStaged(id) }
                    Button(L("在文件夹中显示")) { model.revealStaged(id) }
                } else if state != "receiving" && state != "queued" { Button(L(state=="pending" ? "开始传输":"重新传输")) { model.stageAction("stage-start",id) } }
                if state == "receiving" || state == "queued" { Button(L("取消传输")) { model.stageAction("stage-cancel", id) } }
                else { Button(L("删除")) { model.removeStaged(row) } }
            }.disabled(model.stageBusy.contains(id))
            if state == "ready" { StagedDragOut(model: model, id: id).frame(width: 160, height: 30).disabled(model.stageBusy.contains(id)) }
            if let error=row["error"] as? String,!error.isEmpty { Text(Model.displayMessage(error)).font(.caption).foregroundStyle(Palette.danger) }
        }.frame(minWidth:280,alignment:.leading).buttonStyle(.borderless)
    }
}

struct OutgoingStagingCard: View {
    @ObservedObject var model: Model; let row: [String: Any]
    var id: String { row["id"] as? String ?? "" }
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
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            TransferHeader(model:model,row:row,sending:true,status:status)
            if let error = row["error"] as? String, !error.isEmpty { Text(Model.displayMessage(error)).font(.caption).foregroundStyle(Palette.danger) }
            HStack {
                if state == "failed" || state == "cancelled" { Button(L("重新发送")) { model.stageAction("stage-outgoing-retry", id) } }
                if !["ready", "completed", "complete", "cancelled"].contains(state) { Button(L("取消发送")) { model.stageAction("stage-outgoing-cancel", id) } }
                if ["failed", "cancelled", "completed", "complete", "ready"].contains(state) { Button(L("清除记录")) { model.clearOutgoing(row) } }
            }.disabled(model.stageBusy.contains(id))
        }.frame(minWidth:280,alignment:.leading).buttonStyle(.borderless)
    }
}

// A real AppKit drag source exposes a file URL, and removes the row only after a copy succeeds.
struct StagedDragOut:NSViewRepresentable {
    var model:Model;var id:String
    func makeNSView(context:Context)->StagedDragView { let view=StagedDragView(); view.model=model;view.id=id;return view }
    func updateNSView(_ view:StagedDragView,context:Context) { view.model=model;view.id=id }
}
@MainActor final class StagedDragView:NSView,NSDraggingSource {
    weak var model:Model?;var id="";var path:String?;var down:NSEvent?;var preparing=false
    override init(frame:NSRect) { super.init(frame:frame);let label=NSTextField(labelWithString:"拖到文件夹以保存");label.textColor=NSColor.systemBlue;label.translatesAutoresizingMaskIntoConstraints=false;addSubview(label);NSLayoutConstraint.activate([label.centerXAnchor.constraint(equalTo:centerXAnchor),label.centerYAnchor.constraint(equalTo:centerYAnchor)]);label.isSelectable=false }
    required init?(coder:NSCoder) { fatalError("init(coder:) has not been implemented") }
    override func hitTest(_ point:NSPoint)->NSView? { bounds.contains(convert(point,from:superview)) ? self:nil }
    override func mouseDown(with event:NSEvent) { down=event;preparing=false }
    override func mouseUp(with event:NSEvent) { down=nil }
    override func mouseDragged(with event:NSEvent) {
        guard let down,!preparing,let model else { return }; guard abs(event.locationInWindow.x-down.locationInWindow.x)+abs(event.locationInWindow.y-down.locationInWindow.y)>6 else { return }; preparing=true
        Task { do { let result=try await model.call("stage-ready",["id":id]);guard self.down != nil,NSEvent.pressedMouseButtons&1 != 0,let path=result["path"] as? String else { preparing=false;return };let item=NSDraggingItem(pasteboardWriter:URL(fileURLWithPath:path) as NSURL);item.setDraggingFrame(bounds,contents:NSWorkspace.shared.icon(forFile:path));beginDraggingSession(with:[item],event:event,source:self) } catch { model.notice=error.localizedDescription;preparing=false } }
    }
    func draggingSession(_ session:NSDraggingSession,sourceOperationMaskFor context:NSDraggingContext)->NSDragOperation { .copy }
    func ignoreModifierKeys(for session:NSDraggingSession)->Bool { true }
    func draggingSession(_ session:NSDraggingSession,endedAt point:NSPoint,operation:NSDragOperation) {
        down = nil
        preparing = false
        if operation.contains(.copy) { model?.showSuccessToast("已交给目标应用复制", symbol: "info.circle") }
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
