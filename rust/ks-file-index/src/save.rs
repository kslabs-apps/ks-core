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

/// Self-contained FIPS 180-4 SHA-256 (zero external dependencies).
pub(crate) fn sha256(data: &[u8]) -> [u8; 32] {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];

    let process = |h: &mut [u32; 8], block: &[u8]| {
        let mut w = [0u32; 64];
        for (i, &chunk) in block.as_chunks::<4>().0.iter().enumerate() {
            w[i] = u32::from_be_bytes(chunk);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = *h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        for (dst, val) in h.iter_mut().zip([a, b, c, d, e, f, g, hh]) {
            *dst = dst.wrapping_add(val);
        }
    };

    let (blocks, rem) = data.as_chunks::<64>();
    for block in blocks {
        process(&mut h, block);
    }
    let mut tail = [0u8; 128];
    tail[..rem.len()].copy_from_slice(rem);
    tail[rem.len()] = 0x80;
    let total_bits = (data.len() as u64).wrapping_mul(8);
    if rem.len() < 56 {
        tail[56..64].copy_from_slice(&total_bits.to_be_bytes());
        process(&mut h, &tail[..64]);
    } else {
        tail[120..128].copy_from_slice(&total_bits.to_be_bytes());
        process(&mut h, &tail[..64]);
        process(&mut h, &tail[64..128]);
    }

    let mut out = [0u8; 32];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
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
}
