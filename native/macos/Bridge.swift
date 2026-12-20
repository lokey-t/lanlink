import Foundation
import AppKit
import CoreGraphics
import ScreenCaptureKit
import AVFoundation
import ApplicationServices

// Build with the macOS 14+ SDK. Keep this executable at a stable path for TCC.
let marker: Int64 = 0x4c414e4c
let keyCodes: [String: CGKeyCode] = [
 "KeyA":0,"KeyS":1,"KeyD":2,"KeyF":3,"KeyH":4,"KeyG":5,"KeyZ":6,"KeyX":7,"KeyC":8,"KeyV":9,"KeyB":11,"KeyQ":12,"KeyW":13,"KeyE":14,"KeyR":15,"KeyY":16,"KeyT":17,
 "Digit1":18,"Digit2":19,"Digit3":20,"Digit4":21,"Digit6":22,"Digit5":23,"Equal":24,"Digit9":25,"Digit7":26,"Minus":27,"Digit8":28,"Digit0":29,"BracketRight":30,"KeyO":31,"KeyU":32,"BracketLeft":33,"KeyI":34,"KeyP":35,"Enter":36,"KeyL":37,"KeyJ":38,"Quote":39,"KeyK":40,"Semicolon":41,"Backslash":42,"Comma":43,"Slash":44,"KeyN":45,"KeyM":46,"Period":47,"Tab":48,"Space":49,"Backquote":50,"Backspace":51,"Escape":53,"MetaRight":54,"MetaLeft":55,"ShiftLeft":56,"CapsLock":57,"AltLeft":58,"ControlLeft":59,"ShiftRight":60,"AltRight":61,"ControlRight":62,"F1":122,"F2":120,"F3":99,"F4":118,"F5":96,"F6":97,"F7":98,"F8":100,"F9":101,"F10":109,"F11":103,"F12":111,"Home":115,"PageUp":116,"Delete":117,"End":119,"PageDown":121,"ArrowLeft":123,"ArrowRight":124,"ArrowDown":125,"ArrowUp":126,"Numpad0":82,"Numpad1":83,"Numpad2":84,"Numpad3":85,"Numpad4":86,"Numpad5":87,"Numpad6":88,"Numpad7":89,"Numpad8":91,"Numpad9":92
]
let reverseCodes = Dictionary(uniqueKeysWithValues: keyCodes.map { ($0.value, $0.key) })
let motionOutputLock = NSLock()
var compactMotionOutput = false
let output = BridgeOutput { value in
 motionOutputLock.lock();let compact=compactMotionOutput;motionOutputLock.unlock()
 if compact,value["type"] as? String == "input",value["kind"] as? String == "move",let dx=value["dx"] as? Double,let dy=value["dy"] as? Double { print("@D \(dx) \(dy)");fflush(stdout);return }
 guard let data = try? JSONSerialization.data(withJSONObject: value), let line = String(data: data, encoding: .utf8) else { return }
 print(line); fflush(stdout)
}
func emit(_ value: [String: Any]) { output.emit(value) }
let bluetoothHid = BluetoothHid()
let commandCapacity = DispatchSemaphore(value: 128)
let screenCapacity = DispatchSemaphore(value: 2)
var mouseSmooth = false, mouseReverse = false, mouseDisableAcceleration = false
var mouseSensitivity = 1.0, wheelPending = 0.0
var wheelModifiers: CGEventFlags = []
func wheelPost(_ delta: Int32) { let e=CGEvent(scrollWheelEvent2Source:nil,units:.pixel,wheelCount:1,wheel1:delta,wheel2:0,wheel3:0); e?.flags=wheelModifiers;post(e) }
func wheelInput(_ delta: Double, _ modifiers: CGEventFlags? = nil) { wheelModifiers=modifiers ?? flags();let d=mouseReverse ? -delta:delta;if mouseSmooth {if wheelPending*d<0 {wheelPending=0};wheelPending+=d}else{wheelPost(Int32(d))} }
var remote = false
var remoteBluetooth = false
var inputSessionActive = true
var cursorDetached = false
var capturedCursorPosition: CGPoint?
var capturedDisplay: CGDirectDisplayID?
var syntheticCursor = false
var lease = Date.distantPast
var inputLease = Date.distantPast
var held = Set<CGKeyCode>()
var physicalModifiers = Set<CGKeyCode>()
var localModifierUps = Set<CGKeyCode>()
var buttons = Set<Int>()
var tap: CFMachPort?
var tapSource: CFRunLoopSource?
var inputUnavailable = true
var tapRecoveryPending = false
var tapRetryAfter = Date.distantPast
var clipboardCount = NSPasteboard.general.changeCount
func post(_ event: CGEvent?) { event?.setIntegerValueField(.eventSourceUserData, value: marker); event?.post(tap: .cghidEventTap) }
func flags() -> CGEventFlags {
 var f: CGEventFlags = []
 if held.contains(55) || held.contains(54) { f.insert(.maskCommand) }
 if held.contains(56) || held.contains(60) { f.insert(.maskShift) }
 if held.contains(58) || held.contains(61) { f.insert(.maskAlternate) }
 if held.contains(59) || held.contains(62) { f.insert(.maskControl) }
 return f
}
func key(_ code: CGKeyCode, _ down: Bool) {
 if down { held.insert(code) } else { held.remove(code) }
 let event = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: down); event?.flags = flags(); post(event)
}
func mouseButton(_ button: Int, _ down: Bool) {
 let b: CGMouseButton = button == 0 ? .left : button == 2 ? .right : .center
 let type: CGEventType = button == 0 ? (down ? .leftMouseDown : .leftMouseUp) : button == 2 ? (down ? .rightMouseDown : .rightMouseUp) : (down ? .otherMouseDown : .otherMouseUp)
 let p = CGEvent(source: nil)?.location ?? .zero
 let e = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: p, mouseButton: b); e?.flags = flags(); post(e)
 if down { buttons.insert(button) } else { buttons.remove(button) }
}
func releaseAll() { wheelPending=0; for k in Array(held) { key(k, false) }; for b in Array(buttons) { mouseButton(b, false) } }
func stopCapture(preserveInbound: Bool = false) {
 remote = false
 remoteBluetooth = false
 if cursorDetached { _ = CGAssociateMouseAndMouseCursorPosition(1); cursorDetached = false }
 capturedCursorPosition = nil
 if let display = capturedDisplay { _ = CGDisplayShowCursor(display); capturedDisplay = nil }
 if !preserveInbound { releaseAll() }
 bluetoothHid.reset()
}
let callback: CGEventTapCallBack = { _, type, event, _ in
 if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
  // Fail open immediately. TCC can disable a tap while permissions are being
  // revoked; re-enabling it here can repeatedly seize the system input path.
  if !tapRecoveryPending {
   tapRecoveryPending = true
   DispatchQueue.main.async { interruptTap() }
  }
  return Unmanaged.passUnretained(event)
 }
 guard !inputUnavailable && !tapRecoveryPending else { return Unmanaged.passUnretained(event) }
 if event.getIntegerValueField(.eventSourceUserData) == marker { return Unmanaged.passUnretained(event) }
 if [.mouseMoved,.leftMouseDragged,.rightMouseDragged,.otherMouseDragged].contains(type) { syntheticCursor = false }
 let code = CGKeyCode(event.getIntegerValueField(.keyboardEventKeycode))
 if type == .keyDown && code == 111 && event.flags.contains([.maskControl, .maskAlternate]) { stopCapture(); emit(["type":"emergency"]); return nil }
 if type == .flagsChanged {
  let f=event.flags;let mask=(f.contains(.maskControl) ? 1:0)|(f.contains(.maskAlternate) ? 2:0)|(f.contains(.maskShift) ? 4:0)|(f.contains(.maskCommand) ? 8:0)
  emit(["type":"modifiers","mask":mask])
  let flag:CGEventFlags = code==57 ? .maskAlphaShift:[54,55].contains(code) ? .maskCommand:[56,60].contains(code) ? .maskShift:[58,61].contains(code) ? .maskAlternate:.maskControl
  if f.contains(flag){physicalModifiers.insert(code)}else{physicalModifiers.remove(code)}
 }
 guard remote else {
  if type == .scrollWheel && event.getIntegerValueField(.scrollWheelEventIsContinuous)==0 && (mouseSmooth || mouseReverse) {
   let delta=event.getDoubleValueField(.scrollWheelEventPointDeltaAxis1)
   wheelInput(delta != 0 ? delta:event.getDoubleValueField(.scrollWheelEventDeltaAxis1)*10,event.flags);return nil
  }
  if [.mouseMoved,.leftMouseDragged,.rightMouseDragged,.otherMouseDragged].contains(type) && (mouseSensitivity != 1 || mouseDisableAcceleration) {
   // Core Graphics unaccelerated pointer fields (170/171) avoid changing global system preferences.
   let old=CGEvent(source:nil)?.location ?? event.location
   let dx=mouseDisableAcceleration ? event.getDoubleValueField(CGEventField(rawValue:170)!):event.getDoubleValueField(.mouseEventDeltaX)
   let dy=mouseDisableAcceleration ? event.getDoubleValueField(CGEventField(rawValue:171)!):event.getDoubleValueField(.mouseEventDeltaY)
   event.location=CGPoint(x:old.x+dx*mouseSensitivity,y:old.y+dy*mouseSensitivity)
  }
  return Unmanaged.passUnretained(event)
 }
 if type == .keyDown || type == .keyUp || type == .flagsChanged {
  var down = type == .keyDown
  if type == .flagsChanged { down = physicalModifiers.contains(code) }
  if let name = reverseCodes[code] {
   if remoteBluetooth && type == .flagsChanged && code == 57 {
    emit(["type":"input","kind":"key","code":name,"down":true])
    emit(["type":"input","kind":"key","code":name,"down":false])
   } else { emit(["type":"input","kind":"key","code":name,"down":down]) }
  }
  if !down && localModifierUps.remove(code) != nil{return Unmanaged.passUnretained(event)}
 } else if [.mouseMoved, .leftMouseDragged, .rightMouseDragged, .otherMouseDragged].contains(type) {
  if let position = capturedCursorPosition { _ = CGWarpMouseCursorPosition(position) }
  emit(["type":"input","kind":"move","dx":event.getIntegerValueField(.mouseEventDeltaX),"dy":event.getIntegerValueField(.mouseEventDeltaY)])
 } else if type == .scrollWheel { emit(["type":"input","kind":"wheel","delta":max(-2400,min(2400,event.getIntegerValueField(.scrollWheelEventDeltaAxis1)*120))]) }
 else {
  let down = [.leftMouseDown,.rightMouseDown,.otherMouseDown].contains(type)
  let b = [.leftMouseDown,.leftMouseUp].contains(type) ? 0 : [.rightMouseDown,.rightMouseUp].contains(type) ? 2 : 1
  emit(["type":"input","kind":"button","button":b,"down":down])
 }
 return nil
}
func reply(_ id: String, _ result: [String: Any] = [:]) { output.emit(["replyTo":id,"result":result]) { commandCapacity.signal() } }
func failure(_ id: String, _ message: String) { output.emit(["replyTo":id,"error":message]) { commandCapacity.signal() } }
func injectInput(_ a: [String:Any], _ bounds: CGRect) -> Bool {
  switch a["kind"] as? String {
  case "relative":
   syntheticCursor = true
   let cursor = CGEvent(source: nil)?.location ?? CGPoint(x: bounds.midX, y: bounds.midY)
   let p = CGPoint(x: max(bounds.minX,min(bounds.maxX-1,cursor.x+(a["dx"] as? Double ?? 0)*mouseSensitivity)), y: max(bounds.minY,min(bounds.maxY-1,cursor.y+(a["dy"] as? Double ?? 0)*mouseSensitivity)))
   let type: CGEventType = buttons.contains(0) ? .leftMouseDragged : buttons.contains(2) ? .rightMouseDragged : .mouseMoved
   post(CGEvent(mouseEventSource:nil,mouseType:type,mouseCursorPosition:p,mouseButton:buttons.contains(2) ? .right : .left))
  case "move":
   syntheticCursor = true
   let p = CGPoint(x:bounds.minX + (a["x"] as? Double ?? 0.5)*(bounds.width-1),y:bounds.minY + (a["y"] as? Double ?? 0.5)*(bounds.height-1))
   let type: CGEventType = buttons.contains(0) ? .leftMouseDragged : buttons.contains(2) ? .rightMouseDragged : .mouseMoved
   post(CGEvent(mouseEventSource:nil,mouseType:type,mouseCursorPosition:p,mouseButton:buttons.contains(2) ? .right : .left))
  case "key": if let name = a["code"] as? String, let code = keyCodes[name] { key(code,a["down"] as? Bool ?? false) }
  case "button": mouseButton(a["button"] as? Int ?? 0,a["down"] as? Bool ?? false)
  case "wheel": wheelInput((a["delta"] as? NSNumber)?.doubleValue ?? 0)
  default: return false
  }
 return true
}
// The input watchdog owns this snapshot. A peer poll must not query TCC.
private var inputAccess = false, listenAccess = false
func passiveCapabilities(_ bounds: CGRect) -> [String: Any] {
 ["mouseFeel":1,"inputBatch":1,"compactMotion":1,"relativeInput":true,
  "host":!inputUnavailable && !tapRecoveryPending && inputAccess && (tap.map { CGEvent.tapIsEnabled(tap: $0) } ?? false),
  "input":inputAccess,"inputMonitoring":listenAccess,
  "clipboard":true,"shutdown":true,"width":bounds.width,"height":bounds.height]
}
func command(_ message: [String: Any]) {
 guard let id = message["id"] as? String, let method = message["method"] as? String else { return }
 let a = message["args"] as? [String: Any] ?? [:]
 let display = CGMainDisplayID(), bounds = CGDisplayBounds(display)
 switch method {
 case "hid-start":
  guard let map = a["reportMap"] as? [UInt8], !map.isEmpty, map.count <= 512 else { failure(id, "HID 报告描述无效"); return }
  let serviceId = (a["serviceId"] as? String).flatMap(UUID.init(uuidString:))
  bluetoothHid.start(Data(map), serviceId:serviceId); reply(id)
 case "hid-stop": bluetoothHid.stop(); reply(id)
 case "hid-claim":
  guard let nonce = a["nonce"] as? String, let host = bluetoothHid.claim(nonce) else { failure(id, "蓝牙连接凭证已过期"); return }
  reply(id,["host":host.uuidString])
 case "hid-status": reply(id, bluetoothHid.status())
 case "bt-input":
  guard let host = (a["host"] as? String).flatMap(UUID.init(uuidString:)),
        let frames = a["frames"] as? [[UInt8]], !frames.isEmpty, frames.count <= 64,
        frames.allSatisfy({ !$0.isEmpty && $0.count <= 20 }) else { failure(id, "蓝牙输入数据无效"); return }
  var sent = true
  for frame in frames { sent = bluetoothHid.sendInput(host: host, data: Data(frame)) && sent }
  reply(id, ["sent": sent])
 case "hid-send":
  guard let host = (a["host"] as? String).flatMap(UUID.init(uuidString:)), let raw = a["reports"] as? [[Any]], raw.count <= 256 else { failure(id, "HID 报告无效"); return }
  let reports: [(Int, Data)] = raw.compactMap { report in
   guard report.count == 2, let number = report[0] as? Int, [1,2].contains(number),
         let bytes = report[1] as? [UInt8], bytes.count == (number == 1 ? 4 : 8) else { return nil }
   return (number - 1, Data(bytes))
  }
  guard reports.count == raw.count else { failure(id, "HID 报告无效"); return }
  guard remote && inputSessionActive || reports.allSatisfy({ $0.1.allSatisfy { $0 == 0 } }) else {
   failure(id, "本机键鼠会话已结束"); return
  }
  bluetoothHid.send(host, values: reports) { sent in
   if sent { reply(id) } else { failure(id, "蓝牙键鼠报告无法发送") }
  }
 case "compactMotion": motionOutputLock.lock();compactMotionOutput=a["enabled"] as? Bool ?? false;motionOutputLock.unlock();reply(id)
 case "mouse-feel":
  mouseSmooth=a["smooth"] as? Bool ?? false;mouseReverse=a["reverse"] as? Bool ?? false;mouseDisableAcceleration=a["disableAcceleration"] as? Bool ?? false;mouseSensitivity=max(0.2,min(3,(a["sensitivity"] as? NSNumber)?.doubleValue ?? 1));wheelPending=0;reply(id)
 case "capabilities": reply(id,passiveCapabilities(bounds))
 case "mediaStatus":
  switch a["key"] as? String {
  case "screen": reply(id, ["allowed":CGPreflightScreenCaptureAccess()])
  case "microphone": reply(id, ["allowed":AVCaptureDevice.authorizationStatus(for: .audio) == .authorized])
  default: failure(id,"未知权限")
  }
 case "mode":
  wheelPending=0
  if a["remote"] as? Bool == true {
   ensureInputTap()
   guard inputSessionActive else { failure(id,"CONTROL_ENDED: 本机系统会话未激活"); return }
   guard AXIsProcessTrusted() else { failure(id,"HOST_INPUT_PERMISSION: 请在本机系统设置中开启辅助功能"); return }
   guard CGPreflightListenEventAccess() else { failure(id,"HOST_INPUT_PERMISSION: 请在本机系统设置中开启输入监控"); return }
   guard !inputUnavailable && !tapRecoveryPending else { failure(id,"HOST_INPUT_PERMISSION: 本机键鼠监听尚未就绪"); return }
   if !remote {
    guard let tap, CGEvent.tapIsEnabled(tap: tap) else {
     failure(id,CGPreflightListenEventAccess() ? "HOST_INPUT_PERMISSION: 本机键鼠监听尚未就绪" : "HOST_INPUT_PERMISSION: 请在本机系统设置中开启输入监控")
     return
    }
    guard CGAssociateMouseAndMouseCursorPosition(0) == .success else { failure(id,"无法暂停本机鼠标，请重新授予辅助功能权限"); return }
    cursorDetached = true; capturedCursorPosition = CGEvent(source: nil)?.location
    guard CGDisplayHideCursor(display) == .success else { stopCapture(); failure(id,"无法隐藏本机光标，已恢复本机操作"); return }
    capturedDisplay = display; localModifierUps = physicalModifiers; remote = true
   }
   remoteBluetooth = a["inputTransport"] as? String == "bluetooth"
   lease = Date().addingTimeInterval(3)
  } else if remote || cursorDetached || capturedDisplay != nil { stopCapture() }
  reply(id)
 case "file-drag-cancel": if remote { key(53,true);key(53,false);mouseButton(0,false) }; reply(id)
 case "heartbeat": lease = Date().addingTimeInterval(3); inputLease = lease; reply(id)
 case "release": releaseAll(); reply(id)
 case "warp": CGWarpMouseCursorPosition(CGPoint(x: bounds.minX + (a["x"] as? Double ?? 0.5) * bounds.width, y: bounds.minY + (a["y"] as? Double ?? 0.5) * bounds.height)); reply(id)
 case "inputBatch":
  guard inputSessionActive else { failure(id,"CONTROL_ENDED: 本机系统会话未激活"); return }
  guard AXIsProcessTrusted() else {failure(id,"缺少辅助功能权限");return}
  guard let inputs=a["inputs"] as? [[String:Any]],!inputs.isEmpty,inputs.count<=64,inputs.allSatisfy({["move","relative"].contains($0["kind"] as? String ?? "")}) else {failure(id,"无效批量输入");return}
  inputLease=Date().addingTimeInterval(3)
  for input in inputs {guard injectInput(input,bounds) else {failure(id,"不支持的输入");return}};reply(id)
 case "input":
  guard inputSessionActive else { failure(id,"CONTROL_ENDED: 本机系统会话未激活"); return }
  guard AXIsProcessTrusted() else { failure(id,"请在系统设置中授予辅助功能权限，然后重启客户端"); return }
  inputLease = Date().addingTimeInterval(3)
  guard injectInput(a,bounds) else {failure(id,"不支持的输入");return}; reply(id)
 case "text":
  guard AXIsProcessTrusted() else { failure(id,"缺少辅助功能权限"); return }
  let text = Array((a["text"] as? String ?? "").utf16)
  for start in stride(from:0,to:text.count,by:20) { let chars = Array(text[start..<min(start+20,text.count)]); let e = CGEvent(keyboardEventSource:nil,virtualKey:0,keyDown:true); e?.keyboardSetUnicodeString(stringLength:chars.count,unicodeString:chars); post(e); let up = CGEvent(keyboardEventSource:nil,virtualKey:0,keyDown:false); up?.keyboardSetUnicodeString(stringLength:chars.count,unicodeString:chars); post(up) }; reply(id)
 case "paste": key(55,true);key(9,true);key(9,false);key(55,false); reply(id)
 case "clipboardGet":
  let pb = NSPasteboard.general
  let urls = pb.readObjects(forClasses:[NSURL.self],options:[.urlReadingFileURLsOnly:true]) as? [URL] ?? []
  reply(id,["text":pb.string(forType:.string) ?? "","files":urls.map(\.path)])
 case "clipboardSet":
  let pb = NSPasteboard.general; pb.clearContents()
  if let files = a["files"] as? [String] { pb.writeObjects(files.map { NSURL(fileURLWithPath:$0) }) } else { pb.setString(a["text"] as? String ?? "",forType:.string) }
  clipboardCount = pb.changeCount; reply(id)
 case "screen":
  guard CGPreflightScreenCaptureAccess() else { failure(id,"请授予屏幕录制权限，然后重启客户端"); return }
  let requestedWidth = a["maxWidth"] as? Double ?? 1440, requestedQuality = a["quality"] as? Double ?? 0.65
  let maxWidth = Int(requestedWidth.isFinite ? max(320,min(1920,requestedWidth)) : 1440)
  let quality = requestedQuality.isFinite ? max(0.2,min(0.85,requestedQuality)) : 0.65
  DispatchQueue.global(qos: .utility).async {
   screenCapacity.wait()
   func screenReply(_ value: [String: Any]) { output.emit(value) { screenCapacity.signal(); commandCapacity.signal() } }
   SCShareableContent.getExcludingDesktopWindows(false,onScreenWindowsOnly:true) { content,error in
   guard let screen = content?.displays.first(where: { $0.displayID == display }) else { screenReply(["replyTo":id,"error":error?.localizedDescription ?? "无法获取屏幕"]); return }
   let config = SCStreamConfiguration();config.width = min(maxWidth,screen.width);config.height = max(1,screen.height*config.width/screen.width);config.showsCursor = true
   let filter = SCContentFilter(display:screen,excludingWindows:[])
   SCScreenshotManager.captureImage(contentFilter:filter,configuration:config) { image,error in
    guard let image = image, let data = NSBitmapImageRep(cgImage:image).representation(using:.jpeg,properties:[.compressionFactor:quality]) else { screenReply(["replyTo":id,"error":error?.localizedDescription ?? "屏幕捕获失败"]); return }
    screenReply(["replyTo":id,"result":["mime":"image/jpeg","data":data.base64EncodedString(),"width":image.width,"height":image.height]])
   }
  }
  }
 case "shutdown":
  let process = Process();process.executableURL = URL(fileURLWithPath:"/usr/bin/osascript");process.arguments = ["-e","tell application \"System Events\" to shut down"];process.standardOutput = FileHandle.standardError
  process.terminationHandler = { p in if p.terminationStatus != 0 { emit(["type":"error","message":"系统未允许关机，请检查自动化权限或未保存文档"]) } }
  do { try process.run(); reply(id) } catch { failure(id,error.localizedDescription) }
 default: failure(id,"不支持的原生操作")
 }
}
func interruptTap() {
 interruptInput(preserveInbound: inputSessionActive && AXIsProcessTrusted())
}
func interruptInput(preserveInbound: Bool = false) {
 let notify = !inputUnavailable
 inputUnavailable = true
 stopCapture(preserveInbound: preserveInbound && !remote)
 if let source = tapSource { CFRunLoopRemoveSource(CFRunLoopGetMain(),source,.commonModes) }
 tapSource = nil
 if let t = tap { CGEvent.tapEnable(tap:t,enable:false); CFMachPortInvalidate(t) }
 tap = nil
 physicalModifiers.removeAll(); localModifierUps.removeAll()
 tapRecoveryPending = false
 tapRetryAfter = Date().addingTimeInterval(1)
 if notify { emit(["type":"input-interrupted","blocked":true]) }
}

