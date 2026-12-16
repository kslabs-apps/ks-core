// spec: ISO/IEC 14496-12 (ISO base media file format) §4.2 (Object structure: Box, FullBox,
// largesize, size 0 to the end of the file, 'uuid' extended type); Apple QuickTime File Format
// Specification, "Atoms" (the same layout).

//! Box (atom) headers, from a source (top level) or from bytes in memory (inside a loaded box).

use super::error::{MResult, Reason, fail};
use super::source::{SourceReader, be, fourcc_at, latin1};

/// One box's header: its type, where it starts, its header size and its whole size.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct BoxHeader {
    pub kind: [u8; 4],
    pub start: u64,
    pub header_size: u64,
    pub size: u64,
    /// Size 0 on a source of unknown length: the box runs to the end, wherever that is.
    pub open_ended: bool,
}

impl BoxHeader {
    pub fn data_start(&self) -> u64 {
        self.start + self.header_size
    }

    pub fn data_size(&self) -> u64 {
        self.size - self.header_size
    }

    pub fn end(&self) -> u64 {
        self.start.saturating_add(self.size)
    }

    /// `data_start` and `end` as indices into the bytes the header was read from.
    pub fn range(&self) -> (usize, usize) {
        (self.data_start() as usize, self.end() as usize)
    }
}

/// The box header at `at` in `bytes` before `limit`, or `None` when it is not whole or its size
/// does not fit. Size 0 runs to `limit`. `base` is the file position of `bytes[0]`.
pub(crate) fn header_in(bytes: &[u8], at: usize, limit: usize, base: u64) -> Option<BoxHeader> {
    let limit = limit.min(bytes.len());
    if at >= limit || limit - at < 8 {
        return None;
    }
    let mut size = be(bytes, at, 4);
    let kind = fourcc_at(bytes, at + 4);
    let mut header_size = 8u64;
    if size == 1 {
        if limit - at < 16 {
            return None;
        }
        size = be(bytes, at + 8, 8);
        header_size = 16;
    } else if size == 0 {
        size = (limit - at) as u64;
    }
    if &kind == b"uuid" {
        header_size += 16;
    }
    if size < header_size || size > (limit - at) as u64 {
        return None;
    }
    Some(BoxHeader { kind, start: base + at as u64, header_size, size, open_ended: false })
}

/// The top-level box header at file `position`, or `None` at the end of the source. Size 0 runs
/// to the end of the source. Fails as malformed when the header is not valid.
pub(crate) fn header_at(reader: &mut SourceReader, position: u64) -> MResult<Option<BoxHeader>> {
    if reader.at_end(position) {
        return Ok(None);
    }
    let bytes = reader.peek(position, 32)?;
    if bytes.is_empty() {
        return Ok(None);
    }
    reader.visit(position)?;
    if bytes.len() < 8 {
        return fail(Reason::Truncated, "box header cut", position);
    }
    let mut size = be(&bytes, 0, 4);
    let kind = fourcc_at(&bytes, 4);
    let mut header_size = 8u64;
    let mut open_ended = false;
    match size {
        1 => {
            if bytes.len() < 16 {
                return fail(Reason::Truncated, "box header cut", position);
            }
            size = be(&bytes, 8, 8);
            header_size = 16;
        }
        0 => match reader.size {
            Some(s) => size = s - position,
            None => {
                size = u64::MAX - position;
                open_ended = true;
            }
        },
        _ => {}
    }
    if &kind == b"uuid" {
        header_size += 16;
    }
    if size < header_size {
        return fail(Reason::Malformed, format!("box '{}' of {size} bytes", printable(&kind)), position);
    }
    Ok(Some(BoxHeader { kind, start: position, header_size, size, open_ended }))
}

/// The child boxes in `bytes[from..to]`; stops at the first child that is not whole.
pub(crate) fn children(bytes: &[u8], from: usize, to: usize) -> Children<'_> {
    Children { bytes, at: from, to }
}

pub(crate) struct Children<'b> {
    bytes: &'b [u8],
    at: usize,
    to: usize,
}

impl Iterator for Children<'_> {
    type Item = BoxHeader;

    fn next(&mut self) -> Option<BoxHeader> {
        if self.at >= self.to {
            return None;
        }
        let child = header_in(self.bytes, self.at, self.to, 0)?;
        self.at = child.end() as usize;
        Some(child)
    }
}

/// The first child of type `kind` in `bytes[from..to]`.
pub(crate) fn child(bytes: &[u8], from: usize, to: usize, kind: &[u8; 4]) -> Option<BoxHeader> {
    children(bytes, from, to).find(|b| &b.kind == kind)
}

/// A box type made safe for messages.
pub(crate) fn printable(kind: &[u8; 4]) -> String {
    latin1(kind).chars().map(|c| if (' '..='~').contains(&c) { c } else { '?' }).collect()
}
