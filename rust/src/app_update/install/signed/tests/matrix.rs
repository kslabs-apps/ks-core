//! The update swap on a Mac, case by case (KU-067; `shared/app-update/test/cases.tsv`, the same
//! table the Kotlin `SwapMatrixTest` reads): the previous app is kept until the new one has shown
//! that it started and comes back, with a failed-update.json, when it did not; a failed or
//! interrupted swap (SIGKILL and SIGTERM at nine steps) never loses the old app or the person's
//! data. Each case runs in its own temporary folder with its own HOME and Applications folder,
//! never the real ones (every path is checked, and the `mv` and `rm` stand-ins refuse any path
//! outside the case folder). The `full` cases go through `install_with_options`; the script is the
//! shared one. `a3` and `c3` use the real `/usr/bin/open` and only run with KS_TEST_REAL_OPEN=1.

use super::mac::{Folder, sign};
use super::*;
use std::collections::HashMap;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::sync::Mutex;

type Case = HashMap<String, String>;

fn shared() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../shared/app-update").canonicalize().unwrap()
}

fn cases(shared: &Path) -> Vec<Case> {
    let text = fs::read_to_string(shared.join("test/cases.tsv")).unwrap();
    let mut lines = text.lines().filter(|l| !l.trim().is_empty() && !l.starts_with('#'));
    let head: Vec<&str> = lines.next().unwrap().split('\t').collect();
    lines
        .map(|l| {
            head.iter()
                .zip(l.split('\t'))
                .map(|(k, v)| ((*k).to_owned(), if v == "-" { String::new() } else { v.to_owned() }))
                .collect()
        })
        .collect()
}

fn write(path: &Path, text: &str, executable: bool) {
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(path, text).unwrap();
    fs::set_permissions(path, fs::Permissions::from_mode(if executable { 0o755 } else { 0o644 })).unwrap();
}

/// A fake program: it logs, and as the mode says exits, keeps running, or writes its signs to the
/// state file like the helper does.
fn exe(version: &str, mode: &str, marker: &Path, state: &Path) -> String {
    let head = format!(
        "#!/bin/sh\nM=\"{}\"; S=\"{}\"\nN=$(sed -n 's/^nonce //p' \"$S\" 2>/dev/null)\necho \"started {version} ({mode})\" >> \"$M\"\n",
        marker.display(),
        state.display()
    );
    let started = "[ ! -f \"$S\" ] || echo \"started $N\" >> \"$S\"\n";
    let confirmed = "[ ! -f \"$S\" ] || echo \"confirmed $N\" >> \"$S\"\n";
    let stay = "/bin/sleep 30\n";
    head + &match mode {
        "exit0" => "exit 0\n".to_owned(),
        "crash" => "exit 3\n".to_owned(),
        "exit1s" => "/bin/sleep 1\nexit 0\n".to_owned(),
        "adopt" => format!("{started}/bin/sleep 1\n{confirmed}{stay}"),
        "late" => format!("{started}/bin/sleep 3\n{confirmed}{stay}"),
        "hang" => format!("{started}{stay}"),
        "dropold" => format!(
            "{started}O=\"{}\"\ncase \"$O\" in */ks-swap-matrix*/Applications/.Player.app.previous) /bin/rm -rf \"$O\" ;; esac\n{stay}",
            confirm::previous_path(&state.with_file_name("Player.app")).display()
        ),
        "diestarted" => format!("{started}/bin/sleep 1\nexit 0\n"),
        _ => stay.to_owned(),
    }
}

fn fake_app(dir: &Path, version: &str, mode: &str, marker: &Path, state: &Path) -> PathBuf {
    let app = dir.join("Player.app");
    write(
        &app.join("Contents/Info.plist"),
        &format!(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>\
             <key>CFBundleIdentifier</key><string>com.example.player</string><key>CFBundleExecutable</key><string>Player</string>\
             <key>LSBackgroundOnly</key><true/><key>CFBundleName</key><string>Player</string><key>CFBundlePackageType</key><string>APPL</string>\
             <key>CFBundleShortVersionString</key><string>{version}</string></dict></plist>"
        ),
        false,
    );
    write(&app.join("Contents/MacOS/Player"), &exe(version, mode, marker, state), true);
    write(&app.join("Contents/Resources/payload.txt"), &format!("resources of {version}\n{}", "x".repeat(2048)), false);
    app
}

