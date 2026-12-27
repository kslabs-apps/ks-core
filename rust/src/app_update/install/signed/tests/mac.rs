//! With macOS's own tools (`hdiutil`, `ditto`, `PlistBuddy`); on the macOS runner, like the
//! Kotlin `SignedUpdateTest`. The release is signed with `update-sign.mjs` and a throwaway key,
//! so the test is skipped where there is no `node`.

use super::*;
use std::cell::RefCell;
use std::fs;

pub(super) struct Folder(pub(super) PathBuf);

impl Folder {
    pub(super) fn new() -> Folder {
        Folder(temp_dir("ks-signed-test-").unwrap())
    }
    pub(super) fn path(&self, p: &str) -> PathBuf {
        self.0.join(p)
    }
}

impl Drop for Folder {
    fn drop(&mut self) {
        let _ = Command::new("/bin/rm").arg("-rf").arg(&self.0).status();
    }
}

fn app(where_: &Path, version: &str, id: &str) -> PathBuf {
    let app = where_.join("Player.app");
    fs::create_dir_all(app.join("Contents/MacOS")).unwrap();
    fs::write(
        app.join("Contents/Info.plist"),
        format!(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>\
             <key>CFBundleIdentifier</key><string>{id}</string><key>CFBundleShortVersionString</key><string>{version}</string>\
             </dict></plist>"
        ),
    )
    .unwrap();
    // A program that keeps running for a while, as a real app does, so the swap script sees it.
    let exe = app.join("Contents/MacOS/Player");
    fs::write(&exe, format!("#!/bin/sh\n# {version}\n/bin/sleep 4\n")).unwrap();
    fs::set_permissions(&exe, std::os::unix::fs::PermissionsExt::from_mode(0o755)).unwrap();
    app
}

fn image(folder: &Folder, version: &str, id: &str, name: &str) -> PathBuf {
    let content = folder.path(&format!("content-{name}"));
    fs::create_dir_all(&content).unwrap();
    app(&content, version, id);
    let dmg = folder.path(name);
    output(&strings(&["/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", &content.to_string_lossy(), "-volname", "Player", "-ov", &dmg.to_string_lossy()])).unwrap();
    dmg
}

/// A throwaway key and its signature of `sums`, from the release tool; `None` without node.
pub(super) fn sign(folder: &Folder, sums: &[u8]) -> Option<(String, String)> {
    let tool = concat!(env!("CARGO_MANIFEST_DIR"), "/../typescript/tools/update-sign.mjs");
    let pem = folder.path("key.pem");
    let public = output(&strings(&["node", tool, "keygen", &pem.to_string_lossy()])).ok()?.trim().to_owned();
    let list = folder.path("SHA256SUMS");
    let sig = folder.path("SHA256SUMS.sig");
    fs::write(&list, sums).unwrap();
    let status = Command::new("node").args([tool, "sign", &list.to_string_lossy(), &sig.to_string_lossy(), "--public-keys", &public]).env("KS_UPDATE_KEY", fs::read_to_string(&pem).unwrap()).status().ok()?;
    status.success().then(|| (public, fs::read_to_string(&sig).unwrap()))
}

/// An `open -n APP` that starts the app's program, so the swap script sees the new app running.
fn starting_opener(folder: &Folder) -> String {
    let opener = folder.path("opener.sh");
    fs::write(&opener, "#!/bin/sh\n( \"$2/Contents/MacOS/Player\" >/dev/null 2>&1 & )\n").unwrap();
    fs::set_permissions(&opener, std::os::unix::fs::PermissionsExt::from_mode(0o755)).unwrap();
    opener.to_string_lossy().into_owned()
}

/// The options for a test: its own home folder and short waits.
fn options(folder: &Folder, retry_failed: bool) -> Options {
    let home = folder.path("home");
    fs::create_dir_all(&home).unwrap();
    Options { home, retry_failed, grace_seconds: 1, ceiling_seconds: 3 }
}

