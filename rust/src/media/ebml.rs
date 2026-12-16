// spec: RFC 8794 (Extensible Binary Meta Language), §4 (Variable-Size Integer), §5 (Element ID),
// §6 (Element Data Size, including §6.2 unknown data size), §7 (Element data types),
// §11.2 (EBML header elements), §11.3 (global elements).

//! EBML reading: element headers from a source or from bytes in memory, and the data types.

use super::error::{MResult, Reason, fail};
use super::source::{SourceReader, be};

/// RFC 8794 §11.2: the EBML header element and the DocType read from it.
pub(crate) const EBML: u64 = 0x1A45_DFA3;
pub(crate) const DOC_TYPE: u64 = 0x4282;
/// RFC 8794 §11.2: the header's other children, written by the muxer.
pub(crate) const EBML_VERSION: u64 = 0x4286;
pub(crate) const EBML_READ_VERSION: u64 = 0x42F7;
pub(crate) const EBML_MAX_ID_LENGTH: u64 = 0x42F2;
pub(crate) const EBML_MAX_SIZE_LENGTH: u64 = 0x42F3;
pub(crate) const DOC_TYPE_VERSION: u64 = 0x4287;
pub(crate) const DOC_TYPE_READ_VERSION: u64 = 0x4285;
/// RFC 8794 §11.3: global elements that may stand anywhere.
pub(crate) const CRC32: u64 = 0xBF;
pub(crate) const VOID: u64 = 0xEC;

/// §5: IDs are at most 4 octets long here.
const MAX_ID_LENGTH: usize = 4;
/// §6: Element Data Size is at most 8 octets long.
const MAX_SIZE_LENGTH: usize = 8;

/// One element's header: its ID (VINT_MARKER kept, as specifications write IDs), where it
/// starts, where its data starts, and its data size, `None` for an unknown size (§6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Element {
    pub id: u64,
    pub start: u64,
    pub data_start: u64,
    pub size: Option<u64>,
}

impl Element {
    /// The position just after the data, or `None` for an unknown size.
    pub fn end(&self) -> Option<u64> {
        self.size.map(|s| self.data_start + s)
    }
}

/// §4.1: the VINT length from its first octet (leading zero bits plus one), or 0 for a zero octet.
pub(crate) fn vint_length(first: u8) -> usize {
    if first == 0 { 0 } else { first.leading_zeros() as usize + 1 }
}

/// The element header at `at` in `bytes` (before `limit`), or `None` when it is not whole or
/// not valid. `base` is the file position of `bytes[0]`.
pub(crate) fn header_in(bytes: &[u8], at: usize, limit: usize, base: u64) -> Option<Element> {
    let limit = limit.min(bytes.len());
    if at >= limit {
        return None;
    }
    let id_length = vint_length(bytes[at]);
    if !(1..=MAX_ID_LENGTH).contains(&id_length) || at + id_length > limit {
        return None;
    }
    let id = be(bytes, at, id_length);
    let size_at = at + id_length;
    if size_at >= limit {
        return None;
    }
    let size_length = vint_length(bytes[size_at]);
    if !(1..=MAX_SIZE_LENGTH).contains(&size_length) || size_at + size_length > limit {
        return None;
    }
    let raw = be(bytes, size_at, size_length);
    let marker = 1u64 << (7 * size_length);
    let value = raw ^ marker;
    // §6.2: all VINT_DATA bits set means unknown size.
    let size = if value == marker - 1 { None } else { Some(value) };
    Some(Element { id, start: base + at as u64, data_start: base + (size_at + size_length) as u64, size })
}

/// The element header at file `position`, or `None` at the end of the source. Fails as malformed
/// (or truncated near the end) when the bytes there are not a valid header.
pub(crate) fn header_at(reader: &mut SourceReader, position: u64) -> MResult<Option<Element>> {
    if reader.at_end(position) {
        return Ok(None);
    }
    let bytes = reader.peek(position, MAX_ID_LENGTH + MAX_SIZE_LENGTH)?;
    if bytes.is_empty() {
        return Ok(None);
    }
    reader.visit(position)?;
    match header_in(&bytes, 0, bytes.len(), position) {
        Some(e) => Ok(Some(e)),
        None => {
            let reason = if bytes.len() < MAX_ID_LENGTH + MAX_SIZE_LENGTH { Reason::Truncated } else { Reason::Malformed };
            fail(reason, "invalid EBML element header", position)
        }
    }
}