// Also called by the watchdog: permission revocation need not deliver a tap
// notification, and a live heartbeat must not keep the local cursor detached.
@discardableResult func refreshInputPermissions(accessibility: Bool, monitoring: Bool) -> Bool {
 guard accessibility && monitoring && inputSessionActive else {
  // Listening to local events and injecting remote events have different
  // permissions. A missing listen grant must not end a valid inbound drag.
  let canInject = accessibility && inputSessionActive
  let mustRelease = !canInject && (!held.isEmpty || !buttons.isEmpty)
  if !inputUnavailable || tap != nil || remote || cursorDetached || capturedDisplay != nil || mustRelease {
   interruptInput(preserveInbound: canInject)
  }
  return false
 }
 return true
}
func ensureInputTap() {
 inputAccess = AXIsProcessTrusted()
 listenAccess = CGPreflightListenEventAccess()
 guard refreshInputPermissions(accessibility:inputAccess,monitoring:listenAccess) else { return }
 guard !tapRecoveryPending, Date() >= tapRetryAfter else { return }
 if let t = tap {
  // Rebuild disabled/invalid ports outside the event callback, with a cooldown.
  guard CFMachPortIsValid(t), CGEvent.tapIsEnabled(tap:t) else { interruptTap(); return }
 } else {
  let types: [CGEventType] = [.keyDown,.keyUp,.flagsChanged,.mouseMoved,.leftMouseDragged,.rightMouseDragged,.otherMouseDragged,.leftMouseDown,.leftMouseUp,.rightMouseDown,.rightMouseUp,.otherMouseDown,.otherMouseUp,.scrollWheel]
  let mask = types.reduce(CGEventMask(0)) { $0 | (CGEventMask(1) << $1.rawValue) }
  guard let t = CGEvent.tapCreate(tap:.cghidEventTap,place:.headInsertEventTap,options:.defaultTap,eventsOfInterest:mask,callback:callback,userInfo:nil),
        let source = CFMachPortCreateRunLoopSource(kCFAllocatorDefault,t,0) else { tapRetryAfter = Date().addingTimeInterval(1); return }
  tap = t; tapSource = source
  CFRunLoopAddSource(CFRunLoopGetMain(),source,.commonModes)
  CGEvent.tapEnable(tap:t,enable:true)
  guard CGEvent.tapIsEnabled(tap:t) else { interruptTap(); return }
 }
 if inputUnavailable { inputUnavailable = false; emit(["type":"input-restored"]) }
}

