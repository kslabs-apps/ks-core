// spec: none (byte sources and bounded big-endian reading shared by the EBML and ISO BMFF
// readers, as media-core's `ByteSource.kt` and `internal/Readers.kt`).

//! Where the bytes come from, and bounded reading of them.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

use super::error::{MResult, MediaError, MediaLimits, Reason, fail};

/// Random-access bytes: a file, or bytes in memory.
pub trait ByteSource {
    /// The size in bytes, or `None` when it is not known.
    fn size(&self) -> Option<u64>;
    /// Reads up to `buf.len()` bytes at `position`; fewer (or 0) only at the end.
    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> io::Result<usize>;
}

impl<T: ByteSource + ?Sized> ByteSource for &mut T {
    fn size(&self) -> Option<u64> {
        (**self).size()
    }

    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> io::Result<usize> {
        (**self).read_at(position, buf)
    }
}

impl<T: ByteSource + ?Sized> ByteSource for Box<T> {
    fn size(&self) -> Option<u64> {
        (**self).size()
    }

    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> io::Result<usize> {
        (**self).read_at(position, buf)
    }
}

/// A local file.
pub struct FileSource {
    file: File,
    size: u64,
}

impl FileSource {
    /// Opens `path` for reading.
    pub fn open(path: &Path) -> io::Result<Self> {
        let file = File::open(path)?;
        let size = file.metadata()?.len();
        Ok(FileSource { file, size })
    }
}

impl ByteSource for FileSource {
    fn size(&self) -> Option<u64> {
        Some(self.size)
    }

    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> io::Result<usize> {
        if position >= self.size {
            return Ok(0);
        }
        self.file.seek(SeekFrom::Start(position))?;
        let mut done = 0;
        while done < buf.len() {
            match self.file.read(&mut buf[done..]) {
                Ok(0) => break,
                Ok(n) => done += n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(e) => return Err(e),
            }
        }
        Ok(done)
    }
}

/// Bytes in memory.
pub struct SliceSource<'a>(pub &'a [u8]);

impl ByteSource for SliceSource<'_> {
    fn size(&self) -> Option<u64> {
        Some(self.0.len() as u64)
    }

    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> io::Result<usize> {
        let len = self.0.len() as u64;
        if position >= len {
            return Ok(0);
        }
        let from = position as usize;
        let n = buf.len().min(self.0.len() - from);
        buf[..n].copy_from_slice(&self.0[from..from + n]);
        Ok(n)
    }
}

const WINDOW: usize = 64 * 1024;

/// Reads ranges of a source for the parsers, keeping one window of recent bytes so the many small
/// header reads of a walk cost one read each. Counts visited structures against the limits.
pub(crate) struct SourceReader<'a> {
    source: Box<dyn ByteSource + 'a>,
    pub limits: MediaLimits,
    pub size: Option<u64>,
    window_start: u64,
    window: Vec<u8>,
    visited: u64,
    kept: u64,
}

impl<'a> SourceReader<'a> {
    pub fn new(source: Box<dyn ByteSource + 'a>, limits: MediaLimits) -> Self {
        let size = source.size();
        SourceReader { source, limits, size, window_start: 0, window: Vec::new(), visited: 0, kept: 0 }
    }

    /// Counts one more structure visited; fails past the limit.
    pub fn visit(&mut self, position: u64) -> MResult<()> {
        self.visited += 1;
        if self.visited > self.limits.max_elements {
            return fail(Reason::LimitExceeded, format!("more than {} elements", self.limits.max_elements), position);
        }
        Ok(())
    }

    /// Whether `position` is at or past the end of a source of known size.
    pub fn at_end(&self, position: u64) -> bool {
        self.size.is_some_and(|s| position >= s)
    }

    /// Up to `length` bytes at `position`, fewer only at the end of the source.
    pub fn peek(&mut self, position: u64, length: usize) -> MResult<Vec<u8>> {
        if length > WINDOW {
            return self.read_raw(position, length);
        }
        let in_window = position >= self.window_start
            && position + length as u64 <= self.window_start + self.window.len() as u64;
        if !in_window {
            self.window = self.read_raw(position, WINDOW)?;
            self.window_start = position;
        }
        let from = (position - self.window_start) as usize;
        let to = (from + length).min(self.window.len());
        Ok(if from >= to { Vec::new() } else { self.window[from..to].to_vec() })
    }

    /// [`SourceReader::read_fully`] for a structure the caller keeps (a `moov`, a Tracks element):
    /// it also counts towards [`MediaLimits::max_total_allocation_bytes`], checked before reading.
    pub fn read_kept(&mut self, position: u64, length: u64) -> MResult<Vec<u8>> {
        if length > self.limits.max_total_allocation_bytes.saturating_sub(self.kept) {
            return fail(
                Reason::LimitExceeded,
                format!("structures of more than {} bytes in all", self.limits.max_total_allocation_bytes),
                position,
            );
        }
        let bytes = self.read_fully(position, length)?;
        self.kept += length;
        Ok(bytes)
    }

