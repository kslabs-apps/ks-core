//! The signed, in-place Mac install (specs/app-update.md, "Signed updates"), the counterpart of
//! `DesktopInstaller.install` and `MacInstall.kt`. Only with the feature `signed-update`.
//!
//! [`install`] checks the release's signature and the file's checksum; on a Mac it then copies
//! the new app out of the disk image beside the running one and starts a detached script that
//! swaps them once the app has quit, without Gatekeeper's check. Where that cannot be done
//! ([`Why`]) the file goes to [`super::open`], which keeps Gatekeeper's check. Everything the
//! decisions need is a pure function, tested without running anything.
//!
//! On [`Installation::Installing`] the app does its own clean-up and quits after
//! [`INSTALL_QUIT_AFTER`] (Tauri's `app.exit`), as for `Opened::Mac`.

use std::fmt;
use std::io;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

use super::{Opened, mark_from_internet, open, plan, windows_relaunch_command_with_failed};
use super::spawn_detached;
use crate::app_update::confirm;
use crate::app_update::signature::{self, Check, SUITE_PUBLIC_KEYS};
use crate::app_update::{is_dev_build, is_newer};
use crate::sha256::{sha256_file, sha256_matches};

/// How long the Mac app shows that it installs before it quits to be replaced.
pub const INSTALL_QUIT_AFTER: Duration = Duration::from_millis(1_500);

/// What an app trusts: the update key's public keys ([`signature::check`]), its own macOS
/// bundle ID, and the version it runs.
#[derive(Clone, Debug)]
pub struct Trust {
    pub public_keys: Vec<String>,
    pub bundle_id: String,
    pub current_version: String,
}

impl Trust {
    /// What a KS-Suite app trusts: the suite's keys ([`SUITE_PUBLIC_KEYS`]).
    pub fn suite(bundle_id: &str, current_version: &str) -> Trust {
        Trust {
            public_keys: SUITE_PUBLIC_KEYS.iter().map(|k| (*k).to_owned()).collect(),
            bundle_id: bundle_id.to_owned(),
            current_version: current_version.to_owned(),
        }
    }
}

/// Why an update was not installed in place but handed to the system as [`open`] does.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Why {
    /// Windows shows its own installer.
    NotMac,
    /// No longer happens: an update without a signature is refused ([`Refusal::Signature`]).
    /// Kept so that apps which name it still build.
    NotSigned,
    /// A DEV build never updates itself.
    DevBuild,
    /// The program does not run from an app bundle.
    NotPackaged,
    /// The app runs from its disk image.
    DiskImage,
    /// macOS runs a copy of the app from elsewhere (translocation).
    Translocated,
    /// The app or its folder cannot be written to.
    NotWritable,
    /// The quarantine mark could not be taken off the staged app (KU-038): Gatekeeper must check it.
    QuarantineRemains,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Installation {
    /// The new version is ready: the app quits shortly and opens again (`common.appUpdate.installing`).
    Installing,
    /// Handed to the system; say what [`open`] says for `how` (`openedMacCloses`, `openedWindows`).
    Handed { how: Opened, why: Why },
}

/// What an update failed to prove. Nothing was opened or changed (`common.appUpdate.refused`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    Signature,
    Checksum,
    WrongApp,
    NotNewer,
    /// This very file was installed before and rolled back because the new app did not start
    /// (KU-067); [`install_with_options`] with `retry_failed` tries it again.
    PreviouslyFailed,
}

#[derive(Debug)]
pub enum InstallError {
    /// The update was refused: show `common.appUpdate.refused`.
    Refused(Refusal),
    /// Something failed while installing or opening: show `common.appUpdate.installFailed`.
    Io(io::Error),
}