fn run_case(root: &Path, shared: &Path, c: &Case) -> Vec<String> {
    let name = &c["name"];
    let casedir = root.join(name);
    assert!(casedir.starts_with(root), "GUARD: {} is outside {}", casedir.display(), root.display());
    let apps = casedir.join("Applications");
    let home = casedir.join("home");
    let marker = home.join("launch.log");
    for d in [&apps, &home, &casedir.join("tmp"), &casedir.join("content"), &casedir.join("dmg")] {
        assert!(d.starts_with(&casedir));
        fs::create_dir_all(d).unwrap();
    }
    // The person's data, outside the bundle: hashed by the driver before and after.
    let data = home.join("Library/Application Support/Player");
    write(&data.join("library.db"), &(0..4096u32).map(|i| char::from(b'a' + (i % 26) as u8)).collect::<String>(), false);
    write(&data.join("settings.json"), "{\"theme\":\"dark\",\"language\":\"hi\"}\n", false);
    write(&home.join(".config/player/token.txt"), "TEST-TOKEN-NOT-REAL\n", false);
    let state = apps.join(".Player.app.update-state");
    let installed = fake_app(&apps, "1.0.0", "stay", &marker, &state);
    let (new, old) = staging_paths(&installed);
    if c["stale"] == "yes" {
        fs::rename(fake_app(&casedir.join("stale-src"), "0.9.0", "stay", &marker, &state), &old).unwrap();
    }
    let blocked = c["blocked"] == "yes";
    if blocked {
        write(&new.join("keep.txt"), "blocked", false);
        assert!(Command::new("/usr/bin/chflags").args(["-R", "uchg"]).arg(&new).status().unwrap().success());
    }
    let failed_file = confirm::failed_path("com.example.player", &home);
    let opener = if c["opener"] == "real" { "/usr/bin/open".to_owned() } else { "open".to_owned() };
    let grace: u32 = c["grace"].parse().unwrap();
    let ceiling: u32 = c["ceiling"].parse().unwrap();
    let mut pidmode = c["pid"].clone();
    let sha: String;
    let argv: Vec<String>;
    if c["path"] == "full" {
        let content = casedir.join("content");
        fake_app(&content, "1.1.0", &c["exe"], &marker, &state);
        let dmg = casedir.join("dmg/player-v1.1.0-macos-arm64.dmg");
        output(&strings(&["/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", &content.to_string_lossy(), "-volname", "Player", "-ov", &dmg.to_string_lossy()])).unwrap();
        sha = sha256_file(&dmg).unwrap();
        let sums = format!("{sha}  {}\n", dmg.file_name().unwrap().to_string_lossy()).into_bytes();
        // The key lives in a folder of its own, removed when it is dropped.
        let keys = Folder(casedir.join("keys"));
        fs::create_dir_all(&keys.0).unwrap();
        let Some((public, signature)) = sign(&keys, &sums) else { return vec![format!("{name}: no node to sign with")] };
        let trust = Trust { public_keys: vec![public], bundle_id: "com.example.player".into(), current_version: "1.0.0".into() };
        let started = std::cell::RefCell::new(Vec::<Vec<String>>::new());
        let start = |cmd: &[String]| -> io::Result<()> {
            started.borrow_mut().push(cmd.to_vec());
            Ok(())
        };
        let ctx = Context { os: "macos", exe: Some(installed.join("Contents/MacOS/Player")), pid: 0, start: &start };
        let options = Options { home: home.clone(), retry_failed: false, grace_seconds: grace, ceiling_seconds: ceiling };
        let result = install_with_options(&dmg, "Player", &sums, Some(&signature), &trust, &ctx, &options);
        fs::write(casedir.join("staging.txt"), format!("install returned: {result:?}\n")).unwrap();
        if matches!(result, Ok(Installation::Installing)) {
            let mut cmd = started.borrow().last().unwrap().clone();
            let original = PathBuf::from(&cmd[1]);
            assert!(original.file_name().unwrap().to_string_lossy().starts_with("ks-update-"));
            assert_eq!(fs::read_to_string(&original).unwrap(), SWAP_SCRIPT);
            let mine = casedir.join("tmp").join(original.file_name().unwrap());
            fs::copy(&original, &mine).unwrap();
            fs::remove_file(&original).unwrap();
            cmd[1] = mine.to_string_lossy().into_owned();
            cmd[6] = opener;
            argv = cmd;
        } else {
            pidmode = "none".into();
            argv = strings(&["/usr/bin/true", "none", "0", &installed.to_string_lossy(), &new.to_string_lossy(), &old.to_string_lossy()]);
        }
    } else {
        // The same staging in a faster way: the new app is put beside the old one, then the installer's own command is built.
        let staged = fake_app(&casedir.join("content"), "1.1.0", &c["exe"], &marker, &state);
        fs::rename(&staged, &new).unwrap();
        sha = "5".repeat(64);
        let nonce = confirm::new_nonce();
        confirm::write_state(&installed, &nonce, "1.1.0").unwrap();
        let script = casedir.join("tmp/ks-update-fast.sh");
        write(&script, SWAP_SCRIPT, false);
        let mut cmd = swap_command(&script, 0, &installed, &new, &old, &state, &nonce, "1.1.0", &sha, &failed_file, grace, ceiling);
        cmd[6] = opener;
        argv = cmd;
    }
    let mut driver = Command::new("bash");
    driver.arg(shared.join("test/swapcase.sh")).arg(&casedir).arg(if c["fault"].is_empty() { "" } else { &c["fault"] }).arg(&pidmode).arg("--").args(&argv);
    driver.env("AST_GUARD", root).stdout(Stdio::null()).stderr(Stdio::null());
    if !c["openFails"].is_empty() {
        driver.env("AST_OPEN_FAILS_FOR", &c["openFails"]);
    }
    driver.status().unwrap();
    let _ = Command::new("/usr/bin/chflags").args(["-R", "nouchg"]).arg(&casedir).status();
    let verdict: HashMap<String, String> = fs::read_to_string(casedir.join("verdict.txt"))
        .unwrap()
        .lines()
        .filter_map(|l| l.split_once('=').map(|(k, v)| (k.to_owned(), v.to_owned())))
        .collect();
    let mut problems = Vec::new();
    let mut expect = |what: &str, expected: &str, actual: &str| {
        if expected != actual {
            problems.push(format!("{name}: {what} is '{actual}', expected '{expected}'"));
        }
    };
    let app_text = &verdict["app_at_original_path"];
    expect("app at its path", &c["expApp"], &if app_text == "ABSENT" { "ABSENT".to_owned() } else { app_text.split("version=").nth(1).unwrap_or("").split(' ').next().unwrap_or("").to_owned() });
    expect("old app restorable", &c["expOld"], if verdict["old_recoverable"].starts_with("YES") { "yes" } else { "no" });
    expect("failed-update.json", &c["expFailed"], if verdict["failed_update"].contains(&sha) { "yes" } else { "no" });
    expect("state file left", &c["expState"], &verdict["state_file_left"]);
    expect("script left", &c["expScript"], &verdict["script_file_left"]);
    expect("entries in Applications", &c["expEntries"], verdict["applications_entries"].trim());
    expect("refused paths", "0", &verdict["guard_refusals"]);
    if let Some((min, max)) = c["expPolls"].split_once('-') {
        let polls: u32 = verdict["polls"].parse().unwrap();
        if polls < min.parse().unwrap() || polls > max.parse().unwrap() {
            problems.push(format!("{name}: looked {polls} times for the program, expected {min}-{max}"));
        }
    }
    if !verdict["test_data"].starts_with("UNCHANGED") {
        problems.push(format!("{name}: the person's data changed"));
    }
    if problems.is_empty() {
        let _ = Command::new("/bin/rm").arg("-rf").arg(&casedir).status();
    }
    problems
}

