//! What the app does so that an update can be undone (specs/app-update.md, "Keeping the previous
//! app", KU-067): the counterpart of Kotlin's `UpdateConfirm`. The installer keeps the old app
//! beside the new one until the new one has shown that it started: call [`on_start`] as early as
//! the process can, and [`confirm_startup`] when the first window has been drawn. An app that
//! calls neither is judged by the swap script alone: its program must still be running
//! [`GRACE_SECONDS`] after it was opened.
//!
//! Beside the app (`/Applications/`), hidden, the installer leaves `.X.app.update-state` (the
//! update's nonce and version; the app appends `started <nonce>` and `confirmed <nonce>` lines),
//! the new app as `.X.app.update` while it is staged, and the old one as `.X.app.previous` while
//! the new one is unconfirmed. When an update is rolled back, `failed-update.json`
//! (`{version, sha256, at}`) is written in the person's own `~/Library/Application Support/<bundle id>/`,
//! and the installer refuses that file again unless asked ([`failed_update`]). While the swap script
//! runs it alone deletes the previous app: [`confirm_startup`] only writes its mark, and [`on_start`]
//! removes only what a script that died left behind (KU-074). Standard library only; nothing here
//! opens a connection.

use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};

use crate::app_update::json::Json;

/// How long the swap script waits for a sign from an app that does not use this helper.
pub const GRACE_SECONDS: u32 = 15;
/// How long it waits for `confirmed` from an app that did call [`on_start`].
pub const CEILING_SECONDS: u32 = 60;
/// A staged `.update` folder, or a `.previous` copy that is confirmed or that no update waits for,
/// older than this is removed by [`on_start`].
pub const STALE_AFTER: Duration = Duration::from_secs(60 * 60);
/// An unconfirmed update's state file and its `.previous` copy older than this are removed by [`on_start`].
pub const STALE_PENDING_AFTER: Duration = Duration::from_secs(24 * 60 * 60);

/// The record of an update that was rolled back: the version, the sha256 of its disk image, when (UTC, ISO 8601).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FailedUpdate {
    pub version: String,
    pub sha256: String,
    pub at: String,
}

/// The record of a Windows installer that was cancelled or failed (`failed-install.json`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FailedInstall {
    pub reason: String,
    pub code: i64,
    pub at: String,
    pub version: String,
}

/// What [`on_start`] removed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cleaned {
    pub staging: bool,
    pub previous: bool,
    pub state: bool,
}

const NOTHING: Cleaned = Cleaned { staging: false, previous: false, state: false };

/// The `.app` a program at `exe` (`…/X.app/Contents/MacOS/<bin>`) runs from; `None` otherwise.
pub fn running_bundle(exe: &Path) -> Option<PathBuf> {
    let macos = exe.parent()?;
    let contents = macos.parent()?;
    let app = contents.parent()?;
    let named = |p: &Path, n: &str| p.file_name().is_some_and(|f| f == n);
    (named(macos, "MacOS") && named(contents, "Contents") && app.extension().is_some_and(|e| e == "app")).then(|| app.to_path_buf())
}

fn current_bundle() -> Option<PathBuf> {
    std::env::current_exe().ok().and_then(|e| running_bundle(&e))
}

/// Call at process start: tells the swap script that this new app is running the helper, and
/// removes what an update whose script died left behind.
pub fn on_start() -> Cleaned {
    on_start_for(current_bundle().as_deref(), SystemTime::now())
}

/// Call when the first window has been drawn (any screen the person can see counts, a sign-in
/// included): confirms the update to the swap script, which then removes the previous app. True
/// when an update was waiting for it. Safe on the UI thread: it reads two small files, never
/// panics, and writes the mark on a thread of its own.
pub fn confirm_startup() -> bool {
    confirm_with(current_bundle().as_deref(), |job| {
        let _ = std::thread::Builder::new().name("ks-update-confirm".into()).spawn(job);
    })
}

/// The update that was rolled back, if one is recorded for `bundle_id`; `None` when none.
pub fn failed_update(bundle_id: &str) -> Option<FailedUpdate> {
    failed_update_in(&failed_path(bundle_id, &user_home()))
}

