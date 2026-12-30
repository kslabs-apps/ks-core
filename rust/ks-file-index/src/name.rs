//! Names: the round trip between the system and our bytes, and the form that is searched.
//!
//! Stored are the bytes of the name as they are: UTF-8 or any other bytes on the Mac and Android, WTF-8 (UTF-8 that may
//! hold lone surrogates) on Windows. The searched form: canonical decomposition (NFD), small letters, without signs
//! that nobody sees.

use std::ffi::{OsStr, OsString};

use crate::tables::{CLASSES, DECOMPOSED, PARTS};

#[cfg(not(windows))]
pub(crate) fn to_bytes(name: &OsStr) -> Vec<u8> {
    std::os::unix::ffi::OsStrExt::as_bytes(name).to_vec()
}

#[cfg(not(windows))]
pub(crate) fn from_bytes(bytes: &[u8]) -> OsString {
    std::os::unix::ffi::OsStringExt::from_vec(bytes.to_vec())
}

#[cfg(windows)]
pub(crate) fn to_bytes(name: &OsStr) -> Vec<u8> {
    let mut out = Vec::with_capacity(name.len());
    wtf8_push(&mut out, std::os::windows::ffi::OsStrExt::encode_wide(name));
    out
}

#[cfg(windows)]
pub(crate) fn from_bytes(bytes: &[u8]) -> OsString {
    std::os::windows::ffi::OsStringExt::from_wide(&wtf8_to_wide(bytes))
}

/// Appends UTF-16, which may hold lone surrogates, as WTF-8. Nothing is lost.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn wtf8_push(out: &mut Vec<u8>, wide: impl Iterator<Item = u16>) {
    for unit in char::decode_utf16(wide) {
        match unit {
            Ok(c) => out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes()),
            Err(lone) => {
                let s = lone.unpaired_surrogate();
                out.extend_from_slice(&[0xE0 | (s >> 12) as u8, 0x80 | (s >> 6 & 0x3F) as u8, 0x80 | (s & 0x3F) as u8]);
            }
        }
    }
}

/// The other way. Bytes that are not WTF-8 (only in a damaged list) become U+FFFD.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn wtf8_to_wide(bytes: &[u8]) -> Vec<u16> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut rest = bytes;
    while !rest.is_empty() {
        match std::str::from_utf8(rest) {
            Ok(good) => {
                out.extend(good.encode_utf16());
                break;
            }
            Err(e) => {
                let (good, bad) = rest.split_at(e.valid_up_to());
                out.extend(std::str::from_utf8(good).unwrap_or("").encode_utf16());
                if let [0xED, b @ 0xA0..=0xBF, c @ 0x80..=0xBF, ..] = *bad {
                    out.push(0xD000 | u16::from(b & 0x3F) << 6 | u16::from(c & 0x3F));
                    rest = &bad[3..];
                } else {
                    out.push(0xFFFD);
                    rest = &bad[1..];
                }
            }
        }
    }
    out
}

/// Signs that nobody sees: joiners (Hindi can be typed with and without them), direction signs, variation selectors.
fn unseen(c: char) -> bool {
    matches!(c, '\u{AD}' | '\u{61C}' | '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2069}' | '\u{FE00}'..='\u{FE0F}' | '\u{FEFF}')
}

fn class(c: char) -> u8 {
    let cp = c as u32;
    if cp < 0x300 {
        return 0;
    }
    let i = CLASSES.partition_point(|r| r.1 < cp);
    CLASSES.get(i).map_or(0, |r| if r.0 <= cp { r.2 } else { 0 })
}

fn decompose(c: char, out: &mut Vec<char>) {
    let cp = c as u32;
    if cp < 0xC0 {
        return out.push(c);
    }
    if (0xAC00..0xD7A4).contains(&cp) {
        let s = cp - 0xAC00;
        out.extend([0x1100 + s / 588, 0x1161 + s % 588 / 28].into_iter().filter_map(char::from_u32));
        if !s.is_multiple_of(28) {
            out.extend(char::from_u32(0x11A7 + s % 28));
        }
        return;
    }
    match DECOMPOSED.binary_search_by_key(&cp, |r| r.0) {
        Ok(i) => {
            let (_, start, len) = DECOMPOSED[i];
            out.extend(PARTS[start as usize..start as usize + len as usize].iter().filter_map(|&p| char::from_u32(p)));
        }
        Err(_) => out.push(c),
    }
}

