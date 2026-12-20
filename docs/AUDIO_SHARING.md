# LanLink 音频共享

## 试用方法

1. 在同组设备上使用支持统一权限的客户端。设备必须在线且系统音频能力可用。
2. Windows 和 macOS 从左侧「音频共享」进入。Android 从「控制中心 → 音频共享」进入。
3. 在声音源设备的「本组设备权限」或「音频共享 → ···」管理扬声器转发。同组默认允许。接收端无需另开权限。升级前曾明确关闭播放的设备，可在接收端点对应设备的「··· → 解除旧版播放限制」。
4. 将 B 的输出拖到 A，B 的声音在 A 播放。接收端开始播放后，桌面源设备自动静音。停止转发、断线或权限撤销后释放静音，原先已静音的设备保持静音。若硬件不提供可调输出，源设备显示「本机静音失败」。手机使用长按拖动。点击气泡也能选择目标。拖回原设备可恢复本地。
5. A 控制 B 时，B 自动切换到被控配置，初始值跟随当前控制端。此次对 B 的调整只写入被控配置。退出后恢复日常，下次进入时沿用被控设置。菜单里的「跟随当前控制端」可清除固定偏好。普通跨屏键鼠不会切换配置。
6. 离线保留路由，重连重新校验当前配置及授权。为避免系统回采产生循环，如果播放设备本身还要把输出转往其他设备，上游共享会暂停。设置该播放设备的输出为本机即可重新接收。

## 开发者选项中的麦克风测试

- Windows 和 macOS 连点侧边栏「我的设备」10 次，在「工具 → 开发者选项」中选择「麦克风测试」。Android 在「关于」里连点应用图标 10 次，然后打开下方的「开发者选项 → 麦克风测试」。
- 两端分别点击「开启本次麦克风测试」。在 A 上为 B 单独允许「麦克风接管」，可选仅本次连接或始终允许。将 B 的输入拖到 A，B 的会议应用即可通过已安装的虚拟输入设备使用 A 的麦克风。
- 测试默认关闭。关闭测试、关闭开发者选项或结束应用进程都会停止本机测试，清除本次临时许可。持久授权、拒绝记录和已保存的路由不会改变。测试关闭时，远程桌面只跟随扬声器配置，不会探测虚拟输入设备或申请录音权限。

## 当前能力边界

| 平台 | 系统声音 | 麦克风 |
| --- | --- | --- |
| Windows | 优先使用 WASAPI 进程回采，旧系统回退到端点回采，部分声卡静音会同时影响回采 | 可提供本机麦克风。接收需要已安装的 LanLink WaveRT 驱动及启用的播放、录音端点 |
| macOS | ScreenCaptureKit 回采和 AVAudioEngine 播放，需系统授权。通过 Core Audio 临时静音默认输出 | 提供麦克风需系统授权。接收需要 LanLink Core Audio HAL 插件 |
| Android | 可接收播放。发送媒体声音需 Android 12+ 和已授权且运行新版代码的 ADB 助手 | 仅应用前台且有录音权限时可提供麦克风。尚不支持将远端麦克风注入任意 Android 应用 |

扬声器转发无需安装虚拟麦克风。气泡位置表示配置目标，实际连接状态以气泡文字为准。

Android 向 Windows 转发媒体时，手机按系统音量曲线补偿采集衰减，不会更改任一设备的音量或解除静音。Windows 播放器确认写入扬声器后才回报播放状态。若持续显示「未收到媒体声音」，请先播放普通音乐，检查手机媒体音量和应用是否允许采集。显示「已转移」但听不到时，请检查 Windows 默认输出设备和音量混合器。

Android 接收时，网络读取和扬声器写入分别运行。应用保留最新两包，丢弃在队列中等待超过 80 毫秒的包。AudioTrack 的缓冲目标为 40 毫秒，实际延迟还受系统、网络和耳机影响。

## LanLink Virtual Microphone

举例来说，要让 Mac 上的会议应用使用 Windows 上的麦克风，请在 Mac 上安装组件，在 Windows 上允许这台 Mac 接管麦克风。将 Mac 的输入拖到 Windows，并在 Mac 会议应用里选择 **LanLink Virtual Microphone**。不要把虚拟设备设为系统默认扬声器或麦克风。系统中有麦克风访问权限的其他应用也可能使用这个输入端点。

组件属于接收端系统能力。安装、修复或重连不会授予任何设备权限。端到端延迟包括采集、传输、排队和系统音频缓冲。应用停止发送后，系统中已经排队的少量音频可能继续播放。

### 用户态引擎与驱动分工