/// The children of the element whose data is `bytes[from..to]`, each with the end of its data.
/// A child of unknown size runs to `to`. Stops at the first child that is not whole.
pub(crate) fn children(bytes: &[u8], from: usize, to: usize) -> Children<'_> {
    Children { bytes, at: from, to: to.min(bytes.len()) }
}

pub(crate) struct Children<'b> {
    bytes: &'b [u8],
    at: usize,
    to: usize,
}

impl Iterator for Children<'_> {
    type Item = (Element, usize);

    fn next(&mut self) -> Option<Self::Item> {
        if self.at >= self.to {
            return None;
        }
        let child = header_in(self.bytes, self.at, self.to, 0)?;
        let data_start = child.data_start as usize;
        let end = match child.size {
            Some(size) => {
                if size > (self.to - data_start) as u64 {
                    self.at = self.to;
                    return None;
                }
                data_start + size as usize
            }
            None => self.to,
        };
        self.at = end;
        Some((child, end))
    }
}

/// §7.2 Unsigned Integer: 0 to 8 octets, big-endian; empty is 0. `None` when longer.
pub(crate) fn unsigned(bytes: &[u8], from: usize, to: usize) -> Option<u64> {
    if to < from || to - from > 8 { None } else { Some(be(bytes, from, to - from)) }
}

/// §7.3 Float: 0, 4 or 8 octets, IEEE 754 big-endian; empty is 0.
pub(crate) fn float(bytes: &[u8], from: usize, to: usize) -> Option<f64> {
    match to.checked_sub(from)? {
        0 => Some(0.0),
        4 => Some(f32::from_bits(be(bytes, from, 4) as u32) as f64),
        8 => Some(f64::from_bits(be(bytes, from, 8))),
        _ => None,
    }
}

/// §7.4 String and §7.5 UTF-8: the text up to the first zero octet.
pub(crate) fn string(bytes: &[u8], from: usize, to: usize) -> String {
    let data = &bytes[from..to];
    let end = data.iter().position(|&b| b == 0).unwrap_or(data.len());
    String::from_utf8_lossy(&data[..end]).into_owned()
}

/// §4 and §5: the octets of element ID `id` (it already carries its VINT_MARKER).
pub(crate) fn id_bytes(id: u64) -> Vec<u8> {
    let length = (8 - id.leading_zeros() as usize / 8).max(1);
    id.to_be_bytes()[8 - length..].to_vec()
}

/// §4 and §6: `size` as a data size VINT of `length` octets (1 to 8), or of the fewest octets
/// when `length` is 0. All-ones is reserved for "unknown", so a value needs one bit of headroom.
pub(crate) fn size_bytes(size: u64, length: usize) -> Vec<u8> {
    let mut n = if length == 0 { 1 } else { length };
    while n < 8 && size >= (1u64 << (7 * n)) - 1 {
        n += 1;
    }
    let value = size | (1u64 << (7 * n));
    value.to_be_bytes()[8 - n..].to_vec()
}

/// §6.2: the one-octet data size that means "unknown".
#[cfg_attr(not(test), allow(dead_code))] // read by the tests
pub(crate) const UNKNOWN_SIZE_8: [u8; 8] = [0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vints_round_trip() {
        assert_eq!(id_bytes(0x1A45_DFA3), vec![0x1A, 0x45, 0xDF, 0xA3]);
        assert_eq!(id_bytes(0xEC), vec![0xEC]);
        assert_eq!(size_bytes(0, 0), vec![0x80]);
        assert_eq!(size_bytes(126, 0), vec![0xFE]);
        assert_eq!(size_bytes(127, 0), vec![0x40, 0x7F]);
        assert_eq!(size_bytes(5, 8), vec![0x01, 0, 0, 0, 0, 0, 0, 5]);
        let mut bytes = id_bytes(0x4282);
        bytes.extend(size_bytes(4, 0));
        bytes.extend(b"webm");
        let e = header_in(&bytes, 0, bytes.len(), 0).unwrap();
        assert_eq!((e.id, e.data_start, e.size), (0x4282, 3, Some(4)));
        assert_eq!(string(&bytes, 3, 7), "webm");
    }

    #[test]
    fn unknown_size_and_bad_headers() {
        let e = header_in(&[0x1F, 0x43, 0xB6, 0x75, 0xFF], 0, 5, 10).unwrap();
        assert_eq!((e.start, e.size), (10, None));
        assert_eq!(header_in(&[0x00, 0x81], 0, 2, 0), None);
        assert_eq!(header_in(&[0x81, 0x00], 0, 2, 0), None);
        assert_eq!(header_in(&[0x81], 0, 1, 0), None);
    }
}
