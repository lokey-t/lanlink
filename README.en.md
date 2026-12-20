<p align="center">
  <img src="docs/assets/lanlink-icon.png" width="96" height="96" alt="LanLink icon">
</p>

<h1 align="center">LanLink</h1>

<p align="center"><strong>One keyboard and mouse. Your computers and phone, connected.</strong></p>
<p align="center">Cross-screen input · Remote desktop · Audio sharing · Clipboard and files<br>Windows · macOS · Android</p>
<p align="center"><a href="README.md">简体中文</a> · <strong>English</strong></p>
<p align="center"><a href="https://lanlink.sites.show/">Official website</a> · <a href="#quick-start">Get started</a> · <a href="#build">Build from source</a> · <a href="#architecture">Architecture</a> · <a href="#directory">Code map</a> · <a href="CHANGELOG.md">Changelog</a></p>

Use one keyboard and mouse across computers and Android phones on the same LAN. Keep several remote screens open, play phone audio through your computer’s headphones, or copy text on your phone and paste it on your computer.

No account is required, and everyday collaboration works without cloud services or internet access. Devices join a group through a temporary numeric code or QR code, then exchange data over encrypted direct connections. Desktop clients use native windows and ship with their runtime.

## What’s new in v0.94.0

- **Keep several screens in view.** Windows and Mac open one remote window per device. Click a window to move the keyboard and mouse there while the others keep streaming. Android controls one device at a time.
- **Choose where sound plays.** In Audio Sharing, drag your phone’s output to your computer to listen through its headphones. Everyday use and remote desktop remember separate destinations. Ending a session restores your everyday choice.
- **Switch between typing and touch.** Android pointer movement now accounts for acceleration and discards stale motion when crossing screens. Typing from a computer hides the on-screen keyboard. Tapping a text field on the phone brings it back. Restart the phone’s input helper after upgrading.
- **Add devices without installing LanLink on them.** Use Add device → Other devices on a compatible Windows or Mac host to pair a Bluetooth keyboard and mouse target. These devices receive input only. Game mode pauses edge switching when it detects a game.
- **Find recent text and files.** Clipboard and staged file histories use chat bubbles to distinguish incoming and outgoing items. Transfers no longer stay queued after a disconnect or show as sending after delivery when an acknowledgment is lost.

