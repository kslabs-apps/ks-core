//! The self-test's file sandbox. A self-test drives real file work (deletes, extractions, saves) in the
//! real app, so every rule that keeps it away from anything else lives here, in Rust, not in the script
//! that runs it:
//!
//! - one new folder with a random name under the system temp folder (mode 0700 on Unix), made fresh, never
//!   adopted;
//! - [`Sandbox::resolve`] turns a relative name into a path only when every step of it, a symlink or a
//!   junction too, stays strictly inside the folder; a path that leads out, loops back to the folder
//!   itself or cannot be resolved is refused;
//! - the folder is removed when the value is dropped (a panic too) or by [`Sandbox::close`], which also
//!   tells whether it worked. Both first check that what they remove is still the folder this value
//!   made: a plain folder, with that name, directly under the temp folder it was made in.
//!
//! This keeps a test honest, it is not a security boundary against another process: between the check
//! and the use the folder's content can change. Keep the `Sandbox` in a local variable: a `static` is
//! never dropped, and `std::process::exit` skips drops, so call `close()` before exiting.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::thread::sleep;
use std::time::Duration;

use super::path::shell_form;

const PREFIX: &str = "ks-selftest-";

#[derive(Debug)]
pub struct Sandbox {
    /// The folder, canonical (on Windows with the `\\?\` prefix: see [`Sandbox::root_shell`]).
    root: PathBuf,
    /// The canonical folder it was made in, and its name there.
    parent: PathBuf,
    leaf: String,
    removed: bool,
}

fn refused(what: &str) -> io::Error {
    io::Error::new(io::ErrorKind::PermissionDenied, format!("the self-test sandbox refuses {what}"))
}

fn random_id() -> String {
    use std::hash::{BuildHasher, Hasher};
    let mut h = std::collections::hash_map::RandomState::new().build_hasher();
    let nanos = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    h.write_u128(nanos);
    h.write_u32(std::process::id());
    format!("{:016x}", h.finish())
}

/// The names of a `/`-separated relative path, or `None` unless each is a plain name: not empty, not `.`
/// or `..`, with no `\`, `:` or NUL (so it means the same on every platform and holds no drive or stream).
fn plain_names(rel: &str) -> Option<Vec<&str>> {
    let names: Vec<&str> = rel.split('/').collect();
    names.iter().all(|n| !n.is_empty() && *n != "." && *n != ".." && !n.contains(['\\', ':', '\0'])).then_some(names)
}

impl Sandbox {
    /// A new sandbox in the system temp folder, for the app `app_id` (lowercase letters, digits and `-`).
    pub fn new(app_id: &str) -> io::Result<Sandbox> {
        Sandbox::new_in(&std::env::temp_dir(), app_id)
    }

