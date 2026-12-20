# Rust 桌面核心与性能验证

本次在 Windows x64 工作区对照。改动前的基线包含当时工作区的未提交改动。保留 Node 服务、设备权限、控制租约、现有加密和网络协议。没有增加授权项。音频沿用原 Rust 引擎。

## 实现和回退

| 阶段 | 实现 | 运行边界 |
|---|---|---|
| 1. Windows 视频接收 | `native/core/src/bin/lanlink-video.rs` 驱动 FFmpeg，原始 BGRA 管道直接读入两个共享槽位。Node 只收进程号和帧通知，在窗口取帧时才复制到原有 UI 映射。 | 一代解码器独占一对槽，只有发布下一帧后才允许复用前一槽。换尺寸时清空借用视图。Windows Job 随辅助进程退出并回收 FFmpeg。库缺失时使用原路径，运行错误时请求关键帧并在同一会话回退。 |
| 2. Windows GPU | 可选 D3D11VA 硬解。Rust 通过 D3D9Ex 将共享内存包装成系统纹理，再向 WPF 的 D3DImage 上传。在锁内更新，尺寸变化时重新创建。 | 仍有显存读回和上传。GPU 初始化允许最多 500 ms 的管道阻塞，2 MiB 上限保留，首帧后恢复 200 ms。硬解错误退到软件解码，纹理失败退到 WriteableBitmap。 |
| 3. QUIC 视频 | 桌面 FFI 和 Android JNI 支持视频二进制输入与事件。收发沿用认证连接、队列上限、拥塞处理与关键帧恢复。 | 新事件入口的类型 2 为大端 conn:u64、channel:u32、sequence:u32 和帧字节。旧入口仍返回 JSON。Android 从本机库的 ready 事件识别版本。对端无需同时升级。 |
| 4. 桌面文件 | Rust 在调用方持有的缓冲区写入加密记录。Node 负责异步写入生命周期，每条连接最多缓存两块，收到写完成回调后才回收。分片读取逐段填充，接收区按连接复用。 | 继续由 node:crypto 做 SHA-256 和 AES-GCM，写盘前验证标签与摘要。保持逐块授权、限速、已验证偏移和重连规则。 |
| 5. 桌面鼠标 | 稀疏事件沿用 JS。近期历史达到 48 条后迁移到 Rust 的 121 个毫秒桶，计算包含边界的最近 120 ms 位移。 | 每个发送方独立，重置清空。按钮、按键和可靠输入顺序仍由原协议处理。Android 继续使用自身输入策略。 |

首次构建在项目根目录执行 `cargo fetch --locked --manifest-path native/core/Cargo.toml`。之后 `npm run build:core` 离线构建。Windows 可用 `scripts\build-core-windows.cmd test` 运行 Rust 单测。QUIC 使用各平台已有构建脚本。Windows 和 macOS 打包流程已加入桌面核心，Windows 另带视频辅助程序。

| 环境变量 | 用途 |
|---|---|
| `LANLINK_VIDEO_ENGINE=legacy` | Windows 回到 Node 组帧和位图显示。 |
| `LANLINK_VIDEO_ENGINE=gpu` | Windows 试用硬解和纹理上传。默认有组件时启用 Rust 组帧和软件解码。 |
| `LANLINK_QUIC_VIDEO=legacy` | 桌面本地接口切回 JSON 视频。 |
| `LANLINK_CORE=legacy` | 桌面文件记录和鼠标窗口使用 JS 实现。 |

## 对照数据

[逐轮数据](qa/rust-core-windows.json) 来自 Ryzen 7 9850X3D，Windows 10.0.26300，Node 26.13.1。视频用 NVENC 预生成约 30 Mbps 的 H.264 合成画面，按 60 fps 回放，三个方案按正序再逆序各运行一次。每轮预热 60 帧，测量 240 帧，每帧抽样 64 个像素。各轮抽样一致，帧率 59.83–60.16 fps。

| 分辨率 | 路径 | 总 CPU ms/帧 | 从提交到共享帧就绪 P95 ms |
|---|---|---:|---:|
| 1080p | 原路径 | 12.92 | 10.99 |
| 1080p | Rust + 软件解码 | 8.63 | 8.04 |
| 1080p | Rust + D3D11VA | 6.19 | 6.55 |
| 1440p | 原路径 | 17.42 | 17.28 |
| 1440p | Rust + 软件解码 | 12.31 | 13.92 |
| 1440p | Rust + D3D11VA | 13.90 | 11.74 |

