//! Optional one-erasure repair within an authenticated QUIC video frame.
//! Data packets keep their original layout. Kind 4 carries the XOR of
//! zero-padded payloads, with index == count and the original byte length.
use super::{VideoWrite, PART};
use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};

const MIN_SIZE: usize = 8 * PART; // cap overhead at one extra packet per eight
const HEADER: usize = 17;

fn xor(dst: &mut [u8], src: &[u8]) {
    for (a, b) in dst.iter_mut().zip(src) {
        *a ^= b;
    }
}

pub(super) fn parity(frame: &VideoWrite) -> Option<Vec<u8>> {
    let data = &frame.bytes;
    // Only H.264 from a sender that negotiated videoParity with its viewer.
    if data.len() < MIN_SIZE || data[0] != 2 || data[7] & 1 == 0 {
        return None;
    }
    let count = data.len().div_ceil(PART) as u16;
    let mut packet = Vec::with_capacity(HEADER + PART);
    packet.push(if repairable(frame) { 5 } else { 4 });
    packet.extend(frame.channel.to_be_bytes());
    packet.extend(frame.seq.to_be_bytes());
    packet.extend(count.to_be_bytes());
    packet.extend(count.to_be_bytes());
    packet.extend((data.len() as u32).to_be_bytes());
    packet.resize(HEADER + PART, 0);
    for chunk in data.chunks(PART) {
        xor(&mut packet[HEADER..], chunk);
    }
    Some(packet)
}

// Kind 5 is parity on an IDR that offers one limited retransmission.
pub(super) fn repairable(f: &VideoWrite) -> bool {
    (MIN_SIZE..=512*1024).contains(&f.bytes.len()) && f.bytes.starts_with(&[2,1]) && f.bytes[7] == 3
}

pub(super) fn request(b: &[u8]) -> Option<(u32,u32,Vec<u16>)> {
    if !(11..=17).contains(&b.len()) || b[0]!=6 || b.len()%2==0 { return None; }
    let channel=u32::from_be_bytes(b[1..5].try_into().ok()?);
    let seq=u32::from_be_bytes(b[5..9].try_into().ok()?);
    let indices=b[9..].chunks_exact(2).map(|i|u16::from_be_bytes([i[0],i[1]])).collect();
    Some((channel,seq,indices))
}

pub(super) fn fragment(v: &VideoWrite, i: usize) -> Vec<u8> {
    let count=v.bytes.len().div_ceil(PART);
    let offset=i*PART;
    let b=&v.bytes[offset..(offset+PART).min(v.bytes.len())];
    let mut p=Vec::with_capacity(HEADER+b.len());
    p.push(2);
    p.extend(v.channel.to_be_bytes());
    p.extend(v.seq.to_be_bytes());
    p.extend((i as u16).to_be_bytes());
    p.extend((count as u16).to_be_bytes());
    p.extend((v.bytes.len() as u32).to_be_bytes());
    p.extend(b);
    p
}

struct Partial {
    at: Instant,
    bytes: Vec<u8>,
    seen: Vec<bool>,
    received: usize,
    parity: Option<Vec<u8>>,
    asked: bool,
}

#[derive(Default)]
pub(super) struct Assembly {
    parts: HashMap<(u32, u32), Partial>,
    // A trailing parity packet or late original must not reopen an old frame.
    completed: VecDeque<(u32, u32)>,
}

