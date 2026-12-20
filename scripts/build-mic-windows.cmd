@echo off
setlocal
cd /d "%~dp0.."
if exist ".tools\quic-buildtools\VC\Auxiliary\Build\vcvars64.bat" call .tools\quic-buildtools\VC\Auxiliary\Build\vcvars64.bat >nul
if exist ".tools\quic-bootstrap\rustup\toolchains\stable-x86_64-pc-windows-msvc\bin\rustc.exe" set "PATH=%cd%\.tools\quic-bootstrap\rustup\toolchains\stable-x86_64-pc-windows-msvc\bin;%PATH%"
if not defined WDK_ROOT if exist ".tools\vmic\c\Include" set "WDK_ROOT=%cd%\.tools\vmic\c"
if not defined WDK_ROOT set "WDK_ROOT=%WindowsSdkDir%"
if not defined WDK_VERSION set "WDK_VERSION=10.0.26100.0"
set "km=%WDK_ROOT%\Include\%WDK_VERSION%\km"
set "libs=%WDK_ROOT%\Lib\%WDK_VERSION%\km\x64"
set "src=native\virtual-mic"
set "obj=.tools\vmic\obj"
set "out=dist\virtual-mic\windows-x64"
if not exist "%obj%" mkdir "%obj%"
if not exist "%out%" mkdir "%out%"
cargo test --target-dir "%obj%\tests" --manifest-path "%src%\Cargo.toml" --locked --offline || exit /b 1
rustc --target x86_64-pc-windows-msvc --edition 2021 --crate-type lib --emit=obj -C panic=abort -C no-redzone=yes -O "%src%\src\lib.rs" -o "%obj%\mic.obj" || exit /b 1
cl /nologo /W4 /WX /O2 /Fo"%obj%\probe.obj" /Fe"%obj%\probe.exe" "%src%\windows\probe.cpp" "%obj%\mic.obj" || exit /b 1
"%obj%\probe.exe" || exit /b 1
cl /nologo /std:c++17 /c /kernel /Zl /O2 /W4 /GS /GR- /D_AMD64_ /DAMD64 /D_WIN64 /D_WIN32_WINNT=0x0A00 /DNTDDI_VERSION=0x0A000008 /I"%km%" /I"%km%\crt" /Fo"%obj%\driver.obj" "%src%\windows\driver.cpp" || exit /b 1
link /nologo /driver /subsystem:native /entry:GsDriverEntry /kernel /nodefaultlib /dynamicbase /nxcompat /machine:x64 /release /out:"%out%\LanLinkMic.sys" "%obj%\driver.obj" "%obj%\mic.obj" /libpath:"%libs%" ntoskrnl.lib hal.lib portcls.lib ks.lib BufferOverflowFastFailK.lib || exit /b 1
copy /y "%src%\windows\LanLinkMic.inf" "%out%\" >nul || exit /b 1
"%WDK_ROOT%\tools\%WDK_VERSION%\x64\infverif.exe" /w "%out%\LanLinkMic.inf" || exit /b 1
"%WDK_ROOT%\bin\%WDK_VERSION%\x86\Inf2Cat.exe" /driver:"%out%" /os:10_VB_X64,10_GE_X64 || exit /b 1
echo Unsigned development build only. No driver installed.
