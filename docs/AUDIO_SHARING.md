# LanLink 音频共享

## 试用方法

1. 在同组设备上运行更新后的客户端。Windows 解压整个便携包后启动 LanLink.exe。Android 为调试签名，不能保证覆盖安装正式签名版本，建议用独立测试设备。请保留已有账号和配对数据。
2. Windows 和 macOS 从左侧「音频共享」进入。Android 从「控制中心 → 音频共享」进入。
3. 先在接收端点击发送设备的「···」，打开「允许在本机播放」。如果要在 A 上摆放 B 的气泡，在 B 上点击 A 的「···」，打开「允许管理本机音频」。该授权允许对方修改本机声音去向，仅授予可信设备。
4. 将 B 的输出拖到 A，B 的声音在 A 播放。将 B 的输入拖到 A，B 的会议应用可使用 A 的麦克风。此时还需在 A 上为 B 单独授予麦克风权限，可选仅本次连接或始终允许。关闭此权限会结束共享。输入端点要求见下表。
5. 拖动气泡之间的六点手柄可同时移动同一设备的两路。手机使用长按拖动。分开后可用原设备「···」一起移动。点击气泡也能选择目标。拖回原设备可恢复本地。
6. A 控制 B 时，B 自动切换到被控配置，初始值跟随当前控制端。此次对 B 的调整只写入被控配置。退出后恢复日常，下次进入时沿用被控设置。菜单里的「跟随当前控制端」可清除固定偏好。普通跨屏键鼠不会切换配置。
7. 离线保留路由，重连重新校验当前配置及授权。为避免系统回采产生循环，如果播放设备本身还要把输出转往其他设备，上游共享会暂停。设置该播放设备的输出为本机即可重新接收。

## 当前能力边界

| 平台 | 系统声音 | 麦克风 |
| --- | --- | --- |
| Windows | WASAPI 回采与同步播放，原设备仍可能外放 | 提供本机麦克风。接收时需已安装 VB-CABLE，应用选择 CABLE Output |
| macOS | ScreenCaptureKit 回采和 AVAudioEngine 播放，需系统授权 | 提供麦克风需系统授权。接收需 BlackHole 2ch，应用选择该输入。尚未完成原生编译和实机验证 |
| Android | 可接收播放。发送媒体声音需 Android 12+ 和已授权且运行新版代码的 ADB 助手 | 仅应用前台且有录音权限时可提供麦克风。尚不支持将远端麦克风注入任意 Android 应用 |

未安装虚拟输入时，成对拖往其他设备会被拒绝，可单独移动输出。等待授权、未就绪或离线时，气泡位置会反映配置目标，请结合状态文字判断。当前版本不安装驱动，不更改操作系统默认设备，不保证桌面端独占转移或断线时静音。全局麦克风授权不等同于音频路由成功，实际采集还依赖系统权限和目标端点。音频通过现有加密媒体通道传输，未增加落盘录音。

## 尚需真机验证

- 在已登录的 Mac 上用 Xcode 对 desktop/macos 和 native/macos 分别执行类型检查，并运行原生 UI 测试。检查麦克风、屏幕录制授权、BlackHole 路由和撤权停止。
- 实机检查 Android ADB 媒体重定向、麦克风前台切换以及回声。验证 VB-CABLE 和 BlackHole 在会议软件中的实际输入、长时间播放与热插拔。未做三台实体设备联调。
- 对比三端常规模式、被控模式、远控异常中断、第三方目标掉线再上线。验证无重复播放、无麦克风残留。桌面原端消音与 Android 通用虚拟录音端点仍属功能缺口。

## 可重复执行的命令

```sh
node scripts/check.js
node --test tests/audio-sharing.test.js
node --test --test-concurrency=1 tests/*.test.js
# 安装调试包和对应仪器测试包后，使用实际的临时模拟器编号
node scripts/audio-android-smoke.js emulator-5578
# 在 Mac 的项目根目录执行
xcrun swiftc -typecheck -swift-version 5 -target arm64-apple-macos14.0 desktop/macos/*.swift
xcrun swiftc -typecheck -swift-version 5 -target arm64-apple-macos14.0 native/macos/*.swift
LANLINK_MAC_UI_TESTS=1 node --test --test-concurrency=1 tests/mac-*.test.js
```