    /// A new sandbox in `parent` (which must exist), named `ks-selftest-<app_id>-<random>`.
    pub fn new_in(parent: &Path, app_id: &str) -> io::Result<Sandbox> {
        if app_id.is_empty() || !app_id.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-') {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "the app id must be lowercase letters, digits and -"));
        }
        let parent = fs::canonicalize(parent)?;
        for _ in 0..5 {
            let leaf = format!("{PREFIX}{app_id}-{}", random_id());
            let mut builder = fs::DirBuilder::new();
            #[cfg(unix)]
            std::os::unix::fs::DirBuilderExt::mode(&mut builder, 0o700);
            match builder.create(parent.join(&leaf)) {
                Ok(()) => {
                    let root = fs::canonicalize(parent.join(&leaf))?;
                    if root.parent() != Some(parent.as_path()) {
                        let _ = fs::remove_dir(parent.join(&leaf));
                        return Err(refused("a folder that is not where it was made"));
                    }
                    return Ok(Sandbox { root, parent, leaf, removed: false });
                }
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            }
        }
        Err(io::Error::new(io::ErrorKind::AlreadyExists, "no free sandbox name"))
    }

    /// The sandbox folder (canonical; on Windows with the `\\?\` prefix).
    pub fn root(&self) -> &Path {
        &self.root
    }

    /// The folder as a shell takes it (no `\\?\`), for command lines and for text the app shows.
    pub fn root_shell(&self) -> String {
        shell_form(&self.root)
    }

    /// The path of `rel` (names separated by `/`) inside the sandbox, with every symlink resolved. The
    /// path need not exist yet (its missing tail is plain names). Refused: an empty, absolute, `.`, `..`
    /// or otherwise odd name, a link that leads out of the sandbox, a link that cannot be resolved, and
    /// the sandbox folder itself.
    pub fn resolve(&self, rel: &str) -> io::Result<PathBuf> {
        let names = plain_names(rel).ok_or_else(|| refused("a name that is not a plain relative path"))?;
        let mut cur = self.root.clone();
        for (i, name) in names.iter().enumerate() {
            let next = cur.join(name);
            match fs::symlink_metadata(&next) {
                Ok(_) => {
                    // Resolving every existing step, not only links, also covers a Windows junction.
                    cur = fs::canonicalize(&next).map_err(|_| refused("a path that cannot be resolved"))?;
                    if !cur.starts_with(&self.root) {
                        return Err(refused("a path that leads outside the sandbox"));
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => {
                    // Nothing exists from here on, so no link can either.
                    cur = next;
                    cur.extend(&names[i + 1..]);
                    return Ok(cur);
                }
                Err(e) => return Err(e),
            }
        }
        if cur == self.root {
            return Err(refused("the sandbox folder itself"));
        }
        Ok(cur)
    }

    /// Whether `path` (absolute) is strictly inside the sandbox once every symlink is resolved. Use it
    /// on a path the app under test reports or was given.
    pub fn contains(&self, path: &Path) -> bool {
        let mut tail = Vec::new();
        let mut base = path;
        // The deepest part that exists; what is below it is not made yet.
        loop {
            match fs::symlink_metadata(base) {
                Ok(_) => break,
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(_) => return false,
            }
            match (base.parent(), base.file_name()) {
                (Some(parent), Some(name)) => {
                    tail.push(name.to_owned());
                    base = parent;
                }
                _ => return false,
            }
        }
        let Ok(mut resolved) = fs::canonicalize(base) else { return false };
        for name in tail.iter().rev() {
            if name == ".." || name == "." {
                return false;
            }
            resolved.push(name);
        }
        resolved != self.root && resolved.starts_with(&self.root)
    }

    /// Whether something (a link too, even a dangling one) is at `rel` inside the sandbox.
    pub fn exists(&self, rel: &str) -> bool {
        self.resolve(rel).is_ok_and(|p| fs::symlink_metadata(p).is_ok())
    }

    /// Makes the folder `rel` and the ones above it.
    pub fn create_dir_all(&self, rel: &str) -> io::Result<()> {
        fs::create_dir_all(self.resolve(rel)?)
    }

    /// Writes the file `rel` (making its folders), replacing what is there.
    pub fn write(&self, rel: &str, contents: &[u8]) -> io::Result<()> {
        let path = self.resolve(rel)?;
        if let Some(dir) = path.parent() {
            fs::create_dir_all(dir)?;
        }
        fs::write(path, contents)
    }

    /// Removes the folder and everything in it, and says whether that worked. A leftover is an error, so a
    /// self-test cannot report PASS and leave test data behind. After a success the drop does nothing.
    pub fn close(mut self) -> io::Result<()> {
        let result = self.remove();
        self.removed = result.is_ok();
        result
    }

    fn remove(&self) -> io::Result<()> {
        // Still the folder this value made, and nothing else.
        if self.root.parent() != Some(self.parent.as_path()) || self.root.file_name().and_then(|n| n.to_str()) != Some(self.leaf.as_str()) || !self.leaf.starts_with(PREFIX) {
            return Err(refused("to remove a folder that is not the one it made"));
        }
        let mut last = None;
        for attempt in 0..4 {
            match fs::symlink_metadata(&self.root) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
                Ok(m) if m.is_dir() && !m.file_type().is_symlink() => {
                    // A virus scanner or an indexer can hold a file for a moment on Windows.
                    last = fs::remove_dir_all(&self.root).err();
                    if attempt < 3 && last.is_some() {
                        sleep(Duration::from_millis(100));
                    }
                }
                Ok(_) => return Err(refused("to remove what is no longer a plain folder")),
                Err(e) => return Err(e),
            }
        }
        match (fs::symlink_metadata(&self.root), last) {
            (Err(e), _) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            (_, Some(e)) => Err(io::Error::new(e.kind(), format!("cannot remove {}: {e}", shell_form(&self.root)))),
            _ => Err(io::Error::other(format!("{} is still there", shell_form(&self.root)))),
        }
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        if !self.removed {
            let _ = self.remove();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn it_makes_a_private_random_folder_and_removes_it_on_drop() {
        let (a, b) = (Sandbox::new("ks-test").unwrap(), Sandbox::new("ks-test").unwrap());
        assert_ne!(a.root(), b.root());
        let name = a.root().file_name().unwrap().to_str().unwrap().to_owned();
        assert!(name.starts_with("ks-selftest-ks-test-"), "{name}");
        assert_eq!(a.root().parent().unwrap(), fs::canonicalize(std::env::temp_dir()).unwrap());
        #[cfg(unix)]
        assert_eq!(std::os::unix::fs::PermissionsExt::mode(&fs::metadata(a.root()).unwrap().permissions()) & 0o777, 0o700);
        let root = a.root().to_owned();
        a.write("d/e f/file.txt", b"x").unwrap();
        assert!(root.join("d/e f/file.txt").exists());
        drop(a);
        assert!(!root.exists(), "removed with everything in it");
        assert!(b.root().exists(), "another sandbox is not touched");
    }

    #[test]
    fn it_is_removed_when_the_test_panics() {
        let root = std::sync::Mutex::new(PathBuf::new());
        let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let s = Sandbox::new("ks-test").unwrap();
            *root.lock().unwrap() = s.root().to_owned();
            panic!("the self-test fails half way");
        }));
        assert!(r.is_err());
        assert!(!root.lock().unwrap().exists());
    }

    #[test]
    fn bad_app_ids_are_refused() {
        for bad in ["", "Ks", "a b", "a/b", "..", "a_b"] {
            assert!(Sandbox::new(bad).is_err(), "{bad}");
        }
        assert!(Sandbox::new_in(Path::new("/definitely/not/here"), "ks-test").is_err());
    }

    #[test]
    fn resolve_takes_plain_names_only() {
        let s = Sandbox::new("ks-test").unwrap();
        s.create_dir_all("ok dir").unwrap();
        let p = s.resolve("ok dir/new.txt").unwrap();
        assert_eq!(p, s.root().join("ok dir").join("new.txt"));
        for bad in ["", "/etc", "/", "../x", "a/../b", "./a", "a/./b", "a//b", "a/", "/a", "C:\\x", "c:x", "a\\b", "a:stream", "a\0b", ".."] {
            assert!(s.resolve(bad).is_err(), "{bad:?}");
        }
        assert!(s.resolve("a/b/c/d").is_ok(), "a missing tail is fine");
        assert!(!s.exists("a"));
        s.write("a/b.txt", b"1").unwrap();
        assert!(s.exists("a") && s.exists("a/b.txt") && !s.exists("a/c.txt"));
        assert!(!s.exists("../x"));
    }

    #[cfg(unix)]
    #[test]
    fn resolve_refuses_every_link_that_leads_out_and_allows_one_that_stays() {
        use std::os::unix::fs::symlink;
        let s = Sandbox::new("ks-test").unwrap();
        let outside = Sandbox::new("ks-outside").unwrap();
        outside.write("victim/f.txt", b"keep").unwrap();
        s.create_dir_all("ok dir").unwrap();
        symlink(outside.root(), s.root().join("escape")).unwrap();
        symlink(outside.root().join("victim"), s.root().join("link-to-victim")).unwrap();
        symlink(outside.root().join("victim/f.txt"), s.root().join("link-to-file")).unwrap();
        symlink(s.root().join("ok dir"), s.root().join("link-in")).unwrap();
        symlink("../../../../../../../../etc", s.root().join("relative-out")).unwrap();
        symlink(s.root().join("gone"), s.root().join("dangling")).unwrap();
        symlink(".", s.root().join("self")).unwrap();
        symlink("loop-b", s.root().join("loop-a")).unwrap();
        symlink("loop-a", s.root().join("loop-b")).unwrap();
        for bad in ["escape", "escape/victim", "escape/new", "link-to-victim", "link-to-victim/f.txt", "link-to-file", "relative-out", "relative-out/passwd", "dangling", "dangling/x", "self", "loop-a", "loop-a/x"] {
            assert!(s.resolve(bad).is_err(), "{bad} must be refused");
            assert!(!s.exists(bad), "{bad}");
        }
        assert!(s.write("escape/new.txt", b"x").is_err());
        assert!(s.create_dir_all("link-to-victim/sub").is_err());
        assert!(!outside.root().join("new.txt").exists());
        assert_eq!(fs::read(outside.root().join("victim/f.txt")).unwrap(), b"keep");
        assert_eq!(s.resolve("link-in").unwrap(), s.root().join("ok dir"));
        assert_eq!(s.resolve("link-in/new").unwrap(), s.root().join("ok dir/new"));
        assert_eq!(s.resolve("self/ok dir").unwrap(), s.root().join("ok dir"), "a link back into the folder is fine");
        // Removing the sandbox removes the links, never what they point at.
        s.close().unwrap();
        assert_eq!(fs::read(outside.root().join("victim/f.txt")).unwrap(), b"keep");
    }

    #[cfg(unix)]
    #[test]
    fn contains_means_strictly_inside_after_resolving_links() {
        use std::os::unix::fs::symlink;
        let s = Sandbox::new("ks-test").unwrap();
        let outside = Sandbox::new("ks-outside").unwrap();
        let sibling = PathBuf::from(format!("{}-evil", s.root().display()));
        fs::create_dir(&sibling).unwrap();
        s.create_dir_all("ok dir").unwrap();
        symlink(outside.root(), s.root().join("escape")).unwrap();
        symlink(s.root().join("ok dir"), s.root().join("link-in")).unwrap();
        assert!(s.contains(&s.root().join("ok dir")));
        assert!(s.contains(&s.root().join("ok dir/not made yet/x")));
        assert!(s.contains(&s.root().join("link-in")), "a link that stays inside");
        assert!(!s.contains(s.root()), "the sandbox itself is not inside it");
        assert!(!s.contains(&s.root().join("escape")));
        assert!(!s.contains(&s.root().join("escape/x")));
        assert!(!s.contains(outside.root()));
        assert!(!s.contains(&sibling), "a longer sibling name is not inside");
        assert!(!s.contains(&s.root().join("..").join(sibling.file_name().unwrap())));
        assert!(!s.contains(&s.root().join("ok dir/../../x")));
        assert!(!s.contains(Path::new("relative")));
        fs::remove_dir(&sibling).unwrap();
    }

    #[test]
    fn close_reports_a_leftover_and_the_drop_that_follows_does_not_hide_it() {
        let s = Sandbox::new("ks-test").unwrap();
        let root = s.root().to_owned();
        s.close().unwrap();
        assert!(!root.exists());

        // The folder was replaced by a plain file: close says so, and removes nothing.
        let s = Sandbox::new("ks-test").unwrap();
        let root = s.root().to_owned();
        fs::remove_dir(&root).unwrap();
        fs::write(&root, b"not a folder").unwrap();
        let err = s.close().unwrap_err();
        assert!(err.to_string().contains("no longer a plain folder"), "{err}");
        assert!(root.exists(), "the stranger's file is still there");
        fs::remove_file(&root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn a_folder_swapped_for_a_link_is_never_followed_on_removal() {
        let s = Sandbox::new("ks-test").unwrap();
        let outside = Sandbox::new("ks-outside").unwrap();
        outside.write("precious.txt", b"keep").unwrap();
        let root = s.root().to_owned();
        fs::remove_dir(&root).unwrap();
        std::os::unix::fs::symlink(outside.root(), &root).unwrap();
        assert!(s.close().is_err());
        assert_eq!(fs::read(outside.root().join("precious.txt")).unwrap(), b"keep");
        fs::remove_file(&root).unwrap();
    }

    #[test]
    fn a_vanished_folder_is_not_an_error() {
        let s = Sandbox::new("ks-test").unwrap();
        fs::remove_dir_all(s.root()).unwrap();
        s.close().unwrap();
    }

    #[test]
    fn root_shell_has_no_extended_prefix() {
        let s = Sandbox::new("ks-test").unwrap();
        assert!(!s.root_shell().starts_with(r"\\?\"));
        assert!(Path::new(&s.root_shell()).exists());
    }
}
