use std::sync::{Arc, Mutex};

use memchr::memmem::{find, Finder};

const PACKET: usize = 188;
const SYNC: u8 = 0x47;
const NULL_PID: u16 = 0x1FFF;
const ANCHOR_PACKETS: usize = 8;
const MAX_TAIL: usize = 256 * 1024;
const MAX_CHUNK: usize = 1024 * 1024;

#[derive(uniffi::Object)]
pub struct StreamSplicer {
    finder: Finder<'static>,
    carry: Mutex<Vec<u8>>,
}

fn is_distinctive(packet: &[u8]) -> bool {
    let pid = (u16::from(packet[1] & 0x1F) << 8) | u16::from(packet[2]);
    let body = &packet[4..];
    pid != NULL_PID && packet[3] & 0x10 != 0 && body[body.len() / 2..].windows(2).filter(|w| w[0] != w[1]).count() > PACKET / 8
}

fn anchor(tail: &[u8]) -> Option<&[u8]> {
    if tail.len() < PACKET * ANCHOR_PACKETS || tail.len() > MAX_TAIL {
        return None;
    }
    let start = (0..PACKET).find(|&o| tail[o..].iter().step_by(PACKET).all(|&b| b == SYNC))?;
    let from = (start..tail.len() - PACKET + 1)
        .step_by(PACKET)
        .rev()
        .filter(|&p| is_distinctive(&tail[p..p + PACKET]))
        .nth(ANCHOR_PACKETS - 1)?;
    let anchor = &tail[from..];
    find(tail, anchor).is_some_and(|at| at == from).then_some(anchor)
}

#[uniffi::export]
pub fn stream_splicer(tail: Vec<u8>) -> Option<Arc<StreamSplicer>> {
    let anchor = anchor(&tail)?;
    Some(Arc::new(StreamSplicer { finder: Finder::new(anchor).into_owned(), carry: Mutex::default() }))
}

#[uniffi::export]
impl StreamSplicer {
    pub fn push(&self, chunk: Vec<u8>) -> Option<u32> {
        if chunk.len() > MAX_CHUNK {
            return None;
        }
        let mut carry = self.carry.lock().ok()?;
        let before = carry.len();
        carry.extend_from_slice(&chunk);
        let len = self.finder.needle().len();
        if let Some(at) = self.finder.find(&carry) {
            return u32::try_from(at + len - before).ok();
        }
        let surplus = carry.len().saturating_sub(len - 1);
        carry.drain(..surplus);
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stream(packets: usize, seed: u64) -> Vec<u8> {
        let mut x = seed | 1;
        let mut out = Vec::with_capacity(packets * PACKET);
        for i in 0..packets {
            let null = i % 5 == 4;
            let pid: u16 = if null { NULL_PID } else { 0x100 };
            out.extend([SYNC, (pid >> 8) as u8, pid as u8, 0x10 | (i % 16) as u8]);
            for _ in 4..PACKET {
                x ^= x << 13;
                x ^= x >> 7;
                x ^= x << 17;
                out.push(if null { 0xFF } else { (x >> 24) as u8 });
            }
        }
        out
    }

    fn resume(tail: &[u8], fresh: &[u8], chunk: usize) -> Option<usize> {
        let s = stream_splicer(tail.to_vec())?;
        let mut seen = 0;
        for c in fresh.chunks(chunk) {
            if let Some(at) = s.push(c.to_vec()) {
                assert!(at as usize <= c.len() && at > 0);
                return Some(seen + at as usize);
            }
            seen += c.len();
        }
        None
    }

    #[test]
    fn continues_at_the_exact_byte() {
        let all = stream(4_000, 7);
        for cut in [300_000, 300_001, 300_187, 299_860] {
            for chunk in [1, 187, 1_500, 4_096, 65_536] {
                for start in [0, 100, 188 * 50] {
                    let at = resume(&all[cut - 65_536..cut], &all[start..], chunk).unwrap();
                    assert_eq!(start + at, cut);
                }
            }
        }
    }

    #[test]
    fn missing_overlap_is_reported() {
        let all = stream(4_000, 7);
        assert_eq!(resume(&all[100_000..160_000], &all[170_000..], 4_096), None);
        assert_eq!(resume(&all[100_000..160_000], &stream(4_000, 9), 4_096), None);
    }

    #[test]
    fn useless_tails_are_refused() {
        assert!(stream_splicer(Vec::new()).is_none());
        assert!(stream_splicer(vec![SYNC; 65_536]).is_none());
        assert!(stream_splicer(vec![0; 65_536]).is_none());
        assert!(stream_splicer(b"<html>".repeat(10_000)).is_none());
        assert!(stream_splicer(vec![1; MAX_TAIL + 1]).is_none());
        let nulls: Vec<u8> = (0..300).flat_map(|_| [SYNC, 0x1F, 0xFF, 0x10].into_iter().chain([0xFF; 184])).collect();
        assert!(stream_splicer(nulls).is_none());
        let part = stream(20, 3);
        assert!(stream_splicer(part.repeat(4)).is_none());
    }

    #[test]
    fn memory_stays_bounded() {
        let all = stream(1_000, 7);
        let s = stream_splicer(all[..65_536].to_vec()).unwrap();
        let noise = stream(5_000, 11);
        for c in noise.chunks(65_536) {
            assert_eq!(s.push(c.to_vec()), None);
            assert!(s.carry.lock().unwrap().len() < 65_536);
        }
        assert_eq!(s.push(vec![0; MAX_CHUNK + 1]), None);
    }
}
