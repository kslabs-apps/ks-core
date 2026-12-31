//! End-to-end test of `ks-file-index` public API inside `~/aiDevTest/ksfi-test`.

use std::fs;
use std::path::PathBuf;
use std::time::Duration;

use ks_file_index::{FileIndex, Filter, Kind, ListState, Pace, display_name, kind_of};

#[test]
fn end_to_end_scan_search_persist_and_release() {
    let home = std::env::var("HOME").unwrap();
    let base = PathBuf::from(home).join(format!("aiDevTest/ksfi-test-{}", std::process::id()));
    let data = base.join("data");
    let tree = base.join("tree");
    let _ = fs::remove_dir_all(&base);
    fs::create_dir_all(tree.join("Wedding")).unwrap();
    fs::create_dir_all(tree.join("Docs")).unwrap();
    fs::write(tree.join("Wedding/part 1.mp4"), vec![0u8; 4096]).unwrap();
    fs::write(tree.join("Wedding/album.zip"), vec![1u8; 2048]).unwrap();
    fs::write(tree.join("Docs/café.pdf"), vec![2u8; 1024]).unwrap();
    fs::write(tree.join("Docs/app.apk"), vec![3u8; 512]).unwrap();
    #[cfg(unix)]
    let _ = std::os::unix::fs::symlink(tree.join("Docs"), tree.join("docs_link"));

    // 1. Open, add_root, scan, wait
    let idx = FileIndex::open(&data).unwrap();
    let drive = idx.add_root(&tree).unwrap();
    let handle = idx.scan(drive, Pace::Fast).unwrap();
    let prog = handle.wait().unwrap();
    assert!(prog.finished);
    assert!(prog.files >= 4);

    // 2. Folder size & children (symlink counted as 0-byte link, NOT followed/doubled!)
    let root_id = idx.folder(&tree).unwrap();
    let size = idx.folder_size(root_id).unwrap();
    assert_eq!(size.bytes, 4096 + 2048 + 1024 + 512);
    #[cfg(unix)]
    assert_eq!(size.files, 5); // 4 real files + 1 unfollowed symlink entry
    #[cfg(not(unix))]
    assert_eq!(size.files, 4);

    let listing = idx.children(root_id).unwrap();
    assert!(listing.read);
    #[cfg(unix)]
    assert!(listing.entries.iter().any(|e| e.name == "docs_link" && e.attributes.is_link()));

    // 3. Search: multi-word, wildcard, Unicode folding, kind filter
    let searcher = idx.searcher();
    let res = searcher.search("wedding mp4", &Filter::default(), 50).unwrap();
    assert_eq!(res.total, 1);
    assert_eq!(res.hits[0].name, "part 1.mp4");

    let res_cafe = searcher.search("cafe", &Filter::default(), 50).unwrap();
    assert_eq!(res_cafe.total, 1);

    let f_apk = Filter { kind: Some(Kind::Apks), ..Filter::default() };
    let res_apk = searcher.search("", &f_apk, 50).unwrap();
    assert_eq!(res_apk.total, 1);

    // 4. Bidi display & kind_of
    assert_eq!(display_name("pic\u{202E}gpj.exe".as_ref()), "pic[U+202E]gpj.exe");
    assert_eq!(kind_of("pic\u{202E}gpj.exe".as_ref()), None);

    // 5. Release & resume drive
    idx.release_drive(drive).unwrap();
    idx.resume_drive(drive).unwrap();

    // 6. Save & close, then reopen and verify instant persistence
    let rev = idx.changes(0).revision;
    assert!(rev > 0);
    let _ = idx.wait_changes(rev, Duration::from_millis(5));
    idx.close().unwrap();

    let idx2 = FileIndex::open(&data).unwrap();
    let drives = idx2.drives();
    let dinfo = drives.iter().find(|d| d.id == drive).unwrap();
    #[cfg(unix)]
    assert_eq!(dinfo.files, 5);
    #[cfg(not(unix))]
    assert_eq!(dinfo.files, 4);
    assert_eq!(dinfo.list, ListState::NeedsCompare);
    let res2 = idx2.searcher().search("*.apk", &Filter::default(), 50).unwrap();
    assert_eq!(res2.total, 1);

    // 7. Forget drive removes list from memory and disk
    idx2.forget_drive(drive).unwrap();
    let drives_after = idx2.drives();
    let dinfo_after = drives_after.iter().find(|d| d.id == drive).unwrap();
    assert_eq!(dinfo_after.list, ListState::NotIndexed);
    idx2.close().unwrap();

    let _ = fs::remove_dir_all(&base);
}

#[cfg(any(target_os = "macos", windows))]
#[test]
fn real_disk_watch_notices_new_renamed_and_deleted_files() {
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    let home = std::env::var("HOME")
        .or_else(|_| std::env::var("USERPROFILE"))
        .unwrap();
    let base = PathBuf::from(home).join(format!("aiDevTest/ksfi-watch-{}", std::process::id()));
    let _ = fs::remove_dir_all(&base);
    let _cleanup = Cleanup(base.clone());
    let data = base.join("data");
    let tree = base.join("tree");
    fs::create_dir_all(tree.join("sub")).unwrap();
    fs::write(tree.join("seed.txt"), b"seed").unwrap();

    let idx = FileIndex::open(&data).unwrap();
    let drive = idx.add_root(&tree).unwrap();
    idx.scan(drive, Pace::Fast).unwrap().wait().unwrap();
    let searcher = idx.searcher();

    let wait_until = |pred: &dyn Fn() -> bool, what: &str| {
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut rev = idx.changes(0).revision;
        while std::time::Instant::now() < deadline {
            if pred() {
                return;
            }
            let ch = idx.wait_changes(rev, Duration::from_millis(200));
            rev = ch.revision;
        }
        assert!(pred(), "timed out waiting for {what}");
    };

    // 1. New file created on real disk (inside a subdirectory)
    let created = tree.join("sub/fresh_watch_item.txt");
    fs::write(&created, b"hello watch").unwrap();
    wait_until(
        &|| searcher.search("fresh_watch_item", &Filter::default(), 10).unwrap().total == 1,
        "new file",
    );

    // 2. Rename file on real disk (old name disappears, new name appears)
    let renamed = tree.join("sub/renamed_watch_item.txt");
    fs::rename(&created, &renamed).unwrap();
    wait_until(
        &|| {
            searcher.search("fresh_watch_item", &Filter::default(), 10).unwrap().total == 0
                && searcher.search("renamed_watch_item", &Filter::default(), 10).unwrap().total == 1
        },
        "renamed file",
    );

    // 3. Delete file on real disk
    fs::remove_file(&renamed).unwrap();
    wait_until(
        &|| searcher.search("renamed_watch_item", &Filter::default(), 10).unwrap().total == 0,
        "deleted file",
    );

    // 4. New nested folder + file inside it created together
    fs::create_dir_all(tree.join("nested/deep")).unwrap();
    fs::write(tree.join("nested/deep/buried_watch_file.md"), b"nested").unwrap();
    wait_until(
        &|| searcher.search("buried_watch_file", &Filter::default(), 10).unwrap().total == 1,
        "new nested folder and file",
    );

    // 5. Release drive stops watching cleanly (new file is NOT picked up while released)
    idx.release_drive(drive).unwrap();
    let released_file = tree.join("while_released.txt");
    fs::write(&released_file, b"ignored").unwrap();
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(searcher.search("while_released", &Filter::default(), 10).unwrap().total, 0);

    idx.close().unwrap();
}