impl fmt::Display for InstallError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            InstallError::Refused(r) => write!(f, "The update was refused: {r:?}"),
            InstallError::Io(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for InstallError {}

impl From<io::Error> for InstallError {
    fn from(e: io::Error) -> Self {
        InstallError::Io(e)
    }
}

/// The `.app` a program at `exe` (`…/X.app/Contents/MacOS/<bin>`) runs from; `None` otherwise.
pub fn running_bundle(exe: &Path) -> Option<PathBuf> {
    let macos = exe.parent()?;
    let contents = macos.parent()?;
    let app = contents.parent()?;
    let named = |p: &Path, n: &str| p.file_name().is_some_and(|f| f == n);
    (named(macos, "MacOS") && named(contents, "Contents") && app.extension().is_some_and(|e| e == "app")).then(|| app.to_path_buf())
}

/// Why `app` cannot be replaced where it is; `None` when it can. `writable` says whether a
/// folder can be written to.
pub fn blocked_by(app: &Path, writable: &dyn Fn(&Path) -> bool) -> Option<Why> {
    let path = app.to_string_lossy();
    let parent = app.parent();
    if path.contains("/AppTranslocation/") {
        Some(Why::Translocated)
    } else if parent.is_none_or(|p| !writable(p)) {
        // A disk image is read-only; another volume that can be written to is fine.
        Some(if path.starts_with("/Volumes/") { Why::DiskImage } else { Why::NotWritable })
    } else {
        None
    }
}

/// What [`precheck`] decided.
#[derive(Debug, PartialEq, Eq)]
enum Precheck {
    Hand(Why),
    /// The file is proven; replace this app.
    Replace(PathBuf),
}

/// Everything decided before anything is mounted: the signature, the checksum and where the app
/// runs. `file_sha` gives the file's SHA-256 (hashing a disk image is slow, so it is asked only
/// when the signature passes).
#[allow(clippy::too_many_arguments)]
fn precheck(
    os: &str,
    file: &Path,
    file_sha: &dyn Fn() -> io::Result<String>,
    sums: &[u8],
    sig: Option<&str>,
    trust: &Trust,
    exe: Option<&Path>,
    writable: &dyn Fn(&Path) -> bool,
) -> Result<Precheck, InstallError> {
    // An unsigned update is never handed on: nothing shows that the release workflow made it.
    let Some(sig) = sig else { return Err(InstallError::Refused(Refusal::Signature)) };
    let keys: Vec<&str> = trust.public_keys.iter().map(String::as_str).collect();
    if signature::check(sums, sig, &keys) != Check::Valid {
        return Err(InstallError::Refused(Refusal::Signature));
    }
    let name = file.file_name().and_then(|n| n.to_str()).unwrap_or_default();
    match signature::checksum(sums, name) {
        Some(expected) if sha256_matches(&file_sha()?, &expected) => {}
        _ => return Err(InstallError::Refused(Refusal::Checksum)),
    }
    if os != "macos" {
        return Ok(Precheck::Hand(Why::NotMac));
    }
    if !name.to_ascii_lowercase().ends_with(".dmg") {
        return Err(InstallError::Io(io::Error::new(io::ErrorKind::InvalidInput, format!("not a disk image: {name}"))));
    }
    if is_dev_build(&trust.current_version) {
        return Ok(Precheck::Hand(Why::DevBuild));
    }
    let Some(app) = exe.and_then(running_bundle) else { return Ok(Precheck::Hand(Why::NotPackaged)) };
    if let Some(why) = blocked_by(&app, writable) {
        return Ok(Precheck::Hand(why));
    }
    Ok(Precheck::Replace(app))
}

/// What an app bundle's `Info.plist` says it is.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BundleInfo {
    pub id: String,
    pub version: String,
}

// ---- Command lines and the script: built here, run elsewhere. ----

fn strings(parts: &[&str]) -> Vec<String> {
    parts.iter().map(|s| (*s).to_owned()).collect()
}

/// The ways to mount `dmg` out of sight, read-only, at `mount`, in the order to try them: newer
/// macOS says `hdiutil attach` is deprecated (KU-036) and has `diskutil image attach`; older
/// macOS only has `hdiutil`. The first that succeeds is used; a warning on stderr is not a failure.
pub fn attach_commands(dmg: &Path, mount: &Path) -> Vec<Vec<String>> {
    let (dmg, mount) = (dmg.to_string_lossy(), mount.to_string_lossy());
    vec![
        strings(&["/usr/sbin/diskutil", "image", "attach", "--mountOptions", "nobrowse", "--readOnly", "--mountPoint", &mount, &dmg]),
        strings(&["/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", &mount, &dmg]),
    ]
}