/// Forgets the recorded failure of `bundle_id`, so the installer offers that file again.
pub fn clear_failed_update(bundle_id: &str) {
    let _ = fs::remove_file(failed_path(bundle_id, &user_home()));
}

/// The optional `reason` field recorded in `failed-update.json` for `bundle_id`.
pub fn failed_update_reason(bundle_id: &str) -> Option<String> {
    failed_update_reason_in(&failed_path(bundle_id, &user_home()))
}

/// The base directory for Windows `failed-install.json`: `%LOCALAPPDATA%`, falling back to `%TEMP%`.
fn windows_failed_base() -> Option<PathBuf> {
    std::env::var_os("LOCALAPPDATA")
        .filter(|s| !s.is_empty())
        .or_else(|| std::env::var_os("TEMP").filter(|s| !s.is_empty()))
        .map(PathBuf::from)
}

/// The Windows `failed-install.json` path under an explicit `base` directory.
pub fn failed_install_file(bundle_id: &str, base: &Path) -> PathBuf {
    let safe: String = bundle_id
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') { c } else { '_' })
        .collect();
    base.join("KS-Suite").join("updates").join(safe).join("failed-install.json")
}

/// The Windows `failed-install.json` path (`%LOCALAPPDATA%\KS-Suite\updates\<safeBundleId>\failed-install.json`,
/// falling back to `%TEMP%`).
pub fn failed_install_path(bundle_id: &str) -> Option<PathBuf> {
    Some(failed_install_file(bundle_id, &windows_failed_base()?))
}

/// Reads the Windows `failed-install.json` record for `bundle_id`, if present and valid.
pub fn failed_install(bundle_id: &str) -> Option<FailedInstall> {
    failed_install_in(&failed_install_path(bundle_id)?)
}

/// Removes the Windows `failed-install.json` marker for `bundle_id`.
pub fn clear_failed_install(bundle_id: &str) {
    if let Some(path) = failed_install_path(bundle_id) {
        let _ = fs::remove_file(path);
    }
}

// ---- The pieces, with the app and the clock given, for the tests. ----

pub fn staged_path(app: &Path) -> PathBuf {
    beside(app, "update")
}

pub fn previous_path(app: &Path) -> PathBuf {
    beside(app, "previous")
}

pub fn state_path(app: &Path) -> PathBuf {
    beside(app, "update-state")
}

fn beside(app: &Path, kind: &str) -> PathBuf {
    let name = app.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    app.parent().unwrap_or(Path::new(".")).join(format!(".{name}.{kind}"))
}

pub fn user_home() -> PathBuf {
    std::env::var_os("HOME").map(PathBuf::from).unwrap_or_default()
}

pub fn failed_path(bundle_id: &str, home: &Path) -> PathBuf {
    home.join("Library").join("Application Support").join(bundle_id).join("failed-update.json")
}

/// A random 128-bit nonce as 32 hex digits (from `/dev/urandom`; the clock and process id when that cannot be read).
pub fn new_nonce() -> String {
    let mut bytes = [0u8; 16];
    let read = fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut bytes));
    if read.is_err() {
        static SEQ: AtomicU64 = AtomicU64::new(1);
        let seq = SEQ.fetch_add(1, Ordering::Relaxed);
        let nanos = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
        let hi = (u64::from(std::process::id()) << 32) ^ seq;
        let lo = nanos as u64;
        bytes[..8].copy_from_slice(&hi.to_be_bytes());
        bytes[8..].copy_from_slice(&lo.to_be_bytes());
    }
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// What the state file says: the update's nonce and version, and every line.
#[derive(Debug)]
pub struct State {
    pub nonce: String,
    pub version: String,
    lines: Vec<String>,
}

impl State {
    pub fn has(&self, mark: &str) -> bool {
        let want = format!("{mark} {}", self.nonce);
        self.lines.contains(&want)
    }
}

