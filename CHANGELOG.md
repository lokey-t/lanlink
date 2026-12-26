# 更新记录 · Changelog

[中文说明](README.md) · [English README](README.en.md)

这里保留原 README 中的版本记录，按版本从新到旧排列。同一版本的补充记录已归并。
历史内容描述对应版本发布时的实现与验证状态，不代表当前行为；当前功能、权限默认值、构建方式与验证范围请以 README 和最新验证记录为准。

This file preserves the original release notes in Chinese, with same-version addenda grouped together.
Historical entries describe their version at the time. For current behavior, permission defaults, build instructions, and validation scope, use the READMEs and the latest validation reports.

## v0.94.1 测试版 / Beta

- **用手机控制 Windows。** 支持的电脑可通过 DXGI 采集桌面并用 NVENC 编码。Android 在本地先显示鼠标移动，随后用远端坐标校正。硬件路径不可用时仍可使用 FFmpeg。
- **网络波动后的画面恢复。** Android 向桌面发送 QUIC H.264 画面时，可用校验数据补回单个丢失的分片。Android 查看 Windows 或 Mac 查看远程桌面时，遇到持续卡帧可单独重开视频通道。
- **配对和后台运行。** 合并设备组时会在保存前再次核对成员，减少配对中断后两边记录不一致的情况。Android 检查增强保活无需重启手机，安装更新前还会检查桌面入口和图标。
- **升级。** 三端增量包以 v0.94.0 为基线。Android 沿用正式签名，版本码 98。macOS 沿用固定自签名，未经 Apple 公证。

- **Control Windows from Android.** Compatible PCs can capture the desktop with DXGI and encode it with NVENC. Android draws pointer movement locally, then corrects the position using the remote coordinates. FFmpeg remains available as a fallback.
- **Recover from stalled video.** Android can send parity data to recover one lost fragment when streaming H.264 over QUIC to a desktop. Android viewers of Windows and Mac viewers of remote desktops can reopen just the video channel after a persistent stall.
- **Pairing and background activity.** Group merges recheck membership before saving to reduce inconsistencies after an interrupted pairing. Android can check background readiness without a reboot and verifies the launcher entry and icon before installing an update.
- **Upgrades.** All three deltas start from v0.94.0. Android retains the production signing certificate with version code 98. The Mac app remains self-signed and unnotarized.

## v0.94.0

- **同时查看多台设备。** Windows 和 Mac 可以为每台设备各开一个远程窗口。点击另一个窗口，键鼠就跟过去，其他窗口继续显示画面。Android 仍一次控制一台。
- **把声音送到正在用的设备。** 在「音频共享」里把手机的输出拖到电脑，就能用电脑的耳机听手机音乐。日常使用和远程桌面分别记住播放位置，结束远控后自动恢复日常设置。
- **用电脑操作手机。** 修正跨屏进入 Android 时的指针跳动，减少移动积压和突然加速。使用电脑键盘时收起软键盘，手指点回手机输入框时恢复。升级后请重启手机端输入助手。
- **给没有安装 LanLink 的设备用上键鼠。** 在「添加设备 → 其他设备」中，通过支持蓝牙键鼠的 Windows 或 Mac 连接平板等设备。蓝牙设备只接收键鼠。游戏模式识别到游戏时会暂停边缘切换，减少误切屏。
- **查找文字和文件。** 剪贴板和暂存文件都用对话气泡区分收发方向。修复了断线后文件一直排队、收件方已收完但发送方仍显示传输中的问题。

- **画面与连接。** 调整视频发送节奏、关键帧恢复和降档时机，减少手机控制电脑时的帧率波动，以及 Mac 远控时因短暂超时而断开的情况。支持高码率的连接可从 12 Mbps 起步，桌面控制端最高 30 Mbps，Android 控制端最高 20 Mbps。实际帧率和码率取决于设备与网络。
- **声音与权限。** 修复 Android 向 Windows 转发媒体时音量过低的问题，减少手机接收声音时的播放积压。远程桌面会检查键鼠、屏幕和扬声器权限，独立触控板只需键鼠权限。撤销权限后会停止受影响的操作。
- **Android 后台运行。** 「设置 → 增强保活」可检查通知、电池限制和助手恢复状态。修复仅有 Root 或以 Root 启动的 Shizuku 时可能清空剪贴板的问题。这两种情况下请在前台同步，后台同步需要 ADB 或以 Shell 身份运行的 Shizuku。
- **布局与性能。** 离线成员收进「不在线设备」，拖动画布空白处可平移布局。桌面端用 Rust 处理音频缓冲、文件分块和高频鼠标移动，Windows 还用它接收解码后的画面。

- **升级。** macOS 从临时签名迁移到固定自签名，未公证。Android 沿用正式签名，版本码升至 97。包含蓝牙设备的布局需要组内客户端一起升级。

- **Keep several screens in view.** Windows and Mac open one remote window per device. Click a window to move the keyboard and mouse there while the others keep streaming. Android controls one device at a time.
- **Choose where sound plays.** In Audio Sharing, drag your phone’s output to your computer to listen through its headphones. Everyday use and remote desktop remember separate destinations. Ending a session restores your everyday choice.
- **Switch between typing and touch.** Android pointer movement now accounts for acceleration and discards stale motion when crossing screens. Typing from a computer hides the on-screen keyboard. Tapping a text field on the phone brings it back. Restart the phone’s input helper after upgrading.
- **Add devices without installing LanLink on them.** Use Add device → Other devices on a compatible Windows or Mac host to pair a Bluetooth keyboard and mouse target. These devices receive input only. Game mode pauses edge switching when it detects a game.
- **Find recent text and files.** Clipboard and staged file histories use chat bubbles to distinguish incoming and outgoing items. Transfers no longer stay queued after a disconnect or show as sending after delivery when an acknowledgment is lost.