/// The ways to let the image at `mount` go, in the order to try them (the last forces it).
pub fn detach_commands(mount: &Path) -> Vec<Vec<String>> {
    let mount = mount.to_string_lossy();
    vec![
        strings(&["/usr/sbin/diskutil", "eject", &mount]),
        strings(&["/usr/bin/hdiutil", "detach", &mount]),
        strings(&["/usr/bin/hdiutil", "detach", "-force", &mount]),
    ]
}

/// Reads one key of an app's `Info.plist`.
pub fn plist_command(app: &Path, key: &str) -> Vec<String> {
    strings(&["/usr/libexec/PlistBuddy", "-c", &format!("Print :{key}"), &app.join("Contents/Info.plist").to_string_lossy()])
}

pub fn ditto_command(from: &Path, to: &Path) -> Vec<String> {
    strings(&["/usr/bin/ditto", &from.to_string_lossy(), &to.to_string_lossy()])
}

/// Removes the quarantine mark from the new app: checked by us now; without this Gatekeeper
/// would stop an update it was told to check.
pub fn unquarantine_command(app: &Path) -> Vec<String> {
    strings(&["/usr/bin/xattr", "-dr", "com.apple.quarantine", &app.to_string_lossy()])
}

/// True when `app`, or anything inside it, still has a quarantine mark, or when that cannot be
/// told (KU-038).
pub fn quarantine_remains(app: &Path) -> bool {
    output(&strings(&["/usr/bin/xattr", "-lr", &app.to_string_lossy()])).map_or(true, |t| t.contains("com.apple.quarantine"))
}

/// Where the new app is staged, beside `app`, and where the old one is kept while swapping.
pub fn staging_paths(app: &Path) -> (PathBuf, PathBuf) {
    let name = app.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let parent = app.parent().unwrap_or(Path::new("."));
    (parent.join(format!(".{name}.update")), parent.join(format!(".{name}.previous")))
}

/// The swap script, one file for Kotlin and Rust (`shared/app-update/mac-swap.sh`): waits for the
/// app to quit, puts the new app in place, opens it and keeps the old one until the new one has
/// shown that it started, else puts the old one back and records the failure (KU-067). See the
/// file for its arguments.
pub const SWAP_SCRIPT: &str = include_str!("../../../../shared/app-update/mac-swap.sh");

/// The command that starts the swap script `script`: process id, the app, the new app beside it,
/// where the old one is kept, the program that opens an app, the state file and this update's
/// nonce, version and sha256, where a failure is recorded, and the grace and ceiling seconds
/// ([`confirm::GRACE_SECONDS`], [`confirm::CEILING_SECONDS`]).
#[allow(clippy::too_many_arguments)]
pub fn swap_command(
    script: &Path,
    pid: u32,
    app: &Path,
    new: &Path,
    old: &Path,
    state: &Path,
    nonce: &str,
    version: &str,
    sha256: &str,
    failed: &Path,
    grace_seconds: u32,
    ceiling_seconds: u32,
) -> Vec<String> {
    let p = |x: &Path| x.to_string_lossy().into_owned();
    vec![
        "/bin/sh".to_owned(),
        p(script),
        pid.to_string(),
        p(app),
        p(new),
        p(old),
        "/usr/bin/open".to_owned(),
        p(state),
        nonce.to_owned(),
        version.to_owned(),
        sha256.to_owned(),
        p(failed),
        grace_seconds.to_string(),
        ceiling_seconds.to_string(),
    ]
}

// ---- Running them. ----