fn gone_pid() -> u32 {
    let mut c = Command::new("true").spawn().unwrap();
    let pid = c.id();
    c.wait().unwrap();
    pid
}

fn listing(dir: &Path) -> Vec<String> {
    let mut names: Vec<String> = fs::read_dir(dir).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
    names.sort();
    names
}

fn setup(folder: &Folder, installed_version: &str, new_version: &str, new_id: &str) -> Option<(PathBuf, PathBuf, Trust, Vec<u8>, String)> {
    let installed = app(&{
        let d = folder.path("Applications");
        fs::create_dir_all(&d).unwrap();
        d
    }, installed_version, ID);
    let name = format!("player-v{new_version}-macos-arm64.dmg");
    let dmg = image(folder, new_version, new_id, &name);
    let sums = format!("{}  {name}\n", sha256_file(&dmg).unwrap()).into_bytes();
    let (public, signature) = sign(folder, &sums)?;
    Some((installed, dmg, Trust { public_keys: vec![public], bundle_id: ID.into(), current_version: installed_version.into() }, sums, signature))
}

#[test]
fn the_new_app_is_put_beside_the_running_one_and_swapped_in_after_it_quits() {
    let folder = Folder::new();
    let Some((installed, dmg, trust, sums, signature)) = setup(&folder, "1.0.0", "1.1.0", ID) else { return println!("Skipped: no node") };
    let gone = gone_pid();
    let started = RefCell::new(Vec::<Vec<String>>::new());
    let start = |c: &[String]| -> io::Result<()> {
        started.borrow_mut().push(c.to_vec());
        Ok(())
    };
    let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: gone, start: &start };
    let result = install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options(&folder, false)).unwrap();
    assert_eq!(result, Installation::Installing);
    let mut command = started.borrow().last().unwrap().clone();
    assert_eq!((command[0].as_str(), command[2].as_str(), command[3].as_str()), ("/bin/sh", gone.to_string().as_str(), installed.to_str().unwrap()));
    let new = PathBuf::from(&command[4]);
    assert_eq!(new.parent(), installed.parent());
    assert_eq!(bundle_info(&new), Some(BundleInfo { id: ID.into(), version: "1.1.0".into() }));
    // Untouched until the script runs, and no quarantine mark on the new one.
    assert_eq!(bundle_info(&installed).unwrap().version, "1.0.0");
    assert!(!output(&strings(&["/usr/bin/xattr", &new.to_string_lossy()])).unwrap().contains("com.apple.quarantine"));
    // The state file holds the update's nonce and version; the sha256 is the image's.
    let state = confirm::read_state(&installed).unwrap();
    assert_eq!((state.nonce.as_str(), state.version.as_str(), command[10].as_str()), (command[8].as_str(), "1.1.0", sha256_file(&dmg).unwrap().as_str()));
    // The script, with the opener replaced so no window opens in a test; the new app (a script) runs and the old one goes.
    command[6] = starting_opener(&folder);
    command[12] = "1".into();
    command[13] = "3".into();
    output(&command).unwrap();
    assert_eq!(bundle_info(&installed).unwrap().version, "1.1.0");
    assert_eq!(listing(installed.parent().unwrap()), ["Player.app"]);
    assert!(!Path::new(&command[1]).exists());
}

