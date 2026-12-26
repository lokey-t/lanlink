use std::{env, path::PathBuf, process::Command};

fn main() {
    if env::var("CARGO_CFG_TARGET_OS").unwrap() != "windows" {
        return;
    }
    println!("cargo:rerun-if-changed=src/direct.cpp");
    let direct = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("direct.obj");
    let build = Command::new("cl.exe")
        .args(["/nologo", "/O2", "/MT", "/EHsc", "/c", "src/direct.cpp"])
        .arg(format!("/Fo{}", direct.display()))
        .status()
        .expect("build Windows video adapter");
    assert!(build.success());
    println!("cargo:rustc-link-arg-bin=lanlink-video={}", direct.display());
    // Use the same MSVC environment as scripts/build-core-windows.cmd.
    // The SDK contains versioned bitfields and unions. Let cl lay them out.
    println!("cargo:rerun-if-changed=src/capture/nvenc.c");
    println!("cargo:rerun-if-changed=src/capture/nvEncodeAPI.h");
    let obj = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("nvenc.obj");
    let status = Command::new("cl.exe")
        .args(["/nologo", "/O2", "/MT", "/c", "src/capture/nvenc.c"])
        .arg(format!("/Fo{}", obj.display()))
        .status()
        .expect("run scripts/build-core-windows.cmd with MSVC");
    assert!(status.success());
    println!("cargo:rustc-link-arg-bin=lanlink-capture={}", obj.display());
}
