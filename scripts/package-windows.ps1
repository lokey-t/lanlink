param([string]$NodeRuntime = '', [string]$VideoRuntime = '', [switch]$NoZip, [string]$AdbRuntime = $env:LANLINK_ADB_DIST)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$version = (Get-Content (Join-Path $root 'package.json') -Raw | ConvertFrom-Json).version
if (-not $NodeRuntime) { $NodeRuntime = Split-Path (Get-Command node).Source }
$runtime = (Resolve-Path $NodeRuntime).Path
if ($AdbRuntime) {
    $AdbRuntime = (Resolve-Path -LiteralPath $AdbRuntime).Path
    foreach ($file in @('adb.exe', 'NOTICE')) {
        if (!(Test-Path -LiteralPath (Join-Path $AdbRuntime $file) -PathType Leaf)) { throw "ADB runtime is missing $file" }
    }
}
& node (Join-Path $root 'scripts/build-info.js')
if ($LASTEXITCODE -ne 0) { throw 'Build identity generation failed' }
if (-not (Test-Path -LiteralPath (Join-Path $runtime 'node.exe'))) { throw 'Node runtime missing' }
if (-not (Test-Path -LiteralPath (Join-Path $root 'node_modules/werift/package.json'))) {throw 'Run npm ci --ignore-scripts before packaging the WebRTC dependencies.'}
$output = Join-Path $root "dist/LanLink-$version-windows-x64"
if (Test-Path -LiteralPath $output) { throw 'Output already exists; preserve the previous build before rebuilding.' }
& node (Join-Path $root 'scripts/build-audio.js')
if ($LASTEXITCODE -ne 0) { throw 'Rust audio engine build failed' }
& node (Join-Path $root 'scripts/build-core.js')
if ($LASTEXITCODE -ne 0) { throw 'Rust desktop core build failed' }
$license = @((Join-Path $runtime 'NODE-LICENSE'), (Join-Path $runtime 'LICENSE'), (Join-Path $runtime '../LICENSE')) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $license) { throw 'Node license missing: use a complete official runtime directory.' }
New-Item -ItemType Directory -Force (Join-Path $output 'runtime') | Out-Null
Copy-Item -LiteralPath (Join-Path $root 'native/audio-engine/target/release/lanlink_audio.dll') -Destination (Join-Path $output 'runtime/lanlink_audio.dll')
foreach ($name in @('lanlink_core.dll','lanlink-video.exe','lanlink-capture.exe')) {
    Copy-Item -LiteralPath (Join-Path $root "native/core/target/release/$name") -Destination (Join-Path $output "runtime/$name")
}
Copy-Item -LiteralPath (Join-Path $runtime 'node.exe') -Destination (Join-Path $output 'runtime/node.exe')
Copy-Item -LiteralPath $license -Destination (Join-Path $output 'runtime/NODE-LICENSE')
if ($AdbRuntime) {
    Copy-Item -LiteralPath $AdbRuntime -Destination (Join-Path $output 'runtime/platform-tools') -Recurse
}
if ($VideoRuntime) {
    $video = (Resolve-Path $VideoRuntime).Path
    foreach ($file in @('bin/ffmpeg.exe', 'LICENSE.txt')) { if (-not (Test-Path -LiteralPath (Join-Path $video $file))) { throw "Video runtime missing $file" } }
    Copy-Item -LiteralPath (Join-Path $video 'bin/ffmpeg.exe') -Destination (Join-Path $output 'runtime/ffmpeg.exe')
    Copy-Item -LiteralPath (Join-Path $video 'LICENSE.txt') -Destination (Join-Path $output 'runtime/FFMPEG-LICENSE.txt')
    if (Test-Path -LiteralPath (Join-Path $root 'vendor/ffmpeg')) { Copy-Item -LiteralPath (Join-Path $root 'vendor/ffmpeg') -Destination (Join-Path $output 'runtime/ffmpeg-notices') -Recurse }
}
foreach ($name in @('src','vendor','docs')) { Copy-Item -LiteralPath (Join-Path $root $name) -Destination $output -Recurse }
& node (Join-Path $root 'scripts/package-node-modules.js') $output 'win32_x64'
if ($LASTEXITCODE -ne 0) { throw 'Runtime dependency packaging failed' }
New-Item -ItemType Directory -Force (Join-Path $output 'native/quic') | Out-Null
$hidProject = Join-Path $root 'native/windows/Hid/LanLinkHid.csproj'
$hidBuild = Join-Path $root '.tools/windows-hid-build'
$hidPackages = Join-Path $hidBuild 'packages'
$hidOutput = Join-Path $output 'runtime/hid'
# Keep the self-contained HID helper small enough for the desktop update format.
& dotnet publish $hidProject -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:EnableCompressionInSingleFile=true -p:DebugType=None --artifacts-path $hidBuild "-p:RestorePackagesPath=$hidPackages" -o $hidOutput
if ($LASTEXITCODE -ne 0) { throw 'Windows Bluetooth HID build failed. Install the .NET 8 SDK.' }
$hidAssets = Get-Content (Join-Path $hidBuild 'obj/LanLinkHid/project.assets.json') -Raw | ConvertFrom-Json
$hidFramework = $hidAssets.project.frameworks.PSObject.Properties | Select-Object -First 1
$hidRuntime = $hidFramework.Value.downloadDependencies | Where-Object { $_.name -eq 'Microsoft.NETCore.App.Runtime.win-x64' } | Select-Object -First 1
if (!$hidRuntime -or $hidRuntime.version -notmatch '^\[([^,]+),') { throw 'Could not identify the Windows HID runtime license.' }
$hidRuntimePath = Join-Path $hidPackages ('microsoft.netcore.app.runtime.win-x64/' + $Matches[1])
foreach ($file in @('LICENSE.TXT','THIRD-PARTY-NOTICES.TXT')) {
    Copy-Item -LiteralPath (Join-Path $hidRuntimePath $file) -Destination (Join-Path $hidOutput ".NET-$file")
}
Copy-Item -LiteralPath (Join-Path $root 'native/macos') -Destination (Join-Path $output 'native') -Recurse
New-Item -ItemType Directory -Force (Join-Path $output 'native/windows') | Out-Null
foreach($name in @('bridge.ps1','Bridge.cs','BridgeWork.cs','audio.ps1','Audio.cs')) {
    Copy-Item -LiteralPath (Join-Path $root "native/windows/$name") -Destination (Join-Path $output 'native/windows')
}
foreach($name in @('src','Cargo.toml','Cargo.lock')){Copy-Item -LiteralPath (Join-Path $root "native/quic/$name") -Destination (Join-Path $output 'native/quic') -Recurse}
$quicDll=Join-Path $root 'native/quic/target/release/lanlink_quic.dll'
if(!(Test-Path -LiteralPath $quicDll)){throw 'Build the QUIC native library before packaging.'}
Copy-Item -LiteralPath $quicDll -Destination (Join-Path $output 'runtime/lanlink_quic.dll')
if ($env:LANLINK_MIC_DIST) {
    $mic = Join-Path $output 'runtime/virtual-mic'
    New-Item -ItemType Directory -Force $mic | Out-Null
    $catalog = Join-Path $env:LANLINK_MIC_DIST 'LanLinkMic.cat'
    foreach ($file in @('LanLinkMic.inf','LanLinkMic.sys')) {
        $source = Join-Path $env:LANLINK_MIC_DIST $file
        & signtool.exe verify /kp /c $catalog $source
        if ($LASTEXITCODE -ne 0) { throw "Invalid microphone driver signature for $file" }
        Copy-Item -LiteralPath $source -Destination $mic
    }
    Copy-Item -LiteralPath $catalog -Destination $mic
}
New-Item -ItemType Directory -Force (Join-Path $output 'desktop/windows') | Out-Null
Copy-Item -LiteralPath (Join-Path $root 'desktop/windows/Theme.xaml') -Destination (Join-Path $output 'desktop/windows/Theme.xaml')
foreach ($name in @('build-info.json','package.json','package-lock.json','README.md','README.en.md','CHANGELOG.md','THIRD_PARTY_NOTICES.md')) { Copy-Item -LiteralPath (Join-Path $root $name) -Destination $output }
& (Join-Path $root 'desktop/windows/build.ps1') -Output "dist/LanLink-$version-windows-x64/LanLink.exe"
if (-not $NoZip) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::CreateFromDirectory($output,"$output.zip")
    Get-Item -LiteralPath "$output.zip" | Select-Object FullName,Length
    Get-FileHash -LiteralPath "$output.zip" -Algorithm SHA256
}
