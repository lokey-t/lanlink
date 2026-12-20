# LanLink agent notes

## Permissions for every new collaboration feature

- Follow the device → OS → app switch → per-device permission → feature model in docs/ARCHITECTURE.md. Declare requirements in src/permission-policy.js first. Regenerate Android with node scripts/permission-policy.js and run npm run check. Do not add per-feature grant stores.
- Preflight the specific feature, name the target and missing permissions, then enforce again on the resource owner. Recheck live sessions and stop affected operations on revocation. Treat recovery, reconnection, Root and device approval as independent of app switches.
- Authenticated group members default to trusted, including speaker forwarding (audio). Microphone takeover (microphone) requires a separate first decision. Both permissions are outbound, checked at the source for the actual recipient. Never require a reverse grant to receive, and preserve old playback refusals until explicitly lifted. Keep explicit denials, saved grants and directional differences across migration and reconnect. Test each required capability missing, mixed legacy records, first use, persistence, and mid-session revocation on all affected platforms.

## Build / verify

- Windows desktop: `powershell -ExecutionPolicy Bypass -File desktop\windows\build.ps1 [-Output path\LanLink.exe]` (uses .NET Framework `csc.exe`).
- Core: `npm test`, `npm run check`. Set `LANLINK_FFMPEG` to an absolute `ffmpeg` path to run the codec tests and `node scripts/video-smoke.js [--quic|--rtc]`.
- Windows UI self-test: `LanLink.exe --self-test --data <dir>` inside a packaged layout (copy `dist/LanLink-<version>-windows-x64`, then replace `LanLink.exe` and `src/`).
- Android compile: in `android/`, `gradlew.bat --no-daemon --offline :app:compileDebugJavaWithJavac` with `JAVA_HOME=.tools/jdk/<jdk>` and `GRADLE_USER_HOME=.tools/gradle-home`.
- macOS (on a Mac): `xcrun swiftc -typecheck -swift-version 5 -target arm64-apple-macos14.0 desktop/macos/*.swift`, the same for `native/macos/*.swift`, and `LANLINK_MAC_UI_TESTS=1 node --test tests/mac-remote.test.js` in a logged-in session. The Dock and UX probes need the foreground and fail over SSH.
- Video bitrate ranges and the `maxBitrate` negotiation are duplicated in `src/adaptive-video.js`, Android `AdaptiveVideo.java` and `native/macos/StreamVideo.swift`; change them together.
- The shell in this workspace is PowerShell; source files are UTF-8 without BOM — read them with `-Encoding UTF8`.

## Shared UI design tokens (Windows / macOS / Android)

Keep the three native apps on the same palette. Windows maps the light hex below to its dark value in
`desktop/windows/Theme.cs` (`DarkPalette`); macOS uses `Palette` in `desktop/macos/LanLink.swift`;
Android uses `Ui` in `android/app/src/main/java/com/lanlink/app/Ui.java`.

| Token | Light | Dark | Use |
|---|---|---|---|
| accent | `#5B6BD5` | `#A9B4F5` | primary actions, selection, focus, links |
| accentHover | `#4E5DC4` | `#B8C1F7` | primary hover |
| accentPressed | `#4453B5` | `#C6CDF9` | primary pressed |
| accentSoft | `#ECEEFC` | `#2E3456` | soft buttons, selected rows, hover |
| accentSoftPressed | `#E1E4FA` | `#383F66` | soft pressed / selected nav |
| accentLine | `#C7CDF2` | `#4A5285` | selected borders |
| onAccent | `#FFFFFF` | `#141B27` | text on accent |
| master | `#7B70C5` | `#B3A8F0` | layout master device marker only |
| ink | `#202C43` | `#E4EAF4` | primary text |
| muted | `#65748B` | `#A8B5CA` | secondary text (>= 4.5:1 on card) |
| line | `#DFE5EF` | `#3B4960` | borders, dividers |
| card | `#FFFFFF` | `#222C3C` | cards, inputs |
| canvas | `#F1F5FC` | `#111722` | window background (desktop) |
| surface | `#F9FBFE` | `#171E2B` | sidebar / secondary surface |
| success / soft | `#2F8566` / `#E3F3ED` | `#7AC6A6` / `#203E36` | online, granted |
| warning / soft | `#9A6E1F` / `#FBF1DE` | `#E0B865` / `#3D3420` | not ready, limited |
| danger / soft | `#C04A5C` / `#FBE9EC` | `#EF96A5` / `#45262E` | errors, unauthorized |

Radius scale: control 10, card 16, large surface 20, sheet / phone card 24.
Do not introduce new near-duplicate greys or blues; reuse a token instead.
