#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
VERSION=$(node -p "JSON.parse(require('fs').readFileSync('package.json')).version")
SIGN_IDENTITY=${LANLINK_MAC_SIGN_IDENTITY:-self-signed}
NOTARY_PROFILE=${LANLINK_MAC_NOTARY_PROFILE:-}
if [ "$SIGN_IDENTITY" = self-signed ] || [ "$SIGN_IDENTITY" = "-" ]; then
  if [ -n "$NOTARY_PROFILE" ]; then
    echo 'Set LANLINK_MAC_SIGN_IDENTITY to a Developer ID Application identity'; exit 1
  fi
elif [ -z "$NOTARY_PROFILE" ]; then
  echo 'Set LANLINK_MAC_NOTARY_PROFILE for Developer ID builds'; exit 1
fi
if [ "$SIGN_IDENTITY" = self-signed ]; then
  pin="$HOME/Library/Application Support/LanLink Signing/identity"
  if [ ! -f "$pin" ]; then
    echo 'Run sh scripts/setup-macos-signing.sh once, or restore the original signing identity and fingerprint.' >&2
    exit 1
  fi
  SIGN_IDENTITY=$(cat "$pin")
  case "$SIGN_IDENTITY" in *[!0-9A-Fa-f]*) echo 'Invalid signing fingerprint'; exit 1;; esac
  if [ "${#SIGN_IDENTITY}" != 40 ] || ! security find-identity -p codesigning | awk -v pin="$SIGN_IDENTITY" 'toupper($2)==toupper(pin) {found=1} END {exit !found}'; then
    echo 'Restore the pinned LanLink certificate and private key in Keychain Access.' >&2
    exit 1
  fi
fi
case "$(uname -m)" in arm64) ARCH=arm64;; x86_64) ARCH=x64;; *) echo 'Unsupported architecture'; exit 1;; esac
# Extract an official Node.js 22+ distribution for this Mac before building.
if [ -z "${LANLINK_NODE_DIST:-}" ]; then echo 'Set LANLINK_NODE_DIST to an extracted official Node.js distribution'; exit 1; fi
test -x "$LANLINK_NODE_DIST/bin/node"
test -f "$LANLINK_NODE_DIST/LICENSE"
test -f node_modules/werift/package.json || { echo 'Run npm ci --ignore-scripts before packaging'; exit 1; }
if [ -n "${LANLINK_ADB_DIST:-}" ]; then
  test -x "$LANLINK_ADB_DIST/adb" || { echo 'ADB runtime is missing executable adb'; exit 1; }
  test -f "$LANLINK_ADB_DIST/NOTICE" || { echo 'ADB runtime is missing NOTICE'; exit 1; }
fi
"$LANLINK_NODE_DIST/bin/node" -e 'if(Number(process.versions.node.split(".")[0])<22)process.exit(1)'
DEST="${LANLINK_PACKAGE_DIR:-$(pwd)/dist/LanLink-$VERSION-macos-$ARCH}"
BUNDLE="$DEST/LanLink.app"
if [ -e "$DEST" ]; then echo 'Build already exists'; exit 1; fi
# Older custom runtimes can decode JPEG but lack the rawvideo encoder/muxer.
# Check the actual BGRA output before creating a bundle or signing anything.
if [ -z "${LANLINK_FFMPEG_DIST:-}" ]; then
  sh scripts/build-video-macos.sh
  LANLINK_FFMPEG_DIST="$(pwd)/.tools/video-macos-dist"
fi
test -x "$LANLINK_FFMPEG_DIST/bin/ffmpeg"
test -f "$LANLINK_FFMPEG_DIST/LICENSE.txt"
if ! "$LANLINK_FFMPEG_DIST/bin/ffmpeg" -hide_banner -loglevel error -f lavfi \
    -i color=size=16x16 -frames:v 1 -vf scale=16:16:flags=fast_bilinear \
    -pix_fmt bgra -c:v rawvideo -threads:v 1 -f rawvideo pipe:1 >/dev/null; then
  echo 'FFmpeg cannot output BGRA rawvideo. Unset LANLINK_FFMPEG_DIST to rebuild the bundled runtime.' >&2
  exit 1
fi
node scripts/icon.js
node scripts/build-info.js
sh native/macos/build.sh
sh scripts/build-quic-macos.sh
node scripts/build-audio.js
node scripts/build-core.js
mkdir -p "$BUNDLE/Contents/MacOS" "$BUNDLE/Contents/Resources/runtime"
cp native/audio-engine/target/release/liblanlink_audio.dylib "$BUNDLE/Contents/Resources/runtime/"
cp native/core/target/release/liblanlink_core.dylib "$BUNDLE/Contents/Resources/runtime/"
codesign --force --sign - "$BUNDLE/Contents/Resources/runtime/liblanlink_core.dylib"
codesign --force --sign - "$BUNDLE/Contents/Resources/runtime/liblanlink_audio.dylib"
if [ -z "$NOTARY_PROFILE" ] || [ -n "${LANLINK_MIC_INSTALLER_IDENTITY:-}" ]; then
  LANLINK_MIC_IDENTITY="$SIGN_IDENTITY" sh scripts/build-mic-macos.sh
  cp dist/virtual-mic/LanLinkMic.pkg "$BUNDLE/Contents/Resources/"