- **Streaming and connections.** Frame pacing, keyframe recovery and quality adjustments reduce frame-rate swings when controlling a PC from Android. Mac sessions tolerate brief delays while frames are still arriving. Compatible streams can start at 12 Mbps and reach up to 30 Mbps on desktop viewers or 20 Mbps on Android viewers, subject to hardware and network conditions.
- **Sound and permissions.** Fixed low volume from Android to Windows and reduced playback backlog on Android. Remote desktop checks input, screen and speaker access. The standalone trackpad needs only input access. Revoking a permission stops the affected operation.
- **Android background activity.** Check notifications, battery limits and helper recovery under Settings → Enhanced background activity. Fixed a clipboard clearing issue with Root and root-backed Shizuku. These connections sync in the foreground. Background sync requires ADB or shell-backed Shizuku.
- **Layout and performance.** Offline members move to Offline devices. Drag empty canvas space to pan. Rust handles desktop audio buffers, file chunks and high-frequency pointer movement, as well as decoded video frames on Windows.

- **Upgrades.** macOS switches to a persistent self-signed identity without notarization. Android retains the production key and advances to version code 97. Upgrade all members before using Bluetooth layouts.

## v0.93.0 修复重发 / Corrected rebuild

- 修复 Windows 更新时辅助进程尚未退出导致安装目录被占用的问题；目录替换与回滚会等待短暂占用释放；资源管理器持有目录时，采用参考 NSIS 的逐文件备份与恢复，并记录可恢复的事务。
- macOS 共用辅助进程退出修复，补充桥接程序标识校验；Windows/macOS 升级重启后保留自定义数据目录和启动选项。
- Android 继续沿用生产签名，内部版本码递增至 96；校验安装取消、空间/系统限制错误、重启恢复与损坏 APK 拒绝。
- v0.92.1 使用旧版更新器，若仍提示目录占用，请完全退出后使用本版安装包覆盖更新。已安装初次 v0.93.0 的用户请手动下载修复包；同名版本不会被旧客户端自动识别为更新。便携版请保留个人配置，并在原目录外解压后替换完整安装目录。

- Fixed helper shutdown and transient installation-directory locks on Windows, with bounded retries for replacement and rollback and actionable error details.
- macOS also waits for helper exit and validates the bridge signing identifier. Desktop relaunch preserves a custom data directory.
- Android retains the production signing key and increases versionCode to 96; installer failure/cancellation, restart recovery, and corrupt APK rejection are covered.
- v0.92.1 still runs its old updater. If a directory lock prevents updating, quit completely and install the corrected package manually. Users of the initial v0.93.0 must also download this rebuild manually because old clients do not detect another build with the same version name. Preserve user data and replace a portable installation as a complete directory.

## 0.93.0 · 串流、界面与控制中心 / Streaming, UI, and Control Center

- 优化 Windows、macOS 和 Android 的远程串流逻辑，使远程画面与操作更流畅。
- 优化三端 UI，统一界面样式与交互。
- 新增控制中心，点击状态栏目即可快捷执行相关操作。

- Optimized remote streaming across Windows, macOS, and Android for smoother video and interaction.
- Refined the UI across all three platforms for a consistent appearance and interaction.
- Added Control Center shortcuts: click a status entry to quickly access its related actions.

### 下载 / Downloads

