//! Opens a downloaded desktop update and quits the app so it can be replaced
//! (specs/app-update.md, "How each platform installs"). Nothing is installed silently: the
//! system's installer or Finder does the rest, with the person watching.
//!
//! - **Windows:** marks the installer as downloaded from the internet (`Zone.Identifier`, zone 3,
//!   so SmartScreen checks it), starts a hidden, detached PowerShell process
//!   ([`windows_relaunch_command`]) and returns [`Opened::Windows`]: the app calls its own clean-up
//!   and quits at once. That process waits for the app to end, runs the installer visibly
//!   (`msiexec /i` for an `.msi`) and, when it succeeds (0 or 3010), starts the app again.
//! - **macOS:** quarantines the disk image as a browser download would (so Gatekeeper checks it),
//!   opens it, and returns [`Opened::Mac`]: the app shows `common.appUpdate.openedMacCloses`, then
//!   after [`MAC_QUIT_AFTER`] calls its clean-up and quits, because Finder cannot replace a running
//!   app. The quitting is the app's (Tauri's `app.exit`), so it can save first.

#[cfg(feature = "signed-update")]
mod signed;
#[cfg(feature = "signed-update")]
pub use signed::*;

use std::io;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::Duration;

/// How long the Mac app shows that it now closes before it quits.
pub const MAC_QUIT_AFTER: Duration = Duration::from_secs(6);

/// The internet zone mark of a Windows download.
pub const ZONE_IDENTIFIER: &str = "[ZoneTransfer]\r\nZoneId=3\r\n";

/// What was opened, so the app knows what to show and when to quit.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Opened {
    /// The disk image is open: show `openedMacCloses`, quit after [`MAC_QUIT_AFTER`].
    Mac,
    /// The installer is starting: quit now.
    Windows,
}

/// The `com.apple.quarantine` value of a download: flags 0081, no time, the app as the downloader.
pub fn quarantine_value(app_name: &str) -> String {
    format!("0081;00000000;{};", app_name.replace(';', " "))
}

/// The Windows update script, one file for Kotlin and Rust (`shared/app-update/windows-relaunch.ps1`):
/// waits for the app to end, runs the installer visibly and, when it exits with 0 or 3010, starts
/// the app again. [`windows_relaunch_script`] puts its three values before it.
pub const WINDOWS_RELAUNCH_SCRIPT: &str = include_str!("../../../shared/app-update/windows-relaunch.ps1");

/// `text` as a PowerShell single-quoted string. Inside one only a single quote is special, and
/// PowerShell also takes the typographic ones (U+2018 to U+201B) for it, so each is doubled.
pub fn powershell_literal(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 2);
    out.push('\'');
    for c in text.chars() {
        if matches!(c, '\'' | '\u{2018}' | '\u{2019}' | '\u{201A}' | '\u{201B}') {
            out.push(c);
        }
        out.push(c);
    }
    out.push('\'');
    out
}

/// The whole script [`windows_relaunch_command`] runs: the app's process `pid`, the `installer`
/// and the program to start again (`app`; `None` starts nothing), then
/// [`WINDOWS_RELAUNCH_SCRIPT`].
pub fn windows_relaunch_script(installer: &Path, app: Option<&Path>, pid: u32) -> String {
    let app = app.map(|a| a.to_string_lossy().into_owned()).unwrap_or_default();
    format!(
        "$AppPid = {pid}\r\n$Installer = {}\r\n$App = {}\r\n{WINDOWS_RELAUNCH_SCRIPT}",
        powershell_literal(&installer.to_string_lossy()),
        powershell_literal(&app),
    )
}

#[cfg_attr(not(feature = "signed-update"), allow(dead_code))]
pub(crate) fn windows_relaunch_script_with_failed(
    installer: &Path,
    app: Option<&Path>,
    pid: u32,
    failed: Option<&Path>,
    version: &str,
) -> String {
    let app = app.map(|a| a.to_string_lossy().into_owned()).unwrap_or_default();
    let failed = failed.map(|f| f.to_string_lossy().into_owned()).unwrap_or_default();
    format!(
        "$AppPid = {pid}\r\n$Installer = {}\r\n$App = {}\r\n$Failed = {}\r\n$Version = {}\r\n{WINDOWS_RELAUNCH_SCRIPT}",
        powershell_literal(&installer.to_string_lossy()),
        powershell_literal(&app),
        powershell_literal(&failed),
        powershell_literal(version),
    )
}

