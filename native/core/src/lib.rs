//! Local desktop data processing. No network or device permissions.
#[cfg(windows)]
mod surface;
#[no_mangle]
pub extern "C" fn ll_core_version() -> u32 {
    1
}

const CHUNK: usize = 192 * 1024;
// Node owns the slab until the socket callback. All input slices come from
// the existing authenticated cipher, and are borrowed only during this call.
/// # Safety
/// The destination must have capacity writable bytes. The three distinct
/// inputs must be readable for 32, len and 16 bytes respectively.
#[no_mangle]
pub unsafe extern "C" fn ll_bulk_record(
    out: *mut u8,
    capacity: usize,
    digest: *const u8,
    data: *const u8,
    len: usize,
    tag: *const u8,
) -> usize {
    if out.is_null()
        || digest.is_null()
        || data.is_null()
        || tag.is_null()
        || len > CHUNK
        || capacity < len + 52
    {
        return 0;
    }
    let dst = std::slice::from_raw_parts_mut(out, len + 52);
    dst[..4].copy_from_slice(&((len + 48) as u32).to_be_bytes());
    dst[4..36].copy_from_slice(std::slice::from_raw_parts(digest, 32));
    dst[36..36 + len].copy_from_slice(std::slice::from_raw_parts(data, len));
    dst[36 + len..].copy_from_slice(std::slice::from_raw_parts(tag, 16));
    dst.len()
}

// Millisecond buckets preserve fractional motion over the inclusive 120 ms
// recovery window. Timestamps and totals are per sender, never global.
const SLOTS: usize = 121;
const WORDS: usize = 3 + SLOTS * 3;
#[no_mangle]
pub extern "C" fn ll_motion_words() -> usize {
    WORDS
}

fn accumulate(s: &mut [f64], now: f64, dx: f64, dy: f64) {
    let last = s[2];
    if now < last || now - last >= SLOTS as f64 {
        s.fill(0.);
    } else {
        for t in (last as u64 + 1)..=now as u64 {
            let i = 3 + (t % SLOTS as u64) as usize * 3;
            s[0] -= s[i + 1];
            s[1] -= s[i + 2];
            s[i + 1] = 0.;
            s[i + 2] = 0.;
        }
    }
    let i = 3 + (now as u64 % SLOTS as u64) as usize * 3;
    s[i] = now;
    s[i + 1] += dx;
    s[i + 2] += dy;
    s[0] += dx;
    s[1] += dy;
    s[2] = now;
}

/// # Safety
/// State is a zero-initialized, exclusive, aligned array of words doubles.
#[no_mangle]
pub unsafe extern "C" fn ll_motion_push(
    state: *mut f64,
    words: usize,
    now: f64,
    dx: f64,
    dy: f64,
) -> i32 {
    if state.is_null()
        || !state.is_aligned()
        || words != WORDS
        || !(0.0..=9007199254740991.).contains(&now)
        || now.fract() != 0.
        || !dx.is_finite()
        || !dy.is_finite()
    {
        return -1;
    }
    accumulate(std::slice::from_raw_parts_mut(state, words), now, dx, dy);
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn window() {
        let mut s = [0.; WORDS];
        for _ in 0..8000 {
            accumulate(&mut s, 100., 0.125, -0.25);
        }
        accumulate(&mut s, 220., 1., 2.);
        assert_eq!(s[..2], [1001., -1998.]);
        accumulate(&mut s, 221., 3., 4.);
        assert_eq!(s[..2], [4., 6.]);
        accumulate(&mut s, 99., 0., 1.);
        assert_eq!(s[..2], [0., 1.]);
    }
    #[test]
    fn record_bounds() {
        let mut out = [0u8; 56];
        let pack = |dst: &mut [u8]| unsafe {
            ll_bulk_record(
                dst.as_mut_ptr(),
                dst.len(),
                [1; 32].as_ptr(),
                [2; 4].as_ptr(),
                4,
                [3; 16].as_ptr(),
            )
        };
        assert_eq!(pack(&mut out[..55]), 0);
        assert_eq!(pack(&mut out), 56);
        assert_eq!(out[..4], [0, 0, 0, 52]);
        assert_eq!(out[36..40], [2; 4]);
        assert_eq!(out[40..], [3; 16]);
    }
}