/// The app's own step sees the whole, checked new app, once, after everything was written and before the swap starts.
#[test]
fn the_step_before_the_swap_gets_the_checked_app_and_only_then() {
    let folder = Folder::new();
    let Some((installed, dmg, trust, sums, signature)) = setup(&folder, "1.0.0", "1.1.0", ID) else { return println!("Skipped: no node") };
    let order = RefCell::new(Vec::<String>::new());
    let start = |c: &[String]| -> io::Result<()> {
        order.borrow_mut().push(format!("swap {}", c[4]));
        Ok(())
    };
    let step = |new: &Path| {
        assert_eq!(bundle_info(new), Some(BundleInfo { id: ID.into(), version: "1.1.0".into() }));
        assert!(!quarantine_remains(new) && confirm::read_state(&installed).is_some());
        order.borrow_mut().push(format!("step {}", new.display()));
    };
    let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: gone_pid(), start: &start };
    let options = options(&folder, false);
    let run = |sums: &[u8], signature: &str, os| install_steps(&dmg, "Player", sums, Some(signature), &trust, &Context { os, exe: ctx.exe.clone(), ..ctx }, &options, &step);
    // Another list than the signed one, and a file that is not the one in the list.
    assert!(matches!(run(b"changed", &signature, "macos"), Err(InstallError::Refused(Refusal::Signature))));
    let other = Folder::new();
    let wrong = format!("{}  {}\n", "0".repeat(64), dmg.file_name().unwrap().to_string_lossy()).into_bytes();
    let (public, signed_wrong) = sign(&other, &wrong).unwrap();
    let wrong_trust = Trust { public_keys: vec![public], ..trust.clone() };
    assert!(matches!(install_steps(&dmg, "Player", &wrong, Some(&signed_wrong), &wrong_trust, &ctx, &options, &step), Err(InstallError::Refused(Refusal::Checksum))));
    assert!(order.borrow().is_empty(), "not for a refused update");
    assert_eq!(run(&sums, &signature, "macos").unwrap(), Installation::Installing);
    let new = staging_paths(&installed).0;
    assert_eq!(*order.borrow(), [format!("step {}", new.display()), format!("swap {}", new.display())]);
}

#[test]
fn the_old_app_comes_back_when_the_new_one_cannot_be_opened() {
    let folder = Folder::new();
    let installed = app(&folder.path("Applications"), "1.0.0", ID);
    let (new, old) = staging_paths(&installed);
    let staged = folder.path("staged");
    fs::create_dir_all(&staged).unwrap();
    fs::rename(app(&staged, "1.1.0", ID), &new).unwrap();
    // Opening fails for the new version only.
    let opener = folder.path("opener.sh");
    fs::write(&opener, "#!/bin/sh\ngrep -q 1.0.0 \"$2/Contents/Info.plist\"\n").unwrap();
    let script = folder.path("swap.sh");
    fs::write(&script, SWAP_SCRIPT).unwrap();
    let home = folder.path("home");
    let failed = confirm::failed_path(ID, &home);
    let mut command = swap_command(&script, gone_pid(), &installed, &new, &old, &confirm::state_path(&installed), "n1", "1.1.0", "abc", &failed, 1, 3);
    // The opener is called as a command, so make it one.
    command[6] = opener.to_string_lossy().into_owned();
    Command::new("/bin/chmod").arg("+x").arg(&opener).status().unwrap();
    output(&command).unwrap();
    assert_eq!(bundle_info(&installed).unwrap().version, "1.0.0");
    assert_eq!(listing(installed.parent().unwrap()), ["Player.app"]);
}

#[test]
fn another_app_or_an_older_version_is_refused_and_nothing_changes() {
    let refused = |installed_version: &str, new_version: &str, new_id: &str, trust_id: &str| {
        let folder = Folder::new();
        let (installed, dmg, mut trust, sums, signature) = setup(&folder, installed_version, new_version, new_id)?;
        trust.bundle_id = trust_id.into();
        let start = |_: &[String]| -> io::Result<()> { panic!("nothing may start") };
        let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: 1, start: &start };
        let r = install_with(&dmg, "Player", &sums, Some(&signature), &trust, &ctx);
        assert_eq!(listing(installed.parent().unwrap()), ["Player.app"]);
        match r {
            Err(InstallError::Refused(r)) => Some(r),
            other => panic!("{other:?}"),
        }
    };
    let skipped = || println!("Skipped: no node");
    match refused("1.1.0", "1.0.0", ID, ID) {
        Some(r) => assert_eq!(r, Refusal::NotNewer),
        None => return skipped(),
    }
    assert_eq!(refused("1.1.0", "1.1.0", ID, ID), Some(Refusal::NotNewer));
    assert_eq!(refused("1.1.0", "1.2.0", "com.example.other", ID), Some(Refusal::WrongApp));
    assert_eq!(refused("1.1.0", "1.2.0", ID, "com.example.other"), Some(Refusal::WrongApp));
}

