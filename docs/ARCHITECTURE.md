# 架构与协议 v1

## 产品模型

组连接使用一份可轮换的 32 字节随机秘密，编码为 `lanlink1:<base64url>`。不是用户名
密码。每台设备另外保留独立 RSA-2048 公私钥和 UUID，组有稳定标识。私钥不离开本机，成员移出时为剩余设备分发加密更新，见 [成员密钥](GROUPS.md)。
同一身份的成员彼此信任，但仍受每台设备本地权限开关约束。

桌面：Windows WPF / macOS AppKit + SwiftUI 原生界面，不包含 WebView 或 Electron。
界面启动 Node.js 子进程 src/native-host.js，通过继承的匿名管道发送 JSON 请求/响应。
只有局域网协作端口，无本机 HTTP 控制台。界面退出关闭管道，服务释放控制权并退出。
原生系统操作继续由 C#/Swift 子进程负责，系统权限、目标授权与控制权校验仍在服务端执行。
发送文件由原生文件选择器提供路径，经本机剪贴板共享再粘贴到目标；不会绕过目标输入或剪贴板权限。
设备历史按离线身份保存；切换身份时清除历史设备及布局。配置写入按目录串行化，避免拖拽和发现同时写入损坏。
设备气泡与画布使用同一个设备集合与菜单，布局吸附为主设备四个方向；停留时间全局共用。
Windows 模糊使用系统 DWM backdrop，macOS 使用 NSVisualEffectView；系统不支持时降级。
HTTP 入口仅保留为开发测试工具，原生软件不会启动它。

Android：前台 Service 保持网络连接，Activity 提供界面，AccessibilityService
与 InputMethodService 提供基础控制。MediaProjection 处理用户授权录屏。
可选的 shell UID / root 助手仅负责输入注入，有独立环回通道和临时凭据。

## 组内权限与功能

物理设备 → 操作系统 → LanLink 应用开关 → 逐设备授权 → 功能。控制端按功能预检。资源所属端在执行前重新检查当前已认证的组成员、系统能力、应用开关和对方的授权，长连接在运行时继续检查。权限报告缺项时提示升级。设备状态汇总仅供显示，不能代替单项判断。

| 功能 | 资源所属端需要的权限 |
| --- | --- |
| 远程桌面 | 键鼠控制、屏幕查看、扬声器转发 |
| 仅查看屏幕 | 屏幕查看 |
| 跨屏键鼠、触控板、外接键鼠转发、远程鼠标手感设置 | 键鼠控制 |
| 发送本机系统声音 | 声音源设备允许向实际目标设备执行扬声器转发 |
| 对外提供麦克风（仅开发者选项） | 两端须在本次运行中主动开启测试。 麦克风所在设备向使用方授权麦克风接管，另需系统录音许可。Android 还需处于前台 |
| 剪贴板、文件暂存和传输 | 剪贴板与文件，模拟粘贴和跨屏拖动还要键鼠控制 |
| 远程关机 | 远程关机，Android 不支持 |

音频权限只管理声音从本机发往其他设备的方向。扬声器转发沿用协议字段 audio，麦克风接管使用 microphone。接收方无需开启自身转发权限。旧版明确禁止播放的设备继续保持静音，只有本机用户可以在音频共享菜单单独解除该历史限制。

开发者测试开关仅在本机内存中有效，远端无法代开。常规权限页使用 visiblePermissions，保留完整权限契约用于存储和协议。同组默认信任，麦克风接管待首次确认，允许后按设备记住。仅本次连接授权不向后续连接传递。缺省、明确允许和主动撤销必须区分。拒绝写入 false，不删除记录。协议请求、系统授权、Root 模式和重连都不能自动恢复用户撤销。旧版部分记录中缺失的基础权限继续拒绝。旧版全部拒绝时，新增权限也拒绝，已有明确的音频选择优先。只迁移当前组的音频授权，不改日常与被控配置。

功能定义见 `src/permission-policy.js`。新增功能先声明依赖，再接入预检、执行和撤销。使用 `node scripts/permission-policy.js` 更新 Android 定义，`npm run check` 检查一致性。音频流与系统能力见 [音频共享](AUDIO_SHARING.md)。

