//! Where a message begins and ends: 4 bytes, big-endian, then that many bytes. The top bit says
//! that the message continues in the next frame. A frame of zero bytes is a keep-alive and is
//! discarded without delivering a message.
#![forbid(unsafe_code)]

use zeroize::Zeroize;

use crate::types::Invalid;

/// Maximum bytes in a single frame (1 MiB).
pub const LARGEST_FRAME: usize = 1 << 20;
const MORE: u32 = 1 << 31;
const HEAD: usize = 4;

/// Splits `message` into ready-to-send length-prefixed frames.
pub fn frames(message: &[u8]) -> impl Iterator<Item = Vec<u8>> + '_ {
    let count = message.len().div_ceil(LARGEST_FRAME).max(1);
    (0..count).map(move |n| {
        let part = &message[n * LARGEST_FRAME..message.len().min((n + 1) * LARGEST_FRAME)];
        let more = if n + 1 < count { MORE } else { 0 };
        let head = u32::try_from(part.len()).expect("a frame is small") | more;
        [&head.to_be_bytes()[..], part].concat()
    })
}

/// Reassembles messages from incoming chunks. Wipes consumed buffers because pairing tokens may pass through.
#[derive(Default)]
pub struct Joiner {
    raw: Vec<u8>,
    /// Number of bytes already consumed from the front of `raw`.
    done: usize,
    message: Vec<u8>,
}

impl Drop for Joiner {
    fn drop(&mut self) {
        self.raw.zeroize();
        self.message.zeroize();
    }
}

impl Joiner {
    pub fn add(&mut self, bytes: &[u8]) {
        if self.done == self.raw.len() {
            self.raw.zeroize();
            self.done = 0;
        }
        self.raw.drain(..std::mem::take(&mut self.done));
        self.raw.extend_from_slice(bytes);
    }

    /// Returns the next complete message, or `None` if more bytes are needed.
    /// Rejects any message whose header claims more than `limit` bytes before buffering it.
    pub fn next(&mut self, limit: usize) -> Result<Option<Vec<u8>>, Invalid> {
        loop {
            let rest = &self.raw[self.done..];
            let Some((head, rest)) = rest.split_first_chunk::<HEAD>() else {
                return Ok(None);
            };
            let head = u32::from_be_bytes(*head);
            let (more, length) = (head & MORE != 0, (head & !MORE) as usize);
            if length > LARGEST_FRAME
                || self.message.len().checked_add(length).is_none_or(|n| n > limit)
            {
                return Err(Invalid("a message is too large"));
            }
            // Reject empty continuation frames so a peer cannot stall forever.
            if more && length == 0 {
                return Err(Invalid("an empty part"));
            }
            let Some(part) = rest.get(..length) else {
                return Ok(None);
            };
            self.message.extend_from_slice(part);
            self.done += HEAD + length;
            if !more && !self.message.is_empty() {
                return Ok(Some(std::mem::take(&mut self.message)));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn all(joiner: &mut Joiner, limit: usize) -> Vec<Vec<u8>> {
        std::iter::from_fn(|| joiner.next(limit).unwrap()).collect()
    }

    #[test]
    fn messages_come_out_as_they_went_in_whatever_the_pieces() {
        let messages = [
            vec![1],
            vec![2; 10],
            vec![3; 70_000],
            vec![4; LARGEST_FRAME],
            vec![5; LARGEST_FRAME * 2 + 1],
        ];
        let bytes: Vec<u8> = messages
            .iter()
            .flat_map(|m| frames(m).chain(frames(&[])))
            .flatten()
            .collect();
        for piece in [1021, 65_536, bytes.len()] {
            let (mut joiner, mut out) = (Joiner::default(), Vec::new());
            for part in bytes.chunks(piece) {
                joiner.add(part);
                out.extend(all(&mut joiner, LARGEST_FRAME * 3));
            }
            assert!(out == messages, "{piece}");
        }
        let (mut joiner, mut out) = (Joiner::default(), Vec::new());
        for byte in frames(b"one").chain(frames(b"two")).flatten() {
            joiner.add(&[byte]);
            out.extend(all(&mut joiner, 3));
        }
        assert_eq!(out, [b"one", b"two"]);
    }

    #[test]
    fn what_is_too_large_is_refused_by_its_head_alone() {
        let refused = |bytes: &[u8], limit| {
            let mut joiner = Joiner::default();
            joiner.add(bytes);
            joiner.next(limit).is_err()
        };
        assert!(refused(&11u32.to_be_bytes(), 10));
        assert!(!refused(&10u32.to_be_bytes(), 10));
        assert!(refused(&(LARGEST_FRAME as u32 + 1).to_be_bytes(), usize::MAX));
        assert!(refused(&u32::MAX.to_be_bytes(), usize::MAX));
        assert!(refused(&MORE.to_be_bytes(), 10), "an empty part");
        let part = |n: u32| [&(n | MORE).to_be_bytes()[..], &vec![0; n as usize]].concat();
        assert!(refused(&[part(6), part(6)].concat(), 10), "parts together");
    }

    #[test]
    fn signs_of_life_take_no_room() {
        let mut joiner = Joiner::default();
        for _ in 0..1000 {
            joiner.add(&[0; 400]);
            assert_eq!(joiner.next(10), Ok(None));
        }
        assert!(joiner.raw.len() <= 400);
    }
}