// issue: KU-038
#[test]
fn a_quarantined_image_and_app_end_up_installed_with_no_quarantine() {
    let folder = Folder::new();
    let Some((installed, dmg, trust, sums, signature)) = setup(&folder, "1.0.0", "1.1.0", ID) else { return println!("Skipped: no node") };
    // Marked after the checksum was taken would break it, so build a marked app inside a new image.
    let name = "player-v1.2.0-macos-arm64.dmg";
    let content = folder.path("content-q");
    fs::create_dir_all(&content).unwrap();
    let inside = app(&content, "1.2.0", ID);
    let mark = "0081;00000000;Player;";
    output(&strings(&["/usr/bin/xattr", "-wr", "com.apple.quarantine", mark, &inside.to_string_lossy()])).unwrap();
    let marked = folder.path(name);
    output(&strings(&["/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", &content.to_string_lossy(), "-volname", "Player", "-ov", &marked.to_string_lossy()])).unwrap();
    output(&strings(&["/usr/bin/xattr", "-w", "com.apple.quarantine", mark, &marked.to_string_lossy()])).unwrap();
    let list = format!("{}  {name}\n", sha256_file(&marked).unwrap()).into_bytes();
    let keys = Folder::new();
    let (public, sig) = sign(&keys, &list).unwrap();
    let trust = Trust { public_keys: vec![public], ..trust };
    let _ = (dmg, sums, signature);
    let gone = gone_pid();
    let started = RefCell::new(Vec::<Vec<String>>::new());
    let start = |c: &[String]| -> io::Result<()> {
        started.borrow_mut().push(c.to_vec());
        Ok(())
    };
    let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: gone, start: &start };
    assert_eq!(install_with_options(&marked, "Player", &list, Some(&sig), &trust, &ctx, &options(&folder, false)).unwrap(), Installation::Installing);
    let mut command = started.borrow().last().unwrap().clone();
    assert!(!quarantine_remains(Path::new(&command[4])), "the staged app has no mark, inside or out");
    command[6] = starting_opener(&folder);
    command[12] = "1".into();
    command[13] = "3".into();
    output(&command).unwrap();
    assert!(!quarantine_remains(&installed), "nor has the installed app");
}

// issue: KU-038
#[test]
fn a_mark_left_or_not_checkable_is_never_treated_as_gone() {
    let folder = Folder::new();
    let marked = app(&folder.path("marked"), "1.0.0", ID);
    let clean = app(&folder.path("clean"), "1.0.0", ID);
    output(&strings(&["/usr/bin/xattr", "-w", "com.apple.quarantine", "0081;00000000;Player;", &marked.join("Contents/Info.plist").to_string_lossy()])).unwrap();
    assert!(quarantine_remains(&marked), "a mark deep inside counts");
    assert!(!quarantine_remains(&clean));
    assert!(quarantine_remains(&folder.path("missing.app")), "when it cannot be checked, the app is not installed in place");
}