/// `script` as PowerShell's `-EncodedCommand` takes it: base64 of its UTF-16LE bytes.
pub fn powershell_encoded(script: &str) -> String {
    let bytes: Vec<u8> = script.encode_utf16().flat_map(u16::to_le_bytes).collect();
    base64_encode(&bytes)
}

/// Standard padded base64 (RFC 4648 section 4).
fn base64_encode(bytes: &[u8]) -> String {
    const ABC: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = chunk.iter().enumerate().fold(0u32, |n, (i, b)| n | u32::from(*b) << (16 - 8 * i));
        for i in 0..4 {
            out.push(if i <= chunk.len() { ABC[(n >> (18 - 6 * i) & 63) as usize] as char } else { '=' });
        }
    }
    out
}

/// Windows' own PowerShell, by its full path when `SystemRoot` is known.
fn powershell_exe() -> String {
    match std::env::var("SystemRoot") {
        Ok(root) if !root.is_empty() => format!("{root}\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"),
        _ => "powershell.exe".into(),
    }
}

/// The command that starts the hidden PowerShell process of a Windows update (decision D67):
/// it waits for the process `pid` (this app) to end, runs `installer` visibly and waits for it,
/// and when that exits with 0 or 3010 starts `app` again from the same path (an MSI upgrade
/// keeps the folder). Every path is inside the encoded script, never pasted into the line.
pub fn windows_relaunch_command(installer: &Path, app: Option<&Path>, pid: u32) -> Vec<String> {
    vec![
        powershell_exe(),
        "-NoProfile".into(),
        "-NonInteractive".into(),
        "-WindowStyle".into(),
        "Hidden".into(),
        "-EncodedCommand".into(),
        powershell_encoded(&windows_relaunch_script(installer, app, pid)),
    ]
}

#[cfg_attr(not(feature = "signed-update"), allow(dead_code))]
pub(crate) fn windows_relaunch_command_with_failed(
    installer: &Path,
    app: Option<&Path>,
    pid: u32,
    failed: Option<&Path>,
    version: &str,
) -> Vec<String> {
    vec![
        powershell_exe(),
        "-NoProfile".into(),
        "-NonInteractive".into(),
        "-WindowStyle".into(),
        "Hidden".into(),
        "-EncodedCommand".into(),
        powershell_encoded(&windows_relaunch_script_with_failed(installer, app, pid, failed, version)),
    ]
}

/// Starts `c` so that it outlives the app, with no input or output: in a process group of its
/// own on Unix; on Windows with no console window, in a group of its own and, where the app's
/// job allows it, out of that job.
pub fn spawn_detached(c: &[String]) -> io::Result<()> {
    let mut cmd = Command::new(&c[0]);
    cmd.args(&c[1..]).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    #[cfg(unix)]
    std::os::unix::process::CommandExt::process_group(&mut cmd, 0);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        const CREATE_BREAKAWAY_FROM_JOB: u32 = 0x0100_0000;
        cmd.creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW | CREATE_BREAKAWAY_FROM_JOB);
        if cmd.spawn().is_ok() {
            return Ok(());
        }
        // A job that does not allow breaking away refuses the flag.
        cmd.creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW);
    }
    cmd.spawn().map(|_| ())
}

/// The command that starts a Windows installer (what [`windows_relaunch_command`]'s script runs).
pub fn windows_command(file: &Path) -> Vec<String> {
    let path = file.to_string_lossy().into_owned();
    if has_extension(file, "msi") {
        vec!["msiexec".into(), "/i".into(), path]
    } else {
        vec![path]
    }
}

fn has_extension(file: &Path, ext: &str) -> bool {
    file.extension().and_then(|e| e.to_str()).is_some_and(|e| e.eq_ignore_ascii_case(ext))
}

fn invalid(msg: String) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}

