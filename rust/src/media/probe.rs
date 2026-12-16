// spec: container signatures: RFC 8794 §11.2.1 (EBML header ID 0x1A45DFA3) and §11.2.6 (DocType);
// ISO/IEC 14496-12 §4.2 and §4.3 (box header, ftyp) with the QuickTime File Format's top-level atom
// types; ITU-T H.222.0 §2.4.3.2 (transport packet sync byte 0x47, 188-octet packets); RFC 3533 §6
// ("OggS"); RFC 9639 §6 ("fLaC"); the RIFF WAVE and AVI forms (Microsoft RIFF documentation); ASF
// header object GUID (Microsoft ASF specification); FLV header (Adobe Flash Video File Format
// Specification v10.1, Annex E.2); ID3v2 header (id3.org ID3v2.4.0 §3.1); ADTS and MPEG audio
// frame sync words. The same detection as media-core's `MediaProbe.kt`.

//! Recognise a container from its first bytes, and describe a file from its headers.

use std::path::Path;

use super::error::{MediaError, MediaLimits, Reason};
use super::model::{ContainerFormat, MediaInfo};
use super::source::{ByteSource, FileSource, SliceSource, SourceReader, fourcc_at};
use super::{matroska, mp4};

/// Recognises the container from the first bytes of `source`, or [`ContainerFormat::Unknown`].
pub fn detect(source: &mut dyn ByteSource) -> ContainerFormat {
    let mut reader = SourceReader::new(Box::new(source), MediaLimits::DEFAULT);
    match reader.peek(0, 512) {
        Ok(bytes) => detect_bytes(&bytes),
        Err(_) => ContainerFormat::Unknown,
    }
}

/// Describes the file in `source` from its headers (container, tracks, codecs, languages,
/// durations, sizes, HDR flags) without decoding anything, within `limits`. Reads MP4, MOV, M4A,
/// Matroska and WebM; other containers are recognised and refused with
/// [`Reason::UnsupportedContainer`]. Blocking: call it off the UI thread.
pub fn probe(source: &mut dyn ByteSource, limits: MediaLimits) -> Result<MediaInfo, MediaError> {
    let mut reader = SourceReader::new(Box::new(source), limits);
    let mut container = ContainerFormat::Unknown;
    let result = reader.peek(0, 512).and_then(|head| {
        container = detect_bytes(&head);
        match container {
            ContainerFormat::Matroska | ContainerFormat::Webm => matroska::probe(&mut reader),
            ContainerFormat::Mp4 | ContainerFormat::Mov | ContainerFormat::M4a => mp4::probe(&mut reader),
            ContainerFormat::Unknown => Err(MediaError::new(Reason::UnknownFormat, "not a recognised media container", None)),
            other => Err(MediaError::new(Reason::UnsupportedContainer, format!("{} is recognised but not read", other.name()), None)),
        }
    });
    result.map_err(|e| e.in_container(container))
}

/// [`probe`] of the local file at `path`, with the default limits.
pub fn probe_file(path: &Path) -> Result<MediaInfo, MediaError> {
    let mut source = FileSource::open(path).map_err(|e| MediaError::new(Reason::Io, format!("cannot open: {e}"), None))?;
    probe(&mut source, MediaLimits::DEFAULT)
}

/// [`probe`] of bytes in memory, with the default limits.
pub fn probe_bytes(bytes: &[u8]) -> Result<MediaInfo, MediaError> {
    probe(&mut SliceSource(bytes), MediaLimits::DEFAULT)
}

/// Top-level box types that start ISO BMFF and QuickTime files.
const TOP_LEVEL_BOXES: [&[u8; 4]; 9] = [b"ftyp", b"moov", b"mdat", b"free", b"skip", b"wide", b"pnot", b"styp", b"sidx"];

/// The container whose signature starts `b`.
pub(crate) fn detect_bytes(b: &[u8]) -> ContainerFormat {
    let at = |i: usize, values: &[u8]| b.len() >= i + values.len() && b[i..i + values.len()] == *values;
    if at(0, &[0x1A, 0x45, 0xDF, 0xA3]) {
        return matroska_doc_type(b);
    }
    if b.len() >= 8 && TOP_LEVEL_BOXES.contains(&&fourcc_at(b, 4)) {
        return iso_family(b);
    }
    if at(0, b"OggS") {
        return ContainerFormat::Ogg;
    }
    if at(0, b"fLaC") {
        return ContainerFormat::Flac;
    }
    if at(0, b"RIFF") && at(8, b"WAVE") {
        return ContainerFormat::Wav;
    }
    if at(0, b"RIFF") && at(8, b"AVI ") {
        return ContainerFormat::Avi;
    }
    if at(0, &[0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C]) {
        return ContainerFormat::Asf;
    }
    if at(0, b"FLV") && at(3, &[0x01]) {
        return ContainerFormat::Flv;
    }
    if at(0, &[0x47]) && at(188, &[0x47]) && (b.len() < 377 || at(376, &[0x47])) {
        return ContainerFormat::MpegTs;
    }
    if at(4, &[0x47]) && at(196, &[0x47]) {
        return ContainerFormat::M2ts;
    }
    if at(0, b"ID3") {
        return ContainerFormat::Mp3;
    }
    if b.len() >= 2 && b[0] == 0xFF && b[1] & 0xF6 == 0xF0 {
        return ContainerFormat::Adts;
    }
    if b.len() >= 2 && b[0] == 0xFF && b[1] & 0xE0 == 0xE0 && b[1] & 0x06 != 0 {
        return ContainerFormat::Mp3;
    }
    ContainerFormat::Unknown
}

/// MP4, MOV or M4A from the `ftyp` major brand (QuickTime files may have no `ftyp`).
fn iso_family(b: &[u8]) -> ContainerFormat {
    if &fourcc_at(b, 4) != b"ftyp" || b.len() < 12 {
        return ContainerFormat::Mov;
    }
    match &fourcc_at(b, 8) {
        b"qt  " => ContainerFormat::Mov,
        b"M4A " | b"M4B " | b"M4P " => ContainerFormat::M4a,
        _ => ContainerFormat::Mp4,
    }
}

/// WebM or Matroska from the DocType in the EBML header (both share the signature).
fn matroska_doc_type(b: &[u8]) -> ContainerFormat {
    // RFC 8794 §11.2.6: DocType 0x4282; the header is small, so it is within the first bytes.
    let mut i = 4;
    while i + 3 < b.len() {
        if b[i] == 0x42 && b[i + 1] == 0x82 {
            let size_byte = b[i + 2];
            if size_byte & 0x80 != 0 {
                let length = (size_byte & 0x7F) as usize;
                if i + 3 + length > b.len() {
                    break;
                }
                let text = String::from_utf8_lossy(&b[i + 3..i + 3 + length]);
                return if text.trim_end_matches('\0') == "webm" { ContainerFormat::Webm } else { ContainerFormat::Matroska };
            }
        }
        i += 1;
    }
    ContainerFormat::Matroska
}
