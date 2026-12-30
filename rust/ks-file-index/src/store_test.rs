use super::*;

fn batch(items: &[(&[u8], u64, u32, u32, u16)]) -> Batch {
    let mut b = Batch::default();
    for &(name, size, modified, created, flags) in items {
        let start = b.names.len();
        b.names.extend_from_slice(name);
        b.push(start, size, modified, created, flags);
    }
    b
}

#[test]
fn apply_updates_sums_and_matches_recount() {
    let mut store = Store::default();
    let root = store.add_root(b"C:\\");
    let mut subs = Vec::new();

    let b1 = batch(&[
        (b"Docs", 0, 10, 10, DIR),
        (b"photo.jpg", 500, 11, 10, 0),
        (b"big.iso", 5_000_000_000, 12, 10, 0),
        (b"link", 123, 13, 10, DIR | LINK),
        (b"cloud_dir", 0, 14, 10, DIR | CLOUD),
    ]);
    assert_eq!(store.apply(root, &b1, 1, &mut subs), Some(true));
    // Only non-link, non-cloud directories are returned as sub-folders to scan.
    assert_eq!(subs.len(), 1);
    assert!(subs[0].new);
    let docs = subs[0].slot;

    let (sums, ok) = store.recount(root);
    assert!(ok);
    assert_eq!(sums.files, 2);
    assert_eq!(sums.folders, 3); // Docs, link, cloud_dir
    assert_eq!(sums.bytes, 5_000_000_500);

    // Populate Docs.
    subs.clear();
    let b_docs = batch(&[
        (b"report.pdf", 1_000, 20, 20, 0),
        (b"\xe0\xa4\xb6\xe0\xa4\xbe\xe0\xa4\xa6\xe0\xa5\x80.mp4", 2_000, 21, 20, 0),
    ]);
    assert_eq!(store.apply(docs, &b_docs, 1, &mut subs), Some(true));
    assert!(subs.is_empty());

    let (sums, ok) = store.recount(root);
    assert!(ok);
    assert_eq!(sums.files, 4);
    assert_eq!(sums.bytes, 5_000_003_500);

    // Older ticket is ignored.
    assert_eq!(store.apply(docs, &batch(&[]), 0, &mut subs), None);
    assert_eq!(store.recount(root), (sums, true));

    // Re-applying identical contents reports unchanged.
    assert_eq!(store.apply(docs, &b_docs, 2, &mut subs), Some(false));

    // Shrink big.iso below 4 GiB, remove photo.jpg, add notes.txt.
    subs.clear();
    let b2 = batch(&[
        (b"Docs", 0, 10, 10, DIR),
        (b"big.iso", 100, 15, 10, 0),
        (b"notes.txt", 42, 16, 16, 0),
        (b"link", 123, 13, 10, DIR | LINK),
        (b"cloud_dir", 0, 14, 10, DIR | CLOUD),
    ]);
    assert_eq!(store.apply(root, &b2, 2, &mut subs), Some(true));
    let (sums, ok) = store.recount(root);
    assert!(ok);
    assert_eq!(sums.files, 4);
    assert_eq!(sums.bytes, 3_142);

    // Delete Docs recursively and confirm sums & recount match.
    let b3 = batch(&[(b"notes.txt", 42, 16, 16, 0)]);
    assert_eq!(store.apply(root, &b3, 3, &mut subs), Some(true));
    assert!(!store.alive(docs, subs.first().map_or(1, |s| s.stamp)));
    let (sums, ok) = store.recount(root);
    assert!(ok);
    assert_eq!(sums.files, 1);
    assert_eq!(sums.folders, 0);
    assert_eq!(sums.bytes, 42);
}