/// The steps [`open`] takes on `os` (`"macos"` or `"windows"`, as `std::env::consts::OS`), for
/// tests and for [`open`] itself. An error for another system or file. On Windows this is the
/// installer's own command, which [`windows_relaunch_command`] runs once the app has ended;
/// [`plan_with`] gives what [`open_with`] starts.
pub fn plan(file: &Path, app_name: &str, os: &str) -> io::Result<Vec<Vec<String>>> {
    let path = file.to_string_lossy().into_owned();
    match os {
        "windows" if has_extension(file, "msi") || has_extension(file, "exe") => Ok(vec![windows_command(file)]),
        "windows" => Err(invalid(format!("not a Windows installer: {path}"))),
        "macos" if has_extension(file, "dmg") => Ok(vec![
            vec!["xattr".into(), "-w".into(), "com.apple.quarantine".into(), quarantine_value(app_name), path.clone()],
            vec!["open".into(), path],
        ]),
        "macos" => Err(invalid(format!("not a disk image: {path}"))),
        other => Err(invalid(format!("updates are installed by this helper only on macOS and Windows, not {other}"))),
    }
}

/// [`plan`], with the running program `exe` and its process `pid`: on Windows the one step is
/// [`windows_relaunch_command`], which starts `exe` again after a successful install.
pub fn plan_with(file: &Path, app_name: &str, os: &str, exe: Option<&Path>, pid: u32) -> io::Result<Vec<Vec<String>>> {
    let steps = plan(file, app_name, os)?;
    Ok(if os == "windows" { vec![windows_relaunch_command(file, exe, pid)] } else { steps })
}

/// Marks `file` as downloaded from the internet (zone 3), so SmartScreen checks it. Best effort.
pub fn mark_from_internet(file: &Path) {
    let mut mark = file.as_os_str().to_owned();
    mark.push(":Zone.Identifier");
    let _ = std::fs::write(Path::new(&mark), ZONE_IDENTIFIER);
}

/// Opens `file` on this system. The app then quits: at once for [`Opened::Windows`], after
/// [`MAC_QUIT_AFTER`] for [`Opened::Mac`]. On Windows the app opens again after a successful
/// install ([`windows_relaunch_command`], from this program's path and process).
pub fn open(file: &Path, app_name: &str) -> io::Result<Opened> {
    open_with(file, app_name, std::env::current_exe().ok().as_deref(), std::process::id())
}

/// [`open`] with the running program `exe` (started again on Windows; `None` starts nothing) and
/// its process `pid` (waited for on Windows).
pub fn open_with(file: &Path, app_name: &str, exe: Option<&Path>, pid: u32) -> io::Result<Opened> {
    let os = std::env::consts::OS;
    let steps = plan_with(file, app_name, os, exe, pid)?;
    if os == "windows" {
        mark_from_internet(file);
        spawn_detached(&steps[0])?;
        return Ok(Opened::Windows);
    }
    // The quarantine mark is best effort; opening the image is not.
    let q = &steps[0];
    let _ = Command::new(&q[0]).args(&q[1..]).status();
    let o = &steps[1];
    let status = Command::new(&o[0]).args(&o[1..]).status()?;
    if !status.success() {
        return Err(io::Error::other(format!("open exited with {status}")));
    }
    Ok(Opened::Mac)
}

/// Windows' own `msiexec.exe`, by its full path when `SystemRoot` is known (never searched in PATH or CWD).
pub fn system_msiexec() -> String {
    match std::env::var("SystemRoot") {
        Ok(root) if !root.is_empty() => format!("{root}\\System32\\msiexec.exe"),
        _ => "C:\\Windows\\System32\\msiexec.exe".into(),
    }
}

