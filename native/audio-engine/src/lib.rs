//! Per-stream user-mode DSP. All clients exchange 20 ms stereo PCM16LE.
//! No driver dependencies, device access, networking or global session state.
mod speech;
use speech::Speech;
use std::collections::VecDeque;

const RATE: u32 = 48_000;
const FRAMES: usize = 960;
const BYTES: usize = FRAMES * 4;
const VOICE_PACKETS: usize = 3;
const SPEAKER_PACKETS: usize = 10;
const RAMP: usize = 144; // 3 ms at 48 kHz
type Packet = [u8; BYTES];

#[derive(Clone, Copy, PartialEq)]
enum Lane {
    Speaker,
    MicrophoneSource,
    MicrophoneSink,
}

pub struct Stream {
    lane: Lane,
    rate: u32,
    channels: usize,
    tail: [u8; 4],
    used: usize,
    phase: u32,
    previous: Option<[i16; 2]>,
    building: Packet,
    cursor: usize,
    ready: VecDeque<Packet>,
    limit: usize,
    last_output: [i16; 2],
    discontinuity: bool,
    speech: Option<Speech>,
}

impl Stream {
    fn new(lane: Lane, rate: u32, channels: usize) -> Option<Self> {
        // Native device APIs negotiate hardware formats. This converter also
        // accepts mono and lower-rate PCM from capture adapters.
        if !(8_000..=RATE).contains(&rate) || !matches!(channels, 1 | 2) {
            return None;
        }
        let limit = if lane == Lane::Speaker {
            SPEAKER_PACKETS
        } else {
            VOICE_PACKETS
        };
        Some(Self {
            lane,
            rate,
            channels,
            tail: [0; 4],
            used: 0,
            phase: 0,
            previous: None,
            building: [0; BYTES],
            cursor: 0,
            ready: VecDeque::with_capacity(limit),
            limit,
            last_output: [0; 2],
            discontinuity: true,
            speech: (lane == Lane::MicrophoneSource).then(Speech::new),
        })
    }

    fn append(&mut self, frame: [i16; 2]) {
        let pair = if self.lane == Lane::Speaker {
            frame
        } else {
            [((frame[0] as i32 + frame[1] as i32) / 2) as i16; 2]
        };
        self.building[self.cursor..self.cursor + 2].copy_from_slice(&pair[0].to_le_bytes());
        self.building[self.cursor + 2..self.cursor + 4].copy_from_slice(&pair[1].to_le_bytes());
        self.cursor += 4;
        if self.cursor == BYTES {
            if self.ready.len() == self.limit {
                self.discontinuity = true;
                self.ready.pop_front();
            }
            self.ready.push_back(self.building);
            self.cursor = 0;
        }
    }

    fn convert(&mut self, frame: [i16; 2]) {
        if self.rate == RATE {
            self.append(frame);
            return;
        }
        // Causal interpolation with an integer phase, including across reads.
        let from = self.previous.replace(frame).unwrap_or(frame);
        self.phase += RATE;
        while self.phase >= self.rate {
            self.phase -= self.rate;
            let t = (RATE - self.phase) as i64;
            self.append([0, 1].map(|ch| {
                ((from[ch] as i64 * (RATE as i64 - t) + frame[ch] as i64 * t) / RATE as i64) as i16
            }));
        }
    }

    fn push(&mut self, mut bytes: &[u8]) {
        let width = self.channels * 2;
        while !bytes.is_empty() {
            let n = (width - self.used).min(bytes.len());
            self.tail[self.used..self.used + n].copy_from_slice(&bytes[..n]);
            bytes = &bytes[n..];
            self.used += n;
            if self.used == width {
                self.used = 0;
                let [a, b, c, d] = self.tail;
                let left = i16::from_le_bytes([a, b]);
                let right = if self.channels == 1 {
                    left
                } else {
                    i16::from_le_bytes([c, d])
                };
                self.convert([left, right]);
            }
        }
    }

