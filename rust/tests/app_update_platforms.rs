//! The app update code every platform builds, called from outside the crate. `v0.31.0` did not compile on
//! Windows; CI's Windows job builds and runs this.

use ks_utility::app_update::confirm::{on_start_for, staged_path};
use std::fs;
use std::time::{Duration, SystemTime};

// issue: KU-076
#[test]
fn the_start_clean_up_builds_and_runs_on_every_platform() {
    let dir = std::env::temp_dir().join(format!("ks-platforms-{}", std::process::id()));
    let app = dir.join("Player.app");
    let staged = staged_path(&app);
    fs::create_dir_all(&app).unwrap();
    fs::create_dir_all(&staged).unwrap();
    let now = SystemTime::now();
    assert!(!on_start_for(Some(&app), now).staging && staged.exists(), "a fresh copy stays");
    assert!(on_start_for(Some(&app), now + Duration::from_secs(30 * 24 * 3600)).staging, "an old one goes");
    assert!(!staged.exists() && app.exists());
    fs::remove_dir_all(&dir).unwrap();
}
