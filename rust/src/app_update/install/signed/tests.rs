use super::*;
use crate::app_update::signature::{SIGNATURE_NAME, SUMS_NAME};
use std::cell::RefCell;

// Throwaway keys made by `typescript/tools/update-sign.mjs keygen` for these tests; `A` is "in
// use", `B` the spare and `C` a stranger. The signatures are Node's, over SUMS (the dmg's line)
// and SUMS_MSI.
const KEY_A: &str = "MCowBQYDK2VwAyEALD0hsMrYsmZD8d0wpiFzNCFuv8BlVozr3RPnNQP7QC4=";
const KEY_B: &str = "MCowBQYDK2VwAyEAIImUe/67vnZJwuraGA2zPabtTHmZ08amdQk7Y4tW3eI=";
const KEY_C: &str = "MCowBQYDK2VwAyEA/3Fd0rAKFX+S2+a8k1B0615m/faQ6Uoelj2spgDGnh0=";
const SIG_A: &str = "/xe+LaYPr6pkZekh/Rsfs4M/84pNlAFguwHCigM7befRl4Lyh6iNLNbrEwS18eTbJjDgjRsZN4AYnsxcNa1fCw==";
const SIG_B: &str = "QHlO8TH8849PyrJHAjBlXS+Jv1pKjt23UR+ZAR73+N0/QjqAyTe0mSsRnhfAzYjbO7EM2LwJ3VEvmm86HVEqDw==";
const SIG_C: &str = "Ba9TPu4Z3jQ3Fn/UmDEqhJ+GrGQQB4nIT6Tcap614YcoIViW8XsZ0zT3hQD9LvIqvBjNFINKUTHB+uTtqZv6DA==";
const SIG_MSI_A: &str = "qNpPPkNiPfkwW+sRB872cViq+VjPvewiQ6Kf5IfmGqOlwvs5Btv6H1UZ+j7x+3MrK8PLK8TVvM1U3gvjJhwgAQ==";
// SHA-256 of the text "image".
const IMAGE_SHA: &str = "6105d6cc76af400325e94d588ce511be5bfdbb73b437dc51eca43917d7a43e3d";
const DMG: &str = "player-v1.1.0-macos-arm64.dmg";
const MSI: &str = "player-v1.1.0-windows-x64.msi";
const ID: &str = "com.example.player";

fn sums(name: &str) -> Vec<u8> {
    format!("{IMAGE_SHA}  {name}\n").into_bytes()
}

fn trust(version: &str) -> Trust {
    Trust { public_keys: vec![KEY_A.into(), KEY_B.into()], bundle_id: ID.into(), current_version: version.into() }
}

fn image_sha() -> io::Result<String> {
    Ok(IMAGE_SHA.to_owned())
}

fn always(_: &Path) -> bool {
    true
}

fn pre(os: &str, name: &str, sig: Option<&str>, trust: &Trust, exe: Option<&str>, writable: &dyn Fn(&Path) -> bool) -> Result<Precheck, InstallError> {
    let list = if name.ends_with(".msi") { format!("{IMAGE_SHA}  {MSI}\n").into_bytes() } else { sums(DMG) };
    precheck(os, Path::new(name), &image_sha, &list, sig, trust, exe.map(Path::new), writable)
}

fn refusal(r: Result<Precheck, InstallError>) -> Refusal {
    match r {
        Err(InstallError::Refused(r)) => r,
        other => panic!("expected a refusal, got {other:?}"),
    }
}

const RUNNING: &str = "/Applications/Player.app/Contents/MacOS/Player";

#[test]
fn the_running_app_is_found_from_the_programs_path() {
    assert_eq!(running_bundle(Path::new(RUNNING)), Some(PathBuf::from("/Applications/Player.app")));
    assert_eq!(running_bundle(Path::new("/Applications/KS Player.app/Contents/MacOS/KS Player")), Some(PathBuf::from("/Applications/KS Player.app")));
    assert_eq!(running_bundle(Path::new("/usr/local/bin/player")), None);
    assert_eq!(running_bundle(Path::new("/Applications/Player.app/Contents/Resources/player")), None);
    assert_eq!(running_bundle(Path::new("/target/debug/player")), None);
    assert_eq!(running_bundle(Path::new("player")), None);
}