#if !LANLINK_BRIDGE_TEST

@main struct BridgeMain {
static func main() {
if CommandLine.arguments.dropFirst().first == "--video-capture" { StreamVideo.run(CommandLine.arguments.dropFirst(2)) }
if CommandLine.arguments.contains("--audio-mute") {
 signal(SIGPIPE, SIG_IGN)
 do { try StreamAudio.muteWhileConnected() } catch { exit(1) }
 exit(0)
}
if CommandLine.arguments.contains("--audio-probe") { exit(StreamAudio.virtualDevice() == nil ? 2 : 0) }
if CommandLine.arguments.contains("--audio-mic") { StreamAudio.microphone() }
if CommandLine.arguments.contains("--audio-virtual") {
 do { try StreamAudio.play(virtual: true) } catch { exit(1) }
 exit(0)
}
if CommandLine.arguments.contains("--audio-capture") { StreamAudio.capture() }
if CommandLine.arguments.contains("--audio-play") {
 do { try StreamAudio.play() } catch { exit(1) }
 return
}
_ = NSApplication.shared
let wheelTimer=Timer(timeInterval:0.016,repeats:true){_ in
 guard wheelPending != 0 else{return}
 var step=Int32(wheelPending*0.32);if step==0{step=Int32(wheelPending)}
 if step==0{wheelPending=0;return};wheelPending-=Double(step);wheelPost(step)
}
RunLoop.main.add(wheelTimer,forMode:.common)
ensureInputTap()
let workspace = NSWorkspace.shared.notificationCenter
let workspaceObservers = [
 workspace.addObserver(forName: NSWorkspace.sessionDidResignActiveNotification, object: nil, queue: .main) { _ in
  inputSessionActive = false; interruptInput()
 },
 workspace.addObserver(forName: NSWorkspace.sessionDidBecomeActiveNotification, object: nil, queue: .main) { _ in
  inputSessionActive = true; ensureInputTap()
 },
 workspace.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { _ in
  stopCapture(); emit(["type":"emergency"])
 }
]
defer { workspaceObservers.forEach(workspace.removeObserver) }
// Resolve the foreground bundle only when the active application changes.
var gamePID: pid_t = -1
var foregroundGame = false
func refreshForegroundGame() {
 guard let app = NSWorkspace.shared.frontmostApplication else {
  gamePID = -1; foregroundGame = false; return
 }
 guard gamePID != app.processIdentifier else { return }
 gamePID = app.processIdentifier
 foregroundGame = false
 guard let url = app.bundleURL else { return }
 let category = Bundle(url: url)?.object(forInfoDictionaryKey:"LSApplicationCategoryType") as? String ?? ""
 let path = url.path.lowercased()
 foregroundGame = category == "public.app-category.games" || category.hasSuffix("-games")
   || path.contains("/steamapps/common/") || path.contains("/applications/games/")
   || FileManager.default.fileExists(atPath:url.appendingPathComponent("Contents/Frameworks/UnityPlayer.dylib").path)
}
var ticks = 0
Timer.scheduledTimer(withTimeInterval:0.02,repeats:true) { _ in
 if remote && Date()>lease { stopCapture();emit(["type":"emergency"]) }
 if (!held.isEmpty || !buttons.isEmpty) && Date()>inputLease { releaseAll() }
 // This timer is scheduled on the main run loop in BridgeMain.main().
 if !remote && ticks%4==0 { MainActor.assumeIsolated { refreshForegroundGame() } }
 if !remote { let p=CGEvent(source:nil)?.location ?? .zero;let b=CGDisplayBounds(CGMainDisplayID());emit(["type":"cursor","x":p.x-b.minX,"y":p.y-b.minY,"width":b.width,"height":b.height,"gameActive":foregroundGame,"synthetic":syntheticCursor]) }
 ticks += 1
 // Check live input every 500 ms. Space out retries when no tap can be created.
 if ticks % (inputUnavailable && !remote && held.isEmpty && buttons.isEmpty ? 250 : 25) == 0 { ensureInputTap() }
 if ticks%25==0 && NSPasteboard.general.changeCount != clipboardCount { clipboardCount=NSPasteboard.general.changeCount;emit(["type":"clipboardChanged"]) }
}
DispatchQueue.global().async {
 while let line = readLine() { let m: [String:Any]
  if line.hasPrefix("@M ") {
   let parts=line.split(separator:" ");guard parts.count==7,["m","r"].contains(parts[2]),let x=Double(parts[3]),let y=Double(parts[4]),let dx=Double(parts[5]),let dy=Double(parts[6]),[x,y,dx,dy].allSatisfy({$0.isFinite}) else { continue }
   m=["id":String(parts[1]),"method":"input","args":["kind":parts[2]=="m" ? "move":"relative","x":x,"y":y,"dx":dx,"dy":dy]]
  }else{guard let data=line.data(using:.utf8),let parsed=(try? JSONSerialization.jsonObject(with:data)) as? [String:Any],parsed["id"] is String,parsed["method"] is String else {continue};m=parsed};commandCapacity.wait();DispatchQueue.main.async { command(m) } }
 DispatchQueue.main.async { stopCapture();NSApplication.shared.terminate(nil) }
}
signal(SIGTERM, SIG_IGN)
let terminationSignal = DispatchSource.makeSignalSource(signal: SIGTERM, queue: .main)
terminationSignal.setEventHandler { stopCapture(); exit(0) }
terminationSignal.resume()
NSApplication.shared.run()
}
}
#endif