// issue: KU-067
#[test]
fn a_file_that_was_rolled_back_is_not_installed_again_unless_asked_and_another_file_is() {
    let folder = Folder::new();
    let Some((installed, dmg, trust, sums, signature)) = setup(&folder, "1.0.0", "1.1.0", ID) else { return println!("Skipped: no node") };
    let started = RefCell::new(0u32);
    let start = |_: &[String]| -> io::Result<()> {
        *started.borrow_mut() += 1;
        Ok(())
    };
    let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: gone_pid(), start: &start };
    let record = |o: &Options| confirm::failed_path(ID, &o.home);
    let write_failed = |o: &Options, sha: &str| {
        let f = record(o);
        fs::create_dir_all(f.parent().unwrap()).unwrap();
        fs::write(f, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-14T20:00:00Z\"}}\n")).unwrap();
    };
    let sha = sha256_file(&dmg).unwrap();
    // This very file: refused, and nothing in the folder changes.
    let options = options(&folder, false);
    write_failed(&options, &sha.to_ascii_uppercase());
    let r = install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options);
    assert!(matches!(r, Err(InstallError::Refused(Refusal::PreviouslyFailed))), "{r:?}");
    assert_eq!(listing(installed.parent().unwrap()), ["Player.app"]);
    assert_eq!(*started.borrow(), 0);
    // Another file of the same version (a rebuild) is not the one that failed.
    write_failed(&options, &"b".repeat(64));
    assert!(matches!(install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options), Ok(Installation::Installing)));
    assert!(record(&options).exists(), "the record of another file stays");
    // Asked to try again: the record is cleared first.
    write_failed(&options, &sha);
    let again = Options { retry_failed: true, ..options.clone() };
    assert!(matches!(install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &again), Ok(Installation::Installing)));
    assert!(!record(&options).exists());
}

// issue: KU-067 (Claude Point 3)
#[test]
fn non_startup_swap_failures_do_not_permanently_block_a_healthy_version() {
    let folder = Folder::new();
    let Some((installed, dmg, trust, sums, signature)) = setup(&folder, "1.0.0", "1.1.0", ID) else { return println!("Skipped: no node") };
    let start = |_: &[String]| -> io::Result<()> { Ok(()) };
    let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: gone_pid(), start: &start };
    let options = options(&folder, false);
    let failed = confirm::failed_path(ID, &options.home);
    fs::create_dir_all(failed.parent().unwrap()).unwrap();
    let sha = sha256_file(&dmg).unwrap();

    for reason in ["app_still_running", "move_old_failed", "move_new_failed"] {
        fs::write(&failed, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"{reason}\"}}")).unwrap();
        let res = install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options);
        assert!(matches!(res, Ok(Installation::Installing)), "{reason} should not block: {res:?}");
    }
    for reason in ["dead", "timeout", "open_failed"] {
        fs::write(&failed, format!("{{\"version\":\"1.1.0\",\"sha256\":\"{sha}\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"{reason}\"}}")).unwrap();
        let res = install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options);
        assert!(matches!(res, Err(InstallError::Refused(Refusal::PreviouslyFailed))), "{reason} should block: {res:?}");
    }
}

// issue: KU-067
#[test]
fn the_swap_script_starts_in_a_group_of_its_own_and_ignores_a_hang_up() {
    let folder = Folder::new();
    let script = folder.path("rec.sh");
    fs::write(&script, format!("#!/bin/sh\necho \"$$ $(ps -o pgid= -p $$ | tr -d ' ')\" > \"{0}/started\"\n/bin/sleep 2\necho alive > \"{0}/alive\"\n", folder.0.display())).unwrap();
    spawn_detached(&strings(&["/bin/sh", &script.to_string_lossy()])).unwrap();
    let until = std::time::Instant::now() + Duration::from_secs(10);
    while !folder.path("started").exists() && std::time::Instant::now() < until {
        std::thread::sleep(Duration::from_millis(50));
    }
    let text = fs::read_to_string(folder.path("started")).unwrap();
    let (pid, pgid) = text.trim().split_once(' ').unwrap();
    let mine = output(&strings(&["/bin/ps", "-o", "pgid=", "-p", &std::process::id().to_string()])).unwrap();
    assert_ne!(mine.trim(), pgid, "not in this program's process group");
    assert_eq!(pid, pgid, "leader of a group of its own");
    // The script itself ignores a hang-up, so ending the app's session cannot stop a swap half way.
    assert!(SWAP_SCRIPT.contains("trap '' HUP"));
    let until = std::time::Instant::now() + Duration::from_secs(10);
    while !folder.path("alive").exists() && std::time::Instant::now() < until {
        std::thread::sleep(Duration::from_millis(50));
    }
    assert!(folder.path("alive").exists(), "it ran to its end");
}