#[test]
fn a_wrong_signature_or_file_is_refused_on_every_system() {
    for os in ["macos", "windows"] {
        assert_eq!(refusal(pre(os, DMG, Some(SIG_C), &trust("1.0.0"), None, &always)), Refusal::Signature);
        // Signed, but for another list, or a file that does not match its line.
        assert_eq!(refusal(pre(os, DMG, Some(SIG_MSI_A), &trust("1.0.0"), None, &always)), Refusal::Signature);
    }
    let wrong_file = precheck("macos", Path::new(DMG), &|| Ok("0".repeat(64)), &sums(DMG), Some(SIG_A), &trust("1.0.0"), None, &always);
    assert_eq!(refusal(wrong_file), Refusal::Checksum);
    // Signed for the list, but the list has no line for this file.
    assert_eq!(refusal(pre("macos", "other.dmg", Some(SIG_A), &trust("1.0.0"), None, &always)), Refusal::Checksum);
    // No key at all.
    let none = Trust { public_keys: vec![], ..trust("1.0.0") };
    assert_eq!(refusal(pre("macos", DMG, Some(SIG_A), &none, None, &always)), Refusal::Signature);
    // The stranger's own key accepts the stranger's signature, and the apps' keys do not.
    assert!(pre("macos", DMG, Some(SIG_C), &Trust { public_keys: vec![KEY_C.into()], ..trust("1.0.0") }, None, &always).is_ok());
}

#[test]
fn either_key_signs() {
    let ok = |sig: &str| pre("macos", DMG, Some(sig), &trust("1.0.0"), Some(RUNNING), &always);
    assert_eq!(ok(SIG_A).unwrap(), Precheck::Replace(PathBuf::from("/Applications/Player.app")));
    // B signs nothing here (its signature is over the same list, so it passes as the spare).
    assert_eq!(ok(SIG_B).unwrap(), Precheck::Replace(PathBuf::from("/Applications/Player.app")));
}

#[test]
fn an_update_without_a_signature_is_refused_and_nothing_starts() {
    let none = Trust { public_keys: vec![], ..trust("1.0.0") };
    for os in ["macos", "windows"] {
        for name in [DMG, MSI] {
            // With the keys or without any, from a release or a DEV build, packaged or not.
            for t in [trust("1.0.0"), trust("1.0.0-dev+abc1234"), none.clone()] {
                for exe in [Some(RUNNING), None] {
                    assert_eq!(refusal(pre(os, name, None, &t, exe, &always)), Refusal::Signature);
                }
            }
        }
    }
    // Through the public call too: Windows would otherwise start the installer.
    let started = RefCell::new(Vec::<Vec<String>>::new());
    let start = |c: &[String]| -> io::Result<()> {
        started.borrow_mut().push(c.to_vec());
        Ok(())
    };
    let ctx = Context { os: "windows", exe: None, pid: 1, start: &start };
    let result = install_with(Path::new(MSI), "Player", &sums(MSI), None, &trust("1.0.0"), &ctx);
    assert!(matches!(result, Err(InstallError::Refused(Refusal::Signature))), "{result:?}");
    assert!(started.borrow().is_empty());
}

#[test]
fn where_it_cannot_replace_the_app_the_system_gets_the_file() {
    let why = |version: &str, exe: Option<&str>, writable: &dyn Fn(&Path) -> bool| match pre("macos", DMG, Some(SIG_A), &trust(version), exe, writable).unwrap() {
        Precheck::Hand(why) => why,
        other => panic!("{other:?}"),
    };
    assert_eq!(why("1.0.0-dev+abc1234", Some(RUNNING), &always), Why::DevBuild);
    assert_eq!(why("0.0.0", Some(RUNNING), &always), Why::DevBuild);
    assert_eq!(why("1.0.0", None, &always), Why::NotPackaged);
    assert_eq!(why("1.0.0", Some("/target/debug/player"), &always), Why::NotPackaged);
    assert_eq!(why("1.0.0", Some("/private/var/folders/x/AppTranslocation/y/d/Player.app/Contents/MacOS/Player"), &always), Why::Translocated);
    assert_eq!(why("1.0.0", Some("/Volumes/Player/Player.app/Contents/MacOS/Player"), &|_| false), Why::DiskImage);
    assert_eq!(why("1.0.0", Some("/Applications/Player.app/Contents/MacOS/Player"), &|_| false), Why::NotWritable);
    // Another volume that can be written to is fine.
    let on_volume = pre("macos", DMG, Some(SIG_A), &trust("1.0.0"), Some("/Volumes/Data/Player.app/Contents/MacOS/Player"), &always).unwrap();
    assert_eq!(on_volume, Precheck::Replace(PathBuf::from("/Volumes/Data/Player.app")));
}