/// Runs `command` and gives what it printed; an error when it fails.
fn output(command: &[String]) -> io::Result<String> {
    let out = Command::new(&command[0]).args(&command[1..]).stdin(Stdio::null()).output()?;
    let mut text = String::from_utf8_lossy(&out.stdout).into_owned();
    text.push_str(&String::from_utf8_lossy(&out.stderr));
    if !out.status.success() {
        let tail: String = text.trim().chars().take(500).collect();
        return Err(io::Error::other(format!("{} failed ({}): {tail}", command[0], out.status)));
    }
    Ok(text)
}

/// Runs each of `commands` until one succeeds; the last error when none does.
fn first_that_works(commands: &[Vec<String>]) -> io::Result<String> {
    let mut last = io::Error::other("no command");
    for c in commands {
        match output(c) {
            Ok(text) => return Ok(text),
            Err(e) => last = e,
        }
    }
    Err(last)
}

/// The id and version in `app`'s `Info.plist`; `None` when it has none.
pub fn bundle_info(app: &Path) -> Option<BundleInfo> {
    if !app.join("Contents/Info.plist").is_file() {
        return None;
    }
    let value = |key: &str| output(&plist_command(app, key)).ok().map(|t| t.trim().to_owned());
    Some(BundleInfo { id: value("CFBundleIdentifier")?, version: value("CFBundleShortVersionString")? })
}

/// Whether a folder can be written to: a small file is made in it and removed.
fn can_write(dir: &Path) -> bool {
    let probe = dir.join(format!(".ks-write-check-{}", std::process::id()));
    let ok = std::fs::OpenOptions::new().write(true).create_new(true).open(&probe).is_ok();
    let _ = std::fs::remove_file(&probe);
    ok
}

/// A name no other call of this process or another process gets: the process, the clock and a
/// counter (a coarse clock gave two threads the same name).
fn unique() -> String {
    static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let nanos = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    format!("{}-{nanos}-{}", std::process::id(), COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed))
}

/// A new empty folder in the system's temporary folder.
fn temp_dir(prefix: &str) -> io::Result<PathBuf> {
    let dir = std::env::temp_dir().join(format!("{prefix}{}", unique()));
    std::fs::create_dir(&dir)?;
    Ok(dir)
}

/// Mounts `dmg` out of sight, finds the app with `bundle_id` in it and gives it to `use_app`;
/// the image is let go afterwards. `None` when it holds no such app.
fn with_app_in<T>(dmg: &Path, bundle_id: &str, use_app: impl FnOnce(&Path, &BundleInfo) -> Result<T, InstallError>) -> Result<Option<T>, InstallError> {
    let mount = temp_dir("ks-update-")?;
    let result = (|| {
        first_that_works(&attach_commands(dmg, &mount))?;
        let found = (|| {
            let mut apps: Vec<_> = std::fs::read_dir(&mount).ok()?.filter_map(Result::ok).map(|e| e.path()).collect();
            apps.sort();
            apps.into_iter()
                .filter(|p| p.extension().is_some_and(|e| e == "app") && p.is_dir() && !p.is_symlink())
                .find_map(|app| bundle_info(&app).filter(|i| i.id == bundle_id).map(|i| (app, i)))
        })();
        let used = found.map(|(app, info)| use_app(&app, &info));
        let _ = first_that_works(&detach_commands(&mount));
        used.transpose()
    })();
    // Empty once detached; never deleted with contents, which would be the image's.
    let _ = std::fs::remove_dir(&mount);
    result
}

/// What [`install`] needs from the running program; split out so a test can stand in for it.
pub struct Context<'a> {
    /// `std::env::consts::OS`.
    pub os: &'a str,
    /// The running program (`std::env::current_exe()`).
    pub exe: Option<PathBuf>,
    /// The process that must end before the swap.
    pub pid: u32,
    /// Starts the detached swap script.
    pub start: &'a dyn Fn(&[String]) -> io::Result<()>,
}