| 设备 / 安装方式 | GitHub 下载 | Gitee 发行页 |
| --- | --- | --- |
| Windows 10/11 x64 · 便携版 | [LanLink-0.93.0-windows-x64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.93.0/LanLink-0.93.0-windows-x64.zip) | [发行页](https://gitee.com/lokey-t/lanlink/releases/tag/v0.93.0) |
| Windows 10/11 x64 · 安装版 | [LanLink-0.93.0-windows-x64-setup.exe](https://github.com/lokey-t/lanlink/releases/download/v0.93.0/LanLink-0.93.0-windows-x64-setup.exe) | [发行页](https://gitee.com/lokey-t/lanlink/releases/tag/v0.93.0) |
| macOS 14+ · Apple Silicon DMG | [LanLink-0.93.0-macos-arm64.dmg](https://github.com/lokey-t/lanlink/releases/download/v0.93.0/LanLink-0.93.0-macos-arm64.dmg) | [发行页](https://gitee.com/lokey-t/lanlink/releases/tag/v0.93.0) |
| macOS 14+ · Apple Silicon ZIP | [LanLink-0.93.0-macos-arm64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.93.0/LanLink-0.93.0-macos-arm64.zip) | [发行页](https://gitee.com/lokey-t/lanlink/releases/tag/v0.93.0) |
| Android 10+ · 正式签名 | [LanLink-0.93.0-android.apk](https://github.com/lokey-t/lanlink/releases/download/v0.93.0/LanLink-0.93.0-android.apk) | [发行页](https://gitee.com/lokey-t/lanlink/releases/tag/v0.93.0) |

## 0.92.1 · 修复 HID 跨屏返回 / HID cross-screen return fix

- 修复 Windows 与 macOS 组内蓝牙 HID 跨屏后鼠标无法返回的问题。回程使用被控端的实际光标位置，光标回报中断时自动恢复本机操作。

- Fixed the mouse getting stuck after crossing screens over Bluetooth HID between grouped Windows and macOS devices. The return edge follows the target cursor, and the source releases capture if cursor feedback stops.

## 0.92.0 · HID 键鼠与分平台增量更新 / HID input and per-platform updates

- 新增 Windows 和 macOS 组内蓝牙 HID 键鼠通道。跨屏控制优先使用已就绪的 HID 通道，可在获授权时回退到网络。
- 修复增量更新错误。Windows x64、macOS arm64 和 Android 各自提供独立增量包，并在补丁不可用时下载对应的全量包。
- 优化 Android 界面和横屏触控板，修复若干问题。

- Added a Bluetooth HID keyboard and mouse channel for grouped Windows and macOS devices. Cross-screen input prefers a ready HID channel and can fall back to the network when authorized.
- Fixed incremental updates. Windows x64, macOS arm64, and Android each get a separate delta and fall back to their full package when needed.
- Improved the Android interface and landscape touchpad, and fixed several issues.

## 0.91.1 · 组内日志与连接质量 / Group logs and connection quality

- 设置新增「导出日志」。并行收集本机和在线同组设备各自最近 100 条运行日志，合并后另存为文本文件，并标明未能收集的设备。
- Export logs from Settings to save one text file with up to 100 recent activity entries per device. The report identifies devices whose logs could not be collected.
- 新增连接质量分析，显示延迟、抖动及探测超时情况。安卓首页改用红色本机图标提示未就绪，点按图标可打开授权教程。
- 修复远控会话结束后的消息串扰、离线设备切换路径和拖放暂存问题。
- Added connection quality diagnostics and an Android home-screen setup guide accessible from the red local-device icon.
- Fixed interference from ended control sessions, offline-device switching paths, and drag-and-drop staging issues.
- Android 新增「关于」页，集中显示更新设置和日志导出，并为设置子页面添加预测式返回预览。
- Android groups update controls and log export under About and supports predictive back previews on settings subpages.

## 0.91.0 · 三端更新与分发 / Updates and distribution

- 三端自动检测版本更新，可在设置中关闭或手动检查；GitHub / Gitee Release 镜像。
- 每个版本一个跨平台增量包；不匹配、损坏或合成失败时下载全量更新。桌面暂存后退出替换，Android 使用系统安装器。
- Windows 便携 ZIP 与当前用户安装 EXE；macOS DMG 构建；Android APK。
- 中英双语 README 增补平台下载、使用流程、同类工具比较与技术目录。
- Automatic checks with a local opt-out, manual checks, and GitHub / Gitee release discovery.
- One combined delta per version, verified reconstruction, and full-download fallback.
- Windows portable ZIP and per-user setup EXE, macOS DMG packaging, and Android APK.
- Bilingual documentation covers downloads, usage, comparisons, technology, and source layout.

## 0.3.47 混合设备控制与共享布局

- 同组设备共享一张固定坐标布局；任意设备旁都可继续连接其他设备，支持多级串联和分支。布局修改、离线重连和主控鼠标选择在组内同步，切换主控不移动设备位置。
- 只有选定的主控鼠标可发起跨屏输入；沿远端屏幕邻边继续切换时保持主控键鼠捕获，释放原目标后再向新目标输入。保留修饰键顺序，离线邻居、拒绝、取消和迟到终止消息不会留下占用。
- Windows 输入到达后直接唤醒处理，截屏和剪贴板各用独立工作线程；Mac/Windows 输出采用独立写线程并合并连续鼠标样本，避免慢画面输出阻塞输入回调。
- QUIC 按设备限制普通请求，为输入、续租、回复和关闭预留容量；本机暂忙不再被误判成设备断线。鼠标发送间隔仍按网络压力在 8–24ms 之间调节。
- 修复未连接的安卓辅助通道超时误释放鼠标、旧通道迟到失败影响新通道等问题。Windows 保持 USB 辅链时，Mac 可直接通过局域网使用安卓已启动的输入助手。
- 验证依据与实机边界见 [共享布局与混合设备记录](docs/SHARED-LAYOUT-0.3.47.md)。

## 0.3.46 深度测试问题修复

- macOS、Windows、Android 设置新增本机语言选择，提供「跟随系统」及 11 种语言；首次使用匹配系统语言，识别中文脚本与地区，无法匹配时回退英语。语言切换立即保存，桌面保留设置草稿；共享设置页与常用文案资源，其余提示使用英语回退。
- 鼠标低延迟补充：自动发送间隔改为 8–24ms，稳定高 RTT 不再直接触发限速；修复连续移动妨碍恢复、视频/文件请求误判和续租阻塞输入队列。Android 触控板采用扣除发送耗时的 8ms 基础周期。详见[鼠标调节记录](docs/MOUSE-LATENCY-2026-10-09.md)。
- 修复桌面与 Android 剪贴板 X→Y→X 回切丢同步，以及重复上传同一文件淘汰有效分享的问题；在线改名立即传播。
- 桌面可逐项管理手机等成员访问本机的权限；并发权限修改与设置保存采用持久化事务，拒绝的设置不留下部分改动。
- Mac 恢复标准编辑快捷键；两桌面端所有页面显示错误并可重启服务；Windows 远控状态始终可见、权限刷新保留焦点；配对码支持分组空白粘贴与纯数字复制。
- 收发文件具有真实完成确认、取消、重试和清除记录；接收文件可选择保存位置，拒绝覆盖同名文件。取消不会复活排队项目，也不会阻塞其他任务；桌面暂存记录使用原子提交，保存失败保留可恢复记录。
- Android 修复触控板掉线后使用旧连接、连续点击重复发送、未保存文件无确认删除；纠正扫码说明和共享设置入口。
- 统一构建版本，随包记录源码指纹、修订和构建时间；修复 Android 探针夹具竞争并保留原 UI 断言。完整清单与验证边界见 [修复与验收记录](docs/FIXES-0.3.46-2026-10-09.md)。

## 0.3.45 多设备连接与弱网远控

- macOS 在启动界面与服务前执行跨版本单实例检查；同一配置目录的重复启动会唤起已有窗口，服务启动失败显示实际原因。旧版先运行时，新版会唤起旧版；未修复的旧包后启动仍不具备新机制，建议各安装位置都替换为新版。
- 已认证的组内设备默认允许键鼠、屏幕、剪贴板文件和受支持的关机功能，首次请求不再要求逐设备确认。保留已保存的禁用选项和系统权限检查；撤销设备权限后持续拒绝，只有主动重新授权才能恢复。
- Android 助手就绪时，其他同组电脑通过加密连接直接使用，无需安装本机 ADB 或重新接数据线。助手未运行、手机重启或系统授权失效时才需要恢复；电脑自己的 USB 调试信任仍由 Android 系统确认。
- 多设备连接按设备身份隔离控制权、鼠标队列、USB 身份验证和画面会话；选择另一台远控设备时等待旧会话结束，避免仍显示旧设备或迟到关闭影响新设备。
- 鼠标根据延迟与发送积压自动降低发送频率，合并最新移动、裁剪过时位移，保留点击及按键顺序。画面根据往返延迟、断流和积压降低码率，链路稳定后缓慢恢复。
- 验证范围及待实机检查项见 [本次验证记录](docs/MULTI-DEVICE-VALIDATION-2026-10-09.md)。

## 0.3.44 文件分享与暂存区

- 安卓注册系统文件分享入口，电脑增加原生分享设备选择窗口与文件 / 文件夹菜单入口；收到文件进入独立暂存区，不改变系统剪贴板。
- 电脑新增「暂存文件」侧栏，支持查看和拖出保存；手机 dock 改为「控制中心」，底部切换文件暂存区与剪贴板，支持系统位置选择保存。
- 文件跨屏拖动先创建待传输清单。源文件删除或本次鼠标会话结束后清理未开始的条目，已经开始的任务继续；成功保存 / 拖出移除接收端条目，保留发送端原文件。
- QUIC 可靠流与独立加密 TCP 均支持队列接收；兼容通道增加接收完成确认，避免结束连接时截断最后一块数据。
- 使用方式、范围与验证限制见 [文件暂存区说明](docs/FILE-STAGING.md)。

## 0.3.43 ADB 授权引导恢复

- 首次 ADB 未授权和手机撤销授权均可收到手机确认提示；首次提示不再因「没有主动撤销」而被过早清除。
- 连接初次检查后，在准备、取得控制或初始鼠标定位时发现 ADB 权限不足，会释放本机捕获并重新进入引导；仍需手机确认及电脑连接配置，不自动授予设备控制权限。
- 安卓授权页在「未就绪」下说明 ADB 未授权或已被解除，保存的电脑绑定不覆盖手机实际授权状态；Root 助手未就绪时提示检查 Root，避免进入数据线引导。

## 0.3.42 弱网鼠标边界恢复

- 修复 QUIC 鼠标绝对位置消息丢弃原始移动量的问题。安卓虚拟外接鼠标使用累计原始位移，电脑计算坐标达到边界后仍能继续移动手机实际光标。
- 丢包恢复保留方向和小数位移，分段注入，点击前补齐最后的移动；重复包与乱序包不重复移动。
- 连续丢包造成过大的历史位移时，丢弃该段旧移动并更新基准，后续移动可以恢复，避免持续卡死。
- 建议电脑与安卓同时更新；模拟器与原生 QUIC 测试通过，实体手机弱网尚待验证。

## 0.3.41 跨屏反馈与剪贴板快捷同步

- 丢包补偿、点击前位置校正和其他远端注入移动不作为本机跨屏手势；停在边缘时保持未触发，离开后再重新接近才可触发。Windows 过滤带本应用标记的原始输入，避免输入回环。
- 主设备向鼠标当前所在设备发送实际倒计时，仅在移出的一侧显示 0→50，切换成功后 50→100→0；取消、断线和旧会话消息不能播放延迟闪光。安卓沿用本机光效开关，开启时需要显示在其他应用上层权限。
- 关闭任一剪贴板自动同步方向后才显示首页快捷按钮设置，保留单端偏好。电脑使用两个圆形矢量图标，手机使用中间分隔的圆角按钮，均在添加设备左侧并与其配色一致。
- 修复授权引导取消时重复结束控制，避免紧接着再次控制或发送文件被误判为正在切换。

## 0.3.40 QUIC＋Datagram

- 三端共用原生 quiche 核心。鼠标移动和画面走 Datagram，点击、键盘、权限、剪贴板与文件走可靠流。
- 鼠标累计位移补偿丢包，序号过滤乱序和重复，点击前校正最后位置，保留操作顺序边界。
- 保留授权检查及 USB / WebRTC / TCP 回退；Windows 与安卓模拟器互通已验证，macOS 尚未编译验证。
- 协议、构建入口与限制见 [QUIC 说明](docs/QUIC.md)。

## 0.3.39 串流稳定性与帧率统计

- WebRTC 保留最多 8 帧 / 4 MiB 的短参考链，积压超过 150ms 时清空并请求关键帧；心跳不会覆盖待解码画面。
- 安卓保活独立于视频接收和解码，旧会话失败不会关闭新会话。发送队列同样保留短参考链，并将 WebRTC 发送积压纳入码率反馈。
- 关闭 FFmpeg 解码输出补帧。桌面 FPS 统计最近一秒实际画面更新，Windows 按渲染回调、macOS 按视图绘制计数；安卓继续按 TextureView 更新计数，并在无新帧时更新为零。
- 已通过 3 分钟 720×1600 本机串流测试，含周期性 90ms 消费停顿；不代表小米实机、弱网或更长时间运行已经验证。

## 0.3.38 局域网传输优化

- 文件建立独立 AES-GCM 二进制连接，192KB 分块校验，不再把文件 Base64 数据放入控制消息。桌面最多同时下载两个文件，发送端最多四个会话；传输中断可在本次任务内从最后已校验、已写入的位置最多重试两次。旧版设备使用原传输协议。
- 文件按连接数量共享速率预算，正常传输总预算 32MiB/s，键鼠控制期间降低预算；发送画面时进一步依据视频码率限制文件占用，为实时画面和输入保留空间。
- 桌面输入调度合并相邻鼠标移动，保留相对移动距离；点击、按键及控制权变化作为顺序边界，不能跨越或重复发送。
- 两端支持时，局域网画面默认使用原生 WebRTC 的 DTLS / SCTP DataChannel 承载已有 H.264 / JPEG 数据。普通画面分片不排序、不重传，关键帧走可靠通道；分片、队列或帧序列缺失时等待关键帧并请求恢复。保留既有原生编码器、解码器与授权流程，并非浏览器界面或 Moonlight 协议。
- 不使用公网 STUN / TURN；SDP 协商通过已配对的加密控制通道。WebRTC 失败后冷却 30 秒并使用新的 TCP 串流会话。已选择的数据线辅助路径继续优先使用二进制 TCP / ADB。
- Node WebRTC 固定为 werift 0.24.4，Android 固定为 io.github.webrtc-sdk:android:150.7871.01。源码运行 / 打包前执行 `npm ci --ignore-scripts`；软件包携带桌面依赖，无需用户安装。

## 0.3.37 组剪贴板

- 组内默认自动上传复制内容、自动获取到本机；两项设置各端独立保存，关闭后可用旁边的上传 / 下载按钮手动同步并显示 Toast。单独禁用某个设备的剪贴板权限仍生效，剪贴板同步不授予键鼠控制权限。
- 设置增加「共享剪贴板」分类，可打开首页快捷上传 / 下载图标，位于添加设备按钮左侧。桌面侧边栏和手机 Dock 增加「剪贴板」页面，按新到旧显示最近 10 分钟的最多 30 条文字，显示来源、上传时间并可复制完整内容；文件不进入文字历史。
- 重连及在线期间按记录 ID 增量补齐缺失文字，保留原来源，避免循环回传和重复上传；较慢的文件接收不会覆盖刚复制的新内容。历史仅保存在运行时内存，超时、超量清理，重新启动后可从在线成员补齐。
- 安卓前台可直接监听；后台读写通过已授权的 ADB / Root 助手完成，未就绪时设置显示前台同步限制。助手升级为 v10，下次通过已有授权恢复时更新。不同厂商系统的后台能力仍需实机验证。

## 桌面 0.3.36 设置分区与主设备选择

设置整合为「通用」「无界鼠标」「其他」。组内 Windows/Mac 可选择为键鼠主设备，选择在电脑端同步，离线成员重连后应用；光效、快捷键与停留时间仍按本机保存。新配置默认停留 100ms，已有数值保留，滑到 0 时提示连接仍需少量等待。

Windows 支持普通登录自启动与管理员登录启动。管理员方式首次启用需 UAC 确认，使用当前用户交互式登录任务、零延迟触发；不会在无人登录时运行桌面程序，也不保证所有电脑的实际启动速度。关闭管理员方式恢复普通登录启动，关闭自启动移除任务及普通启动项。

## 桌面 0.3.35 离开边缘取消切换

连接尚未完成时继续检测原切换边缘；鼠标离开或松开所需快捷键立即取消等待光效和请求。迟到的成功响应不会重新触发切换，已取得的控制会释放；移回边缘也不会复活旧请求。

## 桌面 0.3.34 光效连续过渡

计时完成后保持 50% 亮度等待连接，成功后沿用同一光效窗口开始 50→100→50% 闪光，不再先熄灭；连接失败或取消时清除等待光效。

## 桌面 0.3.33 边缘光效与返回保护

成功切换后至少等待 1 秒才允许从对方边缘返回。仅实际切换侧显示光效：等待亮度 0→50%，移走 50→100→50%，返回 50→100→0%。开启「鼠标移走后不显示光效」后，移走为 50→100→0%，返回为 0→50→0%。此选项仅保存在本机。

## 桌面 0.3.32 切换方式

设置中的「切换设备」支持边缘停留与按住快捷键到达边缘两种方式。停留时间通过一条 0–3000 毫秒滑条设置，滑到 0 即立即切换；计时期间边缘光效逐渐增强，切换时扩展闪动。快捷键模式可选 Ctrl+Alt、Ctrl+Shift、Alt+Shift 或 Win+Shift（macOS 对应 Control、Option、Command）。设置仅保存在当前设备，不同步到组内其他设备。

## 0.3.31 键鼠切换边缘光效

电脑默认启用键鼠切换边缘光效，可在设置关闭。跨屏键鼠切换成功后，切换方向的边缘播放短暂紫蓝色光效，不抢焦点或拦截输入。手机默认关闭，在设置开启；缺少「显示在其他应用上层」权限时提供用途说明和设置入口，已有权限直接启用。手机光效显示在鼠标进入的对应边缘；普通桌面控制不触发。悬浮权限仅用于此可选光效，不是输入或串流的前置条件。

## Windows 0.3.30 系统弹窗中断恢复

键鼠输入端进入 UAC 等安全桌面或系统解除鼠标捕获时，自动终止本次控制并释放本机鼠标。安全桌面退出后保持本机操作，需主动重新连接或离开边缘后再次触发切换；已有设备授权不变。

## Android 0.3.29 提前设置设备授权

手机「设置 → 组设备授权管理」展示组内设备，包括离线以及从未直接连接过的成员。用户可在对方发起控制前分别设置键鼠、屏幕和剪贴板文件权限；保存后按设备生效。查看列表不会自动授权，未选择的功能继续禁止，系统 ADB / Root 就绪设置独立管理。

## 0.3.28 外扩侧栏与会话中止

侧栏通过向右扩展窗口平滑展示，不遮挡画面；画面、三键导航、关闭按钮和切换按钮保持原位。手机中止控制只结束本次会话，保留已有授权和单项权限限制；阻止旧会话自动恢复，手动重新连接无需重复授权。撤销授权仍在权限管理中单独进行。

## 桌面 0.3.27 平滑浮动侧栏

功能侧栏以 220ms 动画从右侧滑入／滑出，不再改变窗口或画面布局。画面、三键导航、关闭按钮和右下角切换按钮始终保持原位。首次默认隐藏，后续记住每台设备的状态。

## 桌面 0.3.26 底部侧栏开关

隐藏与展开统一使用右下角按钮，三键导航相对手机画面居中。侧栏切换固定窗口右上角，首次打开默认隐藏，之后保留各设备的侧栏状态与窗口位置。

## 桌面 0.3.25 紧凑控制侧栏

- 功能侧栏缩窄至 64，保留四行连接信息及文本边界限制。
- 无已保存布局时，控制窗口按所在屏幕最短边的 80% 等比例适配；已有设备窗口记忆优先。
- 标题栏折叠按钮采用同窗口控制键一致的无边框矢量样式：向左隐藏，向右展开；底部展开入口方向一致。

## 桌面 0.3.24 控制窗口

- 桌面控制使用黑色边框与较小的默认尺寸，按设备记住窗口大小、位置和侧栏折叠状态。
- 右下角分四行显示控制状态、编码格式、帧率及码率（Mbps）；右上角可折叠功能键和连接信息。
- 手机三键导航常驻画面下方；侧栏折叠时，导航右侧保留展开按钮。

## 0.3.23 融合控制与布局

- 当前 USB 辅助通道生效并处于控制中时，主页显示“融合控制中”；普通控制保留原提示。
- 设备布局标出“鼠标在此”，控制连线呈现传输动效，USB + 局域网显示相邻双线；方向切换带平滑过渡，四向布局面板取代文字方向列表，隐藏图中停留时间标签。
- 手机撤销本应用 ADB 授权时，电脑显示专用 SVG 引导并请求手机弹出确认；确认前不会自动恢复权限。
- 安卓设备菜单移除详情权限及重置授权快捷项，统一从本组设备权限管理；手机设置移除屏幕共享结束时间选择入口。

## 0.3.22 连接前检查与状态提示

- 桌面功能先检查就绪与授权，准备完成后才打开桌面控制窗口；未授权功能置灰但保留授权申请入口。
- ADB 引导区分旧版手机、不匹配设备和未连接；手机端需更新至 0.3.21 或以上版本。
- 状态统一采用绿色在线、琥珀色未就绪、玫瑰色未授权、紫色有限授权和灰色离线。

## 0.3.21 权限与连接体验

- 控制前先检查设备就绪状态，再请求同意；授权项目默认全选并收起在高级选项中。
- 本组安卓自动匹配 USB 调试设备，授权页区分 ADB / Root 就绪状态，另提供帮助其他组手机授权入口。
- 桌面默认窗口缩小并记住调整后的尺寸。
- 安卓被控提示使用柔和灰紫色，从 Dock 上方凸出；左侧状态、右侧“中止任务”。

## 0.3.20 安卓连接引导

- 桌面控制与边缘键鼠切换先检查安卓输入助手，未配置 ADB 时在电脑显示原生引导弹窗、简约 SVG 动画与操作说明。
- 明确选择调试设备后授权；手机首次同意后电脑自动继续，准备就绪再开始控制。取消引导会停止这次请求，Root 和短暂恢复状态不误弹 ADB 引导。
- 首次授权后，每次手机重启，打开两端 LanLink，用数据线连接已信任的电脑一次即可自动恢复；恢复成功可拔线。首次仍需允许 USB 调试，已撤销的权限不会自动恢复。

## 0.3.19 数据线辅助与桌面控制

- 界面的「远程控制」统一更名为「桌面控制」。
- 电脑 ↔ 安卓支持已信任 USB 调试连接上的双向加密键鼠和画面通道；保留局域网连接并比较往返耗时，不重复注入输入。
- 电脑 ↔ 电脑支持系统已提供 IP 接口的第二条连接，包括有线网卡和雷电网络等；普通 USB 线且无通信驱动 / 网卡接口时不能直接互传。
- 通道失效时释放按住的键鼠状态，后续控制回退到局域网；画面重新协商。详见 [双通道说明与边界](docs/DUAL-LINK.md)。

## Android 0.3.18 ADB 串流

- 非 Root 在 ADB 助手在线时直接捕获并编码 H.264，不需系统录屏确认；首次设备控制同意和逐设备屏幕许可保持有效。助手不可用时保留系统屏幕共享入口。
- 删除悬浮窗声明、申请、设置和备用指针，跨屏键鼠使用 Android 原生虚拟外接设备。
- 助手 v9 使用当前 APK 路径启动独立采集进程，避免覆盖安装后的旧路径故障；本机串流通道双向认证，沿用动态码率和结束共享延时。

## 0.3.17 虚拟键鼠兼容修复

- 手机兼容旧电脑端只发送鼠标位置的报文，不再将缺失的位移量当作零；新版仍保留原始位移与小数累积。
- 输入助手升级至 v7，认证后退出旧助手，避免更新 APK 后仍复用不支持虚拟键鼠的 ADB 进程。
- Windows 安装目录与安卓调试包同步更新。小米 15 ADB 已验证实际内核鼠标位移；Root 模拟器已验证旧、新报文的系统光标位移。

## 0.3.16 跨屏光标与手机输入

- Windows 跨屏控制使用原始鼠标增量，进入、操作和返回时本机光标均保持原位置；断线超时和紧急返回释放捕获。返回后须先移离屏幕边缘，避免立即再次切换。
- 手机保留自身拼音输入法选词。输入事件按接收顺序执行，按下 / 松开沿用同一按键起始时间；Windows 远程画面转发物理按键，失去焦点时释放按键。
- 跨屏键鼠优先使用 Android 系统识别的虚拟外接鼠标和键盘，系统光标在点击、状态栏和控制中心保持可见；不再申请悬浮窗权限；系统虚拟键鼠不可用时提示恢复助手。远程控制窗口不显示该光标。
- Android 输入助手升级至 v6。请同时更新 Windows 和 Android；普通 ADB 模式可通过已信任的调试连接更新助手，Root 模式由应用恢复新版助手。
- 已验证 Windows 实际原始鼠标输入、模拟器连续数字键、状态栏拖动和控制中心按钮点击。小米 15 上的真实拼音选词及厂商控制中心仍需新版实机复验。

## 0.3.15 Root 串流恢复与手机画面比例

- Root 编码器 / 显示镜像临时异常时尝试重建，10 秒持续失败后才交给控制端重连；打开应用、旋转及显示层变化期间继续使用 H.264。
- Root 会话明确声明仅支持 H.264。电脑和手机播放器在断流 / 解码异常后重试该通道，不再永久回退到 Root 不支持的截图模式。Root 输入助手恢复期间也不再误报缺少系统录屏许可。
- 视频尺寸改变后重建桌面解码器，丢弃旧解码器的延迟回调；输出图像尺寸与传输尺寸保持一致。
- Windows 手机窗口按视频像素比例显示，避免 JPEG DPI 信息导致画面压矮、上下留空；首帧使用实际尺寸校准，拖动窗口仍保持比例。macOS 同步按像素尺寸处理图片并测量实际工具栏占用。
- 已通过模拟器真实 Root 串流跨应用 / 旋转、加密视频尺寸切换、Windows 黑边复现回归。小米 15 的本次断开仍需新版真机复验；目前读取到的真机版本为 0.3.13。

## 0.3.14 首次连接与跨屏操作

- Root / 非 Root 切换期间禁用重复操作，服务层也拒绝并发切换；重复点击已选中的模式不再弹出撤销授权。解除 Root 仍需进入独立授权项确认。
- 手机扫码或从图片识别后自动配对；双方检测到已认证连接后从配对页面回到设备首页。已成组设备加入其他组时，仍保留解散整个原组的确认。
- 手机首次连接新设备时显示设备权限确认，允许逐项选择并记住；建立连接本身不会自动取得控制。已保存的允许 / 拒绝决定不会反复询问。
- 电脑控制手机的三键导航放大，与底部状态提示共用一行；平时显示状态，鼠标移入后显示导航键，保持手机画面比例。
- 拖动设备或设置跨屏方位时启用本机键鼠主设备。当时通过居中解决边缘外移被裁剪的问题；0.3.16 已改为原始鼠标增量，不再移动本机光标。
- 模拟器扫码连接、首次确认、Root 切换防重入、跨屏实际点击，以及 Windows 原生界面与鼠标捕获检查通过；详见验证记录。

## 0.3.13 手机设置与 Root 实时串流

- Root 投屏改为屏幕 Surface → MediaCodec H.264，复用独立加密视频通道、自适应码率、关键帧恢复与结束共享延时；支持横竖屏变化，静止画面重连也可获得新关键帧。Root 模式不再使用周期截图 / JPEG 回退，控制端需支持 H.264。
- 手机首页取消设备列表末尾加号，保留右上角添加设备入口。设置按「设备名称 → 权限使用模式 → 组设备授权管理 → 结束屏幕共享 → 使用说明」排列。
- Root / 非 Root 使用分段按钮切换；非 Root 模式显示 ADB 实际授权状态。点击先解释用途与操作方式，已授权项可解除或跳转系统设置撤销。
- 组设备分别管理键鼠、屏幕、剪贴板 / 文件权限，保存离线设备选择，撤销立即生效。手机解除 ADB 后阻止电脑按旧绑定自动恢复；再次授权需手机明确重新允许。
- Android 15 模拟器已验证真实 Root H.264 编解码、旋转和静止画面关键帧恢复；Magisk / KernelSU 与小米 15 的完整 Root 流程仍需真机验证。

## 0.3.12 授权与控制恢复

- 手机指针仅用于跨屏键鼠共享；远程窗口悬停只更新触摸位置，滚轮转换为触摸滚动，右键 / 中键对应返回 / 主页。
- 输入助手异步提交事件，避免目标应用卡顿阻塞输入通道。临时派发失败、助手重连和真正的权限拒绝分别处理；后台查询不注入探测按键、不弹权限框，不重启正在恢复的助手。
- 左栏统一为「安卓授权」：显示本组安卓设备、实际助手状态与保存的授权，已授权不再显示授权按钮。「其他设备授权」进入调试设备选择页，新手机须先加入组。
- 添加设备内容嵌入「我的信息」，包括二维码骨架、按需查看、八位数字码与刷新进度、加入其他组和手动连接。
- 手机开启 Root 模式后，核验 UID 0 再显示「已 Root 授权」，隐藏普通权限设置，自动使用 Root 输入和独立屏幕采集；关闭后恢复原设置。首次对端同意仍保留。当时采用 JPEG 兼容采集，0.3.13 已改为 H.264 实时串流。

## 0.3.11 导航、触控板与视野跟随

- 电脑左栏新增「本组设备权限」和「安卓 ADB 授权」；「我的信息」独立显示本机与组身份。协作权限开关从设置移至本组设备权限中的本机卡片；ADB 页面先选择本组手机。
- Windows 触控板使用系统相对输入，保留小数增量，不再反复设置绝对光标位置。被控电脑向当前获准控制者回传真实位置。
- 手机远程窗口增加「缩放画面跟随鼠标」，默认开启并保存选择。靠近当前视野边缘时平移画面；关闭后保持手动位置，正在拖动 / 双指缩放时暂停跟随。
- Windows 远程窗口因切到 ADB 页面等失去焦点后，回来可恢复控制；主动暂停仍保持暂停。输入错误不会再被新视频帧状态掩盖。
- Android 主键点击 / 拖动使用 ADB 触摸事件，右 / 中键补齐鼠标按钮事件；这不使用无障碍服务。输入异常保留真实原因，手机弹窗提供开发者选项入口。小米的额外调试安全权限需用户在系统中开启，软件不会绕过系统限制。
- 升级后仅重启匹配设备私有绑定的旧助手。旧版常驻助手不再使新输入实现失效。

### 0.3.11 连接准备与恢复

- 远程控制先申请本机同意并检查输入、屏幕共享权限；跨屏键鼠使用原生虚拟鼠标，不申请悬浮窗权限。准备就绪后才取得控制并启动串流。
- 网络中断后保留远程窗口，重新使用在线连接协商画面与控制；不重放断开期间的输入。主动结束、拒绝或控制冲突会停止自动重试。
- 电脑控制手机按手机屏幕比例缩放，底部返回、主页、最近任务键在鼠标悬停时显示。
- 手机设置支持结束控制后立即、1/5/10/30/60 分钟或永不自动结束共享；默认 1 分钟。倒计时期间重新连接会取消计时。
- 跨屏键鼠优先显示系统鼠标位置，结束控制时注销虚拟设备；备用指针需允许「显示在其他应用上层」。
- 设备每秒广播发现，启动时加发并回应同组设备，减少首次发现等待。

Android 系统终止屏幕共享、手机重启或应用退出后，仍需重新确认系统共享授权；「永不」只表示应用不主动关闭。网络断开时输入会立即释放，共享授权按延时设置保留。需要同时升级控制端与被控端以使用完整的准备流程。新版 ADB 助手会随已保存的授权连接恢复；不启用无障碍或额外输入法。

## 0.3.9 持久助手、权限详情与触控板

- 移除安卓无障碍触控备用方案与 LanLink 输入法。手机受控使用 ADB / Root 助手；手机控制电脑仍支持系统键盘输入。
- ADB 助手保存私有绑定并自动重连。电脑记住手动选定的调试设备；手机重启后，已信任的 USB / 无线调试可用时自动恢复，无需重复点击授权。无 Root 且没有调试连接时，不能保证重启后立即可控。
- 桌面「设备详情」汇总本组所有设备的应用开关、系统能力、对本电脑的允许情况；离线与旧版本显示未知，不冒充已授权。
- 修复原生启动入口固定打开旧版的问题；触控板保留微小移动，连接失败时展示原因与重试入口。

## 0.3.8 组与配对

- 统一使用「组」。添加设备默认邀请其他设备加入本组；已有成员时，加入入口显示「解散当前组并加入其他组」。
- 解散会让原组所有成员退出，清除原组连接、授权和布局。先验证新组邀请，错误或过期配对码不会解散原组；界面有明确的二次确认。
- 安卓添加设备页：上方加入其他组，提供相机扫码、手动输入、从图片选择；下方邀请其他设备加入本组，显示动态八位数字、刷新进度和按需显示的二维码。
- 解散通知带设备签名并持久保存。离线成员上线后，需在局域网内遇到至少一台持有通知的原成员，才能同步退出；请所有设备升级到 0.3.8。加入新组和正常重启不会丢失已保存通知。

详细规则见 [组与成员管理](docs/GROUPS.md)。

## 0.3.7 手机控制与 ADB 授权

- 手机使用 Root／ADB 输入助手。0.3.9 已移除无障碍备用触控和 LanLink 输入法；文字通过剪贴板与系统粘贴输入，需要允许剪贴板。
- 电脑点击安卓设备 →「ADB 键鼠授权」，选择调试设备并启用。自动查找已安装的 Android SDK Platform-Tools；手机需先允许 USB 调试、与电脑配对并允许其键鼠操作。不会静默接受系统调试信任弹窗。
- 手机控制电脑时，上方画面可单指移动、双指缩放和移动；画面操作只改变本地视图，下方触控板负责远程鼠标。
- 电脑被控提示位于「我的信息」上方，可直接结束控制。电脑控制手机采用窄边框和右侧工具栏。
- 连接层禁止一边受控、一边反向控制，包括双方同时发起请求和屏幕查看会话；结束已有会话后才可切换方向。

使用步骤和限制见 [手机控制与 ADB 授权](docs/ANDROID-CONTROL.md)。

## 0.3.6 成员管理与手机触控板

- 点击设备可移出组，包括离线设备；移出后需重新配对。每台设备持有独立 RSA 密钥，连接密钥更新分别加密给剩余成员，其他离线成员保留身份。升级前未交换过设备公钥的旧客户端，需要先升级并上线一次。
- 被控端显示正在受控 / 共享屏幕，可主动结束。结束会话后不会被自动重试夺回控制；再次主动请求需要本机重新同意。安卓通知栏也提供结束入口。
- 手机控制电脑：上方画面，下方触控板，底部键盘、功能键、粘贴。支持相对移动、轻点单击、长按拖动、双指滚动和双指轻点右键；中文输入法在组合完成后发送文字。
- 首次同意会开启所选的应用内功能，控制端自动继续。Android 屏幕捕获和 macOS 系统隐私权限仍须本机用户确认，软件不能静默授予。
- H.264 根据往返时间、画面排队延迟和发送积压，在 0.5–8 Mbps 内调整；初始 4 Mbps，拥塞下降、稳定后缓慢回升。Android 直接调整编码器；桌面调整时会重启编码器并等待关键帧，可能短暂停顿。低延迟是优化目标，不能保证弱网下的固定延迟。

说明与边界见 [成员密钥](docs/GROUPS.md)、[串流说明](docs/STREAMING.md)。

## 0.3.5 低延迟视频串流

远程窗口优先建立独立加密视频连接，持续发送 H.264，取消旧版每帧后 180–250 毫秒等待。
键鼠、配对和授权仍使用原控制连接，视频数据不与文件传输共用该连接。
Windows 包已包含 FFmpeg：优先 NVIDIA / Intel / AMD 编码，再尝试系统或 OpenH264 编码；
Android 通过 MediaCodec Surface 编码和解码。目标为 30 fps，实际表现取决于硬件和网络。
Mac 已接入串流接口及可选 VideoToolbox 编码，须在 Mac 配置 FFmpeg 后编译验证。

窗口显示当前串流方式和帧率。不支持视频编码时自动降为 JPEG 连续串流，旧设备仍可使用
截图兼容模式；0.3.13 的 Root 投屏要求 H.264，不回退 JPEG。关闭窗口、断线、撤销屏幕授权或会话过期后停止串流；静止画面保持连接。
首次确认与系统录屏权限保持有效。双方升级到 0.3.5 后可使用新通道。

当前采用独立 TCP / AES-GCM 视频通道，尚非 Moonlight 的 UDP / FEC 协议，也未实现音频、
HDR 或全程零拷贝。验证通过的本机生成画面约 30 fps，并非真实局域网的端到端延迟保证。
实现、构建和验证步骤见 [串流说明](docs/STREAMING.md)。

## 0.3.4 控制确认与权限引导

打开远程窗口即请求控制，等待首次同意或缺失权限时自动重试；拒绝后停止请求，可手动重试。
桌面远程窗口按目标屏幕尺寸与比例打开，超出本机工作区时等比例缩小。手机画面下方有
返回、主页、最近任务三个导航键，需要手机 ADB / Root 输入助手。

首次控制须由被控设备「同意并记住」，可单独取消键鼠、屏幕、剪贴板 / 文件、关机权限。
安卓不提供关机授权项。决定按设备保存在当前组下，重连不重复询问；更换组会清除。
设备菜单中的「重置此设备的本机授权」可撤销，之后需要重新同意。
系统权限独立检查：手机提供开启入口及「已授权」状态；Mac 提供辅助功能、屏幕录制入口。
手机在后台时通过通知进入确认界面，通知未允许时需回到应用查看。

桌面新建组默认开启操作开关，升级时保留已有选择，仍受每台设备的首次确认限制。
设置新增可选登录自启动，默认关闭：Windows 使用当前用户启动项，Mac 使用系统登录项。
Windows 与安卓已编译验证；Mac 已更新源码，需要 Mac 编译、系统授权及登录自启动实测。

## 早期功能记录 · Early feature notes

### 动态配对码

添加设备默认显示二维码骨架，点击「查看二维码」后才生成并显示二维码。
八位数字配对码直接展示，包含前导零；进度条与倒计时表示距下次自动刷新剩余时间。
每 60 秒刷新，成功使用一次、关闭添加设备或停止显示后均会失效。
点击「加入其他组」展开输入框。已有成员时，该入口改为「解散当前组并加入其他组」，确认并验证邀请后解散整个原组。
二维码与数字码同步更新，不再包含长期组密钥。既有组与已配对设备自动重连不受影响。
新配对需要双方使用 0.3.3 或更新版本，并保持对方的添加设备界面打开。
Windows 原生界面、Android APK 已编译；Mac 界面源码同步，尚未编译或实机验证。

### 内嵌设置与毛玻璃

点击左侧「设备 / 设置」直接切换主窗口内容。设置页分为基本信息、协作权限和应用，
未保存的草稿在切换页面时保留，保存错误直接显示在当前页；运行记录也在页内展开。
设备画布保持原有状态，配对、确认和远程操作继续使用各自的窗口。
侧栏和顶部栏在支持系统 Acrylic 的 Windows 上使用透明底色；设备菜单对背后的应用画面
进行高斯模糊，文字和按钮不参与模糊。系统不支持时保留清晰的浅色界面。
Windows 原生成品已验证；Mac 已同步内嵌设置和原生模糊材质源码，尚未编译验证。