/// Steps to open a companion app's installer (e.g. Agni Forge downloaded by Karya Code) without
/// quitting or relaunching the host app.
pub fn companion_plan(file: &Path, downloader_app_name: &str, os: &str) -> io::Result<Vec<Vec<String>>> {
    let path = file.to_string_lossy().into_owned();
    match os {
        "windows" if has_extension(file, "msi") => Ok(vec![vec![system_msiexec(), "/i".into(), path]]),
        "windows" if has_extension(file, "exe") => Ok(vec![vec![path]]),
        "windows" => Err(invalid(format!("not a Windows installer: {path}"))),
        "macos" if has_extension(file, "dmg") => Ok(vec![
            vec!["xattr".into(), "-w".into(), "com.apple.quarantine".into(), quarantine_value(downloader_app_name), path.clone()],
            vec!["/usr/bin/open".into(), path],
        ]),
        "macos" => Err(invalid(format!("not a disk image: {path}"))),
        other => Err(invalid(format!("companion installers are opened only on macOS and Windows, not {other}"))),
    }
}

/// Opens a companion app's installer visibly without quitting or relaunching the calling app.
/// On macOS, writes `com.apple.quarantine` (best effort) and opens via `/usr/bin/open`.
/// On Windows, marks `Zone.Identifier` (zone 3, best effort) and starts `%SystemRoot%\System32\msiexec.exe /i`
/// (or the `.exe` directly) without searching `PATH` or CWD.
pub fn open_companion_installer(file: &Path, downloader_app_name: &str) -> io::Result<Opened> {
    let os = std::env::consts::OS;
    let steps = companion_plan(file, downloader_app_name, os)?;
    if os == "windows" {
        mark_from_internet(file);
        spawn_detached(&steps[0])?;
        return Ok(Opened::Windows);
    }
    let q = &steps[0];
    let _ = Command::new(&q[0]).args(&q[1..]).status();
    let o = &steps[1];
    let status = Command::new(&o[0]).args(&o[1..]).status()?;
    if !status.success() {
        return Err(io::Error::other(format!("open exited with {status}")));
    }
    Ok(Opened::Mac)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn companion_installer_uses_system_paths_and_never_relaunches_host() {
        let mac = companion_plan(Path::new("/tmp/agni.dmg"), "Karya Code", "macos").unwrap();
        assert_eq!(mac[0], ["xattr", "-w", "com.apple.quarantine", "0081;00000000;Karya Code;", "/tmp/agni.dmg"]);
        assert_eq!(mac[1], ["/usr/bin/open", "/tmp/agni.dmg"]);
        let win_msi = companion_plan(Path::new(r"C:\Temp\agni.msi"), "Karya Code", "windows").unwrap();
        assert_eq!(win_msi.len(), 1);
        assert!(win_msi[0][0].ends_with(r"\System32\msiexec.exe"), "got {}", win_msi[0][0]);
        assert_eq!(&win_msi[0][1..], ["/i", r"C:\Temp\agni.msi"]);
        let win_exe = companion_plan(Path::new(r"C:\Temp\setup.exe"), "Karya Code", "windows").unwrap();
        assert_eq!(win_exe, [[r"C:\Temp\setup.exe"]]);
        assert!(companion_plan(Path::new("a.zip"), "Karya Code", "windows").is_err());
        assert!(companion_plan(Path::new("a.msi"), "Karya Code", "macos").is_err());
        assert!(companion_plan(Path::new("a.dmg"), "Karya Code", "linux").is_err());
    }

    #[test]
    fn mac_quarantines_then_opens_the_disk_image() {
        let steps = plan(Path::new("/tmp/ks-app-v1.2.0-macos-arm64.dmg"), "KS App", "macos").unwrap();
        assert_eq!(steps[0], ["xattr", "-w", "com.apple.quarantine", "0081;00000000;KS App;", "/tmp/ks-app-v1.2.0-macos-arm64.dmg"]);
        assert_eq!(steps[1], ["open", "/tmp/ks-app-v1.2.0-macos-arm64.dmg"]);
        assert_eq!(MAC_QUIT_AFTER, Duration::from_secs(6));
    }

    #[test]
    fn windows_starts_msi_with_msiexec_and_exe_directly() {
        assert_eq!(plan(Path::new("a.MSI"), "X", "windows").unwrap(), [["msiexec", "/i", "a.MSI"]]);
        assert_eq!(plan(Path::new("setup.exe"), "X", "windows").unwrap(), [["setup.exe"]]);
    }

    #[test]
    fn windows_waits_installs_and_opens_the_app_again() {
        let script = windows_relaunch_script(Path::new(r"C:\Users\O'Neil\Down loads\a.msi"), Some(Path::new(r"C:\Program Files\Karya Code\karya.exe")), 4242);
        assert!(script.starts_with(
            "$AppPid = 4242\r\n$Installer = 'C:\\Users\\O''Neil\\Down loads\\a.msi'\r\n$App = 'C:\\Program Files\\Karya Code\\karya.exe'\r\n"
        ));
        assert!(script.ends_with(WINDOWS_RELAUNCH_SCRIPT));
        let body = WINDOWS_RELAUNCH_SCRIPT;
        let at = |needle: &str| body.find(needle).unwrap_or_else(|| panic!("missing: {needle}"));
        // In this order: wait for the app, run the installer visibly and wait, then start the app.
        assert!(at("WaitForExit(60000)") < at("msiexec.exe") && at("msiexec.exe") < at("$installing.WaitForExit()"));
        assert!(at("$installing.WaitForExit()") < at("$again.FileName = $App"));
        assert!(body.contains("$code -eq 0 -or $code -eq 3010"));
        assert!(body.contains("'/i ' + [char]34 + $Installer + [char]34"));
        assert!(!body.contains("/q"), "nothing silent");
        // No app path: nothing is started again.
        assert!(windows_relaunch_script(Path::new("a.msi"), None, 1).contains("$App = ''\r\n"));
    }

    #[test]
    fn windows_quotes_every_single_quote_powershell_knows() {
        assert_eq!(powershell_literal("a b"), "'a b'");
        assert_eq!(powershell_literal("O'Neil"), "'O''Neil'");
        assert_eq!(powershell_literal("x\u{2019}y\u{2018}z"), "'x\u{2019}\u{2019}y\u{2018}\u{2018}z'");
        assert_eq!(powershell_literal("$(calc) `\" ;"), "'$(calc) `\" ;'");
    }

    #[test]
    fn windows_command_carries_the_script_encoded() {
        assert_eq!(base64_encode(b""), "");
        assert_eq!(base64_encode(b"f"), "Zg==");
        assert_eq!(base64_encode(b"fo"), "Zm8=");
        assert_eq!(base64_encode(b"foobar"), "Zm9vYmFy");
        // UTF-16LE: "a" is 61 00; PowerShell's own example, "dir" is ZABpAHIA.
        assert_eq!(powershell_encoded("dir"), "ZABpAHIA");
        let (msi, app) = (Path::new(r"C:\T\it's.msi"), Path::new(r"C:\P\A.exe"));
        let c = windows_relaunch_command(msi, Some(app), 7);
        assert!(c[0].ends_with("powershell.exe"));
        assert_eq!(c[1..6], ["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand"]);
        assert_eq!(c[6], powershell_encoded(&windows_relaunch_script(msi, Some(app), 7)));
        assert!(c[6].bytes().all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b)), "no path on the command line");
        assert_eq!(plan_with(msi, "X", "windows", Some(app), 7).unwrap(), [c]);
        assert_eq!(plan_with(Path::new("a.dmg"), "X", "macos", Some(app), 7).unwrap(), plan(Path::new("a.dmg"), "X", "macos").unwrap());
        assert!(plan_with(Path::new("a.dmg"), "X", "windows", Some(app), 7).is_err());
    }

    #[test]
    fn the_crate_carries_the_shared_windows_script() {
        let shared = Path::new(env!("CARGO_MANIFEST_DIR")).join("../shared/app-update/windows-relaunch.ps1");
        assert_eq!(std::fs::read_to_string(shared).unwrap(), WINDOWS_RELAUNCH_SCRIPT);
        assert!(WINDOWS_RELAUNCH_SCRIPT.is_ascii());
    }

    #[test]
    fn refuses_other_files_and_systems() {
        assert!(plan(Path::new("a.msi"), "X", "macos").is_err());
        assert!(plan(Path::new("a.dmg"), "X", "windows").is_err());
        assert!(plan(Path::new("a.dmg"), "X", "linux").is_err());
        assert_eq!(quarantine_value("A;B"), "0081;00000000;A B;");
    }
}