/// Installs the downloaded `file` and opens the app again, after checking it against the
/// release's own signature: `sums` is the release's `SHA256SUMS` as downloaded and `signature`
/// the text of `SHA256SUMS.sig`, or `None` when the release has none (refused with
/// [`Refusal::Signature`]). `file` must keep its name
/// from the release. `app_name` is the app's name as people see it (for the quarantine mark when
/// the file is handed to the system).
///
/// The signature must be by one of [`Trust::public_keys`] and the file's checksum must be the one
/// signed for its name; on a Mac the app in the image must have [`Trust::bundle_id`] and a higher
/// version than the one running. Anything else is [`InstallError::Refused`]. An update that
/// passes is put in place of the running app once it has quit, without Gatekeeper's check; where
/// that cannot be done ([`Why`]) it goes to [`open`], which keeps it.
///
/// Blocking (the image is hashed and copied): not for the interface's thread.
pub fn install(file: &Path, app_name: &str, sums: &[u8], signature: Option<&str>, trust: &Trust) -> Result<Installation, InstallError> {
    install_retrying(file, app_name, sums, signature, trust, false)
}

/// [`install`], with the choice of trying again a file that was installed before and rolled back
/// because the new app did not start (KU-067): without `retry_failed` that file is refused with
/// [`Refusal::PreviouslyFailed`] and nothing is changed; with it the record is cleared first. A
/// different file (a fixed build has another checksum) is never refused for this.
pub fn install_retrying(file: &Path, app_name: &str, sums: &[u8], signature: Option<&str>, trust: &Trust, retry_failed: bool) -> Result<Installation, InstallError> {
    install_before_swap(file, app_name, sums, signature, trust, retry_failed, &|_| {})
}

/// [`install_retrying`], and `before_swap` is called with the new app, which lies beside the running
/// one, directly before the swap script starts: the release's signature, the checksum, the bundle id,
/// the version and the quarantine mark have been checked by then. Only for an in-place install on a
/// Mac; never when the update is refused or handed to the system. What it does is the app's matter:
/// it cannot stop the update, which waits until it returns, so it has to end by itself.
pub fn install_before_swap(
    file: &Path,
    app_name: &str,
    sums: &[u8],
    signature: Option<&str>,
    trust: &Trust,
    retry_failed: bool,
    before_swap: &dyn Fn(&Path),
) -> Result<Installation, InstallError> {
    let start = |c: &[String]| spawn_detached(c);
    let ctx = Context { os: std::env::consts::OS, exe: std::env::current_exe().ok(), pid: std::process::id(), start: &start };
    install_steps(file, app_name, sums, signature, trust, &ctx, &Options { retry_failed, ..Options::default() }, before_swap)
}

/// What [`install_with_options`] takes besides the running program.
#[derive(Clone, Debug)]
pub struct Options {
    /// The person's home folder, where a failed update is recorded.
    pub home: PathBuf,
    /// Try again a file that was rolled back.
    pub retry_failed: bool,
    /// Seconds the swap script waits for a sign from an app that does not use [`confirm`].
    pub grace_seconds: u32,
    /// Seconds it waits for `confirmed` from an app that does.
    pub ceiling_seconds: u32,
}

impl Default for Options {
    fn default() -> Self {
        Options { home: confirm::user_home(), retry_failed: false, grace_seconds: confirm::GRACE_SECONDS, ceiling_seconds: confirm::CEILING_SECONDS }
    }
}

/// [`install`] with the running program given.
pub fn install_with(file: &Path, app_name: &str, sums: &[u8], signature: Option<&str>, trust: &Trust, ctx: &Context<'_>) -> Result<Installation, InstallError> {
    install_with_options(file, app_name, sums, signature, trust, ctx, &Options::default())
}

/// [`install_with`] with the [`Options`] given.
pub fn install_with_options(
    file: &Path,
    app_name: &str,
    sums: &[u8],
    signature: Option<&str>,
    trust: &Trust,
    ctx: &Context<'_>,
    options: &Options,
) -> Result<Installation, InstallError> {
    install_steps(file, app_name, sums, signature, trust, ctx, options, &|_| {})
}

