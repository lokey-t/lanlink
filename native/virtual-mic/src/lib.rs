//! 48 kHz stereo loopback for Core Audio and WaveRT. No heap, locks, I/O or
//! dependencies in the real-time path. The OS owns and zeroes the storage.
#![no_std]

use core::sync::atomic::{AtomicU64, Ordering::Relaxed};

const SLOTS: usize = 8192;
const DELAY: u64 = 960;
const TAG_MASK: u64 = (1 << 48) - 1;

#[repr(C)]
pub struct Timeline([AtomicU64; SLOTS]);

impl Timeline {
    // The user-mode engine delivers identical L/R samples. Carry one copy.
    // Publish time and sample together. A slot from a prior revolution can
    // never masquerade as fresh data during a dropout (48 bits > 180 years).
    fn write(&self, at: u64, mono: i16) {
        let tag = at.wrapping_add(1) & TAG_MASK;
        self.0[at as usize & (SLOTS - 1)].store((tag << 16) | mono as u16 as u64, Relaxed);
    }

    fn read(&self, at: u64) -> i16 {
        let Some(src) = at.checked_sub(DELAY) else {
            return 0;
        };
        let value = self.0[src as usize & (SLOTS - 1)].load(Relaxed);
        if value >> 16 == (src + 1) & TAG_MASK {
            value as i16
        } else {
            0
        }
    }
}

#[no_mangle]
pub extern "C" fn ll_clear(t: &Timeline) {
    for slot in &t.0 {
        slot.store(0, Relaxed);
    }
}

// Only the integer code below is linked into the Windows kernel driver.
// SAFETY: the stream owns the mapped DMA buffer (capacity stereo frames)
// for the whole call. The caller serializes changes to offset and mapping.
#[cfg(any(windows, test))]
#[no_mangle]
pub unsafe extern "C" fn ll_advance(
    t: &Timeline,
    start: u64,
    elapsed: u64,
    offset: u32,
    capacity: u32,
    pcm: *mut u32,
    capture: u32,
) {
    if capacity == 0 || capacity > 48000 || offset >= capacity || pcm.is_null() {
        return;
    }
    let oldest = elapsed.saturating_sub(capacity as u64);
    if oldest > 0 && capture == 0 {
        return;
    }
    let mut pos = (offset as u64 + oldest % capacity as u64) % capacity as u64;
    for i in oldest..elapsed {
        let slot = pcm.add(pos as usize);
        let at = start.wrapping_add(i);
        if capture != 0 {
            let sample = t.read(at) as u16 as u32;
            slot.write_volatile(sample | (sample << 16));
        } else {
            t.write(at, slot.read_volatile() as i16);
        }
        pos += 1;
        if pos == capacity as u64 {
            pos = 0;
        }
    }
}

#[cfg(any(target_os = "macos", test))]
mod hal {
    use super::*;
    fn pcm(x: f32) -> i16 {
        if x.is_finite() {
            (x * 32768.0) as i16
        } else {
            0
        }
    }

    // SAFETY: HAL provides frames interleaved float32 pairs. The plugin
    // advertises only this exact ASBD and validates the pointers before entry.
    #[no_mangle]
    pub unsafe extern "C" fn ll_render(t: &Timeline, start: u64, data: *const f32, frames: u32) {
        for i in 0..frames as usize {
            t.write(start.wrapping_add(i as u64), pcm(*data.add(2 * i)));
        }
    }

    #[no_mangle]
    pub unsafe extern "C" fn ll_capture(t: &Timeline, start: u64, data: *mut f32, frames: u32) {
        for i in 0..frames as usize {
            let v = t.read(start.wrapping_add(i as u64)) as f32 / 32768.0;
            *data.add(2 * i) = v;
            *data.add(2 * i + 1) = v;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn empty() -> Timeline {
        Timeline([const { AtomicU64::new(0) }; SLOTS])
    }

    #[test]
    fn dropout_wrap_and_stop() {
        let t = empty();
        for i in 0..100_000 {
            assert_eq!(t.read(i + DELAY), 0);
            t.write(i, -500);
            assert_eq!(t.read(i + DELAY), -500);
        }
        ll_clear(&t);
        assert_eq!(t.read(99999 + DELAY), 0);
        assert_eq!(t.read(0), 0);
    }

    #[test]
    fn wave_rt_wrap_and_stall() {
        let t = empty();
        let mut src = [1u32, 2, 3, 4].map(|x| x * 0x10001);
        let mut dst = [0; 4];
        unsafe {
            ll_advance(&t, 100, 4, 2, 4, src.as_mut_ptr(), 0);
            ll_advance(&t, 100 + DELAY, 4, 0, 4, dst.as_mut_ptr(), 1);
            assert_eq!(dst, [src[2], src[3], src[0], src[1]]);
            ll_advance(&t, 104, 8, 0, 4, src.as_mut_ptr(), 0);
            ll_advance(&t, 104 + DELAY, 8, 0, 4, dst.as_mut_ptr(), 1);
            assert_eq!(dst, [0; 4]);
        }
    }

    #[test]
    fn hal_clips_nonfinite_and_supports_independent_readers() {
        let t = empty();
        let src = [-2., -2., 0.5, 0.5, f32::NAN, f32::INFINITY];
        unsafe {
            hal::ll_render(&t, 22, src.as_ptr(), 3);
        }
        for _ in 0..2 {
            let mut dst = [1.; 8];
            unsafe {
                hal::ll_capture(&t, 22 + DELAY, dst.as_mut_ptr(), 4);
            }
            assert_eq!(dst, [-1., -1., 0.5, 0.5, 0., 0., 0., 0.]);
        }
    }
}