    // Only the speaker sink uses this path. Preserve raw stereo on the wire.
    // Ramp to/from silence at underruns and bridge a skipped burst to the
    // last delivered sample. Continuous packets remain bit-exact.
    fn playout(&mut self) -> Option<Packet> {
        let mut packet = self.pop()?;
        let end = self.ready.is_empty();
        for ch in 0..2 {
            for i in 0..RAMP {
                let blend = |p: &mut Packet, frame: usize, from: i16| {
                    let at = frame * 4 + ch * 2;
                    let sample = i16::from_le_bytes([p[at], p[at + 1]]) as i32;
                    let v = from as i32 + (sample - from as i32) * i as i32 / (RAMP - 1) as i32;
                    p[at..at + 2].copy_from_slice(&(v as i16).to_le_bytes());
                };
                if self.discontinuity {
                    blend(&mut packet, i, self.last_output[ch]);
                }
                if end {
                    blend(&mut packet, FRAMES - 1 - i, 0);
                }
            }
            let at = BYTES - 4 + ch * 2;
            self.last_output[ch] = i16::from_le_bytes([packet[at], packet[at + 1]]);
        }
        self.discontinuity = end;
        Some(packet)
    }

    fn pop(&mut self) -> Option<Packet> {
        let mut data = self.ready.pop_front()?;
        if let Some(speech) = &mut self.speech {
            speech.process(&mut data);
        }
        Some(data)
    }
}

// Stable C ABI. The binding owns each handle and calls it synchronously on
// one event loop. No foreign pointer is retained after a buffer call.
#[no_mangle]
pub extern "C" fn ll_audio_abi() -> u32 {
    (1 << 16) | BYTES as u32
}

#[no_mangle]
pub extern "C" fn ll_audio_open(lane: u32, rate: u32, channels: u32) -> *mut Stream {
    let kind = match lane {
        0 => Lane::Speaker,
        1 => Lane::MicrophoneSource,
        2 => Lane::MicrophoneSink,
        _ => return std::ptr::null_mut(),
    };
    Stream::new(kind, rate, channels as usize)
        .map_or(std::ptr::null_mut(), |s| Box::into_raw(Box::new(s)))
}

/// # Safety
/// A live, exclusively accessed handle and a readable input of len bytes.
#[no_mangle]
pub unsafe extern "C" fn ll_audio_push(handle: *mut Stream, input: *const u8, len: u32) -> i32 {
    let Some(s) = handle.as_mut() else { return -1 };
    if input.is_null() || len > 1_048_576 {
        return -1;
    }
    s.push(std::slice::from_raw_parts(input, len as usize));
    s.ready.len() as i32
}

/// # Safety
/// A live, exclusively accessed handle and writable output of len bytes.
#[no_mangle]
pub unsafe extern "C" fn ll_audio_pop(handle: *mut Stream, output: *mut u8, len: u32) -> i32 {
    let Some(s) = handle.as_mut() else { return -1 };
    if output.is_null() || len as usize != BYTES {
        return -1;
    }
    let Some(packet) = s.pop() else { return 0 };
    std::ptr::copy_nonoverlapping(packet.as_ptr(), output, BYTES);
    1
}

/// # Safety
/// A live speaker sink and writable output of exactly BYTES bytes.
#[no_mangle]
pub unsafe extern "C" fn ll_audio_playout(handle: *mut Stream, output: *mut u8, len: u32) -> i32 {
    let Some(s) = handle.as_mut() else { return -1 };
    if s.lane != Lane::Speaker || output.is_null() || len as usize != BYTES {
        return -1;
    }
    let Some(packet) = s.playout() else { return 0 };
    std::ptr::copy_nonoverlapping(packet.as_ptr(), output, BYTES);
    1
}

/// # Safety
/// A live, exclusively accessed microphone handle and one readable speaker
/// packet, or null with zero length to discard the playback reference.
#[no_mangle]
pub unsafe extern "C" fn ll_audio_reference(handle: *mut Stream, data: *const u8, len: u32) -> i32 {
    let Some(speech) = handle.as_mut().and_then(|s| s.speech.as_mut()) else {
        return -1;
    };
    if data.is_null() && len == 0 {
        speech.clear();
        return 0;
    }
    if data.is_null() || len as usize != BYTES {
        return -1;
    }
    speech.reference(&*data.cast::<Packet>());
    0
}

/// # Safety
/// This must be the last call on a handle returned by ll_audio_open.
#[no_mangle]
pub unsafe extern "C" fn ll_audio_close(handle: *mut Stream) {
    if !handle.is_null() {
        drop(Box::from_raw(handle));
    }
}

#[cfg(test)]
mod tests;