pub fn read_state(app: &Path) -> Option<State> {
    let text = fs::read_to_string(state_path(app)).ok()?;
    let lines: Vec<String> = text.lines().map(|l| l.trim().to_owned()).collect();
    let field = |key: &str| lines.iter().find_map(|l| l.strip_prefix(key)).map(|v| v.trim().to_owned()).filter(|v| !v.is_empty());
    Some(State { nonce: field("nonce ")?, version: field("version ")?, lines: lines.clone() })
}

pub fn write_state(app: &Path, nonce: &str, version: &str) -> std::io::Result<()> {
    let version: String = version.chars().filter(|c| !c.is_whitespace()).collect();
    fs::write(state_path(app), format!("nonce {nonce}\nversion {version}\n"))
}

fn append(file: &Path, line: &str) -> std::io::Result<()> {
    OpenOptions::new().append(true).open(file)?.write_all(format!("{line}\n").as_bytes())
}

fn remove(path: &Path) -> bool {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => fs::remove_dir_all(path).is_ok(),
        Ok(_) => fs::remove_file(path).is_ok(),
        Err(_) => false,
    }
}

/// The version in `app`'s `Info.plist` when that is plain XML (as Tauri and jpackage write it),
/// read without starting a program; `None` otherwise.
fn plain_version(app: &Path) -> Option<String> {
    let text = fs::read_to_string(app.join("Contents/Info.plist")).ok()?;
    let (_, rest) = text.split_once("<key>CFBundleShortVersionString</key>")?;
    let (version, _) = rest.trim_start().strip_prefix("<string>")?.split_once("</string>")?;
    (!version.contains(['<', '&'])).then(|| version.trim().to_owned())
}

/// The version in `app`'s `Info.plist`, from macOS's own tool; `None` when it cannot be read.
fn bundle_version(app: &Path) -> Option<String> {
    let out = Command::new("/usr/libexec/PlistBuddy").args(["-c", "Print :CFBundleShortVersionString"]).arg(app.join("Contents/Info.plist")).output().ok()?;
    out.status.success().then(|| String::from_utf8_lossy(&out.stdout).trim().to_owned())
}

/// Whether the running `app` is the version the pending update brings (an old app left running by
/// a dead script is not).
fn is_the_new_app(app: &Path, state: &State) -> bool {
    plain_version(app).or_else(|| bundle_version(app)).as_deref() == Some(state.version.as_str())
}

fn age(now: SystemTime, then: Option<SystemTime>) -> Duration {
    then.and_then(|t| now.duration_since(t).ok()).unwrap_or(Duration::ZERO)
}

/// When the folder last changed its name or place (a renamed folder keeps its contents' times).
#[cfg(unix)]
fn changed(path: &Path) -> Option<SystemTime> {
    use std::os::unix::fs::MetadataExt;
    let m = fs::symlink_metadata(path).ok()?;
    let secs = u64::try_from(m.ctime()).ok()?;
    Some(SystemTime::UNIX_EPOCH + Duration::new(secs, u32::try_from(m.ctime_nsec()).unwrap_or(0)))
}

/// Only macOS swaps an app folder; elsewhere there is no change time in the standard library.
#[cfg(not(unix))]
fn changed(path: &Path) -> Option<SystemTime> {
    modified(path)
}

fn modified(path: &Path) -> Option<SystemTime> {
    fs::symlink_metadata(path).ok()?.modified().ok()
}