一次一个输入控制来源的租约约束保持不变；不同被控设备可以同时接受不同电脑控制。所有输入排队按当前认证 peer 隔离，键/按钮是移动合并边界。原生窗口关闭支持按目标 id 释放，旧目标不能停止不同目标的新会话。

### 增强保活

`src/permission-policy.js` 的 `keepAliveChecks` 与生成的 Android `PermissionPolicy` 定义同一套本机检查。保活属于设备运行状态，单独放在 `permission-status.keepAlive` 中。它不参与组成员授权、远程开关、默认信任或功能预检。桌面端 Windows 和 macOS 无须配置，显示“保活已完成”。未知平台、离线手机和缺少报告的旧手机不能假定已完成。

Android 只在 ADB、Shizuku 或 Root 助手认证成功后默认启用。重连和切换模式时保留本机的增强保活和异常恢复选择。两项均启用时，协作服务返回 `START_STICKY`，文件通知和结束控制不会覆盖该设置。

“保活正常”要求增强保活开关、前台服务、实际常驻通知、系统电池豁免、后台无限制、异常恢复和授权通道七项全部通过。缺失的必需字段、非布尔值和单独的汇总标志均不能证明正常。手机和桌面端均忽略旧报告中的 `boot` 字段，无需重启验证。

开机恢复不再提供独立开关。启用增强保活时，仍沿用旧版中明确关闭开机启动的选择。正常关机时，符合恢复条件的前台服务记录本次系统启动计数。下次启动需要上一轮关机记录，系统任务管理器停止进程时即使未留退出原因，也不会自动拉起。突然断电或系统跳过关机广播后须手动启动。停止协作同时禁止自动启动，直到用户重新打开应用。启动只恢复前台连接服务，屏幕捕获、键鼠控制和已撤销的权限都需要重新检查。

## 动态配对 v2（0.3.3）

