#!/bin/bash
set -euo pipefail

src="$(cd "$(dirname "$0")" && pwd)"
app="${1:?Usage: build.sh /path/to/眼镜纯录屏.app /path/to/adb}"
adb="${2:-$(command -v adb || true)}"
if [[ ! -x "$adb" ]]; then
    echo '找不到 adb，请传入 Android Platform Tools 中的 adb 路径。' >&2
    exit 1
fi

mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$adb" "$app/Contents/Resources/adb"
cat > "$app/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "https://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
    <key>CFBundleIdentifier</key><string>party.xiaoyu.leqi.mac-screen-recorder</string>
    <key>CFBundleExecutable</key><string>LeqiScreenRecorder</string>
    <key>CFBundleName</key><string>眼镜纯录屏</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>0.1.0</string>
    <key>CFBundleVersion</key><string>1</string>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST

xcrun swiftc -O -parse-as-library -target "$(uname -m)-apple-macos13.0" \
    "$src/USBRecorder.swift" "$src/ScreenRecorderApp.swift" -o "$app/Contents/MacOS/LeqiScreenRecorder"
codesign --force --sign - "$app/Contents/Resources/adb"
codesign --force --sign - "$app"
