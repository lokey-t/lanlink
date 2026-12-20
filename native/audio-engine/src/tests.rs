use super::*;

fn packet(f: impl Fn(usize) -> [i16; 2]) -> Packet {
    let mut p = [0; BYTES];
    for (i, chunk) in p.chunks_exact_mut(4).enumerate() {
        let [l, r] = f(i);
        chunk[..2].copy_from_slice(&l.to_le_bytes());
        chunk[2..].copy_from_slice(&r.to_le_bytes());
    }
    p
}
fn open(lane: Lane) -> Stream {
    Stream::new(lane, RATE, 2).unwrap()
}

#[test]
fn fragmented_stereo_is_lossless() {
    let data = packet(|i| [i as i16, -(i as i16)]);
    let mut s = open(Lane::Speaker);
    for split in 0..=BYTES {
        s.push(&data[..split]);
        s.push(&data[split..]);
        assert_eq!(s.pop().unwrap(), data);
        assert!(s.pop().is_none());
    }
}
#[test]
fn bounded_queue_discards_oldest_whole_packets() {
    let mut s = open(Lane::Speaker);
    for i in 0..100 {
        s.push(&[i; BYTES]);
    }
    for i in 90..100 {
        assert_eq!(s.pop().unwrap(), [i; BYTES]);
    }
    assert!(s.pop().is_none());
}
#[test]
fn playout_smooths_only_edges_and_overruns() {
    let mut s = open(Lane::Speaker);
    let full = packet(|_| [32767, -32768]);
    for _ in 0..4 {
        s.push(&full);
    }
    let start = s.playout().unwrap();
    assert_eq!(start[..4], [0; 4]);
    assert_eq!(start[RAMP * 4..], full[RAMP * 4..]);
    assert_eq!(s.playout().unwrap(), full);
    let reversed = packet(|_| [-32768, 32767]);
    for _ in 0..SPEAKER_PACKETS {
        s.push(&reversed);
    }
    let resumed = s.playout().unwrap();
    assert_eq!(resumed[..4], full[..4]);
    assert_eq!(resumed[RAMP * 4..], reversed[RAMP * 4..]);
    while s.ready.len() > 1 {
        assert_eq!(s.playout().unwrap(), reversed);
    }
    let end = s.playout().unwrap();
    assert_eq!(end[BYTES - 4..], [0; 4]);
    assert_eq!(end[..BYTES - RAMP * 4], reversed[..BYTES - RAMP * 4]);
    s.push(&full);
    let solo = s.playout().unwrap();
    assert_eq!(solo[..4], [0; 4]);
    assert_eq!(solo[BYTES - 4..], [0; 4]);
}

#[test]
fn mono_resampling_preserves_time_and_phase() {
    for rate in [8000, 16000, 22050, 44100, 48000] {
        let input: Vec<u8> = (0..rate).flat_map(|i| (i as i16).to_le_bytes()).collect();
        let feed = |size| {
            let mut s = Stream::new(Lane::Speaker, rate, 1).unwrap();
            let mut pcm = Vec::new();
            for chunk in input.chunks(size) {
                s.push(chunk);
                while let Some(p) = s.pop() {
                    pcm.extend_from_slice(&p);
                }
            }
            assert_eq!(s.cursor, 0);
            assert_eq!(pcm.len(), RATE as usize * 4);
            assert!(pcm.chunks_exact(4).all(|p| p[..2] == p[2..]));
            pcm
        };
        assert_eq!(feed(1), feed(317));
    }
}
#[test]
fn mic_mixes_before_delivery_without_overflow() {
    let mut s = open(Lane::MicrophoneSink);
    for (l, r, expected) in [
        (32767, 32767, 32767),
        (-32768, -32768, -32768),
        (-32768, 32767, 0),
        (-300, 100, -100),
    ] {
        s.push(&packet(|_| [l, r]));
        assert_eq!(s.pop().unwrap(), packet(|_| [expected; 2]));
    }
}
#[test]
fn speech_reduces_matching_echo_but_preserves_unrelated_voice() {
    let tone = |i: usize| ((i as f32 * 0.04).sin() * 12000.) as i16;
    let speaker = packet(|i| [tone(i); 2]);
    let mut s = open(Lane::MicrophoneSource);
    s.speech.as_mut().unwrap().reference(&speaker);
    let voice = packet(|i| [((i as f32 * 0.15).sin() * 4000.) as i16; 2]);
    s.push(&voice);
    assert_eq!(s.pop().unwrap(), voice);
    s.push(&speaker);
    let quiet = s.pop().unwrap();
    assert!(quiet[96 * 4..]
        .chunks_exact(4)
        .all(|p| i16::from_le_bytes([p[0], p[1]]).unsigned_abs() <= 961));
    s.speech.as_mut().unwrap().clear();
    s.push(&speaker);
    assert_eq!(s.pop().unwrap(), speaker);
}
#[test]
fn no_output_from_reference_alone_or_a_previous_call() {
    let mut s = open(Lane::MicrophoneSource);
    s.speech.as_mut().unwrap().reference(&[127; BYTES]);
    assert!(s.pop().is_none());
    s.push(&[0; BYTES]);
    assert_eq!(s.pop().unwrap(), [0; BYTES]);
    s.push(&[92; BYTES - 1]);
    drop(s);
    let mut next = open(Lane::MicrophoneSource);
    next.push(&[1]);
    assert!(next.pop().is_none());
}
#[test]
fn invalid_abi_arguments_rejected() {
    assert!(ll_audio_open(3, RATE, 2).is_null());
    assert!(ll_audio_open(0, 0, 1).is_null());
    assert!(ll_audio_open(0, RATE, 3).is_null());
    let handle = ll_audio_open(0, RATE, 2);
    let mut packet = [0; BYTES];
    unsafe {
        assert_eq!(ll_audio_push(handle, std::ptr::null(), 1), -1);
        assert_eq!(ll_audio_push(handle, packet.as_ptr(), u32::MAX), -1);
        assert_eq!(
            ll_audio_reference(handle, packet.as_ptr(), BYTES as u32),
            -1
        );
        assert_eq!(ll_audio_pop(handle, packet.as_mut_ptr(), 1), -1);
        ll_audio_close(handle);
    }
}
