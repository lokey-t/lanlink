# 低延迟串流（0.3.40）

0.3.40 新增原生 QUIC＋Datagram，双方可用时优先传输画面和鼠标移动。认证、分包、关键帧恢复及回退见 [QUIC 说明](QUIC.md)。下文保留 WebRTC / TCP 兼容路径说明。

## Windows 低延迟路径（v0.94.1 测试版）

### Android 控制 Windows

新版 Android 通过 QUIC 打开 Windows 单屏横屏画面时，可协商 DXGI 采集、NVENC 编码和本地光标。采集线程在下一帧到期前提前唤醒，最多用余下的时间等桌面更新，避免刚好错过新图。桌面静止时逐步减少重复编码，间隔目标从 32 ms 增到 110 ms。桌面更新、分辨率切换和关键帧请求可跳过静止限帧。硬件路径不可用时保留 FFmpeg 兼容路径。

只有控制模式请求分离光标。DXGI 能单独提供指针时，Android 根据输入立即绘制通用箭头，最后一次移动 65 ms 后，随下一张带有指针的画面校正坐标。箭头形状可能不同于 Windows 原生指针。本地预测只改变显示，点击和键盘操作仍走原有输入通道。参见 [QUIC 乱序与关键帧恢复](QUIC.md#windows-串流至-android)。

以下选项默认关闭，在相应 Windows 进程启动前设置。清除变量并重启即可恢复默认。

| 在哪台设备设置 | 环境变量 | 作用 |
| --- | --- | --- |
| Windows 被控端 | `LANLINK_VIDEO_HEVC=1` | Android 硬解能力符合要求时尝试 HEVC Main |
| Windows 被控端 | `LANLINK_VIDEO_HIGH_FPS=1` | Android 屏幕和硬解支持，目标为 60 FPS 且码率达到 12 Mbps 时，优先尝试 120 或 90 FPS |
| Windows 控制端 | `LANLINK_VIDEO_ENGINE=direct` | 对收到的 H.264 使用 Media Foundation 和 DXVA 硬解，借助 D3D9Ex 共享纹理送至 WPF |

高刷与 HEVC 可独立启用。高级编码启动失败时先回退常规 H.264。Windows 控制端的共享纹理路径要求解码和显示设备兼容，硬解失败时回退软件解码，显示表面不可用时走原有兼容显示路径。

### 如何验证

每个 QUIC 视频会话保留最近 120 个反馈窗口。采集、编码、原生排队分别统计 P50、P95 和 P99，Android 反馈收帧到提交解码、解码耗时的 P95。各阶段使用各自设备的计时器，不能将百分位数相加作为操作到上屏延迟。

在 Windows 构建原生组件并设置 `LANLINK_FFMPEG` 后，运行 `node scripts/video-benchmark.js --compare-direct`。同一组合成 H.264 画面以 60 FPS、约 30 Mbps 回放，两轮交换执行顺序，每轮预热 60 帧、统计 240 帧。下表是本机两轮 P95 的平均值，单位为毫秒。

| 合成输入 | 软件解码到共享内存就绪 | DXVA 到共享纹理就绪 |
| --- | ---: | ---: |
| 1920 × 1080 | 11.27 | 2.17 |
| 2560 × 1440 | 20.73 | 3.20 |

计时从提交压缩帧开始，不含远端采集、网络、输入、WPF 合成或屏幕刷新。可另运行 `node scripts/video-smoke.js --rust --quic --cadence` 检查回环收帧间隔。真机操作延迟需在同一网络和刷新率下单独测量。

## 多窗口与高码率低延迟档（v0.94.1 测试版）

Windows 与 macOS 可同时打开多台设备的远程桌面窗口，每台设备一个窗口、一路独立串流。被控端一次只接受一个输入来源，本机一次只控制一个目标，因此键鼠控制跟随当前窗口：窗口失去焦点时释放控制并保留画面，重新激活时自动接管。同时存在多个窗口时，后台窗口不会自动抢回控制。Android 控制端保持单会话。

控制端在 `videoOpen` 中声明 `maxBitrate`（以及可选的 `maxSide`）后进入高码率档；没有该字段的旧版控制端行为不变。

| 项目 | 旧档（未声明 `maxBitrate`） | 高码率档 |
| --- | --- | --- |
| 码率 | 4 Mbps 起步，0.5–8 Mbps | 12 Mbps 起步，上限取控制端声明值，最高 30 Mbps |
| 升档 | 连续 6 次良好反馈且间隔 6 秒，+15% | 通常连续 4 次且间隔 4 秒，×1.5。需要重启的桌面 H.264 编码器最近 8 次至少 6 次健康且本次健康，间隔至少 8 秒，下一档达到上限的 90% 时合并最后一步 |
| 帧率 | 30 fps 起步，稳定后升 60 | 控制端支持时直接 60 fps |
| 桌面编码 | 关键帧 1 秒 | High profile，关键帧 2 秒，NVENC p3 |
| 最长边 | 1920 | 1920；16 Mbps 以上且控制端使用原始像素窗口时 2560 |

桌面控制端按 CPU 线程数声明上限，8 线程以上 30 Mbps，4 线程以上 20 Mbps，否则 8 Mbps。Android 控制端在硬件解码达到 60 fps 时声明 20 Mbps。往返时延超过 120 ms 时上限回到 8 Mbps。WebRTC（werift）通道固定 8 Mbps 上限。发送端丢帧或阻塞一律按拥塞处理，降档规则不变（×0.65，至少间隔 2 秒）。Windows FFmpeg 调整码率仍需重启编码器。稳定时，手机的 12 → 18 → 20 Mbps 合并为 12 → 20 Mbps，减少一次画面停顿。

### Windows 单屏横向桌面的 QUIC 硬件编码

Windows 被控端在已授权的 QUIC H.264 会话中优先启动 `runtime/lanlink-capture.exe`。Rust 通过 [DXGI Desktop Duplication](https://learn.microsoft.com/en-us/windows/win32/direct3ddxgi/desktop-dup-api) 取最新画面，在 D3D11 纹理上完成缩放和指针合成，交给 NVENC。Node 保留授权检查、码率决策和 QUIC 连接管理。只有压缩后的图像经过本机管道。

- 使用 [NvEncReconfigureEncoder](https://docs.nvidia.com/video-technologies/video-codec-sdk/13.0/nvenc-video-encoder-api-prog-guide/) 在线修改码率、帧率和分辨率。尺寸改变时输出带 SPS/PPS 的 IDR。分辨率始终受屏幕尺寸和接收端上限约束。目标码率低于 0.6、1、2、16 Mbps 时，最长边分别限制在 640、960、1280、1920 像素。低于 1 Mbps 时采集为 20 fps。
- Android 对 Windows QUIC 的 H.264 画面检查 [MediaCodec 自适应播放能力](https://developer.android.com/reference/android/media/MediaCodec#adaptive-playback)。支持时在 1920×1080 范围内复用 Surface 解码器，直接提交带新配置的关键帧。超出范围或不支持时重建。若驱动拒绝自适应配置或新关键帧，在当前播放器中改用固定尺寸解码。反馈中的 `decoderStarts`、`adaptiveResizes` 和 `acceptedAvc` 分别记录解码器启动、自适应尺寸切换和 QUIC 入队的累计次数。
- 当新帧入队时前方仍有超过 9 KiB 待发送数据，或发送积压超过预算一半时，请求跳过下一次采集。超过预算时请求跳过三次。跳帧发生在生成预测帧之前，最多连续跳三次。关键帧优先，错过的采集时隙不补发。已经丢失参考帧时等待新 IDR。队列中的旧画面只允许被同一视频通道的 IDR 替换。
- Rust QUIC 库支持独立传入 16 字节帧头和压缩数据，并把分片缓冲区直接交给 quiche。旧库继续使用合并帧。桌面发送端的 `stats.history` 记录 `skipRequested` 和 `drops`，前者为请求跳过的次数，后者区分本地队列满、超时、原生队列满、原生分片超时和其他错误。
- 多显示器、竖屏、缺少驱动、编码错误或输出超时会走现有 FFmpeg 路径。单次视频会话内不会反复尝试失败的原生编码器。可用环境变量 `LANLINK_VIDEO_RUST=0` 对照旧路径。此开关只影响 Windows 的视频编码。

用 `scripts\build-core-windows.cmd test` 构建采集进程，并用 `scripts\build-quic-windows.cmd --offline` 构建 QUIC 库。编译使用 MSVC 和仓库内的 [nv-codec-headers n12.1.14.0](https://github.com/FFmpeg/nv-codec-headers/blob/n12.1.14.0/include/ffnvcodec/nvEncodeAPI.h)，运行时从系统目录加载 NVIDIA 驱动。下面的命令仅使用 GPU 合成图案。设置 `LANLINK_FFMPEG` 指向本机 FFmpeg，以便逐组解码验帧。

```powershell
$env:LANLINK_QUIC=(Resolve-Path native/quic/target/release/lanlink_quic.dll).Path
$env:LANLINK_NVENC_TEST='1'
node --test --test-name-pattern 'Rust NVENC' tests/video-process.test.js
$env:LANLINK_VIDEO_SECONDS='7200'
node scripts/video-smoke.js --rust --quic --cadence --soak
```

## macOS 低延迟串流（v0.94.1 测试版）

### Mac 作为被控端

- 新版桥接程序在同一条管道上传递采集和编码耗时、实际配置帧率、缓存帧标记及可选指针坐标。旧版程序仍能使用原来的 H.264 帧头、码率和关键帧命令。新命令只在读到新版首帧后发送。
- 同分辨率下，ScreenCaptureKit 的 `updateConfiguration` 串行更新采集间隔，VideoToolbox 同步调整预期帧率。位于同一个分辨率档时，跨过 8 Mbps 只更新关键帧间隔，保留已协商的编码配置。分辨率切换仍重建采集。若更新失败，按原有恢复路径重建。
- 静止后按 32、55、85、120、240、550 ms 的间隔逐步减少重复编码，最后约每 550 ms 刷新。新采集立即重置计时。收到关键帧请求时立即提交缓存画面。发送积压时可在编码前连续跳过最多 3 张新图，保留最新一张供静止刷新使用。
- 编码回调直接读取连续的 Core Media 数据，分散存储时才分配临时副本。压缩数据在同一份输出缓冲里打包。采集与缓存补帧共用单调递增的时间戳。
- 新版 Windows 和 Mac 控制端可通过 TCP 或 QUIC 接收独立光标，Android 控制端通过 QUIC 接收。控制端先按用户移动绘制，再在最近一次移动 65 ms 后用远端坐标校正。当前显示通用箭头。仅查看、旧端和兼容采集保留画面内光标。发送端检查控制租约及输入权限，控制结束时恢复内嵌指针。
- 可按 [QUIC 说明](QUIC.md#mac-视频扩展) 验证乱序、关键帧修复和独立心跳。桌面连接 Mac 默认保持 TCP 优先。两端升级后仍需对真实局域网的丢包及恢复时间做对照测试。

### Mac 作为控制端

默认沿用 FFmpeg 解码和 BGRA 映射。可选 Metal 路径复用每个窗口的私有映射，一次传递一个压缩访问单元。Swift 在串行解码队列中调用 VideoToolbox，取得 NV12 像素缓冲后交给使用 Metal 的 Core Image 上下文，绘制到窗口的 CAMetalLayer。无需跨进程公开 IOSurface，也无需让 Node 复制解码后的整张 BGRA 图。

压缩画面必须依次解码。队列沿用 8 帧、4 MiB 及 150 ms 的上限，收到新关键帧时可清空之前的参考链。丢失参考后等待关键帧，避免直接拿最新的预测帧解码。硬解或 Metal 初始化失败时，在同一窗口重开视频并回退 FFmpeg。共享映射不可用时继续走原有 JPEG 兼容显示。

每次取帧请求结束后，窗口立即取消该请求的 130 秒超时任务。编码、码率及提示文字只在内容变化时通知界面刷新。收到 `VIDEO_STALLED` 时只重开视频通道，控制权仍由设备状态、输入响应和权限检查决定。

### 启用与验证

以下选项默认关闭。设置对应进程的环境变量后重新启动，移除变量可恢复默认。通过 Finder 启动的 Mac 程序不会自动继承终端里设置的变量，可从终端直接启动应用包里的 `Contents/MacOS/LanLink` 可执行文件。

| 进程 | 选项 | 作用 |
| --- | --- | --- |
| Mac 被控端 | `LANLINK_VIDEO_STATS=1` | 在本机服务日志写入反馈窗口中的采集、编码、队列和接收统计。TCP 与 QUIC 均可用 |
| Mac 被控端 | `LANLINK_VIDEO_HEVC=1` | 对声明 HEVC 能力的新版接收端尝试硬编，失败回退常规 H.264 |
| Mac 被控端 | `LANLINK_VIDEO_HIGH_FPS=1` | 双端支持、码率至少 12 Mbps、处于 60 FPS 档时尝试 90 或 120 FPS。实际采集受显示器刷新率和桌面变化限制 |
| Mac 控制端 | `LANLINK_VIDEO_ENGINE=metal` | 尝试原生硬解和 GPU 显示，并按硬解和窗口所在屏幕能力声明 HEVC 与高刷 |
| Windows 或 Mac 控制端 | `LANLINK_MAC_QUIC=1` | 连接 Mac 时若已有 QUIC 连接且本机支持局部补发，优先尝试 QUIC 视频 |

执行 `node --test tests/video.test.js` 可模拟连续两次 95 ms 延迟反馈，在固定 1080p 下检查 60 → 30 → 60 FPS 是否保留采集会话。旧版命令模拟同一过程重建 2 次，新版命令测试为 0 次。该测试不连接物理显示器。

在支持 HEVC 的 Apple Silicon Mac 执行 `LANLINK_MAC_VIDEO_TESTS=1 node --test tests/mac-remote.test.js` 可验证合成视频和窗口坐标。测试不读取桌面。一次 1080p 离屏实测如下，每组 48 张不同亮度的合成图像，预热 8 张后对其余 40 张计算 P95。每组都包含强制关键帧及 12 → 8 → 12 Mbps 的编码配置变化。

| 编码 | 配置帧率 | 解码到 Metal 命令完成 P95 |
| --- | ---: | ---: |
| H.264 | 60 | 3.614 ms |
| HEVC | 90 | 5.622 ms |
| H.264 | 120 | 5.730 ms |
| HEVC | 120 | 5.523 ms |

帧率列是编码配置。合成图像按顺序提交，未按真实刷新周期播放。测量包含压缩样本整理、硬解和离屏 GPU 绘制，不包含网络、跨进程交付、输入、实际桌面采集、窗口合成或屏幕刷新。不同配置的数值不能直接推算端到端提速比例。

#### 持续测试

在支持 HEVC 的 Mac 上执行以下命令。总时长按秒分给四组，未设置时仍运行每组 48 帧的快速测试。

```sh
LANLINK_MAC_VIDEO_TESTS=1 LANLINK_MAC_SOAK_SECONDS=900 node --test tests/mac-remote.test.js
```

长测使用优化编译，按目标帧率定时提交 1920×1080 合成图，每组保留一个编码会话，每 5 秒请求一次关键帧并切换 12 → 8 → 12 Mbps。探针逐帧检查包头、缓存标记、GPU 状态和采样像素，验证输入帧数与输出帧数一致。前 8 帧不计入延迟及帧间隔统计。P95 从开始整理压缩样本计到离屏 Metal 命令完成，帧间隔按两次命令完成的时间差计算。

Apple Silicon、Swift 6.0.2 上的 900 秒实测结果如下。四组各运行约 225 秒，每组收到 136 个关键帧。共验证 87,750 帧，未观察到超过 100 ms 的帧间隔。

| 编码 | 目标帧率 | 校验帧数 | 解码到绘制完成 P95 | 最长帧间隔 |
| --- | ---: | ---: | ---: | ---: |
| H.264 | 60 | 13,500 | 5.474 ms | 35.753 ms |
| HEVC | 90 | 20,250 | 5.410 ms | 36.122 ms |
| H.264 | 120 | 27,000 | 5.565 ms | 24.164 ms |
| HEVC | 120 | 27,000 | 5.411 ms | 47.887 ms |

每 10 秒采样一次探针进程的常驻内存，启动后为 30.0～35.5 MiB。该数据只覆盖离屏探针。真实桌面采集、跨机网络、窗口显示和音频仍需端到端测试。

另在 Windows 上通过本机加密 TCP 循环回放 Mac 生成的 720p H.264 合成流。停发视频、保留心跳时，8 次常规恢复耗时 1.56～2.12 秒。进一步模拟编码器接受首次关键帧命令却没有输出关键帧，修复前触发 4 秒停帧超时。修复后连续约 10 分钟注入 11 次相同故障，均在原会话恢复，耗时 2.98～3.13 秒。恢复时间从停发开始计到首张新图写入共享缓冲区。

### 桌面控制 Mac 时的画面恢复

- 桌面控制端接收 Mac 的 H.264 时优先走独立加密 TCP，QUIC 尚未就绪也采用相同顺序。TCP 建连失败后仍可改用已协商的 QUIC 或 WebRTC，键鼠保持原通道。
- Mac 原生桥接程序在桌面完全静止后约每 550 毫秒重发一次图像。控制端每秒检查解码输出，超过 1.5 秒没有新图时请求关键帧，达到 4 秒仍无画面时，Windows 和 Mac 单独重连视频。只有心跳时不再无限复用上一帧。其他平台仍允许静止时只发心跳。
- 桥接管道接受请求后，若编码器没有交付关键帧，新版 Mac 发送端允许下一次请求再次强制编码关键帧。等待期间相邻两次强制请求至少相隔 900 ms，期间仍可调整码率和帧率。
- Mac 采集停滞时，桥接程序可能一直重编码缓存图像。内嵌光标时，若连续三次检查都发现本机刚向目标移动过鼠标、链路延迟较低且仅收到缓存刷新，控制端会尝试重开视频。旧版以每秒仅一两帧 H.264 作为判断依据。独立光标移动不会触发该重连。这个判断属于启发式检测，同一连接 30 秒内只尝试一次。
- 控制端检测到 Mac 预测帧相对近期最低传输时间落后至少 250 毫秒，或解码器开始出图后仍有至少 12 帧积压且持续 150 毫秒时，丢弃旧参考链并从关键帧恢复。Mac 端在 TCP 积压消退后补发关键帧。若原生采集在首帧后连续 2 秒没有完整输出，先在原媒体会话内重建一次，再失败则尝试兼容采集。
- 回归测试使用 `LANLINK_FFMPEG` 指向本地 FFmpeg，再执行 `node --test tests/video.test.js tests/video-process.test.js`。覆盖停帧后心跳正常、关键帧恢复、解码积压、重开视频、静止屏幕、续租超时及授权撤销。

### 手机控制 PC 时的帧率稳定性

- 每秒反馈的 `delayMs` 是该秒内的峰值。桌面发送端在码率至少 3.5 Mbps、持续有新画面且队列较短时，先用一次中等延迟峰值暂停升档。连续两次超过对应阈值（帧率 75 ms，码率 100 ms）才降档。延迟达到 150 ms、画面停滞、发送失败以及 RTT 码率上限仍走原有保护路径。
- Android 和桌面用本地单调时钟计算到达间隔，用最近 10 个一秒时间桶的最小时间差估算相对延迟。Android 优先取完整帧进入队列的时间。心跳仅表示连接存活。恢复时检查有效收帧，Windows 向新版 Android 发送时还检查实际显示进度。帧率可在连续 5 次健康或最近 8 次中 6 次健康且当前健康时试升。严重拥塞、等待关键帧和停帧会中断试升。
- Windows 协商高码率 QUIC 视频后，在所有帧率档位按会话平滑 FFmpeg 重启时的突发出帧，调度间隔 7～15 ms。队列上限为 10 张，累计超过 1 MiB 时提前发出旧帧。IDR 取代等待中的旧参考链，停止和重建采集会取消等待。原生发送队列没有扩容。
- Android 接收 Windows 的 QUIC H.264 时，每 500 ms 独立检查收帧、解码、显示。连续 1.5 秒没有有效输入或三秒内只显示零星画面时，按情况请求关键帧或重建解码器。再过三秒仍无有效进展则仅更换 QUIC 视频通道，保留控制权和协商上限。重复参考帧丢失导致交替降速时也能重开视频。Mac 静止画面和 Android 可变帧率来源不启用 Windows 停帧判定。
- 视频续租携带收帧数、字节数和解码显示计数，桌面端 QUIC 视频会话的 `stats.history` 最多保留最近 120 次反馈及本地编码、排队和拒收计数，不保存图像。详见 [恢复方案及验证](QUIC-VIDEO-RECOVERY.md)。

Windows 被控端在单显示器横屏时，QSV / AMF / Media Foundation 也使用 DXGI 桌面采集（经 `hwdownload`），NVENC 在不缩放时仍直接使用采集纹理。Android 被控端采集最长边为 1920。macOS 控制端默认通过私有临时文件映射接收 BGRA 像素，随包 FFmpeg 需包含 rawvideo 编码器与封装器，缺少时自动回到 JPEG 呈现。

本机验证（Windows，RTX 5070 Ti，2560×1440 单显示器，回环 TCP）：真实桌面采集 → NVENC → 加密通道 → 解码稳定 60 fps，码率 12 → 18 → 27 → 30 Mbps；解码到原始像素的中位耗时 1080p 约 6 ms、1440p 约 11 ms。这些是回环吞吐与解码耗时，不是跨设备的输入到显示延迟，也没有在游戏中实测。

## 0.3.38 WebRTC 与独立文件传输

局域网双方声明 `rtcVideo:1` 时，控制端经原有加密控制连接发送 SDP offer，被控端执行屏幕权限 / 控制方向检查后返回 answer。桌面使用 werift 0.24.4，Android 使用原生 WebRTC SDK；ICE 仅收集本机地址，显式禁用 werift ICE 层默认公网 STUN。窗口和 MediaCodec / FFmpeg 编解码入口保留。

本版本采用 DTLS/SCTP DataChannel 传输编码帧，不是 RTP/SRTP 视频轨道。普通帧通道 `ll-video` 无序、零重传；关键帧通道 `ll-key` 可靠有序。每片最多 12000 字节，重组帧最多 4MiB，同时保留最多四组分片，200ms 后清理缺片。帧序列缺失、重组超时或接收队列覆盖 H.264 帧时等待新关键帧，发送 `videoKey` 请求并由原授权路径校验。发送缓冲超限时不积压旧帧。维持原动态码率反馈，失败后 30 秒内使用 TCP，USB / ADB 路径优先保持 TCP。

文件能力字段为 `bulk:1`。`bulkOpen` 按剪贴板授权、源 offer / 文件 ID 和字节范围创建一次性文件连接，密钥仅通过配对控制通道传递；沿用挑战认证，再使用 AES-GCM 的独立 `lanlink-bulk-v1` 域传输最大 192 KiB 的二进制块及 SHA-256。最多同时打开 16 个二进制发送会话。启用 QUIC 时，小文件仍通过 QUIC 请求，支持 `bulk` 且剩余至少 1 MiB 时优先使用连续加密连接，减少逐块往返。数据端口不可达或连接中断时，可通过已有 QUIC 从已校验并写入的位置继续。权限和校验失败直接终止，不跨重启续传。

发送和接收分别按并发数分享速率预算，计时包含磁盘读写、网络等待和调度开销。双方支持 `bulkFast:1` 时空闲预算为 128 MiB/s，旧版协商上限为 32 MiB/s。键鼠控制期间默认 32 MiB/s，近期输入有积压或延迟升高时降至 4 或 1 MiB/s。远程画面正常时根据码率分配 2、8 或 16 MiB/s，码率低于 2 Mbps 或反馈拥塞时按视频码率的 15% 分配，限制在 8 至 128 KiB/s。多个条件同时生效时取较低值。以上均为上限，实际吞吐量取决于链路与设备。

验证包含桌面间真实 WebRTC、协商失败回退、分片丢失 / 重复、独立文件与控制响应、已验证偏移续传、Android / 桌面两方发起 SDP 和双向分片 / 文件，以及安卓 ADB 实际屏幕 H.264 经 WebRTC 到桌面解码。合成帧测试用于编解码与协议回归，不代表实体手机上的输入到显示延迟；详见 VALIDATION.md。

## 0.3.15 恢复与呈现

Root 视频会话通过 `h264Only` 和能力字段 `videoH264Only` 告知控制端不能使用截图回退；旧控制端请求 JPEG 时返回 `VIDEO_H264_REQUIRED`，新版客户端据此恢复 H.264 协商。Root 编码 / 显示源异常在进程内重建，连续不可用超过 10 秒后退出，由窗口重连。输入助手短暂恢复不会被当成缺少 MediaProjection 授权。采集进程错误保存在应用缓存 `root-video-error.log`，编码异常使用 `LanLinkRootVideo` / `LanLinkVideo` 日志标签。

桌面接收侧在宽高变化时重建 FFmpeg 解码器，关闭旧进程并忽略其延迟输出，避免输出旧尺寸或旧比例。Windows 手机画面按像素尺寸锁定窗口，显示控件填满该比例的区域，不再套用 JPEG DPI 的另一套比例；鼠标坐标仍按整个像素画面归一化。macOS 同步使用像素尺寸与实际工具栏测量，尚待编译验证。

## TCP 兼容路径与共同会话管理

- 远程窗口自动协商 `videoOpen`。授权检查在创建监听端口前执行，首个视频客户端认证成功后才启动捕获。
- 每个会话使用随机 256 位密钥，通过现有已配对 AES-GCM 控制连接交付。独立 TCP 端口使用双向 HMAC 挑战验证，结合双方 nonce 派生视频密钥。帧使用 AES-256-GCM、严格递增序号和尺寸上限；重放或篡改会断开。
- 网络上的 H.264 / JPEG 数据是二进制，取消两层 JSON / Base64 图像传输。键鼠继续使用可靠控制连接；新版文件使用独立二进制连接，旧端文件协议仍兼容。
- 视频写队列过大时丢弃新画面，H.264 等待完整 IDR 恢复，避免继续播放无效参考帧。桌面接收侧只保留一张最新解码图；安卓编码侧队列容量为一帧，解码侧只呈现最新可用输出。
- 10 秒会话租约、1 秒控制通道反馈续期、独立视频保活；暂停变化的屏幕无需制造新图像。关闭播放器、断线、撤销授权、关闭屏幕开关或超时均释放媒体连接和编码资源。
- 屏幕授权与输入授权独立，可只看画面。既有首次逐项同意和系统权限引导不会被视频通道绕过。

## 网络自适应

接收侧每秒反馈控制通道 RTT 和相对于近期最小传输时间的积压，抵消设备时钟的固定偏差。
RTT 显著升高、持续排队超过 100 ms 或发送缓冲积压时，目标码率乘 0.65，降档至少间隔 2 秒。不同编码器的升档规则见上表。
异常反馈被忽略。此策略估计拥塞，不是可用带宽的精确测速；JPEG 兼容画面不承诺目标码率。

Android 使用 MediaCodec PARAMETER_KEY_VIDEO_BITRATE；桌面 FFmpeg 进程以新码率重启，旧代回调被丢弃，新画面等 IDR 恢复。
停止控制、移出设备及权限变更均优先释放输入和串流。无声、静止画面仍续租。

## 平台路径

| 平台 | 被控端 | 控制端 |
| --- | --- | --- |
| Windows | FFmpeg gdigrab 主屏采集，优先 NVENC / QSV / AMF，再尝试 Media Foundation / OpenH264；最大长边 1920、30 fps、初始 4 Mbps / 自适应 0.5–8 Mbps、无 B 帧、约 1 秒 IDR | FFmpeg 低延迟解码，经本机匿名管道将最新 JPEG 送至 WPF，后台解码图片 |
| Android | 已授权 MediaProjection 复用同一个 VirtualDisplay，最长边 1920，硬件支持时可达 60 FPS。软件编码最高 30 FPS，宽带档起步不超过 8 Mbps。换帧率时后台准备新编码器，就绪后切换 Surface。[负载保护与故障恢复](QUIC.md#android-串流至桌面) | MediaCodec → TextureView，按比例呈现并保持点击坐标映射，退后台关闭播放器 |
| Android Root | UID 0 镜像主屏 Surface → MediaCodec H.264；最大长边 1600、目标 30 fps、自适应 0.5–8 Mbps；方向变化重建编码器；控制端须支持 H.264 | 与普通 Android 相同 |
| macOS | ScreenCaptureKit 采集与 VideoToolbox 编码，支持可选 HEVC 和高刷 | 默认 FFmpeg 和 AppKit，可选 VideoToolbox 与 Metal |

Windows 在当前 RTX 5070 Ti 上验证了 NVENC 生成画面编码。其他编码器由本机试编码选择，尚未逐台实测。
桌面兼容呈现仍有 JPEG 转换开销。选择 TCP 传输时，弱网丢包会受重传影响。此版本不兼容 Moonlight / Sunshine 协议，不声称达到游戏串流级延迟。

## FFmpeg 与打包

Windows 0.3.5 包含 BtbN 提供的 FFmpeg LGPL 构建。构建日期、上游下载链接和 SHA-256 记录在 `vendor/ffmpeg/build.json`，授权及配置也随包保留。

```powershell
& scripts/package-windows.ps1 -NodeRuntime .tools/native-stage-0.3.3/runtime -VideoRuntime .tools/ffmpeg/ffmpeg-n8.1-latest-win64-lgpl-8.1
```

开发模式可设置 `LANLINK_FFMPEG` 为本机可执行文件的绝对路径。应用不会下载或执行远端传入的程序路径。
Mac 打包支持 `LANLINK_FFMPEG_DIST`，目录须包含 `bin/ffmpeg` 和 `LICENSE.txt`；动态库依赖和签名需在目标 Mac 检查。
缺少 FFmpeg 的桌面可使用普通 JPEG 兼容串流，但不能查看只提供 H.264 的 Root 手机屏幕。安卓使用系统编解码器，无需安装 FFmpeg。

## 验证

```powershell
node --test tests/*.test.js
$env:LANLINK_FFMPEG = (Resolve-Path .tools/ffmpeg/ffmpeg-n8.1-latest-win64-lgpl-8.1/bin/ffmpeg.exe).Path
node scripts/video-smoke.js
```

`video-smoke` 生成 320×240 动态测试图，不捕获用户屏幕，使用实际编码器、加密通道和解码器；跳过最初 30 帧再统计稳定阶段吞吐。输出不是输入到显示的端到端延迟。

运行 `node scripts/video-smoke.js --cadence` 或加上 `--quic`，模拟手机协商 1080p、60 fps 和 20 Mbps 上限。18 秒内每隔 7 秒向反馈注入一次 95 ms 峰值，输出每秒收帧数、调节后的目标帧率、编码器重启次数与解码前的完整帧间隔。只修改反馈值，不对网络注入真实延迟。另用 `--android --hd --wide` 验证 720p 合成画面的 MediaCodec 显示路径。
`--android` 启动仅持续 90 秒的本机测试端点，把临时协商信息写到 `.tools/video-test-session.json`。
已安装测试 APK 的专用模拟器可以执行：

```powershell
$info = Get-Content .tools/video-test-session.json -Raw | ConvertFrom-Json
$adb = "$env:LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
& $adb -s emulator-5580 shell am instrument -w -e videoPort $info.port -e videoKey $info.key com.lanlink.app.test/com.lanlink.app.PermissionFlowTest
```

测试验证 Node → Android 二进制加密互通、实际 TextureView 显示及生成图案颜色；还以 EGL 生成颜色测试 Android Surface 编码 → 解码。不会授予录屏或无障碍权限。投屏授权、旋转、长时间断续网络、真实双设备鼠标到画面延迟仍需局域网实测。

设计参考：[Sunshine](https://docs.lizardbyte.dev/projects/sunshine/latest/)、[FFmpeg](https://www.ffmpeg.org/ffmpeg-all.html)、[Android MediaCodec](https://developer.android.com/reference/android/media/MediaCodec)。

## Root 采集验证

`scripts/root-screen-smoke.js` 的 Root / 旋转测试仅允许 ranchu / goldfish 模拟器；`--adb --serial=<序列号>` 可验证真机的 ADB shell 采集。Root 测试，调用实际 UID 0 显示镜像和编码进程，检查带尺寸边界的 H.264 帧、IDR、码率控制、停止及 FFmpeg 完整解码。`--rotate` 另测横竖屏并恢复模拟器原旋转设置。

ADB / Root 助手按需启动独立采集进程。应用在 127.0.0.1 上创建临时通道，每次使用随机密钥和双向 HMAC 身份校验；认证通过后才开始捕获。控制指令和编码帧通过该设备内部通道传输，局域网仍使用原有加密视频协议。通道关闭后子进程停止。采集启动无帧有超时保护，异常退出关闭媒体会话，让现有播放器重新协商；静止屏幕使用视频心跳。重连请求关键帧时，如果编解码器已停止重复静止 Surface，则重新创建编码 Surface。关闭 Root 或到达共享结束延时会结束采集进程。

模拟器 UID 0 验证不等同 Magisk / KernelSU App 授权流程验证，后者需已 Root 真机。显示镜像接口参考 [AOSP DisplayManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/core/java/android/hardware/display/DisplayManager.java)，内部 API 的 ROM 兼容性仍有限制。
