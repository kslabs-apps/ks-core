//! Windows paths as a shell takes them.

use std::path::Path;

/// The path as a shell or a person writes it: Windows' extended prefix removed. `\\?\C:\a b` becomes
/// `C:\a b`, and the UNC form `\\?\UNC\server\share\d` becomes `\\server\share\d`. Anything else
/// (a plain path, `\\?\Volume{..}\x`, a device path) is returned as it is. Works on the text, so it
/// behaves the same on every platform.
pub fn shell_form_str(p: &str) -> String {
    if let Some(rest) = p.strip_prefix(r"\\?\") {
        let b = rest.as_bytes();
        if b.len() >= 2 && b[0].is_ascii_alphabetic() && b[1] == b':' && (b.len() == 2 || b[2] == b'\\') {
            return rest.to_owned();
        }
        if let Some(share) = rest.get(4..).filter(|s| !s.is_empty() && !s.starts_with('\\'))
            && rest[..4].eq_ignore_ascii_case(r"UNC\")
        {
            return format!(r"\\{share}");
        }
    }
    p.to_owned()
}

/// [`shell_form_str`] of a path (a name that is not valid text is shown with replacement characters).
pub fn shell_form(p: &Path) -> String {
    shell_form_str(&p.to_string_lossy())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drive_paths_lose_the_prefix() {
        assert_eq!(shell_form_str(r"\\?\C:\Users\a b\x"), r"C:\Users\a b\x");
        assert_eq!(shell_form_str(r"\\?\d:\"), r"d:\");
        assert_eq!(shell_form_str(r"\\?\C:"), "C:");
    }

    #[test]
    fn unc_paths_become_double_backslash_paths() {
        assert_eq!(shell_form_str(r"\\?\UNC\server\share\dir\f.txt"), r"\\server\share\dir\f.txt");
        assert_eq!(shell_form_str(r"\\?\unc\server\share"), r"\\server\share");
    }

    #[test]
    fn everything_else_is_left_alone() {
        for p in [
            r"C:\plain",
            "/usr/bin",
            "",
            r"\\?\",
            r"\\?\UNC\",
            r"\\?\UNC\\x",
            r"\\?\Volume{1234}\x",
            r"\\.\COM1",
            r"\\server\share\x",
            r"\\?\1:\x",
            r"\\?\CC:\x",
            r"\\?\é\x",
        ] {
            assert_eq!(shell_form_str(p), p, "{p}");
        }
    }

    #[test]
    fn a_path_is_shown_like_its_text() {
        assert_eq!(shell_form(Path::new("/tmp/a b")), "/tmp/a b");
    }
}