    /// Exactly `length` bytes at `position`, within the element limit; fails when the source ends
    /// first. For bytes dropped before the next read (a `moof`, a packet); see [`SourceReader::read_kept`].
    pub fn read_fully(&mut self, position: u64, length: u64) -> MResult<Vec<u8>> {
        if length > self.limits.max_element_bytes {
            return fail(
                Reason::LimitExceeded,
                format!("structure of {length} bytes is over {}", self.limits.max_element_bytes),
                position,
            );
        }
        let bytes = self.peek(position, length as usize)?;
        if (bytes.len() as u64) < length {
            return fail(Reason::Truncated, "file ends inside a structure", position);
        }
        Ok(bytes)
    }

    fn read_raw(&mut self, position: u64, length: usize) -> MResult<Vec<u8>> {
        let want = match self.size {
            Some(s) => (length as u64).min(s.saturating_sub(position)) as usize,
            None => length,
        };
        // The allocation is tried, not assumed: no memory is a limit result, never an abort.
        let mut out = Vec::new();
        if out.try_reserve_exact(want).is_err() {
            return fail(Reason::LimitExceeded, format!("no memory for {want} bytes"), position);
        }
        out.resize(want, 0);
        let mut done = 0;
        while done < want {
            match self.source.read_at(position + done as u64, &mut out[done..]) {
                Ok(0) => break,
                Ok(n) => done += n,
                Err(e) => return fail(Reason::Io, format!("read failed: {e}"), position + done as u64),
            }
        }
        out.truncate(done);
        Ok(out)
    }
}

/// Big-endian reads from a byte slice between `at` and `end`; any read past `end` fails as truncated.
pub(crate) struct Cursor<'b> {
    pub bytes: &'b [u8],
    pub at: usize,
    pub end: usize,
}

impl<'b> Cursor<'b> {
    pub fn new(bytes: &'b [u8], at: usize, end: usize) -> Self {
        Cursor { bytes, at, end: end.min(bytes.len()) }
    }

    pub fn remaining(&self) -> usize {
        self.end.saturating_sub(self.at)
    }

    pub fn need(&self, n: usize) -> MResult<()> {
        if n > self.remaining() {
            return Err(MediaError::new(Reason::Truncated, "structure ends early", Some(self.at as u64)));
        }
        Ok(())
    }

    pub fn u8(&mut self) -> MResult<u8> {
        self.need(1)?;
        self.at += 1;
        Ok(self.bytes[self.at - 1])
    }

    pub fn u16(&mut self) -> MResult<u16> {
        self.need(2)?;
        self.at += 2;
        Ok(be(self.bytes, self.at - 2, 2) as u16)
    }

    pub fn u24(&mut self) -> MResult<u32> {
        self.need(3)?;
        self.at += 3;
        Ok(be(self.bytes, self.at - 3, 3) as u32)
    }

    pub fn u32(&mut self) -> MResult<u32> {
        self.need(4)?;
        self.at += 4;
        Ok(be(self.bytes, self.at - 4, 4) as u32)
    }

    pub fn u64(&mut self) -> MResult<u64> {
        self.need(8)?;
        self.at += 8;
        Ok(be(self.bytes, self.at - 8, 8))
    }

    pub fn skip(&mut self, n: usize) -> MResult<()> {
        self.need(n)?;
        self.at += n;
        Ok(())
    }

    pub fn fourcc(&mut self) -> MResult<[u8; 4]> {
        self.need(4)?;
        self.at += 4;
        Ok(fourcc_at(self.bytes, self.at - 4))
    }
}

/// Big-endian unsigned value of `length` bytes (0 to 8) at `at`. The caller checks the bounds.
pub(crate) fn be(bytes: &[u8], at: usize, length: usize) -> u64 {
    bytes[at..at + length].iter().fold(0u64, |v, &b| (v << 8) | b as u64)
}

/// The four bytes at `at`. The caller checks the bounds.
pub(crate) fn fourcc_at(bytes: &[u8], at: usize) -> [u8; 4] {
    [bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]]
}

/// A box type or codec tag as text, one char per byte (ISO-8859-1), as media-core shows them.
pub(crate) fn latin1(bytes: &[u8]) -> String {
    bytes.iter().map(|&b| b as char).collect()
}

/// UTF-8 text with bad sequences replaced.
pub(crate) fn utf8(bytes: &[u8]) -> String {
    String::from_utf8_lossy(bytes).into_owned()
}

/// `text` with trailing NULs removed, or `None` when what is left is blank.
pub(crate) fn non_blank(text: String) -> Option<String> {
    let t = text.trim_end_matches('\0');
    if t.trim().is_empty() { None } else { Some(t.to_string()) }
}