else
  echo 'Skipping optional microphone package. Set LANLINK_MIC_INSTALLER_IDENTITY to include it.' >&2
fi
xcrun swiftc -O -swift-version 5 -target "$(uname -m)-apple-macos14.0" -framework AppKit -framework SwiftUI -framework ServiceManagement desktop/macos/LanLink.swift desktop/macos/SharedLayout.swift desktop/macos/Localization.swift desktop/macos/SingleInstance.swift desktop/macos/Remote.swift desktop/macos/AdbGuide.swift desktop/macos/Staging.swift desktop/macos/ConnectionQuality.swift desktop/macos/AudioSharing.swift -o "$BUNDLE/Contents/MacOS/LanLink"
for name in src vendor; do cp -R "$name" "$BUNDLE/Contents/Resources/"; done
node scripts/package-node-modules.js "$BUNDLE/Contents/Resources" "darwin_$ARCH"
mkdir -p "$BUNDLE/Contents/Library/LaunchAgents"
cp desktop/macos/com.lanlink.login.plist "$BUNDLE/Contents/Library/LaunchAgents/"
cp assets/icons/LanLink.icns assets/icons/MenuBarTemplate.png assets/icons/MenuBarTemplate@2x.png "$BUNDLE/Contents/Resources/"
mkdir -p "$BUNDLE/Contents/Resources/native/quic"
cp -R native/macos native/windows "$BUNDLE/Contents/Resources/native/"
cp -R native/quic/src native/quic/Cargo.toml native/quic/Cargo.lock "$BUNDLE/Contents/Resources/native/quic/"
cp runtime/liblanlink_quic.dylib "$BUNDLE/Contents/Resources/runtime/"
cp build-info.json package.json package-lock.json "$BUNDLE/Contents/Resources/"
cp "$LANLINK_NODE_DIST/bin/node" "$BUNDLE/Contents/Resources/runtime/node"
cp "$LANLINK_NODE_DIST/LICENSE" "$BUNDLE/Contents/Resources/runtime/NODE-LICENSE"
if [ -n "${LANLINK_ADB_DIST:-}" ]; then
  cp -R "$LANLINK_ADB_DIST" "$BUNDLE/Contents/Resources/runtime/platform-tools"