CPU 时间累加 Node、Rust 辅助进程和 FFmpeg，P95 取两轮各自 P95 的均值。默认路径每帧总 CPU 时间降低约 33% 和 29%。GPU 在本机两档延迟都较低，1440p 的 CPU 时间高于 Rust 软件解码，因此作为可选项。该测试不含真实采集、传输、WPF 呈现或显示器刷新，未测 GPU 使用率。WPF 自检另行验证纹理颜色更新和尺寸切换。

| 项目 | 改前 | 改后 |
|---|---:|---:|
| 192 KiB 文件打包，µs/块 | 234.96 | 130.54 |
| 独立解包，µs/块 | 113.61 | 125.62 |
| 16 KiB 分片组装，µs/块 | 186.29 | 5.77 |
| 分片读取并解包，µs/块 | 545.88 | 144.61 |
| 125 Hz 移动，µs/事件 | 0.066 | 0.058 |
| 1000 Hz 移动，µs/事件 | 0.303 | 0.210 |
| 8000 Hz 移动，µs/事件 | 3.497 | 0.207 |
| QUIC 回环视频交付 P95，ms | 1.659 | 1.523 |

文件与鼠标取每轮 5 组的中位数，再对两轮平均。独立解包在这组数据中约慢 11%，复测受内存分配影响有波动。分片读取和解包组合独立计时，未计磁盘或实际网络，不能用来预测文件传输速度。鼠标只测发送端移动计算，不含系统注入。QUIC 每轮发送 360 帧，两端位于同一进程，均收到 360 帧。回环的进程 CPU 读数波动大，不用它估算节省比例。

## 功能验证

- Node 基线通过 427 项、跳过 23 项。增加回归测试后使用相同环境通过 431 项。再配置本机 JDK、.NET SDK 和 .NET Framework 引用目录后通过 439 项，跳过 15 项，失败 0 项。跳过项需要 macOS 或非 Windows 环境。Rust 桌面核心单测 2 项通过。
- Windows 编译通过，隔离运行目录的默认和 GPU 模式自检通过。GPU 自检用不同颜色连续更新同尺寸纹理，再切换横竖屏，从 WPF 的背缓冲读回像素验证。上传方式参考微软的 [系统内存纹理说明](https://learn.microsoft.com/en-us/windows/win32/api/d3d9/nf-d3d9-idirect3ddevice9-createtexture) 和 [WPF 与 Direct3D9 互操作说明](https://learn.microsoft.com/en-us/dotnet/desktop/wpf/advanced/performance-considerations-for-direct3d9-and-wpf-interoperability)。
- TCP、WebRTC、QUIC 合成画面回环通过，覆盖码率切换、旋转和断线重连。Windows 共享内存测试额外验证解码器意外退出、同连接退回、等待中关闭。旧 QUIC 动态库与 JS 回退专项测试通过 23 项，主动关闭原生库时跳过一项原生专测。
- Android arm64-v8a 与 x86_64 原生库构建通过，调试包和测试包构建通过。在 Android 35 x86_64 临时模拟器运行 quicProbe，验证二进制视频分片重组、握手、移动丢包恢复、去重和可靠点击顺序。

## 复测

在干净的基线副本和改后工作区分别保留对应的 src 和 QUIC 动态库。不要用 git 重置覆盖开发中的修改。运行以下命令前，设置 `LANLINK_FFMPEG` 为有可用 H.264 编码器的本地 FFmpeg 绝对路径。

```powershell
npm run check
npm test
node scripts/video-benchmark.js --gpu
node scripts/core-benchmark.js
node scripts/core-benchmark.js --receive
node scripts/video-smoke.js
node scripts/video-smoke.js --quic
node scripts/video-smoke.js --rtc
```

视频脚本在同一进程对照旧路径与新路径。文件、鼠标及 QUIC 脚本可用 `--src=<基线目录>/src` 和 `LANLINK_QUIC=<基线动态库绝对路径>` 指定旧版。GPU 自检使用带运行库的隔离副本和独立数据目录，设置 `LANLINK_VIDEO_ENGINE=gpu` 后启动 `LanLink.exe --self-test --data <目录>`。真实局域网、多窗口长时间负载、macOS 运行和 Android 真机仍需独立验证。