pub fn on_start_for(app: Option<&Path>, now: SystemTime) -> Cleaned {
    let Some(app) = app.filter(|a| a.is_dir()) else { return NOTHING };
    let state = read_state(app);
    if let Some(s) = state.as_ref().filter(|s| !s.has("started") && !s.has("confirmed") && is_the_new_app(app, s)) {
        let _ = append(&state_path(app), &format!("started {}", s.nonce));
    }
    let (staged, previous, state_file) = (staged_path(app), previous_path(app), state_path(app));
    let mut cleaned = NOTHING;
    if staged.exists() && age(now, changed(&staged)) > STALE_AFTER {
        cleaned.staging = remove(&staged);
    }
    // A swap script that still runs deletes the previous app itself, or needs it for a rollback, and ends
    // within minutes of the last mark: only what is much older was left by one that died (KU-074).
    let state_age = age(now, modified(&state_file));
    match state {
        Some(s) if state_age > if s.has("confirmed") { STALE_AFTER } else { STALE_PENDING_AFTER } => {
            if previous.exists() {
                cleaned.previous = remove(&previous);
            }
            cleaned.state = remove(&state_file);
        }
        Some(_) => {}
        None => {
            if state_file.exists() && state_age > STALE_AFTER {
                cleaned.state = remove(&state_file); // not readable: nothing waits for it
            }
            if previous.exists() && age(now, changed(&previous)) > STALE_AFTER {
                cleaned.previous = remove(&previous);
            }
        }
    }
    cleaned
}

/// [`confirm_startup`] for `app`, writing the mark before it returns.
pub fn confirm_startup_for(app: Option<&Path>) -> bool {
    confirm_with(app, |job| job())
}

/// `background` runs the part that may wait: writing the mark, and asking macOS for the version
/// when the `Info.plist` is not plain XML.
fn confirm_with(app: Option<&Path>, background: impl FnOnce(Box<dyn FnOnce() + Send>)) -> bool {
    let Some(app) = app.filter(|a| a.is_dir()) else { return false };
    let Some(state) = read_state(app) else { return false };
    let version = plain_version(app);
    if version.as_ref().is_some_and(|v| *v != state.version) {
        return false;
    }
    // Not plain XML: `started` was written by on_start after the full check.
    let (known, started) = (version.is_some(), state.has("started"));
    if !state.has("confirmed") {
        let app = app.to_path_buf();
        background(Box::new(move || {
            if known || is_the_new_app(&app, &state) {
                let _ = append(&state_path(&app), &format!("confirmed {}", state.nonce));
            }
        }));
    }
    known || started
}

fn read_json_strip_bom(file: &Path) -> Option<Json> {
    let text = fs::read_to_string(file).ok()?;
    let trimmed = text.strip_prefix('\u{feff}').unwrap_or(&text);
    Json::parse(trimmed)
}

pub fn failed_update_in(file: &Path) -> Option<FailedUpdate> {
    let json = read_json_strip_bom(file)?;
    let field = |key: &str| json.get(key).and_then(Json::as_str).map(str::to_owned);
    Some(FailedUpdate { version: field("version")?, sha256: field("sha256")?, at: field("at")? })
}

/// Reads the optional `reason` string from `failed-update.json` (stripping a leading UTF-8 BOM).
pub fn failed_update_reason_in(file: &Path) -> Option<String> {
    let json = read_json_strip_bom(file)?;
    json.get("reason").and_then(Json::as_str).filter(|s| !s.is_empty()).map(str::to_owned)
}

/// True ONLY when `file` records a startup rollback (`reason` absent, `"dead"`, `"timeout"`, or
/// `"open_failed"`). Returns `false` for swap/launch failures (`"app_still_running"`,
/// `"move_old_failed"`, `"move_new_failed"`) or a missing/corrupt marker.
pub fn is_startup_rollback(file: &Path) -> bool {
    if failed_update_in(file).is_none() {
        return false;
    }
    matches!(
        failed_update_reason_in(file).as_deref(),
        None | Some("dead") | Some("timeout") | Some("open_failed")
    )
}

