#[cfg(windows)]
#[path = "../capture/mod.rs"]
mod capture;

#[cfg(windows)]
fn main() {
    if let Err(error) = capture::run() {
        eprintln!("{error}");
        std::process::exit(1);
    }
}

#[cfg(not(windows))]
fn main() {}
