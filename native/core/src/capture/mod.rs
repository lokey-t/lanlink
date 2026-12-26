//! One synchronous GPU pipeline. No queue of stale textures or compressed deltas.
mod gpu;
use std::{
    ffi::c_void,
    io::{self, Read, Write},
    ptr,
    sync::{Arc, Mutex},
    thread,
    time::{Duration, Instant},
};
use windows::core::Interface;
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

extern "C" {
    fn ll_open(
        out: *mut *mut c_void,
        device: *mut c_void,
        texture: *mut c_void,
        w: u32,
        h: u32,
        rate: u32,
        fps: u32,
        hevc: i32,
    ) -> i32;
    fn ll_change(enc: *mut c_void, rate: u32, fps: u32, w: u32, h: u32) -> i32;
    fn ll_encode(
        enc: *mut c_void,
        index: u32,
        idr: i32,
        bytes: *mut u8,
        capacity: u32,
        size: *mut u32,
        key: *mut i32,
    ) -> i32;
    fn ll_free(enc: *mut c_void);
}
struct Encoder(*mut c_void);
impl Drop for Encoder {
    fn drop(&mut self) {
        unsafe { ll_free(self.0) }
    }
}
fn check(operation: &str, status: i32) -> Result<()> {
    if status != 0 {
        return Err(format!("NVENC {operation} failed ({status})").into());
    }
    Ok(())
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct Settings {
    rate: u32,
    fps: u32,
}
impl Settings {
    fn size(self, w: u32, h: u32) -> (u32, u32) {
        let limit = match self.rate {
            ..=599_999 => 640,
            ..=999_999 => 960,
            ..=1_999_999 => 1280,
            ..=15_999_999 => 1920,
            _ => 2560,
        };
        let side = w.max(h);
        let fit = |n: u32| (n * side.min(limit) / side & !1).max(2);
        (fit(w), fit(h))
    }
    fn valid(self) -> bool {
        (500_000..=30_000_000).contains(&self.rate) && matches!(self.fps, 20 | 24 | 30 | 60 | 90 | 120)
    }
}
struct Control {
    settings: Settings,
    key: bool,
    skip: u8,
    closed: bool,
}
impl Control {
    // Keep only the latest target, but never lose a pending IDR.
    fn update(&mut self, data: [u8; 8]) {
        let settings = Settings {
            rate: u32::from_be_bytes(data[..4].try_into().unwrap()),
            fps: data[4] as u32,
        };
        if !settings.valid() || data[5] > 1 || data[6] > 3 || data[7] != 0 {
            self.closed = true;
            return;
        }
        self.settings = settings;
        self.key |= data[5] != 0;
        self.skip = if self.key { 0 } else { self.skip.max(data[6]) };
    }
    fn take(&mut self) -> (Settings, bool, u8) {
        let next = (self.settings, self.key, self.skip);
        self.key = false;
        self.skip = 0;
        next
    }
}

pub fn run() -> Result<()> {
    let mut args = std::env::args().skip(1);
    let test = match args.next().as_deref() {
        Some("--synthetic") => true,
        Some("--desktop") => false,
        _ => return Err("missing source".into()),
    };
    let values: Vec<u32> = args
        .map(|v| v.parse())
        .collect::<std::result::Result<_, _>>()?;
    let [sw, sh, w, h, rate, fps] = values[..] else {
        return Err("invalid arguments".into());
    };
    let mut current = Settings { rate, fps };
    if !current.valid()
        || !(2..=16384).contains(&sw)
        || !(2..=16384).contains(&sh)
        || !(2..=2560).contains(&w)
        || !(2..=2560).contains(&h)
        || (w | h) & 1 != 0
    {
        return Err("invalid capture settings".into());
    }
    let control = Arc::new(Mutex::new(Control {
        settings: current,
        key: true,
        skip: 0,
        closed: false,
    }));
    let input = control.clone();
    thread::spawn(move || {
        let mut stdin = io::stdin().lock();
        let mut data = [0; 8];
        while stdin.read_exact(&mut data).is_ok() {
            input.lock().unwrap().update(data);
        }
        input.lock().unwrap().closed = true;
    });

    // Drop the NVENC registration before its D3D texture or device.
    let mut gpu = unsafe { gpu::Gpu::new(test, sw, sh, w, h)? };
    // Opt-in local pipe format. A legacy launcher always gets the five-byte header.
    let metrics = std::env::var_os("LANLINK_CAPTURE_TIMING").is_some();
    gpu.separate_cursor = metrics && std::env::var_os("LANLINK_CAPTURE_POINTER").is_some();
    let adaptive_idle = !test && metrics && std::env::var_os("LANLINK_CAPTURE_IDLE").is_some();
    let hevc = metrics && std::env::var_os("LANLINK_CAPTURE_HEVC").is_some();
    let header = if metrics { 21 } else { 9 };
    let mut encoder = Encoder(ptr::null_mut());
    check("open", unsafe {
        ll_open(
            &mut encoder.0,
            gpu.device.as_raw(),
            gpu.target.as_raw(),
            w,
            h,
            rate,
            fps,
            hevc as i32,
        )
    })?;
    let mut dimensions = (w, h);
    let mut packet = vec![0u8; 4 * 1024 * 1024 + 3];
    let mut stdout = io::stdout().lock();
    let mut index = 0u32;
    let mut next = Instant::now();
    let mut last_key = next;
    let mut last_output = next;
    let mut quiet = 0usize;
    let mut skipped = 0;
    loop {
        // Wake early and spend the final quarter of a period waiting inside DXGI.
        // The deadline remains anchored to the negotiated rate, including on timeout.
        let lead = if test { Duration::ZERO } else { Duration::from_millis(250 / current.fps as u64) };
        thread::sleep(next.saturating_duration_since(Instant::now()).saturating_sub(lead));
        let (settings, key, skip) = {
            let mut c = control.lock().unwrap();
            if c.closed {
                return Ok(());
            }
            c.take()
        };
        let (width, height) = settings.size(w, h);
        let resize = dimensions != (width, height);
        if current != settings || resize {
            check("reconfigure", unsafe {
                ll_change(encoder.0, settings.rate, settings.fps, width, height)
            })?;
            current = settings;
            dimensions = (width, height);
        }
        let period = Duration::from_secs_f64(1.0 / settings.fps as f64);
        let now = Instant::now();
        // Missed deadlines expire. Never emit a catch-up burst after a blocked pipe.
        let wait = next.saturating_duration_since(now).min(lead).as_micros().div_ceil(1000) as u32;
        next = (next + period).max(now + period / 2);
        let idr = key
            || resize
            || last_key.elapsed()
                >= Duration::from_secs(if settings.rate > 8_000_000 { 2 } else { 1 });
        if !idr && skip > 0 && skipped < 3 {
            skipped += 1;
            let mut c = control.lock().unwrap();
            if !c.key {
                c.skip = c.skip.max(skip - 1);
            }
            continue;
        }
        skipped = 0;
        if !unsafe { gpu.draw(index, dimensions, if idr { 0 } else { wait })? } {
            // DXGI may time out before the first actual desktop image.
            control.lock().unwrap().key |= idr;
            continue;
        }
        // Stay above the fixed-cadence viewer's recovery floor. Never hold a change or IDR.
        if gpu.changed { quiet = 0; }
        else if adaptive_idle && !idr && !resize {
            let delay = [32, 48, 64, 88, 110][quiet.min(4)];
            if last_output.elapsed() < Duration::from_millis(delay) { continue; }
            quiet = quiet.saturating_add(1);
        }
        let encode_start = Instant::now();
        let (mut size, mut actual_key) = (0, 0);
        let payload = &mut packet[header..];
        check("picture", unsafe {
            ll_encode(
                encoder.0,
                index,
                idr as i32,
                payload.as_mut_ptr(),
                payload.len() as u32,
                &mut size,
                &mut actual_key,
            )
        })?;
        if idr && actual_key == 0 {
            return Err("NVENC missed requested IDR".into());
        }
        if actual_key != 0 {
            last_key = Instant::now();
        }
        packet[..4].copy_from_slice(&(size + header as u32 - 4).to_be_bytes());
        packet[4] = actual_key as u8;
        packet[5..7].copy_from_slice(&(width as u16).to_be_bytes());
        packet[7..9].copy_from_slice(&(height as u16).to_be_bytes());
        last_output = Instant::now();
        if metrics {
            packet[4] |= if hevc { 0x84 } else { 0x80 };
            packet[9..13].copy_from_slice(&gpu.present_us.to_be_bytes());
            packet[13..17].copy_from_slice(&(encode_start.elapsed().as_micros() as u32).to_be_bytes());
            if let Some((x, y)) = gpu.cursor() {
                packet[4] |= 2;
                packet[17..19].copy_from_slice(&x.to_be_bytes());
                packet[19..21].copy_from_slice(&y.to_be_bytes());
            }
        }
        stdout.write_all(&packet[..size as usize + header])?;
        stdout.flush()?;
        index = index.wrapping_add(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rate_ladder_never_upscales_or_exceeds_the_viewer_limit() {
        for (rate, width) in [
            (500_000, 640),
            (800_000, 960),
            (1_500_000, 1280),
            (12_000_000, 1920),
            (20_000_000, 2560),
        ] {
            let settings = Settings { rate, fps: 30 };
            assert_eq!(settings.size(2560, 1440), (width, width * 9 / 16));
            assert_eq!(settings.size(1280, 720).0, width.min(1280));
            assert_eq!(settings.size(1920, 1080).0, width.min(1920));
        }
    }
    #[test]
    fn latest_rate_preserves_recovery_and_cancels_skips() {
        let mut c = Control {
            settings: Settings {
                rate: 500000,
                fps: 20,
            },
            key: false,
            skip: 0,
            closed: false,
        };
        c.update([0, 7, 161, 32, 20, 0, 3, 0]);
        c.update([0, 7, 161, 32, 20, 0, 0, 0]);
        assert_eq!(c.skip, 3);
        c.update([0, 7, 161, 32, 20, 1, 0, 0]);
        c.update([1, 49, 45, 0, 60, 0, 2, 0]);
        assert_eq!(
            c.take(),
            (
                Settings {
                    rate: 20_000_000,
                    fps: 60
                },
                true,
                0
            )
        );
        assert!(!c.take().1);
        assert!(!c.closed);
        c.update([0; 8]);
        assert!(c.closed);
    }
}