#[test]
fn move_dir_and_follow_moves_preserve_sums() {
    let mut store = Store::default();
    let root = store.add_root(b"/Users/test");
    let mut subs = Vec::new();

    let b_root = batch(&[(b"A", 0, 100, 90, DIR), (b"B", 0, 100, 90, DIR)]);
    store.apply(root, &b_root, 1, &mut subs);
    let slot_a = subs[0].slot;
    let slot_b = subs[1].slot;

    subs.clear();
    let b_a = batch(&[(b"Album", 0, 500, 400, DIR)]);
    store.apply(slot_a, &b_a, 1, &mut subs);
    let album = subs[0].slot;

    subs.clear();
    let b_album = batch(&[(b"img1.jpg", 700, 501, 401, 0), (b"img2.jpg", 300, 502, 402, 0)]);
    store.apply(album, &b_album, 1, &mut subs);

    assert_eq!(store.recount(root).0.bytes, 1_000);
    assert!(store.recount(root).1);

    // Simulate Album moved from A to B with same name & timestamps.
    let b_a_after = batch(&[]);
    let b_b_after = batch(&[(b"Album", 0, 500, 400, DIR)]);
    let moved = store.follow_moves(&[(slot_a, &b_a_after), (slot_b, &b_b_after)]);
    assert_eq!(moved, vec![album]);
    assert!(store.recount(root).1);
    assert_eq!(store.dirs[slot_a as usize].sums.bytes, 0);
    assert_eq!(store.dirs[slot_b as usize].sums.bytes, 1_000);
    assert_eq!(store.dirs[slot_b as usize].sums.files, 2);

    // Applying after follow_moves keeps Album's slot alive.
    subs.clear();
    store.apply(slot_a, &b_a_after, 2, &mut subs);
    store.apply(slot_b, &b_b_after, 2, &mut subs);
    assert_eq!(subs.len(), 1);
    assert_eq!(subs[0].slot, album);
    assert!(!subs[0].new);
    assert!(store.recount(root).1);
}

#[test]
fn area_flags_for_windows_and_mac() {
    let mut win = Store::default();
    let c = win.add_root(b"C:\\");
    let mut subs = Vec::new();
    win.apply(
        c,
        &batch(&[
            (b"Windows", 0, 1, 1, DIR),
            (b"Program Files", 0, 1, 1, DIR),
            (b"Projects", 0, 1, 1, DIR),
            (b"Secret", 0, 1, 1, DIR | HIDDEN | SYSTEM),
        ]),
        1,
        &mut subs,
    );
    let flag = |store: &Store, slot: u32, name: &[u8]| {
        let e = store.children(slot).find(|&e| store.raw_name(e) == name).unwrap();
        store.flags[e as usize]
    };
    assert_ne!(flag(&win, c, b"Windows") & SYSTEM_AREA, 0);
    assert_ne!(flag(&win, c, b"Program Files") & LOW_AREA, 0);
    assert_eq!(flag(&win, c, b"Projects") & (SYSTEM_AREA | LOW_AREA), 0);
    assert_ne!(flag(&win, c, b"Secret") & SYSTEM_AREA, 0);

    let mut mac = Store::default();
    let home = mac.add_root(b"/Users/dev");
    subs.clear();
    mac.apply(home, &batch(&[(b"Library", 0, 1, 1, DIR), (b"Work", 0, 1, 1, DIR)]), 1, &mut subs);
    assert_ne!(flag(&mac, home, b"Library") & SYSTEM_AREA, 0);
    assert_eq!(flag(&mac, home, b"Work") & (SYSTEM_AREA | LOW_AREA), 0);
}

#[test]
fn remove_root_and_denied_and_subfolder_lookup() {
    let mut store = Store::default();
    let r1 = store.add_root(b"D:\\");
    let r2 = store.add_root(b"D:\\Extra");
    let mut subs = Vec::new();
    store.apply(r1, &batch(&[(b"Caf\xc3\xa9", 0, 1, 1, DIR)]), 1, &mut subs);
    store.apply(r2, &batch(&[(b"a.txt", 10, 1, 1, 0)]), 1, &mut subs);

    assert!(store.sub_folder(r1, b"CAFE\xcc\x81", true).is_some());
    assert!(store.sub_folder(r1, b"CAFE\xcc\x81", false).is_none());

    assert!(store.set_denied(r2));
    assert!(!store.set_denied(r2));

    let r1_sums = store.sums();
    assert_eq!(r1_sums.bytes, 10);
    store.remove_dir(r2);
    assert_eq!(store.sums().bytes, 0);
    assert!(store.recount(r1).1);
}