[Full release notes](RELEASE_NOTES.md) · [Version history](CHANGELOG.md) · [Validation](#validation)

<a id="downloads"></a>
## v0.94.0 downloads and updates

**Update all group members before adding Bluetooth devices.** Older clients cannot read layouts containing these devices.

| Device / installation | GitHub download | Gitee release |
| --- | --- | --- |
| Windows 10/11 x64 · portable | [LanLink-0.94.0-windows-x64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-windows-x64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| Windows 10/11 x64 · installer | [LanLink-0.94.0-windows-x64-setup.exe](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-windows-x64-setup.exe) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| macOS 14+ · Apple Silicon DMG | [LanLink-0.94.0-macos-arm64.dmg](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-macos-arm64.dmg) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| macOS 14+ · Apple Silicon ZIP | [LanLink-0.94.0-macos-arm64.zip](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-macos-arm64.zip) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |
| Android 10+ · production-signed | [LanLink-0.94.0-android.apk](https://github.com/lokey-t/lanlink/releases/download/v0.94.0/LanLink-0.94.0-android.apk) | [Release](https://gitee.com/lokey-t/lanlink/releases/tag/v0.94.0) |

- **Windows x64** users can extract the portable ZIP or use the installer for shortcuts and an uninstall entry.
- **macOS 14+ (Apple Silicon)** users can drag LanLink from the DMG into Applications. Moving from the ad-hoc signature in v0.93.0 to a persistent self-signed identity may require granting Accessibility, Input Monitoring and Screen Recording again. Apple has not notarized the app, so Gatekeeper may block it.
- **Android 10+** keeps the v0.93.0 production signing key and increases the version code from 96 to 97. Confirm the update in the system installer. Test builds signed with a different key cannot be upgraded in place.

Windows x64, macOS arm64 and Android each have a separate delta based on the corrected v0.93.0 release. Other versions, mismatched base files or a failed patch check trigger a full download for the platform.

The app checks for stable releases by default. In Settings, switch to beta, turn off automatic checks or check manually. See [client updates](docs/updates.md).

On Android, Settings → About brings together version information, update controls, and log export. On systems that support predictive back, the back gesture previews the parent settings page.

### Where LanLink fits alongside other tools

| Tool / workflow | Why choose LanLink for this scenario | Limits |
| --- | --- | --- |
| [Mouse Without Borders](https://learn.microsoft.com/en-us/windows/powertoys/mouse-without-borders): multi-PC keyboard and mouse | Extend one group across Windows, macOS and Android, including remote screens and a phone touchpad | Android still requires system permissions and ADB / Root preparation for enhanced control |
| [Deskflow](https://github.com/deskflow/deskflow): cross-computer keyboard, mouse and clipboard | Combine device layout, Android screens, staged file reception and per-device permissions in native clients | Deskflow supports Linux; LanLink currently has no Linux client |
| [scrcpy](https://github.com/Genymobile/scrcpy): Android display and control | Add computer-to-computer edge switching and phone-to-computer control to Android interaction | scrcpy focuses on Android; this compares scope, not measured latency, image quality or reliability |

Comparisons use official project documentation reviewed on 2026-10-28. LanLink focuses on account-free LAN collaboration across mixed devices; no across-the-board performance superiority is claimed.

## Contents

- [Why LanLink](#features)
- [Platforms and capabilities](#platforms)
- [Get started](#quick-start)
- [Get the source and build](#build)
- [Architecture](#architecture)
- [Technology stack](#stack)
- [Repository and module guide](#directory)
- [Configuration and networking](#configuration)
- [Troubleshooting](#faq)
- [Current limitations](#limitations)
- [Development, testing, and contributions](#development)
- [Validation status](#validation)
- [Further reading](#documentation)
- [Licensing and third-party components](#license)

<a id="features"></a>
## Why LanLink

| What you want to do | How LanLink helps |
| --- | --- |
| **Share one keyboard and mouse** | Choose a Windows or Mac computer as the primary input device and arrange peers above, below, left, or right. Switch by dwelling at an edge or holding a shortcut at the edge; an emergency shortcut returns input locally. |
| **Watch several devices** | Open a window per device with its own saved layout. Android sessions include Back, Home and Recent apps buttons. |
| **Operate your computer from a phone** | Remote video works with a trackpad, system keyboard, and function keys. Click, drag, scroll with two fingers, or zoom the view; fullscreen mode adds touch areas and gestures. |
| **Copy once and use it elsewhere** | Share text and supported file clipboard content within the group. Text history keeps up to 30 entries from the last 10 minutes. Automatic upload and download can be disabled separately, with manual sync available. |
| **Send files without disrupting your work** | Share files or folders from a computer, or send files through Android's system share menu. Received items go to a separate staging area for viewing, dragging out, or saving, without replacing the system clipboard. |
| **Keep working when the network slows down** | Input queues coalesce adjacent movements and discard stale motion, video adjusts its bitrate to latency and backlog, and file transfers leave bandwidth for active input and video. |
| **Use a cable or a second network** | A trusted USB debugging connection can assist computer–Android sessions. Computers can also use a second IP network interface. LanLink selects a path according to link conditions while the LAN connection stays online. |

### Listen to your phone on your computer

On Android, open Control Center → Audio Sharing. Press and hold the phone’s output bubble and drag it to your computer. You can also select a destination from Audio Sharing in the desktop sidebar. Drag the bubble back to the phone to play locally. If you hear nothing, check the phone’s media volume, the app’s capture restrictions and the computer’s default output. See [Audio sharing](docs/AUDIO_SHARING.md).

<a id="platforms"></a>
## Platforms and capabilities

| Capability | Windows | macOS | Android |
| --- | --- | --- | --- |
| System requirements | Windows 10 / 11, x64; .NET Framework 4.8 and PowerShell 5.1 | macOS 14+; Apple Silicon builds have been validated | Android 10+ (API 29); targets API 35 |
| Native interface | WPF | AppKit / SwiftUI | Java Activity / View |
| Primary device for edge switching | Supported | Supported with system permissions | Not supported; remote video and trackpad control are available |
| Receive keyboard and mouse input | Subject to system integrity levels | Requires Accessibility and related permissions | Requires a ready ADB, Shizuku or Root helper |
| View remote screens | Multiple windows | Multiple windows | One session |
| Speaker forwarding | Send and receive | Send and receive with system capture permission | Receive on Android 10+, send with Android 12+ and an updated ADB helper |
| Share the local screen | Supported | Requires Screen Recording permission | ADB / Root capture, or system-approved MediaProjection |
| Clipboard and file staging | Supported | Supported | Supported; background clipboard access requires the helper |
| Receive a remote shutdown request | Supported | Supported, subject to system restrictions | Not supported |

The macOS packaging script has `arm64` and `x64` paths. Recorded validation covers Apple Silicon; Intel Macs have not been validated. There is no native Linux or iOS client in this repository. “Supported” describes an existing implementation; see [validation status](#validation) for what has actually been tested.

<a id="quick-start"></a>
## Get started

### 1. Launch the clients

Download the package for your platform from the [downloads section](#downloads), or use the [build instructions](#build) to compile it yourself. On Windows, extract the entire package and run `LanLink.exe`. On macOS, open `LanLink.app`. On Android, install the generated APK. Desktop packages include Node.js, so package users do not need to install it separately.

Closing the desktop's main window hides it and returns input locally while the application keeps running in the background. Use **Quit LanLink (退出 LanLink)** in the tray or application menu to exit completely.

Connect the devices to the same LAN with direct access to one another. Allow private-network access when Windows Firewall prompts you. Guest Wi-Fi or access-point isolation can prevent discovery and connections.

On all three platforms, **Settings → Language** offers Simplified Chinese, Traditional Chinese, English, Japanese, Korean, German, French, Spanish, Portuguese, Italian, and Russian. First launch follows a supported system language, with English as the fallback. Manual choices are saved only on this device and apply immediately. Settings and common controls are translated into these languages; other messages fall back to English. Device names, file names, and clipboard content remain unchanged.

### 2. Pair your devices

Open **Add device (添加设备)** on one device to find its **8-digit pairing code**. On the other computer, open **Add device** and enter it in **Enter the other device’s code**. On Android, choose **Join another group (加入其他组)** to enter the code, or scan the QR code with the camera or from an image.

- Codes refresh every 60 seconds and may contain leading zeros. Keep the inviting device's Add device window open.
- An invitation is consumed after a successful pairing and revoked when its window closes. The QR code does not contain the long-term group secret.
- Devices in existing groups can pair directly: if AB and CD are separate groups, pairing B with C merges all four devices into one group while preserving existing device permissions. Offline devices sync when they reconnect, with no need to pair each device again. A merged group supports up to 16 devices.

### 3. Prepare the permissions you need

Authenticated group members are trusted by default. LanLink identifies the target and missing permissions before an operation. System permissions, local app switches and per-device grants all apply. Revoking access stops affected operations. Saved restrictions survive reconnection.

- **Remote desktop** needs input, screen viewing and speaker forwarding. The standalone trackpad needs only input access.
- **Speaker forwarding** is allowed by default within a group. The source controls who receives sound. No reciprocal grant is required. To lift an earlier playback refusal, open the device menu in Audio Sharing on the receiver.
- **Microphone takeover** is available only under Developer Options. Both devices must enable testing and the source must grant access separately. See [Permissions](docs/ARCHITECTURE.md).

- **Windows:** enable the relevant application features. Secure desktops and elevated windows may restrict input.
- **macOS:** follow the prompts for Accessibility, Input Monitoring, and Screen Recording, then restart as instructed. Shutdown may also require Automation permission.
- **To control Android**, select ADB, Shizuku or Root in the phone’s permission settings. For USB setup, enable USB debugging, trust the computer and follow the Android authorization guide. Install Android SDK Platform-Tools if the desktop build lacks ADB. Check the helper after restarting the phone. MediaProjection needs confirmation on the phone.

Using Android to control a computer, or only exchanging staged files, does not require enabling an ADB / Root helper on the phone. See the [Android control guide](docs/ANDROID-CONTROL.md) for details.

### 4. Choose how to work

- **Cross-screen input:** select a Windows / Mac computer as the primary input device, drag peers to its four edges, and choose a switching mode in settings. Edge dwell is configurable from 0–3000 ms, with a 100 ms default for new configurations.
- **Bluetooth devices** join the layout through a compatible primary computer. Keep that host online for other members to control them. See [Bluetooth and game mode](docs/BLUETOOTH-DEVICES.md).
- **Remote desktop** opens from the device menu. Click a window to direct input there or drag it to the edge to tuck it away.
- **Clipboard:** copy text and paste on another device. The clipboard page also lets you inspect and copy history or trigger manual upload / download.
- **File sharing:** choose a recipient through a device menu, Windows file context menu, macOS Finder service, or Android system share menu, then save from the receiving staging area. Dragging files across a computer's screen edge first creates a pending offer; the recipient starts the transfer.

**Return input locally at any time with `Ctrl + Alt + F12`, or `Control + Option + F12` on macOS. Some keyboards also require `Fn`.** The receiving device can end a session locally; Android's foreground notification includes a stop action.

<a id="build"></a>
## Get the source and build

```sh
git clone https://github.com/lokey-t/lanlink.git
cd lanlink
npm ci --ignore-scripts
```

Desktop development requires **Node.js 22+**. Install dependencies from `package-lock.json`. Initial builds need internet access to obtain dependencies and tools; installed LAN features work offline. For an Android-only build, start with the Android steps below; desktop npm dependencies are not required.

**`npm start` opens an already built desktop package for the current version. It does not build the application.** Both desktop packaging scripts refuse to overwrite an existing output directory. Move any build you want to keep before rebuilding the same version.

<details>
<summary><strong>Windows · Build a portable ZIP</strong></summary>

Prepare the following on Windows x64:

- .NET 8 SDK, .NET Framework 4.8, Windows PowerShell 5.1, and Node.js 22+.
- Rust 1.88+ with the MSVC toolchain, Visual Studio C++ Build Tools / Windows SDK, CMake, NASM, and libclang. Use a terminal with the x64 MSVC environment loaded.
- An extracted official Node.js x64 distribution containing `node.exe` and `LICENSE` or `NODE-LICENSE`.
- Preferably, an FFmpeg distribution containing `bin/ffmpeg.exe` and `LICENSE.txt` for H.264 encoding and decoding.

Run from the repository root, replacing these example paths with your local directories:

```powershell
npm run icons
.\scripts\build-quic-windows.cmd
cargo fetch --locked --manifest-path native/core/Cargo.toml
npm run build:core
.\scripts\package-windows.ps1 -NodeRuntime "C:\tools\node-dist" -VideoRuntime "C:\tools\ffmpeg-dist"
npm start
```

Output: `dist/LanLink-0.94.0-windows-x64/` and a `.zip` with the same name. `-VideoRuntime` is optional, but without FFmpeg the desktop is limited to the JPEG fallback and cannot view phone screens that provide H.264 only. Build the native QUIC library before running the packaging script.

</details>

<details>
<summary><strong>macOS · Build the native app and ZIP</strong></summary>

Prepare macOS 14+, Xcode Command Line Tools, Node.js 22+, Rust 1.88+, CMake, and libclang. Extract an official Node.js distribution for your machine's architecture; it must contain `bin/node` and `LICENSE`.

```sh
cargo fetch --locked --manifest-path native/core/Cargo.toml
LANLINK_NODE_DIST="/path/to/node-distribution" sh scripts/package-macos.sh
npm start
```

The script builds the Swift UI, system bridge, and Rust QUIC library. By default, it also builds and bundles FFmpeg from a pinned source release. Set `LANLINK_FFMPEG_DIST` to use an existing video runtime directory containing `bin/ffmpeg` and `LICENSE.txt`.

Apple Silicon output: `dist/LanLink-0.94.0-macos-arm64/LanLink.app` and `dist/LanLink-0.94.0-macos-arm64.zip`. The Intel path uses `macos-x64` and still needs validation. Builds default to a persistent self-signed identity without notarization. Before the first build, run `sh scripts/setup-macos-signing.sh` once on the Mac. Back up the certificate with its private key and the fingerprint in `~/Library/Application Support/LanLink Signing/identity`.

</details>

<details>
<summary><strong>Android · Build a debug APK</strong></summary>

Open `android/` in Android Studio, install Android SDK 35, and use JDK 17 with the included Gradle 8.11.1 Wrapper. Configure the SDK location through Studio or your local `android/local.properties`; do not commit machine-specific paths.

```sh
cd android
./gradlew :app:assembleDebug
```

On Windows, use `gradlew.bat :app:assembleDebug`. Output: `android/app/build/outputs/apk/debug/app-debug.apk`, relative to the repository root. This creates a debug testing package, not a production-signed release.

To include native QUIC, first prepare Rust 1.88+, the Android targets, NDK r27+, CMake, Ninja, and libclang. Build each required ABI from the repository root, then rebuild the APK:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
export ANDROID_NDK_HOME="/path/to/android-ndk"
sh scripts/build-quic-android.sh arm64-v8a
sh scripts/build-quic-android.sh x86_64
```

On Windows, use `scripts/build-quic-android.cmd` for the native library. Libraries are staged under `android/app/src/main/jniLibs/`; an ABI without a usable QUIC library uses compatible fallback transports. See the [Android Studio guide](docs/ANDROID-STUDIO.md) for IDE setup, device connections, and debugging.

</details>

<a id="architecture"></a>
## Architecture

LanLink separates **native interfaces, collaboration services, system capabilities, and network transports**. Desktop UI code handles interaction, while the shared Node.js service owns groups and sessions. C# / Swift bridges perform system input and screen operations. Android's native foreground service handles the equivalent networking and session responsibilities.

```mermaid
flowchart TB
  subgraph Desktop[Windows / macOS]
    UI[WPF / AppKit + SwiftUI]
    Host["native-host.js · JSON over anonymous pipes"]
    Service["Node.js collaboration service<br/>Identity / permissions / input leases / clipboard / staging"]
    Bridge["C# / Swift system bridge<br/>Input / screen / system clipboard"]
    DQuic["Koffi → Rust / quiche"]
    UI <-->|Local process communication| Host
    Host <--> Service
    Service <--> Bridge
    Service <--> DQuic
  end
  subgraph Android[Android]
    App[Activity / View]
    Link["LinkService foreground service<br/>Groups / sessions / permissions / files"]
    System["ADB / Root helper<br/>MediaProjection / MediaCodec"]
    AQuic["JNI → Rust / quiche"]
    App <--> Link
    Link <--> System
    Link <--> AQuic
  end
  LAN["Direct LAN connections<br/>Authenticated control / video / files"]
  Service <--> LAN
  Link <--> LAN
  DQuic <--> LAN
  AQuic <--> LAN
```

### From discovery to collaboration

1. **Identity and pairing:** each device has a UUID and an RSA-2048 identity key pair. Temporary invitations exchange group credentials through SRP-6a. Private keys remain local; member management supports removal, key rotation, and group dissolution.
2. **Discovery and authentication:** IPv4 UDP broadcasts find group members, and the primary TCP connection authenticates peers and derives session keys. Manual connections also require authentication. Peers connect directly without a central server.
3. **Permissions** depend on device identity, OS access, app switches and per-device grants, in that order. Each feature checks all required permissions. A target accepts only one input source at a time.
4. **Transport negotiation:** authenticated connections exchange QUIC tickets, certificate fingerprints, and video / file session information. Transport selection depends on both peers' capabilities and the chosen link.
5. **Cleanup and recovery:** heartbeats, leases, and a native watchdog release held input after connection loss. Sessions are isolated by device identity, so a late close message cannot terminate a new session with another target.

### Which data uses which transport

| Data | Preferred or dedicated path | Fallback and purpose |
| --- | --- | --- |
| Discovery, initial pairing, and base authentication | UDP discovery / invitation probes, then authenticated TCP | Pairing and authentication work before QUIC is negotiated |
| Mouse movement | QUIC Datagram | Sequence numbers, cumulative movement, and short-term recovery; compatible paths retain movement coalescing |
| Clicks, keys, permissions, and clipboard notifications | QUIC reliable streams or the encrypted control connection | Preserve ordering boundaries without injecting the same input over multiple links |
| H.264 / JPEG frames | QUIC Datagram, with WebRTC DataChannel and separate encrypted TCP alternatives | Request a keyframe when the reference chain is lost; a selected USB-assisted path uses TCP |
| File content | QUIC reliable streams or separate AES-GCM binary TCP | SHA-256 chunk checks and bounded retries within a task; legacy chunk protocol remains available |

**H.264 / JPEG describe frame encoding; QUIC / WebRTC / TCP describe transport.** WebRTC carries existing encoded frames over DTLS/SCTP DataChannels and uses no public STUN / TURN service. USB or a second network is an alternative connection path, not a video codec; its bandwidth is not added to Wi-Fi bandwidth.

### Trust and encryption boundaries

The TCP control protocol uses HMAC-SHA256 authentication, HKDF directional keys, and AES-256-GCM. QUIC uses quiche / BoringSSL, with short-lived single-use tickets and certificate fingerprints bound to an authenticated connection. Switching transports does not bypass application permissions.

The current custom TCP pre-shared-key protocol **does not provide forward secrecy and has not undergone an independent security audit**. Share pairing codes only with devices you trust. Authenticated members receive default application-level trust while system permissions and saved restrictions remain effective. See the [protocol architecture](docs/ARCHITECTURE.md) and [group management guide](docs/GROUPS.md) for message formats and member revocation.

<a id="stack"></a>
## Technology stack

| Layer | Technologies | Role in LanLink |
| --- | --- | --- |
| Desktop collaboration core | JavaScript ES modules, Node.js 22+ | Connections, identity, pairing, input leases, synchronization, and file tasks; uses Node's built-in networking, cryptography, and test modules |
| Windows UI and integration | C#, WPF, .NET Framework 4.8, Win32, PowerShell | Native windows and tray, input capture / injection, clipboard, file drag-and-drop, startup integration |
| macOS UI and integration | Swift, AppKit, SwiftUI, CoreGraphics, ScreenCaptureKit, ServiceManagement | Native windows, input events, screen access, Finder sharing service, login items |
| Android client | Java 17, Android SDK 35, Gradle 8.11.1, AGP 8.9.2 | Activity / View UI, foreground service, system sharing, permissions, and lifecycle |
| Native QUIC | Rust 2021, quiche 0.30.0, BoringSSL through boring 5.2.0 | Shared reliable-stream and Datagram implementation across all three platforms; dependencies locked by Cargo.lock |
| Native library bindings | Koffi 2.15.1, JNI | Connect Node.js and Android to the shared Rust core |
| Video encoding and decoding | FFmpeg, VideoToolbox, Android MediaCodec | H.264 processing and JPEG fallback; Windows selects from available encoders |
| WebRTC fallback transport | werift 0.24.4, Android WebRTC SDK 150.7871.01 | LAN video transport over DataChannels |
| QR codes | qrcode-generator 2.0.4, ZXing core 3.5.3 | Desktop pairing-code generation and Android QR recognition |
| Standalone website | HTML, CSS, JavaScript, SVG | Static site without a frontend framework, built independently of the desktop clients |

The desktop UI does not depend on Electron or WebView. `web/` is a historical development console; `website/` is the separate project website. Neither renders the native desktop interface.

<a id="directory"></a>
## Repository and module guide

```text
lanlink/
├── src/                         # Cross-platform desktop collaboration service
├── desktop/
│   ├── windows/                 # WPF windows, device layout, remote control, file drag-and-drop
│   └── macos/                   # AppKit / SwiftUI, remote control, sharing, single-instance handling
├── native/
│   ├── windows/                 # C# / PowerShell system bridge
│   ├── macos/                   # Swift system bridge and build script
│   ├── core/                    # Desktop video, file and pointer processing
│   ├── audio-engine/            # Audio buffering and format conversion
│   ├── virtual-mic/             # Virtual microphone for developer testing
│   └── quic/                    # Shared QUIC core
├── android/
│   ├── app/src/main/java/com/lanlink/app/  # Android application and collaboration service
│   ├── app/src/main/res/         # Icons, themes, strings, and other resources
│   ├── app/src/main/assets/      # Third-party notices distributed with the APK
│   ├── app/src/main/jniLibs/     # Native QUIC build output, by ABI
│   ├── app/src/androidTest/      # Pairing, permission, input, video, and device probes
│   ├── app/src/debug/            # Input probes included only in debug builds
│   └── gradle/                  # Gradle Wrapper; build configuration sits alongside it
├── web/                         # Development-only HTTP console
├── website/                     # Standalone website, translations, tests, and static build
├── assets/                      # App icons, source artwork, and icon concepts
├── vendor/                      # QR component, third-party notices, video build records
├── tests/                       # Node unit / integration tests and Java / Swift probes
├── scripts/                     # Builds, packaging, syntax checks, and focused validation
├── docs/                        # Protocols, usage guides, acceptance and validation reports
├── runtime/                     # Local runtime libraries, generated during builds
├── dist/                        # Generated apps, portable packages, and ZIPs
├── .tools/                      # Local tools, caches, and validation output; not committed
├── package.json / package-lock.json  # Desktop version, commands, and locked Node dependencies
├── start-windows.cmd / start-macos.command  # Platform launch scripts
├── README.md                    # Chinese project overview
├── README.en.md                 # English project overview
├── CHANGELOG.md                 # Preserved release history
└── THIRD_PARTY_NOTICES.md        # Third-party components and distribution notes
```

Generated directories may not exist before the first build. Start with these files when exploring or changing a feature:

| Area | Main entry points |
| --- | --- |
| Desktop entry and action dispatch | `src/native-host.js`, `src/actions.js`; `src/service.js` coordinates the collaboration lifecycle |
| Identity, groups, and encryption | `src/identity.js`, `group.js`, `pairing.js`, `pairing-crypto.js`, `wire.js` |
| Discovery and link selection | `src/discovery.js`, `links.js`; `adb.js` / `adb-guide.js` handle Android helpers and setup guidance |
| Permission checks and control direction | `src/permission-policy.js`, `consent.js`, `permissions.js`, `access.js`, plus lease management in `service.js` |
| Cross-screen input | `src/master.js`, `edge.js`, `input-queue.js`, `quic-motion.js` |
| Video and adaptation | `src/video.js`, `video-wire.js`, `video-codec.js`, `adaptive-video.js`, `frame-rate.js` |
| QUIC / WebRTC integration | `src/quic.js`, `quic-native.js`, `rtc-video.js`, and `native/quic/src/lib.rs` |
| Clipboard, file transfer, and staging | `src/clipboard-sync.js`, `bulk.js`, `staging.js` |
| System operations | `src/native.js` calls `native/windows/Bridge.cs` or `native/macos/Bridge.swift` |
| Desktop UI | `desktop/windows/Main.cs` / `Remote.cs`; `desktop/macos/LanLink.swift` / `Remote.swift` |
| Android sessions and UI | `MainActivity.java`, `LinkService.java`, `TouchpadView.java`, `RemoteFullscreen.java` |
| Android input and video | `ShellAgent.java`, `ShellChannel.java`, `VirtualHid.java`, `VideoHost.java`, `SharedVideoSource.java`, `VideoPlayer.java` |
| Android files and transports | `StagingFiles.java`, `GroupClipboard.java`, `BulkTransfer.java`, `QuicManager.java`, `RtcVideo.java` |

JavaScript filenames with an omitted prefix in the same row are under `src/`. Android filenames are under `android/app/src/main/java/com/lanlink/app/`.

<a id="configuration"></a>
## Configuration and networking

Desktop clients store identity, settings, and received data in **`.lanlink/`** under the user's home directory by default. Android uses private application storage. Use desktop `--data` to select a separate data directory, for example:

```powershell
.\LanLink.exe --data "D:\LanLinkData"
```

Development services also accept `--port`, `--no-discovery`, and `--simulate`. The last option uses simulated system capabilities and cannot validate real input or capture behavior. Text clipboard history stays in memory and can be replenished from online peers after a restart; staging manifests and completed received files are persisted.

| Purpose | Default port / behavior |
| --- | --- |
| Base encrypted control connection | TCP `45831` |
| Group discovery | UDP `45832`, IPv4 broadcast |
| Temporary pairing discovery | UDP `45833`, followed by a temporary TCP port |
| Member updates and group recovery | UDP `45834` |
| QUIC / WebRTC media | Dynamic UDP ports negotiated over an authenticated connection |
| Separate TCP video / files | Dynamic TCP ports negotiated over an authenticated connection |
| Development HTTP console | Enabled only by `npm run dev:http`; defaults to `127.0.0.1:45830` |

**Allowing only the fixed ports does not cover every transport.** Prefer application-level firewall rules on a private LAN, and check guest-network isolation, AP isolation, and broadcast restrictions. Normal native desktop startup does not expose an HTTP console.

<a id="faq"></a>
## Troubleshooting

| Problem | What to check |
| --- | --- |
| `npm start` says to build first | Run the platform packaging script. The launcher looks for a `dist/` package matching the version in `package.json`. |
| Devices are missing or pairing fails | Keep both clients online and the invitation window open, and use the current code. Check the firewall, broadcasts, and network isolation. A known address can be connected manually, but authentication still applies. |
| Android is no longer controllable after reboot | Reconnect a trusted debugging computer to recover the helper, or restore the Root helper on a rooted phone. Saved desktop records do not replace Android's current system authorization. |
| Does another computer need USB if the helper is already ready? | A group computer can reuse the running helper over its encrypted connection. Establishing that computer's own USB debugging trust still requires confirmation on the phone. |
| Android reports incomplete background setup | Open Settings → Enhanced background activity. A successful ADB, Shizuku, or Root connection enables the defaults unless you previously opted out. Check notifications, battery optimization and background restrictions. Restart normally to verify startup. After power loss or a missed shutdown notification, open LanLink manually. Restore the authorized helper if needed. |
| Android's clipboard stops updating in the background | Check ADB or Shizuku running as Shell. If only a Root connection is available, bring LanLink to the foreground to sync. |
| Control connects but no video appears | Check screen permission, capture readiness, FFmpeg / codec availability, and media ports separately. Input access does not imply screen access. |
| Sent files do not appear in the recipient's clipboard | Send files uses the separate staging area. Open the desktop staging page or Android Control Center to view and save them. |
| macOS packaging says the build already exists | The script prevents overwriting its output directory. Preserve or move the old build before retrying. |

<a id="limitations"></a>
## Current limitations

- **Networking and platforms:** designed for directly reachable IPv4 LAN peers, with no public relay, internet NAT traversal, or cloud account. USB assistance still requires the LAN connection. An ordinary cable between computers is usable only if the operating system exposes an IP network interface.
- **Control topology:** edge layouts use four directions around a primary device. Desktop operation uses the primary display, without arbitrary multi-monitor stitching. A target accepts one input owner at a time; a device cannot control a third device while it is being controlled or viewed.
- **Remote media** supports adaptive H.264 and JPEG. Android media forwarding leaves alarms, ringtones and notifications on the phone. HDR, FEC and fully zero-copy processing are unavailable. Frame rate and latency vary by device and network.
- **Files:** staging supports up to 100 top-level items per share, 1,000 files and directories per folder item, and 200 received items. Directory structure and empty folders are preserved; symbolic links and special files are unsupported.
- **Transfer recovery:** bounded retries can resume from verified, written offsets within the current task. Persistent resume across application restarts is not implemented. Saving successfully removes the received staging item while preserving the sender's original files.
- **Clipboard:** text and files are supported; HTML rich text, bitmap clipboard data, and cut/delete semantics are not. Images can be shared as files. The destination application must support the relevant paste format.
- **System permissions:** UAC secure desktops, lock screens, protected content, and vendor debugging restrictions may block input or capture. LanLink cannot silently grant system permissions. Offline devices also need to encounter a member holding an update before learning about removal or group dissolution.

<a id="development"></a>
## Development, testing, and contributions

Run the standard checks from the repository root:

```sh
npm run check
npm test
```

`check` validates JavaScript syntax and Android permission definitions. `npm test` covers identity, protocols, permissions, control conflicts, transport, staging, and recovery. Some integration tests need loopback listeners; native-library and platform-specific tests may be skipped depending on the environment.

On Windows / macOS, you can also check whether the native bridge is available. On macOS, build the package first or run `sh native/macos/build.sh` to build the bridge separately:

```sh
node scripts/native-smoke.js
```

This script loads the system bridge, reads its capabilities, and resets the input mode to local. It does not send keyboard or mouse events, capture the screen, read the clipboard, or shut down a device.

The macOS UI test requires a logged-in graphical session and can be enabled explicitly:

```sh
LANLINK_MAC_UI_TESTS=1 node --test tests/mac-remote.test.js
```

To inspect the collaboration service, start the local HTTP development console with simulated system capabilities and open the full URL printed in the terminal:

```sh
npm run dev:http -- --simulate --data .tools/dev-profile
```

Preview, test, and build the standalone website:

```sh
npm --prefix website run dev
npm --prefix website test
npm --prefix website run build
```

The preview runs at `http://127.0.0.1:4173`; output goes to `website/dist/`. The website currently includes Simplified Chinese, Traditional Chinese, English, Japanese, German, and French. This is separate from language support in the native clients. See the [website source guide](https://github.com/lokey-t/lanlink/blob/main/website/README.md).

When opening an [issue](https://github.com/lokey-t/lanlink/issues), include both client versions, operating systems, device roles, the network / USB path, reproduction steps, expected and actual behavior, and relevant redacted logs. Do not attach group secrets, private keys, pairing codes, or a full configuration directory.

Suggestions and [pull requests](https://github.com/lokey-t/lanlink/pulls) are welcome. Keep changes focused: explain compatibility fallbacks and permission implications for protocol changes, record actual test environments for platform features, and keep both READMEs in sync for documentation changes.

<a id="validation"></a>
## Validation status

These are **results already recorded in the repository**, not a claim that all three platforms were retested while writing this README.

| Report | Covered | Does not establish |
| --- | --- | --- |
| [Android pointer tests](docs/ANDROID-POINTER-2026-12-20.md) · [Rust core benchmarks](docs/RUST-CORE.md) | Windows and Android 15 emulator pointer tests, Windows processing benchmarks | Physical phone latency, real Wi-Fi or game performance |
| [2026-10-09 · 0.3.46 reliability fixes](docs/FIXES-0.3.46-2026-10-09.md) | All 223 regression cases exercised: 221 passed by default, two UI cases passed separately; live Mac UI and isolated Android integration; full Windows cross-compilation and 35 C# assertions | Live Windows WPF, physical-phone poor networks and long-duration testing |
| [2026-10-09 · 0.3.45 multi-device and poor-network changes](docs/MULTI-DEVICE-VALIDATION-2026-10-09.md) | 196 regression cases: 195 passed, 0 failed, 1 Mac UI test skipped by default and passed when enabled separately; Mac app / bridge builds, bundled runtime startup and shutdown; multi-service and adaptation tests | Four physical devices working together; a fresh Windows WPF build for these changes; weak-network or long-running physical-phone testing |
| [2026-10-08 · Mac / Android remote control](docs/REMOTE-CONTROL-VALIDATION-2026-10-08.md) | Real Mac modules with an Android 14 emulator: input, H.264, reverse-direction video, and auxiliary-link fallback | Every vendor ROM or long-running physical mouse use; the focused script's exit cleanup did not pass |
| [2026-10-07 · initial macOS build](docs/MACOS-VALIDATION-2026-10-07.md) | Apple Silicon native build, packaging, signature verification, and basic UI | Intel Macs, Apple notarization, or full three-platform acceptance |

See [VALIDATION.md](docs/VALIDATION.md) for historical Windows / Android results and [ACCEPTANCE.md](docs/ACCEPTANCE.md) for physical-device checks. Older documents retain their original context. For current group trust defaults, available transports, and build behavior, use this README, the current source, and newer validation reports.

<a id="documentation"></a>
## Further reading

The detailed guides and historical release notes are currently primarily in Chinese. The Chinese project overview is [README.md](README.md).

| Document | Contents |
| --- | --- |
| [Architecture and protocol](docs/ARCHITECTURE.md) | Authentication, discovery, message formats, permissions, and security boundaries |
| [Groups and membership](docs/GROUPS.md) | Member removal, key rotation, dissolution, and offline-member recovery |
| [QUIC transport](docs/QUIC.md) | Reliable streams, Datagrams, ticket authentication, and fallback |
| [Video streaming](docs/STREAMING.md) | Codecs, keyframe recovery, WebRTC / TCP, and adaptation |
| [Cable and network cooperation](docs/DUAL-LINK.md) | USB / second IP path selection, recovery, and limitations |
| [File staging](docs/FILE-STAGING.md) | System sharing, cross-screen dragging, storage, and transfer lifecycle |
| [Android control](docs/ANDROID-CONTROL.md) | ADB / Root helpers, input, and platform permissions |
| [Android Studio setup](docs/ANDROID-STUDIO.md) | SDK setup, building, installation, and device debugging |
| [Acceptance checklist](docs/ACCEPTANCE.md) | Physical-device feature and permission checks |
| [Changelog](CHANGELOG.md) | Historical feature changes preserved from the original README |

<a id="license"></a>
## Licensing and third-party components

LanLink's project source code is licensed under the [GNU General Public License, version 3](LICENSE) (`GPL-3.0-only`). Third-party components are governed by their respective licenses.

LanLink uses quiche / BoringSSL, Koffi, werift, Android WebRTC, FFmpeg, qrcode-generator, and ZXing. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for component sources, licenses, and distribution requirements. Preserve the corresponding license notices and source / build information when packaging.

The updater supports automatic checks on all three platforms, separate deltas for each target, and full-download fallback. See [update publishing instructions](docs/updates.md).