/// Reads a Windows `failed-install.json` marker (stripping a leading UTF-8 BOM defensively).
pub fn failed_install_in(file: &Path) -> Option<FailedInstall> {
    let json = read_json_strip_bom(file)?;
    let reason = json.get("reason").and_then(Json::as_str)?.to_owned();
    let code = json.get("code").and_then(Json::as_i64)?;
    let at = json.get("at").and_then(Json::as_str)?.to_owned();
    let version = json.get("version").and_then(Json::as_str).unwrap_or_default().to_owned();
    Some(FailedInstall { reason, code, at, version })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// On Windows this file not compiling is what failed (v0.31.0): the Windows CI job runs it.
    #[test]
    fn a_folders_change_time_is_read_on_every_platform() {
        let f = Folder::new();
        assert!(age(SystemTime::now(), changed(&f.0)) < Duration::from_secs(60));
        assert!(changed(&f.0).is_some());
        assert!(changed(&f.0.join("missing")).is_none());
    }

    struct Folder(PathBuf);

    impl Folder {
        fn new() -> Folder {
            let dir = std::env::temp_dir().join(format!("ks-confirm-{}-{}", std::process::id(), new_nonce()));
            fs::create_dir_all(&dir).unwrap();
            Folder(dir.canonicalize().unwrap())
        }
        fn app(&self, version: &str) -> PathBuf {
            let app = self.0.join("Applications/Player.app");
            fs::create_dir_all(app.join("Contents/MacOS")).unwrap();
            fs::write(
                app.join("Contents/Info.plist"),
                format!(
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict><key>CFBundleIdentifier</key><string>com.example.player</string>\
                     <key>CFBundleShortVersionString</key><string>{version}</string></dict></plist>"
                ),
            )
            .unwrap();
            app
        }
    }

    impl Drop for Folder {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn lines(app: &Path) -> Vec<String> {
        fs::read_to_string(state_path(app)).unwrap().lines().map(str::to_owned).collect()
    }

    fn dir_with(path: &Path) {
        fs::create_dir_all(path).unwrap();
        fs::write(path.join("x"), "x").unwrap();
    }

    #[test]
    fn the_paths_are_hidden_files_beside_the_app() {
        let app = Path::new("/Applications/KS Player.app");
        assert_eq!(staged_path(app), Path::new("/Applications/.KS Player.app.update"));
        assert_eq!(previous_path(app), Path::new("/Applications/.KS Player.app.previous"));
        assert_eq!(state_path(app), Path::new("/Applications/.KS Player.app.update-state"));
        assert_eq!(running_bundle(Path::new("/Applications/KS Player.app/Contents/MacOS/KS Player")), Some(app.to_path_buf()));
        assert_eq!(running_bundle(Path::new("/usr/bin/player")), None);
        assert_ne!(new_nonce(), new_nonce());
        assert_eq!(new_nonce().len(), 32);
    }

    // issue: KU-067
    // issue: KU-074
    #[cfg(target_os = "macos")]
    #[test]
    fn the_new_app_confirms_and_leaves_the_old_one_to_the_script_and_only_the_new_app_confirms() {
        let f = Folder::new();
        let new = f.app("1.1.0");
        write_state(&new, "abc123", "1.1.0").unwrap();
        let previous = previous_path(&new);
        dir_with(&previous);
        // Not the app the update brings (the old one, left running when its swap script was killed): nothing happens.
        let other = f.0.join("other/Player.app");
        fs::create_dir_all(other.join("Contents")).unwrap();
        fs::write(other.join("Contents/Info.plist"), fs::read_to_string(new.join("Contents/Info.plist")).unwrap().replace("1.1.0", "1.0.0")).unwrap();
        fs::copy(state_path(&new), state_path(&other)).unwrap();
        assert!(!confirm_startup_for(Some(&other)));
        assert_eq!(lines(&new), ["nonce abc123", "version 1.1.0"]);
        assert!(previous.exists());
        // The new app: started, then confirmed; the previous copy and the state file stay for the script, its only deleter.
        assert_eq!(on_start_for(Some(&new), SystemTime::now()), NOTHING);
        assert_eq!(lines(&new), ["nonce abc123", "version 1.1.0", "started abc123"]);
        on_start_for(Some(&new), SystemTime::now());
        assert_eq!(lines(&new).len(), 3, "started is written once");
        assert!(confirm_startup_for(Some(&new)));
        assert_eq!(lines(&new).last().unwrap(), "confirmed abc123");
        assert!(previous.join("x").exists(), "the app never deletes it: a rollback may need it");
        assert_eq!(on_start_for(Some(&new), SystemTime::now()), NOTHING, "another start while the script may still run");
        assert!(previous.join("x").exists());
        assert!(confirm_startup_for(Some(&new)), "a second call is harmless");
        assert_eq!(lines(&new).iter().filter(|l| l.starts_with("confirmed")).count(), 1);
        // Nothing pending, nothing to do.
        fs::remove_file(state_path(&new)).unwrap();
        assert!(!confirm_startup_for(Some(&new)));
        assert!(!confirm_startup_for(None));
    }

    // issue: KU-074
    #[cfg(target_os = "macos")]
    #[test]
    fn confirming_never_fails_and_writes_off_the_callers_thread() {
        let f = Folder::new();
        let app = f.app("1.1.0");
        write_state(&app, "abc123", "1.1.0").unwrap();
        let mut job = None;
        assert!(confirm_with(Some(&app), |j| job = Some(j)));
        assert_eq!(lines(&app), ["nonce abc123", "version 1.1.0"], "nothing is written on the caller's thread");
        // The script ended in between: no state file comes back.
        fs::remove_file(state_path(&app)).unwrap();
        job.unwrap()();
        assert!(!state_path(&app).exists());
        // A state file that cannot be written.
        write_state(&app, "abc123", "1.1.0").unwrap();
        let mut read_only = fs::metadata(state_path(&app)).unwrap().permissions();
        read_only.set_readonly(true);
        fs::set_permissions(state_path(&app), read_only).unwrap();
        assert!(confirm_startup_for(Some(&app)));
        assert_eq!(lines(&app).len(), 2);
    }

    // issue: KU-074
    #[cfg(target_os = "macos")]
    #[test]
    fn a_binary_info_plist_is_read_by_macos() {
        let f = Folder::new();
        let app = f.app("1.1.0");
        assert!(Command::new("/usr/bin/plutil").args(["-convert", "binary1"]).arg(app.join("Contents/Info.plist")).status().unwrap().success());
        write_state(&app, "abc123", "1.1.0").unwrap();
        on_start_for(Some(&app), SystemTime::now());
        assert_eq!(lines(&app).last().unwrap(), "started abc123");
        assert!(confirm_startup_for(Some(&app)));
        assert_eq!(lines(&app).last().unwrap(), "confirmed abc123");
        // Another version: not confirmed.
        write_state(&app, "def456", "1.2.0").unwrap();
        assert!(!confirm_startup_for(Some(&app)));
        assert_eq!(lines(&app), ["nonce def456", "version 1.2.0"]);
    }

    // issue: KU-067
    // issue: KU-074
    #[cfg(target_os = "macos")]
    #[test]
    fn what_an_update_left_behind_is_removed_when_it_is_stale_and_not_before() {
        let f = Folder::new();
        let app = f.app("1.1.0");
        let now = SystemTime::now();
        let later = now + Duration::from_secs(2 * 60 * 60);
        let much_later = now + Duration::from_secs(25 * 60 * 60);
        let (staged, previous) = (staged_path(&app), previous_path(&app));
        dir_with(&staged);
        dir_with(&previous);
        // A fresh staging folder and a fresh previous copy stay.
        assert_eq!(on_start_for(Some(&app), now), NOTHING);
        assert!(staged.exists() && previous.exists());
        // After an hour, with no state file waiting for them, both go.
        assert_eq!(on_start_for(Some(&app), later), Cleaned { staging: true, previous: true, state: false });
        assert!(!staged.exists() && !previous.exists());
        // An unconfirmed update that is not a day old keeps its previous copy; a day later it goes with its state file.
        dir_with(&previous);
        write_state(&app, "n1", "1.1.0").unwrap();
        assert_eq!(on_start_for(Some(&app), later), NOTHING);
        assert!(previous.exists());
        assert_eq!(on_start_for(Some(&app), much_later), Cleaned { staging: false, previous: true, state: true });
        // A confirmed one is the script's to remove; what a dead script left goes after an hour.
        dir_with(&previous);
        write_state(&app, "n2", "1.1.0").unwrap();
        assert!(confirm_startup_for(Some(&app)));
        assert_eq!(on_start_for(Some(&app), now), NOTHING);
        assert!(previous.exists());
        assert_eq!(on_start_for(Some(&app), later), Cleaned { staging: false, previous: true, state: true });
        // A state file that cannot be read may be one the installer is writing: it goes after an hour too.
        fs::write(state_path(&app), "").unwrap();
        assert_eq!(on_start_for(Some(&app), now), NOTHING);
        assert_eq!(on_start_for(Some(&app), later), Cleaned { staging: false, previous: false, state: true });
        // A staged copy keeps the (old) time of the app in the disk image; its age is when it was put there.
        dir_with(&staged);
        fs::File::open(&staged).unwrap().set_modified(now - Duration::from_secs(48 * 60 * 60)).unwrap();
        assert_eq!(on_start_for(Some(&app), now), NOTHING);
        assert!(staged.exists());
        // No app, no bundle: nothing.
        assert_eq!(on_start_for(None, now), NOTHING);
    }

    // issue: KU-067
    #[test]
    fn a_failed_update_is_read_back_and_a_torn_file_is_no_record() {
        let f = Folder::new();
        let file = failed_path("com.example.player", &f.0);
        assert_eq!(failed_update_in(&file), None);
        fs::create_dir_all(file.parent().unwrap()).unwrap();
        fs::write(&file, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{}\",\"at\":\"2026-12-14T20:00:00Z\"}}\n", "a".repeat(64))).unwrap();
        assert_eq!(failed_update_in(&file), Some(FailedUpdate { version: "1.1.0".into(), sha256: "a".repeat(64), at: "2026-12-14T20:00:00Z".into() }));
        fs::write(&file, "{\"version\":\"1.1.0\"").unwrap();
        assert_eq!(failed_update_in(&file), None);
        assert_eq!(file, f.0.join("Library").join("Application Support").join("com.example.player").join("failed-update.json"));
    }

    #[test]
    fn failed_install_and_startup_rollback_rules_strip_bom_and_honor_reason() {
        let f = Folder::new();
        let win = failed_install_file("com.example/player", &f.0);
        assert_eq!(win, f.0.join("KS-Suite").join("updates").join("com.example_player").join("failed-install.json"));
        fs::create_dir_all(win.parent().unwrap()).unwrap();
        fs::write(&win, "\u{feff}{\"reason\":\"cancelled\",\"code\":1602,\"at\":\"2026-12-27T00:00:00Z\",\"version\":\"1.2.0\"}").unwrap();
        assert_eq!(
            failed_install_in(&win),
            Some(FailedInstall { reason: "cancelled".into(), code: 1602, at: "2026-12-27T00:00:00Z".into(), version: "1.2.0".into() })
        );
        fs::write(&win, "{\"reason\":\"failed\",\"code\":-1,\"at\":\"2026-12-27T00:00:00Z\"}").unwrap();
        assert_eq!(
            failed_install_in(&win),
            Some(FailedInstall { reason: "failed".into(), code: -1, at: "2026-12-27T00:00:00Z".into(), version: String::new() })
        );

        let mac = failed_path("com.example.player", &f.0);
        fs::create_dir_all(mac.parent().unwrap()).unwrap();
        let sha = "a".repeat(64);
        assert!(!is_startup_rollback(&mac), "missing file");
        fs::write(&mac, format!("\u{feff}{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-27T00:00:00Z\"}}")).unwrap();
        assert!(is_startup_rollback(&mac), "legacy marker without reason");
        assert_eq!(failed_update_reason_in(&mac), None);
        for reason in ["dead", "timeout", "open_failed"] {
            fs::write(&mac, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"{reason}\"}}")).unwrap();
            assert_eq!(failed_update_reason_in(&mac).as_deref(), Some(reason));
            assert!(is_startup_rollback(&mac), "{reason}");
        }
        for reason in ["app_still_running", "move_old_failed", "move_new_failed"] {
            fs::write(&mac, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"{reason}\"}}")).unwrap();
            assert_eq!(failed_update_reason_in(&mac).as_deref(), Some(reason));
            assert!(!is_startup_rollback(&mac), "{reason}");
        }
    }
}