/// The searched form of a text.
pub(crate) fn fold(text: &str) -> String {
    if text.is_ascii() {
        return text.to_ascii_lowercase();
    }
    let mut signs = Vec::with_capacity(text.len());
    let mut one = Vec::new();
    for c in text.chars().filter(|&c| !unseen(c)) {
        one.clear();
        decompose(c, &mut one);
        for &part in &one {
            signs.extend(part.to_lowercase().map(|l| if l == 'ς' { 'σ' } else { l }));
        }
    }
    // Marks on one letter in the order of their class: the order of typing must not matter.
    let mut i = 0;
    while i < signs.len() {
        if class(signs[i]) == 0 {
            i += 1;
            continue;
        }
        let end = signs[i..].iter().position(|&c| class(c) == 0).map_or(signs.len(), |n| i + n);
        signs[i..end].sort_by_key(|&c| class(c));
        i = end;
    }
    signs.into_iter().collect()
}

/// The searched form of the bytes of a name. `None`: plain ASCII, the search looks at the name itself.
pub(crate) fn folded_name(name: &[u8]) -> Option<Vec<u8>> {
    if name.is_ascii() {
        return None;
    }
    Some(fold(&String::from_utf8_lossy(name)).into_bytes())
}

/// The part after the last dot. Not for names like `.profile`.
pub(crate) fn ending(name: &[u8]) -> Option<&[u8]> {
    let dot = name.iter().rposition(|&b| b == b'.')?;
    (dot > 0 && dot + 1 < name.len()).then(|| &name[dot + 1..])
}

/// The name for the screen: hidden signs that turn the direction of writing (they can make `...gpj.exe` look like a
/// picture) are shown as `[U+202E]`, parts that are not Unicode as `\u{FFFD}`.
pub fn display_name(name: &OsStr) -> String {
    let text = name.to_string_lossy();
    let turns = |c: char| matches!(c, '\u{61C}' | '\u{200E}' | '\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}');
    if !text.contains(turns) {
        return text.into_owned();
    }
    let mut out = String::with_capacity(text.len() + 8);
    for c in text.chars() {
        if turns(c) {
            out.push_str(&format!("[U+{:04X}]", c as u32));
        } else {
            out.push(c);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_that_are_not_unicode_survive() {
        let wide = [0x61, 0xD800, 0x62, 0xDC00, 0xD83D, 0xDE00, 0xDFFF];
        let mut bytes = Vec::new();
        wtf8_push(&mut bytes, wide.into_iter());
        assert_eq!(wtf8_to_wide(&bytes), wide);
        assert_eq!(wtf8_to_wide(b"a\xFFb\xED"), [0x61, 0xFFFD, 0x62, 0xFFFD]);
        #[cfg(unix)]
        assert_eq!(to_bytes(&from_bytes(b"a\xFF\x80b")), b"a\xFF\x80b");
        // The readable part of such a name can still be found.
        assert!(folded_name(b"Film\xFF.MP4").unwrap().starts_with(b"film"));
    }

    #[test]
    fn a_sign_stored_in_two_ways_is_one() {
        for (a, b) in [
            ("Caf\u{E9}", "CAFE\u{301}"),
            ("\u{958}\u{932}\u{92E}", "\u{915}\u{93C}\u{932}\u{92E}"), // a nukta letter, and a letter with a nukta
            ("\u{915}\u{94D}\u{200D}\u{937}", "\u{915}\u{94D}\u{937}"), // with and without a joiner
            ("\u{1E69}", "s\u{307}\u{323}"),                           // two marks typed in the other order
            ("\u{D55C}\u{AE00}", "\u{1112}\u{1161}\u{11AB}\u{1100}\u{1173}\u{11AF}"),
            ("\u{39F}\u{3A3}", "\u{3BF}\u{3C2}"),
        ] {
            assert_eq!(fold(a), fold(b), "{a} {b}");
            assert_eq!(fold(&fold(a)), fold(a));
        }
        assert!(fold("Café").contains("cafe"));
    }

    #[test]
    fn hidden_direction_signs_are_shown_and_the_ending_is_the_real_one() {
        let name = OsString::from("photo\u{202E}gpj.exe");
        assert_eq!(display_name(&name), "photo[U+202E]gpj.exe");
        assert_eq!(ending(&folded_name(&to_bytes(&name)).unwrap()), Some(&b"exe"[..]));
        assert_eq!((ending(b".profile"), ending(b"a."), ending(b"a.tar.gz")), (None, None, Some(&b"gz"[..])));
    }
}
