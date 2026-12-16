use ks_utility::app_update;

// issue: KU-037
#[test]
fn a_downloaded_update_is_deleted_once_that_version_runs() {
    let dir = std::env::temp_dir().join(format!("ku037-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let fill = || {
        std::fs::create_dir_all(&dir).unwrap();
        for n in ["ks-app-v1.15.0-macos-arm64.dmg", "ks-app-v1.14.2-macos-arm64.dmg", "ks-app-v1.16.0-macos-arm64.dmg", "notes.txt"] {
            std::fs::write(dir.join(n), b"x").unwrap();
        }
    };
    let names = || {
        let mut v: Vec<String> = std::fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
        v.sort();
        v
    };
    fill();
    assert_eq!(app_update::remove_installed_downloads(&dir, "1.15.0"), 2);
    assert_eq!(names(), ["ks-app-v1.16.0-macos-arm64.dmg", "notes.txt"], "a newer file and an unversioned one stay");
    fill();
    for current in [app_update::DEV_VERSION, "1.15.0-dev+abc1234", "garbage"] {
        assert_eq!(app_update::remove_installed_downloads(&dir, current), 0, "{current}");
    }
    assert_eq!(app_update::remove_installed_downloads(&dir.join("missing"), "1.15.0"), 0);
    assert_eq!(names().len(), 4, "an untagged build deletes nothing");
    std::fs::remove_dir_all(&dir).unwrap();
}
