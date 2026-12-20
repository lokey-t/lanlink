# LanLink v0.94.0

## 从 v0.93.0 升级

- **同时查看多台设备。** Windows 和 Mac 可以为每台设备各开一个远程窗口。点击另一个窗口，键鼠就跟过去，其他窗口继续显示画面。Android 仍一次控制一台。
- **把声音送到正在用的设备。** 在「音频共享」里把手机的输出拖到电脑，就能用电脑的耳机听手机音乐。日常使用和远程桌面分别记住播放位置，结束远控后自动恢复日常设置。
- **用电脑操作手机。** 修正跨屏进入 Android 时的指针跳动，减少移动积压和突然加速。使用电脑键盘时收起软键盘，手指点回手机输入框时恢复。升级后请重启手机端输入助手。
- **给没有安装 LanLink 的设备用上键鼠。** 在「添加设备 → 其他设备」中，通过支持蓝牙键鼠的 Windows 或 Mac 连接平板等设备。蓝牙设备只接收键鼠。游戏模式识别到游戏时会暂停边缘切换，减少误切屏。
- **查找文字和文件。** 剪贴板和暂存文件都用对话气泡区分收发方向。修复了断线后文件一直排队、收件方已收完但发送方仍显示传输中的问题。

- **画面与连接。** 调整视频发送节奏、关键帧恢复和降档时机，减少手机控制电脑时的帧率波动，以及 Mac 远控时因短暂超时而断开的情况。支持高码率的连接可从 12 Mbps 起步，桌面控制端最高 30 Mbps，Android 控制端最高 20 Mbps。实际帧率和码率取决于设备与网络。
- **声音与权限。** 修复 Android 向 Windows 转发媒体时音量过低的问题，减少手机接收声音时的播放积压。远程桌面会检查键鼠、屏幕和扬声器权限，独立触控板只需键鼠权限。撤销权限后会停止受影响的操作。
- **Android 后台运行。** 「设置 → 增强保活」可检查通知、电池限制和助手恢复状态。修复仅有 Root 或以 Root 启动的 Shizuku 时可能清空剪贴板的问题。这两种情况下请在前台同步，后台同步需要 ADB 或以 Shell 身份运行的 Shizuku。
- **布局与性能。** 离线成员收进「不在线设备」，拖动画布空白处可平移布局。桌面端用 Rust 处理音频缓冲、文件分块和高频鼠标移动，Windows 还用它接收解码后的画面。

### 升级前请看

**建议同组设备一起升级。** 旧客户端无法识别包含蓝牙设备的布局。Android 12 及以上版本向外转发媒体声音需要已授权且运行新版代码的 ADB 助手。接收声音无需反向授权。旧版明确拒绝的播放仍会被阻止，可在接收端「音频共享 → ··· → 解除旧版播放限制」中恢复。麦克风接管仅供开发者测试，需要两端开启测试并由麦克风所在设备单独授权。

- **Windows x64** 可直接解压便携版，或使用安装版创建快捷方式并注册卸载入口。
- **macOS 14+（Apple Silicon）** 请把 DMG 中的 LanLink 拖入「应用程序」。从 v0.93.0 的临时签名切换到固定自签名后，首次启动可能需要重新授予辅助功能、输入监控和屏幕录制权限。应用未经 Apple 公证，系统可能阻止打开。
- **Android 10+** 沿用 v0.93.0 的正式签名，版本码从 96 升至 97。请在系统安装器中确认更新。签名不同的测试包无法直接覆盖。

Windows x64、macOS arm64 和 Android 各有基于 v0.93.0 修复重发包的独立增量更新。跨版本升级或基础文件不匹配、补丁校验失败时，客户端会下载对应平台的全量包。

## Changes since v0.93.0

- **Keep several screens in view.** Windows and Mac open one remote window per device. Click a window to move the keyboard and mouse there while the others keep streaming. Android controls one device at a time.
- **Choose where sound plays.** In Audio Sharing, drag your phone’s output to your computer to listen through its headphones. Everyday use and remote desktop remember separate destinations. Ending a session restores your everyday choice.
- **Switch between typing and touch.** Android pointer movement now accounts for acceleration and discards stale motion when crossing screens. Typing from a computer hides the on-screen keyboard. Tapping a text field on the phone brings it back. Restart the phone’s input helper after upgrading.
- **Add devices without installing LanLink on them.** Use Add device → Other devices on a compatible Windows or Mac host to pair a Bluetooth keyboard and mouse target. These devices receive input only. Game mode pauses edge switching when it detects a game.
- **Find recent text and files.** Clipboard and staged file histories use chat bubbles to distinguish incoming and outgoing items. Transfers no longer stay queued after a disconnect or show as sending after delivery when an acknowledgment is lost.

- **Streaming and connections.** Frame pacing, keyframe recovery and quality adjustments reduce frame-rate swings when controlling a PC from Android. Mac sessions tolerate brief delays while frames are still arriving. Compatible streams can start at 12 Mbps and reach up to 30 Mbps on desktop viewers or 20 Mbps on Android viewers, subject to hardware and network conditions.
- **Sound and permissions.** Fixed low volume from Android to Windows and reduced playback backlog on Android. Remote desktop checks input, screen and speaker access. The standalone trackpad needs only input access. Revoking a permission stops the affected operation.
- **Android background activity.** Check notifications, battery limits and helper recovery under Settings → Enhanced background activity. Fixed a clipboard clearing issue with Root and root-backed Shizuku. These connections sync in the foreground. Background sync requires ADB or shell-backed Shizuku.
- **Layout and performance.** Offline members move to Offline devices. Drag empty canvas space to pan. Rust handles desktop audio buffers, file chunks and high-frequency pointer movement, as well as decoded video frames on Windows.

### Before upgrading

**Update the whole group together.** Older clients cannot read layouts containing Bluetooth devices. Sending media from Android requires Android 12 or later and an authorized, updated ADB helper. Receiving audio requires no reciprocal grant. Earlier playback refusals remain in effect until lifted from the receiving device’s Audio Sharing menu. Microphone takeover is a developer test that requires both devices to opt in and the source to grant separate permission.

- **Windows x64** users can extract the portable ZIP or use the installer for shortcuts and an uninstall entry.
- **macOS 14+ (Apple Silicon)** users can drag LanLink from the DMG into Applications. Moving from the ad-hoc signature in v0.93.0 to a persistent self-signed identity may require granting Accessibility, Input Monitoring and Screen Recording again. Apple has not notarized the app, so Gatekeeper may block it.
- **Android 10+** keeps the v0.93.0 production signing key and increases the version code from 96 to 97. Confirm the update in the system installer. Test builds signed with a different key cannot be upgraded in place.

Windows x64, macOS arm64 and Android each have a separate delta based on the corrected v0.93.0 release. Other versions, mismatched base files or a failed patch check trigger a full download for the platform.

## 下载 / Downloads

| 设备 / Platform | GitHub | Gitee |
| --- | --- | --- |
| Windows 10/11 x64 · 便携版 / Portable | [LanLink-0.94.0-windows-x64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-windows-x64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| Windows 10/11 x64 · 安装版 / Setup | [LanLink-0.94.0-windows-x64-setup.exe](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-windows-x64-setup.exe) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| macOS 14+ · Apple Silicon DMG | [LanLink-0.94.0-macos-arm64.dmg](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-macos-arm64.dmg) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| macOS 14+ · Apple Silicon ZIP | [LanLink-0.94.0-macos-arm64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-macos-arm64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| Android 10+ · 正式签名 / Signed APK | [LanLink-0.94.0-android.apk](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-android.apk) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