#[test]
fn windows_checks_the_file_and_then_shows_its_installer() {
    let r = precheck("windows", Path::new(MSI), &image_sha, &format!("{IMAGE_SHA}  {MSI}\n").into_bytes(), Some(SIG_MSI_A), &trust("1.0.0"), None, &always);
    assert_eq!(r.unwrap(), Precheck::Hand(Why::NotMac));
}

#[test]
fn windows_hands_the_installer_to_the_waiting_script_that_opens_the_app_again() {
    let started = RefCell::new(Vec::<Vec<String>>::new());
    let start = |c: &[String]| -> io::Result<()> {
        started.borrow_mut().push(c.to_vec());
        Ok(())
    };
    let exe = PathBuf::from(r"C:\Program Files\Player\player.exe");
    let ctx = Context { os: "windows", exe: Some(exe.clone()), pid: 4242, start: &start };
    let dir = std::env::temp_dir().join(format!("ks-signed-win-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let file = dir.join(MSI);
    std::fs::write(&file, "image").unwrap();
    let r = install_with(&file, "Player", &format!("{IMAGE_SHA}  {MSI}\n").into_bytes(), Some(SIG_MSI_A), &trust("1.0.0"), &ctx);
    assert!(matches!(r, Ok(Installation::Handed { how: Opened::Windows, why: Why::NotMac })), "{r:?}");
    let expected_failed = confirm::failed_install_path(ID);
    assert_eq!(
        *started.borrow(),
        [super::super::windows_relaunch_command_with_failed(&file, Some(&exe), 4242, expected_failed.as_deref(), "1.1.0")]
    );
    // A refused file starts nothing.
    started.borrow_mut().clear();
    let r = install_with(&file, "Player", &format!("{IMAGE_SHA}  {MSI}\n").into_bytes(), Some(SIG_C), &trust("1.0.0"), &ctx);
    assert!(matches!(r, Err(InstallError::Refused(Refusal::Signature))));
    assert!(started.borrow().is_empty());
    std::fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn a_mac_file_must_be_a_disk_image() {
    let list = format!("{IMAGE_SHA}  {MSI}\n").into_bytes();
    let r = precheck("macos", Path::new(MSI), &image_sha, &list, Some(SIG_MSI_A), &trust("1.0.0"), Some(Path::new(RUNNING)), &always);
    assert!(matches!(r, Err(InstallError::Io(_))));
}

// macOS's commands on macOS's paths: joined with `/`, so not on Windows.
#[cfg(unix)]
#[test]
fn the_commands_and_the_script_are_built_without_running_anything() {
    let app = Path::new("/Applications/Player.app");
    let (new, old) = staging_paths(app);
    assert_eq!(new, Path::new("/Applications/.Player.app.update"));
    assert_eq!(old, Path::new("/Applications/.Player.app.previous"));
    let attach = attach_commands(Path::new("/tmp/a.dmg"), Path::new("/tmp/m"));
    assert_eq!(attach[0], ["/usr/sbin/diskutil", "image", "attach", "--mountOptions", "nobrowse", "--readOnly", "--mountPoint", "/tmp/m", "/tmp/a.dmg"]);
    assert_eq!(attach[1], ["/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", "/tmp/m", "/tmp/a.dmg"]);
    let detach = detach_commands(Path::new("/tmp/m"));
    assert_eq!(detach[0], ["/usr/sbin/diskutil", "eject", "/tmp/m"]);
    assert_eq!(detach[1], ["/usr/bin/hdiutil", "detach", "/tmp/m"]);
    assert_eq!(detach[2], ["/usr/bin/hdiutil", "detach", "-force", "/tmp/m"]);
    assert_eq!(plist_command(app, "CFBundleIdentifier"), ["/usr/libexec/PlistBuddy", "-c", "Print :CFBundleIdentifier", "/Applications/Player.app/Contents/Info.plist"]);
    assert_eq!(ditto_command(Path::new("/m/Player.app"), &new), ["/usr/bin/ditto", "/m/Player.app", "/Applications/.Player.app.update"]);
    assert_eq!(unquarantine_command(&new), ["/usr/bin/xattr", "-dr", "com.apple.quarantine", "/Applications/.Player.app.update"]);
    let state = confirm::state_path(app);
    assert_eq!(state, Path::new("/Applications/.Player.app.update-state"));
    let failed = confirm::failed_path(ID, Path::new("/Users/p"));
    assert_eq!(failed, Path::new("/Users/p/Library/Application Support/com.example.player/failed-update.json"));
    assert_eq!(
        swap_command(Path::new("/tmp/s.sh"), 42, app, &new, &old, &state, "n0nce", "1.1.0", "abc", &failed, 15, 60),
        [
            "/bin/sh",
            "/tmp/s.sh",
            "42",
            "/Applications/Player.app",
            "/Applications/.Player.app.update",
            "/Applications/.Player.app.previous",
            "/usr/bin/open",
            "/Applications/.Player.app.update-state",
            "n0nce",
            "1.1.0",
            "abc",
            "/Users/p/Library/Application Support/com.example.player/failed-update.json",
            "15",
            "60"
        ]
    );
}

#[test]
fn the_script_waits_swaps_keeps_the_old_app_until_confirmed_and_cleans_up_in_that_order() {
    let at = |needle: &str| SWAP_SCRIPT.find(needle).unwrap_or_else(|| panic!("missing: {needle}"));
    assert!(at("kill -0") < at("mv \"$app\" \"$old\""));
    assert!(at("mv \"$app\" \"$old\"") < at("if ! mv \"$new\" \"$app\""));
    // The old app is removed only after a verdict, never right after the new one is opened (KU-067).
    assert!(at("\"$opener\" -n \"$app\"") < at("confirmed|grace) rm -rf \"$old\""));
    assert!(SWAP_SCRIPT.contains("rollback"));
    // A program that never quits is never replaced, and the script removes itself.
    assert!(SWAP_SCRIPT.contains("600"));
    assert!(SWAP_SCRIPT.trim_end().ends_with("rm -f \"$0\""));
    assert!(SWAP_SCRIPT.starts_with("#!/bin/sh\n"));
}

#[test]
fn the_app_quits_after_a_moment_and_a_suite_app_trusts_the_suites_two_keys() {
    assert_eq!(INSTALL_QUIT_AFTER, Duration::from_millis(1500));
    let t = Trust::suite(ID, "1.0.0");
    assert_eq!(t.public_keys, SUITE_PUBLIC_KEYS);
    assert_eq!(t.bundle_id, ID);
    assert_eq!(SIGNATURE_NAME, "SHA256SUMS.sig");
    assert_eq!(SUMS_NAME, "SHA256SUMS");
}

#[test]
fn a_decision_that_hands_the_file_over_runs_nothing_of_the_swap() {
    // A DEV build, with a valid signature on a Mac: the system gets the file; no script starts.
    // (`open` is not run in this test: the file name is not a disk image on this system.)
    let started = RefCell::new(Vec::<Vec<String>>::new());
    let start = |c: &[String]| -> io::Result<()> {
        started.borrow_mut().push(c.to_vec());
        Ok(())
    };
    let ctx = Context { os: "linux", exe: None, pid: 1, start: &start };
    let dir = std::env::temp_dir().join(format!("ks-signed-test-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let file = dir.join(DMG);
    std::fs::write(&file, "image").unwrap();
    let r = install_with(&file, "Player", &sums(DMG), Some(SIG_C), &trust("1.0.0"), &ctx);
    assert!(matches!(r, Err(InstallError::Refused(Refusal::Signature))));
    let r = install_with(&file, "Player", &sums(DMG), Some(SIG_A), &trust("1.0.0"), &Context { os: "macos", ..ctx });
    // Not a running bundle (the test binary): handed over, whatever `open` then says.
    assert!(matches!(r, Ok(Installation::Handed { why: Why::NotPackaged, .. }) | Err(InstallError::Io(_))));
    assert!(started.borrow().is_empty());
    std::fs::remove_dir_all(&dir).unwrap();
}

mod names;

#[cfg(target_os = "macos")]
mod mac;
#[cfg(target_os = "macos")]
mod matrix;
