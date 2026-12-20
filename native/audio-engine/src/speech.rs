//! Conservative microphone-only attenuation. Speaker samples are used to
//! measure correlation, never added to the microphone signal.
use super::{Packet, FRAMES};
use std::time::{Duration, Instant};

const STRIDE: usize = 8;
const BLOCK: usize = FRAMES / STRIDE;
const HISTORY: usize = BLOCK * 12;
const MAX_AGE: Duration = Duration::from_millis(240);

fn envelope(packet: &Packet) -> [f32; BLOCK] {
    let mut samples = [0.; BLOCK];
    for (dest, chunk) in samples.iter_mut().zip(packet.chunks_exact(STRIDE * 4)) {
        let sum: i32 = chunk
            .chunks_exact(2)
            .map(|s| i16::from_le_bytes([s[0], s[1]]) as i32)
            .sum();
        *dest = sum as f32 / (STRIDE * 2) as f32;
    }
    samples
}

pub(super) struct Speech {
    history: Vec<f32>,
    updated: Option<Instant>,
    gain: f32,
}

impl Speech {
    pub(super) fn new() -> Self {
        Self {
            history: Vec::with_capacity(HISTORY),
            updated: None,
            gain: 1.,
        }
    }

    pub(super) fn clear(&mut self) {
        self.history.fill(0.);
        self.history.clear();
        self.updated = None;
        self.gain = 1.;
    }

    fn expire(&mut self) {
        if self.updated.is_some_and(|time| time.elapsed() > MAX_AGE) {
            self.clear();
        }
    }

    pub(super) fn reference(&mut self, packet: &Packet) {
        self.expire();
        if self.history.len() == HISTORY {
            self.history.drain(..BLOCK);
        }
        self.history.extend_from_slice(&envelope(packet));
        self.updated = Some(Instant::now());
    }

    fn echo(&self, packet: &Packet) -> bool {
        if self.history.len() < BLOCK {
            return false;
        }
        let mut mic = envelope(packet);
        let mean = mic.iter().sum::<f32>() / BLOCK as f32;
        for x in &mut mic {
            *x -= mean;
        }
        let energy = mic.iter().map(|x| x * x).sum::<f32>();
        if energy < 32. * 32. * BLOCK as f32 {
            return false;
        }
        // Scan overlapping windows for unknown speaker-to-mic delay.
        // Require a dominant matching signal to avoid muting double talk.
        for window in self.history.windows(BLOCK).rev() {
            let (mut sum, mut power, mut cross) = (0., 0., 0.);
            for (&x, &y) in window.iter().zip(&mic) {
                sum += x;
                power += x * x;
                cross += x * y;
            }
            let var = power - sum * sum / BLOCK as f32;
            if var > 64. * 64. * BLOCK as f32
                && energy <= var * 2.25
                && cross * cross > 0.90 * energy * var
            {
                return true;
            }
        }
        false
    }

    pub(super) fn process(&mut self, packet: &mut Packet) {
        self.expire();
        let peak = packet
            .chunks_exact(4)
            .map(|p| i16::from_le_bytes([p[0], p[1]]).unsigned_abs())
            .max()
            .unwrap_or(0);
        // Only attenuate the bottom of the noise floor. Smooth transitions
        // over 2 ms so a decision at a packet boundary doesn't click.
        let target = if peak <= 24 {
            0.
        } else if self.echo(packet) {
            0.08
        } else {
            1.
        };
        if self.gain == 1. && target == 1. {
            return;
        }
        for (i, pair) in packet.chunks_exact_mut(4).enumerate() {
            let gain = self.gain + (target - self.gain) * (i + 1).min(96) as f32 / 96.;
            let sample = (i16::from_le_bytes([pair[0], pair[1]]) as f32 * gain).round() as i16;
            pair[..2].copy_from_slice(&sample.to_le_bytes());
            pair[2..].copy_from_slice(&sample.to_le_bytes());
        }
        self.gain = target;
    }
}