#[allow(clippy::too_many_arguments)]
fn install_steps(
    file: &Path,
    app_name: &str,
    sums: &[u8],
    signature: Option<&str>,
    trust: &Trust,
    ctx: &Context<'_>,
    options: &Options,
    before_swap: &dyn Fn(&Path),
) -> Result<Installation, InstallError> {
    let hand = |why: Why| -> Result<Installation, InstallError> {
        if ctx.os == "windows" {
            // The installer runs once the app has ended, and the app opens again after it.
            plan(file, app_name, ctx.os)?;
            if cfg!(windows) {
                mark_from_internet(file);
            }
            let name = file.file_name().and_then(|n| n.to_str()).unwrap_or_default();
            let version = crate::app_update::version_in_name(name).unwrap_or_default();
            let failed = confirm::failed_install_path(&trust.bundle_id);
            (ctx.start)(&windows_relaunch_command_with_failed(file, ctx.exe.as_deref(), ctx.pid, failed.as_deref(), &version))?;
            return Ok(Installation::Handed { how: Opened::Windows, why });
        }
        Ok(Installation::Handed { how: open(file, app_name)?, why })
    };
    let app = match precheck(ctx.os, file, &|| sha256_file(file), sums, signature, trust, ctx.exe.as_deref(), &can_write)? {
        Precheck::Hand(why) => return hand(why),
        Precheck::Replace(app) => app,
    };
    let Some(installed) = bundle_info(&app) else { return hand(Why::NotPackaged) };
    if installed.id != trust.bundle_id {
        return Err(InstallError::Refused(Refusal::WrongApp));
    }
    let (new, old) = staging_paths(&app);
    let name = file.file_name().and_then(|n| n.to_str()).unwrap_or_default();
    let sha256 = signature::checksum(sums, name).unwrap_or_default().to_ascii_lowercase();
    let failed = confirm::failed_path(&trust.bundle_id, &options.home);
    if options.retry_failed {
        let _ = std::fs::remove_file(&failed);
    } else if confirm::is_startup_rollback(&failed)
        && confirm::failed_update_in(&failed).is_some_and(|f| f.sha256.eq_ignore_ascii_case(&sha256))
    {
        return Err(InstallError::Refused(Refusal::PreviouslyFailed));
    }
    let mut new_version = String::new();
    let copied = with_app_in(file, &trust.bundle_id, |source, info| {
        new_version.clone_from(&info.version);
        // The version inside, so an older signed release cannot be played again.
        if !is_newer(&info.version, &installed.version) {
            return Err(InstallError::Refused(Refusal::NotNewer));
        }
        let _ = output(&strings(&["/bin/rm", "-rf", &new.to_string_lossy()]));
        output(&ditto_command(source, &new)).inspect_err(|_| {
            let _ = output(&strings(&["/bin/rm", "-rf", &new.to_string_lossy()]));
        })?;
        Ok(())
    })?;
    if copied.is_none() {
        return Err(InstallError::Refused(Refusal::WrongApp));
    }
    // If that fails, or any mark is left, the app is never put in place: it would stay
    // quarantined and Gatekeeper would only offer "Move to Bin" (KU-038).
    let _ = output(&unquarantine_command(&new));
    if quarantine_remains(&new) {
        let _ = output(&strings(&["/bin/rm", "-rf", &new.to_string_lossy()]));
        return hand(Why::QuarantineRemains);
    }
    // Not deleted until the new app has shown that it started: the old one is kept beside it (KU-067).
    let nonce = confirm::new_nonce();
    let state = confirm::state_path(&app);
    confirm::write_state(&app, &nonce, &new_version)?;
    let script = std::env::temp_dir().join(format!("ks-update-{}.sh", unique()));
    std::fs::write(&script, SWAP_SCRIPT)?;
    before_swap(&new);
    (ctx.start)(&swap_command(&script, ctx.pid, &app, &new, &old, &state, &nonce, &new_version, &sha256, &failed, options.grace_seconds, options.ceiling_seconds))?;
    Ok(Installation::Installing)
}

#[cfg(test)]
mod tests;