- 每台电脑的 LanLink 服务通过 Koffi 加载同一份 Rust 源码编译的用户态库。Windows 使用 `runtime/lanlink_audio.dll`，macOS 使用 `runtime/liblanlink_audio.dylib`。每路连接独立分配缓冲。设备授权和加密传输由原有服务负责，撤权或断开时销毁对应流。用户态引擎可随应用单独更新。
- `native/audio-engine` 处理 PCM16LE 的任意字节分片和声道转换。系统适配器默认协商 48 kHz 双声道，接口也支持 8–48 kHz 单、双声道输入及线性插值升采样。传输格式保持每包 960 帧、3840 字节。扬声器保留立体声，麦克风取左右平均并复制到两个声道。扬声器队列最多保留 10 包，起播预存 5 包或等待约 100 ms，断续处使用 3 ms 渐变。麦克风保留最近 3 包。扬声器和麦克风分别在 240 ms 和 100 ms 无新数据后清理积压。
- 仅采集麦克风时启用低电平噪声门和回声抑制。只有同一服务恰好有一路扬声器播放时才使用最近的播放参考，按相关性降低疑似回声的增益。不会把参考声音写入麦克风。多路同时播放时关闭参考，播放停止时清空参考。该算法不能保证消除混响或所有双讲回声。
- `native/virtual-mic` 只处理设备接口、系统格式读写和固定时钟缓冲。Windows WaveRT 内核和 Mac HAL 均不链接用户态引擎。端点传递已处理好的相同左右声道，时钟缓冲延迟 960 帧（20 ms），缺帧输出静音。驱动无需网络、凭据或用户配置。

### 开发构建与安装边界

- 两个 Rust 工程均无外部 crate。驱动构建用 rustc 生成目标文件，再由平台链接器链接。构建过程不安装驱动。
- macOS 运行 `sh scripts/build-mic-macos.sh`，生成当前架构的 `dist/virtual-mic/LanLinkMic.driver` 和 `LanLinkMic.pkg`，并加载插件进行进程内回传测试。带有该安装包的客户端可从「开发者选项 → 麦克风测试」开启测试后打开系统安装器。安装位置为 `/Library/Audio/Plug-Ins/HAL/LanLinkMic.driver`，安装后重启。卸载时只移除此插件并重启。开发包使用临时签名，未公证。Developer ID 打包要包含此组件时，另设 `LANLINK_MIC_INSTALLER_IDENTITY` 为 Developer ID Installer 证书。
- Windows 需要 x64 MSVC、Rust MSVC 工具链及对应的 Windows SDK/WDK。运行 `scripts\build-mic-windows.cmd`，默认使用 10.0.26100.0，支持设置 `WDK_ROOT` 和 `WDK_VERSION`。输出在 `dist/virtual-mic/windows-x64`，包括 SYS、INF 和 CAT。通过 InfVerif、Inf2Cat 仅说明安装包通过静态检查。开发包未签名，不应在日常系统加载。发布前需完成微软驱动签名及隔离测试机验证。设置 `LANLINK_MIC_DIST` 指向签名包后，打包脚本会用 SignTool 校验并复制到 `runtime/virtual-mic`。需在设备管理器通过「添加过时硬件 → 从磁盘安装」选择已签名的 INF 创建 `ROOT\LanLinkMic` 设备，单独将 INF 放入驱动存储区不会创建设备。卸载时在设备管理器移除对应 LanLink 设备。

## 验收要点

- 更新后检查旧版管理、播放和麦克风的允许与拒绝组合。重启、重连、切入远程桌面均不得覆盖拒绝。测试仅本次授权在断线后失效。
- 真实设备检查 ADB 媒体重定向、麦克风前后台切换、回声，以及会议应用选中 LanLink Virtual Microphone 后录到的测试音。关闭或移除虚拟设备后确认麦克风音频不会转入扬声器。Windows 需同时检查播放和录音端点，macOS 需核对设备 UID 和两侧音频流。
- 对比日常、被控、异常中断、第三方目标离线再上线。检查重复播放、撤销后的采集残留和虚拟设备热插拔。

### 可重复执行的命令

```sh
node scripts/check.js
npm run build:audio
cargo test --locked --offline --manifest-path native/audio-engine/Cargo.toml
cargo test --locked --offline --manifest-path native/virtual-mic/Cargo.toml
node --test tests/permission-policy.test.js tests/audio-engine.test.js tests/audio-sharing.test.js
node scripts/audio-engine-smoke.js
node --test --test-concurrency=1 tests/*.test.js
# 安装调试包和对应仪器测试包后，使用实际的临时模拟器编号
node scripts/audio-android-smoke.js emulator-5578
# 另测桌面系统播放器，会短暂播放测试音
node scripts/audio-android-smoke.js emulator-5578 --native-output
# 在 Mac 的项目根目录执行
xcrun swiftc -typecheck -swift-version 5 -target arm64-apple-macos14.0 desktop/macos/*.swift
xcrun swiftc -typecheck -swift-version 5 -target arm64-apple-macos14.0 native/macos/*.swift
LANLINK_MAC_UI_TESTS=1 node --test --test-concurrency=1 tests/mac-*.test.js
```

Windows WPF 和 Android Gradle 的构建参数见项目根目录 AGENTS.md。