- 配对展示由本机界面调用 pairing，返回八位数字 code、随机 invitation id、expiresAt、remainingMs、durationMs。默认不返回二维码或组密钥；reveal=true 才生成二维码。
- 数字码使用密码学随机数生成，范围 00000000–99999999，有效期 60 秒。界面轮询只续展 15 秒展示租约，不延长数字码本身有效期；关闭时 pairing-stop 即刻撤销，异常退出最多 15 秒租约后失效。
- 二维码为 lanlink://pair?v=2&code=<8 digits>&id=<invitation id>。仅携带临时邀请，不含长期组密钥；二维码扫描优先匹配该 invitation，手输数字时查找局域网中正在展示邀请的设备。
- UDP 45833 接收探测，探测包含随机 nonce，响应仅带相同 nonce、邀请 id 和临时 TCP 监听端口。网络上不广播数字码、数字码哈希或组密钥。最多收集 16 个候选，同组已有连接仍使用原协议。
- TCP 握手采用 SRP-6a，固定 RFC 5054 附录 A 的 2048-bit N 和 g=2，SHA-256。I 为 lanlink-pair-v2/<id>，P 为八位数字；每次邀请随机 16 字节 salt，每次会话独立随机 256-bit 私有值。
- k=H(PAD(N)|PAD(g))，x=H(salt|H(I:code))，u=H(PAD(A)|PAD(B))；双向公共值及 u 经校验。会话键为 H(PAD(S)|context)，context=H(lanlink-pair-v2|id bytes|salt bytes|PAD(A)|PAD(B))。分别以 HMAC-SHA256(key, client|<context hex>) 与 server|<context hex> 进行双向证明。
- 服务端验证客户端证明后，消费邀请，再将长期 token 和日常设备端口以 AES-256-GCM 加密发送。沿用 wire.js 的 seq=0 / AAD=lanlink-v1:0 格式，每个握手独立会话密钥、只发送一个此类密文。
- 全局每 60 秒最多 10 次握手尝试，不因轮换或关闭重开而重置；限制并发连接、消息大小与超时。数字码相同且来自不同组时拒绝歧义结果。错误或过期邀请不会修改本机组。
- 两端都支持 `prepare` 时，保留原组的一方先在副本上计算成员、撤销列表、证书和离线更新。接收方校验提案（独立加密序号 5），合并时预检迁移记录大小，再回复带组 ID 和版本的 `ready`（序号 6）。收到确认且本地组未变才提交。旧客户端仍可按原流程配对。
- 确认前中断会丢弃草稿。提交后若最后的回包丢失，重新输入新码可以继续。相同设备 ID 和公钥重复入组不另增版本，接收方沿用持久化的待合并记录恢复。合并保留原设备授权与布局，主动解散并切换组仍独立处理。
- 离线更新包含完整成员快照。按接收者和版本排列后，同一签发者及证书链的连续记录只需保留最后一条。保留离线成员遇到的签发链变更，收到已认证设备匹配的组版本和公钥后可清理该设备的旧快照。清理移出设备的投递记录时保留撤销列表。成员表已有的同一公钥无需在信任记录中重复发送或存储。
- 不在线设备按本机记录的上次在线时间倒序显示。普通成员使用已认证连接最近一次收包时间（Unix 毫秒），断开时保存，长连接每分钟更新。蓝牙外设依据本机连接或所属电脑报告的连接状态记录。无历史时间的设备排在末尾，不使用配对时间推算。
- 算法依据：[RFC 5054](https://www.rfc-editor.org/rfc/rfc5054)。应用层消息和证明格式是本项目协议，并非 TLS-SRP，实现尚未经独立安全审计。

## 发现

- UDP 45832，向广播地址及本机网段广播。
- 外层 JSON `{body,proof}`，`proof = HMAC-SHA256(secret,"discovery|"+body)`。
- body 为原始 JSON 字符串：`{v:1,id,port,time}`，时间单位为 Unix 毫秒。
- 接收时间窗 30 秒，校验 UUID、协议版本、端口和身份签名。
- UUID 字典序较小的一端发起连接。重复连接按相同方向优先规则收敛。
- 手动连接仍执行完整身份认证；发现不是授权。

## 会话

TCP 默认 45831。两端先发逐行 JSON hello：

```json
{"kind":"hello","v":1,"id":"设备 UUID","nonce":"32 字节随机数的小写 hex"}
```

按 UUID 字典序拼接 `idA:nonceA|idB:nonceB` 得到 transcript。
双方发送自己的 `HMAC-SHA256(secret,"auth|"+transcript+"|"+自己的UUID)`。
认证失败关闭连接。名称、平台和能力在加密完成后发送。

以 SHA256(transcript) 作为 HKDF salt，secret 作为 IKM，SHA-256 派生两条
32 字节方向密钥。info 分别是 `lanlink-v1/a-b`、`lanlink-v1/b-a`。

每个加密数据包：

```json
{"seq":0,"body":"base64(ciphertext || 16-byte GCM tag)"}
```

- AES-256-GCM，nonce = 4 个零字节 + 8 字节大端序 seq。
- AAD = UTF-8 `lanlink-v1:<seq>`。
- 双方向独立、严格递增序号；错序/重放/认证失败立即断开。
- 每次连接使用全新双端随机数重新派生密钥。
- 单行最多 8 MiB；请求数量、握手时间、连接数、输出缓冲限制。
- 心跳每秒，连接无响应约 10 秒关闭；输入控制租期约 4 秒。
- 原生输入助手另有约 3 秒 watchdog，在上层退出时释放输入。

这是项目自有 PSK 协议，**没有前向保密**：身份秘密泄露可能导致历史会话
被解密。尚未经独立安全审计。产品化前应迁移到成熟、经过审计的 TLS/Noise
方案，并使用逐设备密钥与撤销机制。不能把“使用 AES”视为整体安全已获认证。

## 消息

加密载荷类型为 identity、ping/pong、clipboard、request、response。
request 包含随机 id、method、args，response 使用同一 id 和 result 或 error。

方法：acquire / release / keepControl / input / text / screen / clipboardGet /
fileChunk / paste / shutdown / cancelShutdown。

输入的键名使用 DOM KeyboardEvent.code，位置是目标主显示器的 0–1 归一化坐标。
滚轮采用 Windows 的 120 单位/格。平台层负责转换，中文通过独立 text 方法提交。
一次仅一个输入来源获得控制租约。屏幕查看受独立权限控制。

## 剪贴板与文件

剪贴板通知包含 offer id、文本、文件清单（随机文件 id、名称、大小）。
不向对端泄露本地源路径。接收方记住实际认证连接的 source UUID，粘贴时按需
从该 source 获取分块；所有设备形成直连网状网络。

文件块 192 KiB，以 SHA256 校验块内容，随后按预告长度核对。只有已发放的
offer/file id 可读，分享有效期一小时，最多保留 20 份。Windows/Mac 读取前
检查源文件大小/修改时间。安卓内容提供者可能不支持可靠修改时间，故仅核对
大小、块校验与可读性；传输过程中不要修改源文件。

接收目录每批随机创建；限制大小、文件数，拒绝路径穿越和 Windows 保留名，
不覆盖用户已有文件。传输失败移除该批次；完整接收后设置系统剪贴板。
已完成的接收文件保留，用户可清理。安卓通过只读 ContentProvider 提供内容。

## 系统限制的依据

### 设备授权与系统权限

授权请求按设备 UUID 和 requestId 匹配，最多同时保留 8 条，2 分钟过期。仅资源所属端可确认。确认只改申请中列出的项目，不改变全局开关。麦克风不纳入批量同意。断开清除待确认请求，保留已保存决定。切换到其他组后不继承原组授权。

系统权限独立于设备授权。Windows / Mac 的能力由原生模块报告；Android 检查输入助手
和当前 MediaProjection 会话。客户端遇到 `CONSENT_PENDING` / `PERMISSION_REQUIRED`
时以约 2 秒间隔重试，遇到明确拒绝时停止自动请求。UI 去除这些内部错误前缀。

Android 导航使用 `navigation` 输入类型，action 仅允许 back / home / recents，仍要求
有效控制权。ADB / Root 助手注入系统导航键。

## 控制方向与安卓增强输入（0.3.7）

每个端点一次只处于控制方或被控方。桌面在发出 acquire、videoOpen 和截图请求前同步保留控制方向，Android 远程窗口与待处理 acquire 同样保留方向。入站请求在操作前重新检查方向；取消与换组后，迟到的授权／串流会被释放，不恢复控制。截图兼容路径使用短租约并提供 screenStop 释放；被控提示覆盖输入、串流和截图。该约束也禁止一台设备在被查看时转而控制第三台设备。

0.3.45 起，ADB 页面先通过目标的加密连接查询实时 adbStatus。手机助手已就绪时，另一台同组电脑无需本机 Platform-Tools、USB 或序列号即可使用；该结果不代表新电脑已获得 Android 系统的 USB 调试信任，也不保存未经验证的调试绑定。确需启动助手时才使用本机 Platform-Tools，通过加密辅助连接核对所选 USB 序列号对应的目标身份，固定启动 ShellAgent，再确认助手心跳。adbBootstrap / adbStatus 仍受手机的设备输入限制、暂停状态和应用开关检查。首次不增加应用确认；手机用户明确撤销助手权限后，恢复需要本机确认。

0.3.9 安卓仅使用 Root／ADB 输入助手，移除无障碍触控与 IME 服务。ShellChannel 在应用私有偏好中保存凭据和环回端口，双方使用随机挑战及角色分离 HMAC 验证，ShellAgent 断线后重连。桌面持久保存手动批准的设备公钥与调试序列号，每 30 秒检查授权和助手状态；仍为本组成员且允许输入时恢复已信任的调试设备，不选择其他手机。手机重启仍需可用的调试连接。MediaProjection 需单独确认。
Mac 登录自启动使用 [SMAppService.mainApp](https://developer.apple.com/documentation/servicemanagement/smappservice/mainapp?language=objc)，
如需系统批准，打开登录项设置；Windows 使用当前用户 Run 项，不注册系统服务。

- Windows SendInput 与完整性级别限制：
  https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-sendinput
- macOS ScreenCaptureKit：
  https://developer.apple.com/documentation/screencapturekit
- Android 每次 MediaProjection 授权：
  https://developer.android.com/media/grow/media-projection
- Android ADB：
  https://developer.android.com/tools/adb
- Android 剪贴板和文件 URI：
  https://developer.android.com/develop/ui/views/touch-and-input/copy-paste