// issue: KU-067
// issue: KU-074
// issue: KU-075
#[test]
fn swap_matrix_keeps_the_old_app_until_the_new_one_has_started_and_never_loses_data() {
    let shared = shared();
    assert_eq!(fs::read_to_string(shared.join("mac-swap.sh")).unwrap(), SWAP_SCRIPT, "the crate carries the shared script");
    let root = temp_dir("ks-swap-matrix-").unwrap().canonicalize().unwrap();
    let real_open = std::env::var("KS_TEST_REAL_OPEN").is_ok_and(|v| v == "1");
    let all: Vec<Case> = cases(&shared);
    assert!(all.len() >= 30, "the table is read");
    let todo: Mutex<Vec<Case>> = Mutex::new(all.into_iter().filter(|c| real_open || c["opener"] != "real").collect());
    let problems: Mutex<Vec<String>> = Mutex::new(Vec::new());
    std::thread::scope(|s| {
        for _ in 0..6 {
            s.spawn(|| {
                loop {
                    let Some(c) = todo.lock().unwrap().pop() else { break };
                    let found = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| run_case(&root, &shared, &c))).unwrap_or_else(|_| vec![format!("{}: the case panicked", c["name"])]);
                    problems.lock().unwrap().extend(found);
                }
            });
        }
    });
    let problems = problems.into_inner().unwrap();
    assert!(problems.is_empty(), "{} differences (case folders kept in {}):\n{}", problems.len(), root.display(), problems.join("\n"));
    let mounts = output(&strings(&["/sbin/mount"])).unwrap();
    assert!(!mounts.contains(root.to_string_lossy().as_ref()), "a volume of this test is still mounted");
    let _ = Command::new("/bin/rm").arg("-rf").arg(&root).status();
}