fi
mkdir -p "$BUNDLE/Contents/Resources/runtime/video/bin"
cp "$LANLINK_FFMPEG_DIST/bin/ffmpeg" "$BUNDLE/Contents/Resources/runtime/video/bin/ffmpeg"
cp "$LANLINK_FFMPEG_DIST/LICENSE.txt" "$BUNDLE/Contents/Resources/runtime/FFMPEG-LICENSE.txt"
for library in "$LANLINK_FFMPEG_DIST"/lib/*.dylib; do
  if [ -f "$library" ]; then mkdir -p "$BUNDLE/Contents/Resources/runtime/video/lib"; cp "$library" "$BUNDLE/Contents/Resources/runtime/video/lib/"; fi
done
if [ -d "$LANLINK_FFMPEG_DIST/notices" ]; then cp -R "$LANLINK_FFMPEG_DIST/notices" "$BUNDLE/Contents/Resources/runtime/video/"; fi
cat > "$BUNDLE/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>com.lanlink.native</string>
<key>CFBundleDevelopmentRegion</key><string>en</string>
<key>CFBundleLocalizations</key><array><string>zh-Hans</string><string>zh-Hant</string><string>en</string><string>ja</string><string>ko</string><string>de</string><string>fr</string><string>es</string><string>pt</string><string>it</string><string>ru</string></array>
<key>LanLinkInstanceProtocol</key><integer>1</integer>
<key>CFBundleName</key><string>LanLink</string>
<key>NSBluetoothAlwaysUsageDescription</key><string>LanLink uses Bluetooth to share your keyboard and mouse with targets you bind.</string>
<key>NSMicrophoneUsageDescription</key><string>Share this microphone with a device you explicitly authorize.</string>
<key>NSAudioCaptureUsageDescription</key><string>LanLink shares system playback audio with an authorized device.</string>
<key>CFBundleExecutable</key><string>LanLink</string>
<key>CFBundleIconFile</key><string>LanLink</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleVersion</key><string>$VERSION</string>
<key>CFBundleShortVersionString</key><string>$VERSION</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>NSServices</key><array><dict>
<key>NSMenuItem</key><dict><key>default</key><string>分享文件 · LanLink</string></dict>
<key>NSMessage</key><string>shareFiles</string><key>NSPortName</key><string>LanLink</string>
<key>NSSendTypes</key><array><string>NSFilenamesPboardType</string><string>public.file-url</string></array>
</dict></array>
<key>NSHighResolutionCapable</key><true/>
<key>NSAppleEventsUsageDescription</key><string>在用户启用关机权限后执行设备关机。</string>
</dict></plist>
EOF
bridge="$BUNDLE/Contents/Resources/native/macos/LanLinkBridge"
runtime="$BUNDLE/Contents/Resources/runtime/node"
if [ "$SIGN_IDENTITY" = "-" ]; then
  codesign --force --sign - --identifier com.lanlink.native.bridge "$bridge"
  if [ -f "$BUNDLE/Contents/Resources/runtime/platform-tools/adb" ]; then
    find "$BUNDLE/Contents/Resources/runtime/platform-tools" -type f -exec sh -c '
      set -e
      for item do
        case $(file -b "$item") in
          *Mach-O*) codesign --force --sign - "$item";;
        esac
      done
    ' sign-adb {} +
  fi
  if [ -f "$BUNDLE/Contents/Resources/runtime/video/bin/ffmpeg" ]; then
    codesign --force --sign - "$BUNDLE/Contents/Resources/runtime/video/bin/ffmpeg"
  fi
  codesign --force --sign - "$BUNDLE"
elif [ -z "$NOTARY_PROFILE" ]; then
  find "$BUNDLE/Contents/Resources" -type f ! -path "$bridge" -exec sh -c '
    set -e
    identity=$1
    shift
    for item do
      case $(file -b "$item") in
        *Mach-O*) codesign --force --timestamp=none --sign "$identity" "$item";;
      esac
    done
  ' sign-resources "$SIGN_IDENTITY" {} +
  sign_component() {
    requirement="identifier \"$1\" and certificate leaf = H\"$SIGN_IDENTITY\""
    codesign --force --timestamp=none --sign "$SIGN_IDENTITY" --identifier "$1" \
      -r="designated => $requirement" "$2"
    codesign --verify --strict -R="$requirement" "$2"
  }
  sign_component com.lanlink.native.bridge "$bridge"
  sign_component com.lanlink.native "$BUNDLE"
  codesign --verify --deep --strict "$BUNDLE"
else
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  cat > "$work/node-entitlements.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "https://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>com.apple.security.cs.allow-jit</key><true/>
</dict></plist>
EOF
  # Sign the shipped executables and libraries before sealing the application.
  find "$BUNDLE/Contents/Resources" -type f ! -path "$bridge" ! -path "$runtime" -exec sh -c '
    set -e
    identity=$1
    shift
    for item do
      case $(file -b "$item") in
        *Mach-O*) codesign --force --timestamp --options runtime --sign "$identity" "$item";;
      esac
    done
  ' sign-resources "$SIGN_IDENTITY" {} +
  codesign --force --timestamp --options runtime --sign "$SIGN_IDENTITY" --identifier com.lanlink.native.bridge "$bridge"
  codesign --force --timestamp --options runtime --sign "$SIGN_IDENTITY" --entitlements "$work/node-entitlements.plist" "$runtime"
  codesign --force --timestamp --options runtime --sign "$SIGN_IDENTITY" "$BUNDLE"
  codesign --verify --deep --strict "$BUNDLE"
  ditto -c -k --sequesterRsrc --keepParent "$BUNDLE" "$work/LanLink.zip"
  xcrun notarytool submit "$work/LanLink.zip" --keychain-profile "$NOTARY_PROFILE" --wait
  xcrun stapler staple "$BUNDLE"
  xcrun stapler validate "$BUNDLE"
fi
cp README.md README.en.md CHANGELOG.md THIRD_PARTY_NOTICES.md "$DEST/"
cp -R docs "$DEST/"
ditto -c -k --sequesterRsrc --keepParent "$DEST" "$DEST.zip"
ln -s /Applications "$DEST/Applications"
hdiutil create -volname "LanLink $VERSION" -srcfolder "$DEST" -ov -format UDZO "$DEST.dmg"
if [ -n "$NOTARY_PROFILE" ]; then
  xcrun notarytool submit "$DEST.dmg" --keychain-profile "$NOTARY_PROFILE" --wait
  xcrun stapler staple "$DEST.dmg"
  xcrun stapler validate "$DEST.dmg"
  echo "Built $BUNDLE (Developer ID signed and notarized)"
elif [ "$SIGN_IDENTITY" != "-" ]; then
  echo "Built $BUNDLE (self-signed $SIGN_IDENTITY, not notarized)"
else
  echo "Built $BUNDLE (ad-hoc signed, not notarized)"
fi
