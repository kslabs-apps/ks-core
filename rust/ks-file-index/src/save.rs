//! Atomic, checksummed persistence of one drive's [`Store`] in the app's data folder.
//!
//! Format: `KSFI0001` magic + metadata + store columns + trailing SHA-256 digest.
//! Damaged, truncated, or outdated files return `None` without erroring so the caller simply rescans.

use std::collections::HashMap;
use std::fs::{self, OpenOptions};
use std::io::{self, BufWriter, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::name;
use crate::store::{Dir, NONE, Store, Sums};
use crate::types::{DriveId, Medium};

const MAGIC: &[u8; 8] = b"KSFI0001";
const FLAG_REMOVABLE: u8 = 1 << 0;
const FLAG_NETWORK: u8 = 1 << 1;

pub(crate) struct SavedDrive {
    pub id: DriveId,
    pub label: String,
    pub last_mount: PathBuf,
    pub file_system: String,
    pub total_bytes: u64,
    pub medium: Medium,
    pub removable: bool,
    pub network: bool,
    pub scanned: i64,
    pub roots: Vec<PathBuf>,
    pub store: Store,
}

fn drive_file(data_dir: &Path, id: DriveId) -> PathBuf {
    data_dir.join(format!("{:016x}.ksfi", id.0))
}

/// Saves one drive atomically (`.ksfi-tmp-<hex>`, `sync_all`, mode `0600` on Unix, rename).
pub(crate) fn save_drive(data_dir: &Path, d: &SavedDrive) -> io::Result<()> {
    fs::create_dir_all(data_dir)?;
    let mut buf = Vec::with_capacity(d.store.memory().min(64 * 1024 * 1024) + 1024);
    encode_drive(&mut buf, d);
    let digest = sha256(&buf);
    buf.extend_from_slice(&digest);

    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |t| t.as_nanos())
        ^ u128::from(std::process::id()).wrapping_shl(64)
        ^ u128::from(d.id.0);
    let tmp_name = format!(".ksfi-tmp-{:016x}", nonce as u64);
    let tmp_path = data_dir.join(tmp_name);
    let final_path = drive_file(data_dir, d.id);

    let write_res = (|| -> io::Result<()> {
        let file = OpenOptions::new().write(true).create_new(true).open(&tmp_path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = file.set_permissions(fs::Permissions::from_mode(0o600));
        }
        {
            let mut w = BufWriter::with_capacity(256 * 1024, &file);
            w.write_all(&buf)?;
            w.flush()?;
        }
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp_path, &final_path)?;
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res
}

pub(crate) fn remove_drive(data_dir: &Path, id: DriveId) -> io::Result<()> {
    match fs::remove_file(drive_file(data_dir, id)) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

/// Loads all valid `.ksfi` files from `data_dir`. Any damaged or old file is ignored.
pub(crate) fn load_all(data_dir: &Path) -> Vec<SavedDrive> {
    let Ok(rd) = fs::read_dir(data_dir) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in rd.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("ksfi") {
            continue;
        }
        if let Ok(bytes) = fs::read(&path)
            && let Some(saved) = decode_drive(&bytes)
        {
            out.push(saved);
        }
    }
    out
}

fn put_u16(out: &mut Vec<u8>, v: u16) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_u64(out: &mut Vec<u8>, v: u64) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_i64(out: &mut Vec<u8>, v: i64) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_bytes(out: &mut Vec<u8>, b: &[u8]) {
    put_u32(out, b.len() as u32);
    out.extend_from_slice(b);
}
fn put_u32s(out: &mut Vec<u8>, slice: &[u32]) {
    for &v in slice {
        put_u32(out, v);
    }
}

fn encode_drive(out: &mut Vec<u8>, d: &SavedDrive) {
    out.extend_from_slice(MAGIC);
    put_u64(out, d.id.0);
    put_u64(out, d.total_bytes);
    put_i64(out, d.scanned);
    out.push(match d.medium {
        Medium::Unknown => 0,
        Medium::HardDisk => 1,
        Medium::Ssd => 2,
    });
    let mut flags = 0u8;
    if d.removable {
        flags |= FLAG_REMOVABLE;
    }
    if d.network {
        flags |= FLAG_NETWORK;
    }
    out.push(flags);
    put_bytes(out, d.label.as_bytes());
    put_bytes(out, d.file_system.as_bytes());
    put_bytes(out, &name::to_bytes(d.last_mount.as_os_str()));
    put_u32(out, d.roots.len() as u32);
    for r in &d.roots {
        put_bytes(out, &name::to_bytes(r.as_os_str()));
    }

    let s = &d.store;
    let n = s.flags.len();
    put_u32(out, n as u32);
    put_u32s(out, &s.name[..n]);
    put_u32s(out, &s.parent[..n]);
    put_u32s(out, &s.next[..n]);
    put_u32s(out, &s.size[..n]);
    put_u32s(out, &s.modified[..n]);
    put_u32s(out, &s.created[..n]);
    for &f in &s.flags[..n] {
        put_u16(out, f);
    }
    put_bytes(out, &s.block);
    put_u32(out, s.dirs.len() as u32);
    for dir in &s.dirs {
        put_u32(out, dir.entry);
        put_u32(out, dir.first);
        put_u64(out, dir.sums.bytes);
        put_u32(out, dir.sums.files);
        put_u32(out, dir.sums.folders);
        put_u32(out, dir.stamp);
        put_u32(out, dir.ticket);
    }
    put_u32(out, s.roots.len() as u32);
    put_u32s(out, &s.roots);
    put_u32(out, s.big.len() as u32);
    for (&k, &v) in &s.big {
        put_u32(out, k);
        put_u64(out, v);
    }
    put_u32(out, s.free_entry.unwrap_or(NONE));
    put_u32(out, s.free_dir.unwrap_or(NONE));
    put_u64(out, s.dead as u64);
    put_u32(out, s.stamp);
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?;
        let slice = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }
    fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    #[allow(dead_code)]
    fn u16(&mut self) -> Option<u16> {
        Some(u16::from_le_bytes(self.take(2)?.try_into().ok()?))
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn u64(&mut self) -> Option<u64> {
        Some(u64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    fn bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.u32()? as usize;
        self.take(len)
    }
    fn u32s(&mut self, count: usize) -> Option<Vec<u32>> {
        let raw = self.take(count.checked_mul(4)?)?;
        let mut out = Vec::with_capacity(count);
        for &chunk in raw.as_chunks::<4>().0 {
            out.push(u32::from_le_bytes(chunk));
        }
        Some(out)
    }
}

pub(crate) fn decode_drive(raw: &[u8]) -> Option<SavedDrive> {
    if raw.len() < MAGIC.len() + 32 {
        return None;
    }
    let (body, want_digest) = raw.split_at(raw.len() - 32);
    if sha256(body) != want_digest {
        return None;
    }
    let mut r = Reader { data: body, pos: 0 };
    if r.take(8)? != MAGIC {
        return None;
    }
    let id = DriveId(r.u64()?);
    let total_bytes = r.u64()?;
    let scanned = r.i64()?;
    let medium = match r.u8()? {
        0 => Medium::Unknown,
        1 => Medium::HardDisk,
        2 => Medium::Ssd,
        _ => return None,
    };
    let dflags = r.u8()?;
    let removable = dflags & FLAG_REMOVABLE != 0;
    let network = dflags & FLAG_NETWORK != 0;
    let label = std::str::from_utf8(r.bytes()?).ok()?.to_owned();
    let file_system = std::str::from_utf8(r.bytes()?).ok()?.to_owned();
    let last_mount = PathBuf::from(name::from_bytes(r.bytes()?));
    let root_path_count = r.u32()? as usize;
    let mut roots_paths = Vec::with_capacity(root_path_count);
    for _ in 0..root_path_count {
        roots_paths.push(PathBuf::from(name::from_bytes(r.bytes()?)));
    }

    let n = r.u32()? as usize;
    let names = r.u32s(n)?;
    let parent = r.u32s(n)?;
    let next = r.u32s(n)?;
    let size = r.u32s(n)?;
    let modified = r.u32s(n)?;
    let created = r.u32s(n)?;
    let flags_raw = r.take(n.checked_mul(2)?)?;
    let mut flags = Vec::with_capacity(n);
    for &chunk in flags_raw.as_chunks::<2>().0 {
        flags.push(u16::from_le_bytes(chunk));
    }
    let block = r.bytes()?.to_vec();
    let dirs_len = r.u32()? as usize;
    let mut dirs = Vec::with_capacity(dirs_len);
    for _ in 0..dirs_len {
        let entry = r.u32()?;
        let first = r.u32()?;
        let bytes = r.u64()?;
        let files = r.u32()?;
        let folders = r.u32()?;
        let stamp = r.u32()?;
        let ticket = r.u32()?;
        dirs.push(Dir { entry, first, sums: Sums { bytes, files, folders }, stamp, ticket });
    }
    let store_roots_len = r.u32()? as usize;
    let store_roots = r.u32s(store_roots_len)?;
    let big_len = r.u32()? as usize;
    let mut big = HashMap::with_capacity(big_len);
    for _ in 0..big_len {
        big.insert(r.u32()?, r.u64()?);
    }
    let free_entry = Some(r.u32()?).filter(|&v| v != NONE);
    let free_dir = Some(r.u32()?).filter(|&v| v != NONE);
    let dead = r.u64()? as usize;
    let stamp = r.u32()?;

    if r.pos != body.len() {
        return None;
    }

    // Validate structural bounds so corrupt data can never panic later.
    let block_len = block.len();
    for (&off, &f) in names.iter().zip(&flags) {
        if f & crate::store::FREE != 0 {
            continue;
        }
        let mut at = off as usize;
        if at >= block_len {
            return None;
        }
        let end = skip_span(&block, at)?;
        if end > block_len {
            return None;
        }
        if f & crate::store::FOLDED != 0 {
            at = end;
            if at >= block_len || skip_span(&block, at)? > block_len {
                return None;
            }
        }
    }
    for &p in &parent {
        if p != NONE && p as usize >= dirs.len() {
            return None;
        }
    }
    for &sr in &store_roots {
        if sr as usize >= dirs.len() {
            return None;
        }
    }
    for d in &dirs {
        if d.stamp != 0 && d.entry as usize >= n {
            return None;
        }
        if d.first != NONE && d.first as usize >= n {
            return None;
        }
    }
    for i in 0..n {
        if next[i] != NONE && next[i] as usize >= n {
            return None;
        }
        if flags[i] & crate::store::DIR != 0 && size[i] as usize >= dirs.len() {
            return None;
        }
    }
    for d in &dirs {
        let mut cur = d.first;
        let mut steps = 0usize;
        while cur != NONE {
            steps += 1;
            if steps > n {
                return None;
            }
            cur = next[cur as usize];
        }
    }

    let store = Store {
        name: names,
        parent,
        next,
        size,
        modified,
        created,
        flags,
        block,
        dirs,
        roots: store_roots,
        big,
        free_entry,
        free_dir,
        dead,
        stamp,
    };

    Some(SavedDrive {
        id,
        label,
        last_mount,
        file_system,
        total_bytes,
        medium,
        removable,
        network,
        scanned,
        roots: roots_paths,
        store,
    })
}

fn skip_span(block: &[u8], at: usize) -> Option<usize> {
    let mut i = at;
    let mut len = 0usize;
    let mut shift = 0u32;
    loop {
        let b = *block.get(i)?;
        i += 1;
        len |= ((b & 0x7F) as usize).checked_shl(shift)?;
        if b < 0x80 {
            break;
        }
        shift = shift.checked_add(7)?;
        if shift > 35 {
            return None;
        }
    }
    i.checked_add(len)
}

/// SHA-256 via `ks-utility` (uses hardware acceleration once `feat/java25-checksum` merges).
pub(crate) fn sha256(data: &[u8]) -> [u8; 32] {
    let mut h = ks_utility::sha256::Sha256::new();
    h.update(data);
    h.finish()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{Batch, DIR};

    #[test]
    fn sha256_matches_fips_vectors() {
        let hex = |d: [u8; 32]| d.iter().map(|b| format!("{b:02x}")).collect::<String>();
        assert_eq!(hex(sha256(b"")), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assert_eq!(hex(sha256(b"abc")), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    #[test]
    fn round_trip_and_damaged_file_fallback() {
        let dir = std::env::temp_dir().join(format!("aiDevTest-ksfi-save-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        let mut store = Store::default();
        let root = store.add_root(b"/Users/dev");
        let mut b = Batch::default();
        for &(n, sz, fl) in &[(&b"film.iso"[..], 6_000_000_000u64, 0u16), (b"Docs", 0, DIR), (b"\xe0\xa4\x95.txt", 12, 0)] {
            let s = b.names.len();
            b.names.extend_from_slice(n);
            b.push(s, sz, 100, 90, fl);
        }
        let mut subs = Vec::new();
        store.apply(root, &b, 1, &mut subs);

        let snap = SavedDrive {
            id: DriveId(42),
            label: "Blue 2 TB".into(),
            last_mount: PathBuf::from("/Volumes/Blue"),
            file_system: "apfs".into(),
            total_bytes: 2_000_000_000_000,
            medium: Medium::HardDisk,
            removable: true,
            network: false,
            scanned: 1_700_000_000,
            roots: vec![PathBuf::from("/Users/dev")],
            store,
        };
        save_drive(&dir, &snap).unwrap();

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(drive_file(&dir, DriveId(42))).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }

        let loaded = load_all(&dir);
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].id, DriveId(42));
        assert_eq!(loaded[0].label, "Blue 2 TB");
        assert_eq!(loaded[0].medium, Medium::HardDisk);
        assert!(loaded[0].removable);
        assert!(!loaded[0].network);
        assert!(loaded[0].store.recount(root).1);
        assert_eq!(loaded[0].store.sums().bytes, 6_000_000_012);

        // Flip one byte in the saved file: load_all ignores it cleanly.
        let file = drive_file(&dir, DriveId(42));
        let mut bytes = fs::read(&file).unwrap();
        bytes[10] ^= 0xFF;
        fs::write(&file, &bytes).unwrap();
        assert!(load_all(&dir).is_empty());

        // Truncated file is also ignored.
        fs::write(&file, &bytes[..12]).unwrap();
        assert!(load_all(&dir).is_empty());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    #[ignore = "synthetic 65 MB index load benchmark; run with --release -- --ignored --nocapture"]
    fn bench_load_65mb_index() {
        use std::time::Instant;

        let mut store = Store::default();
        let root = store.add_root(b"C:\\");
        let top_dirs = 200u32;
        let files_per_dir = 5_500u32; // 1,100,000 synthetic files (~65 MB encoded)
        let mut b = Batch::default();
        for d in 0..top_dirs {
            let s = b.names.len();
            b.names.extend_from_slice(format!("Project_{d:03}").as_bytes());
            b.push(s, 0, 1_700_000_000, 1_700_000_000, DIR);
        }
        let mut subs = Vec::new();
        store.apply(root, &b, 1, &mut subs);
        let dir_slots: Vec<u32> = subs.iter().map(|s| s.slot).collect();
        let exts = ["mp4", "jpg", "pdf", "apk", "zip", "rs", "txt", "mkv", "png", "docx"];
        for (di, slot) in dir_slots.into_iter().enumerate() {
            b.clear();
            for fi in 0..files_per_dir {
                let ext = exts[(di + fi as usize) % exts.len()];
                let name = match fi % 1000 {
                    0 => format!("wedding_2019_clip_{di}_{fi}.{ext}"),
                    1 => format!("budget_report_2026_{di}_{fi}.{ext}"),
                    2 => format!("karya_release_installer_{di}_{fi}.{ext}"),
                    _ => format!("document_archive_item_{di:03}_{fi:05}.{ext}"),
                };
                let sz = if fi % 500 == 0 { 2_500_000_000 } else { u64::from((fi % 50_000) * 1024 + 512) };
                let s = b.names.len();
                b.names.extend_from_slice(name.as_bytes());
                b.push(s, sz, 1_700_000_000 + fi, 1_700_000_000, 0);
            }
            subs.clear();
            store.apply(slot, &b, 1, &mut subs);
        }
        store.shrink();

        let snap = SavedDrive {
            id: DriveId(99),
            label: "Bench".into(),
            last_mount: PathBuf::from("C:\\"),
            file_system: "ntfs".into(),
            total_bytes: 2_000_000_000_000,
            medium: Medium::Ssd,
            removable: false,
            network: false,
            scanned: 1_700_000_000,
            roots: vec![PathBuf::from("C:\\")],
            store,
        };

        let mut buf = Vec::new();
        encode_drive(&mut buf, &snap);
        let digest = sha256(&buf);
        buf.extend_from_slice(&digest);
        let size_mb = buf.len() as f64 / (1024.0 * 1024.0);

        // Warmup
        assert!(decode_drive(&buf).is_some());

        let body = &buf[..buf.len() - 32];
        let mut sha_ms = Vec::with_capacity(5);
        let mut load_ms = Vec::with_capacity(5);
        for _ in 0..5 {
            let t0 = Instant::now();
            assert_eq!(sha256(body), digest);
            sha_ms.push(t0.elapsed().as_secs_f64() * 1000.0);

            let t1 = Instant::now();
            let loaded = decode_drive(&buf).expect("valid saved drive");
            load_ms.push(t1.elapsed().as_secs_f64() * 1000.0);
            assert_eq!(loaded.id, DriveId(99));
        }
        sha_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
        load_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
        println!(
            "BENCH 65MB ({size_mb:.2} MB, 1.1M entries): sha256={sha_ms:.2?} med={:.2} ms | decode_drive={load_ms:.2?} med={:.2} ms",
            sha_ms[2], load_ms[2]
        );
    }
}
