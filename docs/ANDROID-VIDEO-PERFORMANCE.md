# Android 视频缓冲区与长测

## 帧的有效范围与生命周期

- 媒体负载位于 `VideoWire.Frame.data[offset .. offset + length)`。编码数组可能有未使用的尾部，接收数组可能包含报头、指针扩展或同一批次的其他数据。统计、解码、发送、校验都只读取有效范围。
- `VideoEncoder.Output.frame` 只在回调期间借出帧。编码器和 ADB 接收端在回调结束时释放自己的引用。每个观众的 `VideoFrameQueue` 单独持有引用，取出后由发送线程在 `finally` 中释放。替换关键帧、积压、断线和关闭时释放被丢弃的引用。异步消费者如果需要保存编码帧，入队前调用 `retain()`，处理完或放弃时调用 `release()`。
- 每个生产者最多保留 12 个空闲数组，合计不超过 2 MiB。超过 512 KiB 的帧单独分配，慢观众不会阻塞编码器等待空闲数组。队列仍以关键帧恢复，积压超过 8 帧或 4 MiB 时丢弃旧链。150 ms 是已有的过期门限。
- TCP 在同一条认证消息中分段提交报头和有效负载，复用密文缓冲区，一次写出完整记录。解密后的数组由接收帧持有。PCM 保留独立的完整数组，便于音量处理。
- QUIC 的二进制回调直接引用 JNI 返回的批次。小帧如果会长期占用较大的无关数据，就单独复制。发送仍按现有 JNI 接口组装精确长度的数组。WebRTC 发端按分片填充同一个缓冲区，依赖当前 SDK 的 `DataChannel.send` 在返回前同步消费数据。升级 SDK 时需要复测这项假设。
- 协议、权限模型、密钥协商、帧率和码率范围保持原有规则。

## 复测方法

使用项目 JDK 和 Gradle 缓存，在 `android/` 下运行 `gradlew.bat --no-daemon --offline :app:assembleDebug :app:assembleDebugAndroidTest`。

以下命令从项目根目录运行。将 `$serial` 设为测试设备序列号。使用已安装本次 debug 和 androidTest 包的独立测试模拟器，避免替换日用设备中的应用。两个独立入口也可以从临时只读 APK 的类路径运行。

```powershell
$app = (& adb -s $serial shell pm path com.lanlink.app).Trim().Substring(8)
$test = (& adb -s $serial shell pm path com.lanlink.app.test).Trim().Substring(8)
$cp = "${app}:$test"
adb -s $serial shell "CLASSPATH=$cp app_process /system/bin com.lanlink.app.VideoBufferProbe 50000"
adb -s $serial shell "CLASSPATH=$cp app_process /system/bin com.lanlink.app.VideoSoak 600"
adb -s $serial shell am instrument -w -e videoBuffers 1 com.lanlink.app.test/com.lanlink.app.PermissionFlowTest
```

`VideoBufferProbe` 验证多观众引用、队列过期与溢出、TCP 大小包切换、音频、QUIC 批次偏移和乱序恢复、WebRTC 分片边界和重复分片。参数是 WebRTC 重组的画面数。`videoBuffers` 使用两个本机 WebRTC 端点检查实际数据通道。

`VideoSoak` 的参数为秒数。用 EGL 生成 1280 × 720 动态画面，以 30 fps 输入 MediaCodec，交替设置 2 和 4 Mbps。每 30 秒记录进程分配量、GC、Java 堆、原生堆和 CPU 时间，结束时核对帧数和有效负载 CRC。延迟从编码输出回调内发送前开始，到本机 TCP 接收端解密后结束，不含采集、编码、外部网络、解码或显示。CPU 时间包含生成画面、两端传输与校验。分配量是累计值，不能当作常驻内存。整机功耗和温升需要独立测量。

完整的桌面到 Android QUIC 断流恢复测试见 [QUIC 视频恢复](QUIC-VIDEO-RECOVERY.md)。

## 本次实测

同一台 23054RA19C，硬件编码器 `c2.mtk.avc.encoder`，USB 供电。优化前后各跑一次 120 秒，均为合成画面和本机加密 TCP 回环。两次有效视频数据量都约为 36.3 MB，收发帧数和有效负载校验均一致。

| 指标 | 优化前 | 优化后 |
|---|---:|---:|
| 收到的编码帧 | 3,594 | 3,586 |
| 累计 Java 分配量 | 527.4 MB | 335.2 MB |
| GC 次数 | 21 | 14 |
| 测试进程 CPU 时间 | 65.16 s | 54.75 s |
| 回环 P50 | 4.561 ms | 3.054 ms |
| 回环 P95 | 7.318 ms | 3.921 ms |
| 回环 P99 | 8.153 ms | 4.282 ms |

优化后另跑 600 秒，17,936 帧、600 个关键帧、181.56 MB 有效负载，平均 29.89 fps，P95 为 3.831 ms。30 秒采样的原生堆约 21.2 MB，Java 堆随 GC 回落。电池温度起止读数均为 22.5 °C，没有测量芯片温度或整机功耗。这里没有足够证据量化发热变化。

独立模拟器上，桌面到 Android 的 300 秒 QUIC 测试显示 9,141 帧。故障注入从第 15 秒开始，原通道只保留稀疏关键帧。最长连续 7 秒每秒显示不超过 1 帧，自动更换通道后恢复，解码器输入超时 0 次。另通过 50,000 帧分片重组、600 帧实际 WebRTC 回环和桌面到 Android 的加密 TCP 显示验证。真机长测没有覆盖真实 Wi-Fi、屏幕采集或多设备同时观看。
