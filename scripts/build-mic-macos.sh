#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
src=native/virtual-mic
out=${1:-dist/virtual-mic}
driver="$out/LanLinkMic.driver"
mkdir -p "$driver/Contents/MacOS"
cp "$src/macos/Info.plist" "$driver/Contents/"
plutil -lint "$driver/Contents/Info.plist"
rustc --edition 2021 --crate-type lib --emit=obj -C panic=abort -O "$src/src/lib.rs" -o "$out/mic.o"
xcrun clang -std=c11 -Wall -Werror -O2 -bundle "$src/macos/hal.c" "$out/mic.o" \
  -framework CoreFoundation -framework CoreAudio -o "$driver/Contents/MacOS/LanLinkMic"
if [ -n "${LANLINK_MIC_INSTALLER_IDENTITY:-}" ]; then
  codesign --force --options runtime --timestamp --sign "${LANLINK_MIC_IDENTITY:?}" "$driver"
else
  codesign --force --sign "${LANLINK_MIC_IDENTITY:--}" "$driver"
fi
codesign --verify --strict "$driver"
xcrun clang -std=c11 -Wall -Werror "$src/macos/probe.c" -framework CoreFoundation -framework CoreAudio -o "$out/probe"
"$out/probe" "$driver/Contents/MacOS/LanLinkMic"
# The app opens the package only on explicit request. The system installer
# handles authorization. Never write to system HAL paths during a build.
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
ditto "$driver" "$stage/LanLinkMic.driver"
set -- --root "$stage" --identifier com.lanlink.virtualmic.pkg --version 0.1.0 \
  --install-location /Library/Audio/Plug-Ins/HAL --ownership recommended
if [ -n "${LANLINK_MIC_INSTALLER_IDENTITY:-}" ]; then
  set -- "$@" --sign "$LANLINK_MIC_INSTALLER_IDENTITY" --timestamp
fi
pkgbuild "$@" "$out/LanLinkMic.pkg"
