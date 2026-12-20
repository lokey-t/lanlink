@echo off
setlocal
cd /d "%~dp0.."
if exist ".tools\quic-buildtools\VC\Auxiliary\Build\vcvars64.bat" call .tools\quic-buildtools\VC\Auxiliary\Build\vcvars64.bat >nul
if exist ".tools\quic-bootstrap\rustup\toolchains\stable-x86_64-pc-windows-msvc\bin\rustc.exe" set "PATH=%cd%\.tools\quic-bootstrap\rustup\toolchains\stable-x86_64-pc-windows-msvc\bin;%PATH%"
set "RUSTFLAGS=-C target-feature=+crt-static"
cargo build --release --locked --offline --manifest-path native\audio-engine\Cargo.toml || exit /b 1
if /i "%~1"=="test" cargo test --release --locked --offline --manifest-path native\audio-engine\Cargo.toml
exit /b %errorlevel%