impl Assembly {
    // Only on receipt of the parity marker, after attempting single-erasure recovery.
    pub(super) fn missing(&mut self, b: &[u8]) -> Option<Vec<u8>> {
        if b.first()!=Some(&5) || b.len()!=HEADER+PART {return None;}
        let id=(u32::from_be_bytes(b[1..5].try_into().ok()?),u32::from_be_bytes(b[5..9].try_into().ok()?));
        let p=self.parts.get_mut(&id)?;
        if p.asked || p.parity.is_none() || p.at.elapsed().as_millis()>85 ||
           !(2..=5).contains(&(p.seen.len()-p.received)) {return None;}
        let mut packet=vec![6];
        packet.extend(&b[1..9]);
        // Leave one erasure to XOR. Never send another request for this IDR.
        for (i,_) in p.seen.iter().enumerate().filter(|(_,seen)|!**seen).skip(1) {
            packet.extend((i as u16).to_be_bytes());
        }
        p.asked=true;
        Some(packet)
    }
    pub(super) fn receive(&mut self, b: &[u8]) -> Option<(u32, u32, Vec<u8>, bool)> {
        if b.len() < HEADER || !matches!(b[0], 2 | 4 | 5) {
            return None;
        }
        let channel = u32::from_be_bytes(b[1..5].try_into().unwrap());
        let seq = u32::from_be_bytes(b[5..9].try_into().unwrap());
        let index = u16::from_be_bytes(b[9..11].try_into().unwrap()) as usize;
        let count = u16::from_be_bytes(b[11..13].try_into().unwrap()) as usize;
        let size = u32::from_be_bytes(b[13..17].try_into().unwrap()) as usize;
        let payload = &b[HEADER..];
        let id = (channel, seq);
        if !(16..=4 * 1024 * 1024).contains(&size) || count != size.div_ceil(PART) {
            return None;
        }
        if b[0] != 2 {
            if size < MIN_SIZE || index != count || payload.len() != PART {
                return None;
            }
        } else if index >= count || payload.len() != (size - index * PART).min(PART) {
            return None;
        }
        if self.completed.contains(&id) {
            return None;
        }
        self.parts.retain(|_, p| p.at.elapsed() < Duration::from_millis(150));
        if self.parts.len() >= 4 && !self.parts.contains_key(&id) {
            let oldest = *self.parts.iter().min_by_key(|(_, p)| p.at)?.0;
            self.parts.remove(&oldest);
        }
        let p = self.parts.entry(id).or_insert_with(|| Partial {
            at: Instant::now(),
            bytes: vec![0; size],
            seen: vec![false; count],
            received: 0,
            parity: None,
            asked: false,
        });
        if p.bytes.len() != size {
            return None;
        }
        if b[0] != 2 {
            p.parity = Some(payload.to_vec());
        } else if !p.seen[index] {
            let offset = index * PART;
            p.bytes[offset..offset + payload.len()].copy_from_slice(payload);
            p.seen[index] = true;
            p.received += 1;
        }
        let repaired = p.received < count;
        if repaired {
            if p.received + 1 != count {
                return None;
            }
            let mut missing = p.parity.take()?;
            let offset = p.seen.iter().position(|seen| !seen)? * PART;
            for chunk in p.bytes.chunks(PART) {
                xor(&mut missing, chunk);
            }
            let len = (size - offset).min(PART);
            p.bytes[offset..offset + len].copy_from_slice(&missing[..len]);
        }
        if self.completed.len() >= 16 {
            self.completed.pop_front();
        }
        self.completed.push_back(id);
        Some((channel, seq, self.parts.remove(&id)?.bytes, repaired))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(size: usize) -> VideoWrite {
        let mut bytes: Vec<_> = (0..size).map(|i| ((i * 13 + i / PART) % 251) as u8).collect();
        bytes[0] = 2;
        bytes[6..8].copy_from_slice(&[0, 1]);
        VideoWrite { channel: 7, seq: 3, bytes, index: 0, at: Instant::now() }
    }

    fn data(frame: &VideoWrite, i: usize) -> Vec<u8> {
        let mut b = parity(frame).unwrap();
        b.truncate(HEADER);
        b[0] = 2;
        b[9..11].copy_from_slice(&(i as u16).to_be_bytes());
        b.extend(frame.bytes.chunks(PART).nth(i).unwrap());
        b
    }

    #[test]
    fn repair_request_is_bounded_one_shot_and_uses_parity_for_last_hole() {
        let mut f=fixture(MIN_SIZE+23);
        f.bytes[1]=1;
        f.bytes[7]=3;
        let mut a=Assembly::default();
        for i in 0..9 {
            if ![0,3,8].contains(&i) {assert!(a.receive(&fragment(&f,i)).is_none());}
        }
        let p=parity(&f).unwrap();
        assert_eq!(p[0],5);
        assert!(a.receive(&p).is_none());
        assert_eq!(request(&a.missing(&p).unwrap()),Some((7,3,vec![3,8])));
        assert!(a.missing(&p).is_none());
        assert!(a.receive(&fragment(&f,8)).is_none());
        assert_eq!(a.receive(&fragment(&f,3)),Some((7,3,f.bytes.clone(),true)));
        assert!(a.receive(&fragment(&f,0)).is_none());
        assert!(request(&[6;19]).is_none());
    }

    #[test]
    fn single_loss_repairs_each_position_once_even_with_reordering() {
        for size in [MIN_SIZE, MIN_SIZE + 31] {
            let f = fixture(size);
            let count = size.div_ceil(PART);
            for lost in 0..count {
                let mut a = Assembly::default();
                let mut packets: Vec<_> = (0..count).rev().filter(|&i| i != lost)
                    .map(|i| data(&f, i)).collect();
                packets.insert(lost, parity(&f).unwrap());
                packets.insert(1, packets[0].clone());
                packets.push(data(&f, lost));
                let delivered: Vec<_> = packets.iter().filter_map(|b| a.receive(b)).collect();
                assert_eq!(delivered, vec![(7, 3, f.bytes.clone(), true)]);
                assert!(a.parts.is_empty());
            }
        }
    }

    #[test]
    fn originals_do_not_wait_and_two_missing_fragments_never_decode() {
        let f = fixture(MIN_SIZE);
        let mut a = Assembly::default();
        let mut repair = parity(&f).unwrap();
        for i in 0..6 {
            assert!(a.receive(&data(&f, i)).is_none());
        }
        assert!(a.receive(&repair).is_none());
        let mut other = fixture(MIN_SIZE);
        other.channel += 1;
        assert!(a.receive(&data(&other, 6)).is_none());
        assert!(a.receive(&data(&f, 7)).unwrap().3);
        assert_eq!(a.parts.len(), 1);
        for i in 0..7 {
            assert!(a.receive(&data(&other, i)).is_none());
        }
        assert_eq!(a.receive(&data(&other, 7)), Some((8, 3, other.bytes, false)));
        repair.pop();
        assert!(Assembly::default().receive(&repair).is_none());
    }

    #[test]
    fn unnegotiated_small_and_non_avc_frames_have_no_parity() {
        let mut f = fixture(MIN_SIZE);
        f.bytes[7] = 0;
        assert!(parity(&f).is_none());
        f.bytes[7] = 1;
        f.bytes[0] = 1;
        assert!(parity(&f).is_none());
        assert!(parity(&fixture(MIN_SIZE - 1)).is_none());
    }
}
