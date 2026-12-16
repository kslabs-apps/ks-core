// spec: none (error model and limits shared by every parser, as media-core's `MediaError.kt`;
// specs/plan-media-engine.md, section 6).

//! Why a file could not be read, and the bounds every parser keeps.

use std::fmt;

use super::model::ContainerFormat;

/// The bounds every parser keeps, because media files are untrusted input.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MediaLimits {
    /// The largest single structure read into memory (a Matroska Tracks element, an MP4 `moov`).
    pub max_element_bytes: u64,
    /// The most tracks one file may declare.
    pub max_tracks: usize,
    /// The most elements or boxes visited in one probe, scanning included.
    pub max_elements: u64,
    /// The most SeekHeads followed in a Matroska file.
    pub max_seek_heads: usize,
    /// The deepest nesting of boxes or elements a parser descends into (real files stay under 12).
    pub max_nesting_depth: u32,
    /// The most samples one track may hold: declared in its tables, or written by a merge (about
    /// 90 hours at 60 frames a second).
    pub max_sample_count: u64,
    /// The most bytes of structures one probe or reader keeps in memory, all structures together.
    pub max_total_allocation_bytes: u64,
}

impl MediaLimits {
    /// The defaults, the same as media-core's.
    pub const DEFAULT: MediaLimits = MediaLimits {
        max_element_bytes: 64 * 1024 * 1024,
        max_tracks: 512,
        max_elements: 2_000_000,
        max_seek_heads: 8,
        max_nesting_depth: 64,
        max_sample_count: 20_000_000,
        max_total_allocation_bytes: 256 * 1024 * 1024,
    };

    /// Fails when a structure at `depth` (1 for a top-level box or a Segment's child) is nested
    /// deeper than [`MediaLimits::max_nesting_depth`].
    pub(crate) fn check_nesting(&self, depth: u32, position: u64) -> MResult<()> {
        if depth > self.max_nesting_depth {
            return fail(Reason::LimitExceeded, format!("structures nested deeper than {}", self.max_nesting_depth), position);
        }
        Ok(())
    }

    /// Fails when one track declares more than [`MediaLimits::max_sample_count`] samples.
    pub(crate) fn check_samples(&self, count: u64, position: u64) -> MResult<()> {
        if count > self.max_sample_count {
            return fail(Reason::LimitExceeded, format!("a track of {count} samples is over {}", self.max_sample_count), position);
        }
        Ok(())
    }
}

impl Default for MediaLimits {
    fn default() -> Self {
        Self::DEFAULT
    }
}

/// The kinds of failure.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Reason {
    /// The bytes match no container we know.
    UnknownFormat,
    /// The container is recognised but not read: see [`MediaError::container`].
    UnsupportedContainer,
    /// A track's codec cannot be written to the requested container.
    UnsupportedCodec,
    /// The file breaks its container's rules.
    Malformed,
    /// The file ends before a structure it needs.
    Truncated,
    /// The file exceeds a [`MediaLimits`] bound.
    LimitExceeded,
    /// Reading or writing failed.
    Io,
}

impl Reason {
    /// media-core's name for it (`UNSUPPORTED_CONTAINER`).
    pub fn name(self) -> &'static str {
        match self {
            Self::UnknownFormat => "UNKNOWN_FORMAT",
            Self::UnsupportedContainer => "UNSUPPORTED_CONTAINER",
            Self::UnsupportedCodec => "UNSUPPORTED_CODEC",
            Self::Malformed => "MALFORMED",
            Self::Truncated => "TRUNCATED",
            Self::LimitExceeded => "LIMIT_EXCEEDED",
            Self::Io => "IO",
        }
    }
}

/// Why a file could not be read, and where. Parsers return this; they never panic on a bad file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MediaError {
    /// The kind of failure.
    pub reason: Reason,
    /// A short English description for logs (apps word their own messages).
    pub message: String,
    /// The container the file was recognised as, or [`ContainerFormat::Unknown`].
    pub container: ContainerFormat,
    /// The byte position the failure was found at, if known.
    pub position: Option<u64>,
}

impl MediaError {
    pub(crate) fn new(reason: Reason, message: impl Into<String>, position: Option<u64>) -> Self {
        MediaError { reason, message: message.into(), container: ContainerFormat::Unknown, position }
    }

    pub(crate) fn io(e: &std::io::Error) -> Self {
        Self::new(Reason::Io, e.to_string(), None)
    }

    pub(crate) fn in_container(mut self, container: ContainerFormat) -> Self {
        self.container = container;
        self
    }
}

impl fmt::Display for MediaError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} ({}", self.message, self.reason.name())?;
        if let Some(p) = self.position {
            write!(f, " at {p}")?;
        }
        write!(f, ")")
    }
}

impl std::error::Error for MediaError {}

/// Shorthand for results inside the media module.
pub(crate) type MResult<T> = Result<T, MediaError>;

/// An error of `reason` at `position`.
pub(crate) fn fail<T>(reason: Reason, message: impl Into<String>, position: u64) -> MResult<T> {
    Err(MediaError::new(reason, message, Some(position)))
}
