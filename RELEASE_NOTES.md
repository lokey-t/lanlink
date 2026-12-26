# LanLink v0.94.1 测试版 / Beta

在「设置 → 更新通道」选择「测试版」，再手动检查更新。正式版通道仍提供 [v0.94.0](https://github.com/lokey-t/lanlink/releases/tag/v0.94.0)。切回正式版不会自动降级。

## 从 v0.94.0 升级

- **用手机控制 Windows。** 支持的电脑可通过 DXGI 采集桌面并用 NVENC 编码。Android 在本地先显示鼠标移动，随后用远端坐标校正。硬件路径不可用时仍可使用 FFmpeg。
- **网络波动后的画面恢复。** Android 向桌面发送 QUIC H.264 画面时，可用校验数据补回单个丢失的分片。Android 查看 Windows 或 Mac 查看远程桌面时，遇到持续卡帧可单独重开视频通道。
- **配对和后台运行。** 合并设备组时会在保存前再次核对成员，减少配对中断后两边记录不一致的情况。Android 检查增强保活无需重启手机，安装更新前还会检查桌面入口和图标。

Windows x64、macOS arm64 和 Android 各有从 v0.94.0 升级的独立增量包。跨版本升级或增量校验失败时，客户端会下载对应的全量包。

- **Windows 10/11 x64** 可解压便携 ZIP 或使用安装程序。两个版本的可执行文件均未签名。
- **macOS 14+（Apple Silicon）** 沿用固定自签名，未经 Apple 公证。如果旧客户端无法验证签名，请用 DMG 手动覆盖「应用程序」中的 LanLink，保留用户数据，并检查辅助功能、输入监控和屏幕录制权限。
- **Android 10+** 沿用 v0.94.0 的正式签名，版本码从 97 升至 98。请在系统安装器中确认更新。

## 下载 / Downloads

| 设备 / Platform | GitHub | Gitee |
| --- | --- | --- |
| Windows 10/11 x64 · 便携版 / Portable | [LanLink-0.94.1-windows-x64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.1/LanLink-0.94.1-windows-x64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.1) |
| Windows 10/11 x64 · 安装版 / Setup | [LanLink-0.94.1-windows-x64-setup.exe](https://github.com/lokey-t/lanlink/releases/download/v0.94.1/LanLink-0.94.1-windows-x64-setup.exe) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.1) |
| macOS 14+ · Apple Silicon DMG | [LanLink-0.94.1-macos-arm64.dmg](https://github.com/lokey-t/lanlink/releases/download/v0.94.1/LanLink-0.94.1-macos-arm64.dmg) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.1) |
| macOS 14+ · Apple Silicon ZIP | [LanLink-0.94.1-macos-arm64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.1/LanLink-0.94.1-macos-arm64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.1) |
| Android 10+ · 正式签名 / Signed APK | [LanLink-0.94.1-android.apk](https://github.com/lokey-t/lanlink/releases/download/v0.94.1/LanLink-0.94.1-android.apk) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.1) |

## Changes since v0.94.0

Select **Beta** under **Settings → Update channel**, then check for updates. The stable channel still offers [v0.94.0](https://github.com/lokey-t/lanlink/releases/tag/v0.94.0). Switching back to Stable does not downgrade the app.

- **Control Windows from Android.** Compatible PCs can capture the desktop with DXGI and encode it with NVENC. Android draws pointer movement locally, then corrects the position using the remote coordinates. FFmpeg remains available as a fallback.
- **Recover from stalled video.** Android can send parity data to recover one lost fragment when streaming H.264 over QUIC to a desktop. Android viewers of Windows and Mac viewers of remote desktops can reopen just the video channel after a persistent stall.
- **Pairing and background activity.** Group merges recheck membership before saving to reduce inconsistencies after an interrupted pairing. Android can check background readiness without a reboot and verifies the launcher entry and icon before installing an update.

Windows x64, macOS arm64 and Android each have a separate delta from v0.94.0. Other versions and failed patch checks trigger a full download for the platform.

- **Windows 10/11 x64** users can extract the portable ZIP or run Setup. The executables are unsigned.
- **macOS 14+ (Apple Silicon)** keeps the existing self-signed identity without Apple notarization. If the older updater cannot verify the signature, replace LanLink in Applications using the DMG, keep your user data and check Accessibility, Input Monitoring and Screen Recording permissions.
- **Android 10+** keeps the v0.94.0 production certificate and increases the version code from 97 to 98. Confirm the update in the system installer.
