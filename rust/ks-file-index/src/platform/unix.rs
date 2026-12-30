//! Unix platform layer.
//!
//! On macOS, folder listing uses `getattrlistbulk(2)` (no per-file stat syscalls, no file opens,
//! detects `SF_DATALESS` iCloud placeholders and `UF_HIDDEN`). On other Unixes, falls back to
//! `std::fs::read_dir` + `symlink_metadata`.

use std::ffi::{CString, OsStr};
use std::fs::{File, OpenOptions};
use std::io;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use crate::platform::VolumeInfo;
use crate::store::{Batch, CLOUD, DIR, HARD_LINK, HIDDEN, LINK, READ_ONLY};
use crate::types::{DriveId, Medium};

#[cfg(target_os = "macos")]
mod mac {
    use super::*;
    use std::mem::MaybeUninit;
    use std::os::raw::{c_char, c_int, c_uint, c_ulong, c_void};

    const O_RDONLY: c_int = 0x0000;
    const O_NOFOLLOW: c_int = 0x0100;
    const O_DIRECTORY: c_int = 0x0010_0000;
    const O_CLOEXEC: c_int = 0x0100_0000;

    const FSOPT_NOFOLLOW: c_ulong = 0x0000_0001;
    const FSOPT_PACK_INVAL_ATTRS: c_ulong = 0x0000_0008;

    const ATTR_BIT_MAP_COUNT: u16 = 5;
    const ATTR_CMN_RETURNED_ATTRS: c_uint = 0x8000_0000;
    const ATTR_CMN_NAME: c_uint = 0x0000_0001;
    const ATTR_CMN_OBJTYPE: c_uint = 0x0000_0008;
    const ATTR_CMN_CRTIME: c_uint = 0x0000_0200;
    const ATTR_CMN_MODTIME: c_uint = 0x0000_0400;
    const ATTR_CMN_FLAGS: c_uint = 0x0004_0000;
    const ATTR_CMN_ERROR: c_uint = 0x2000_0000;
    const ATTR_FILE_LINKCOUNT: c_uint = 0x0000_0001;
    const ATTR_FILE_DATALENGTH: c_uint = 0x0000_0200;

    const VREG: u32 = 1;
    const VDIR: u32 = 2;
    const VLNK: u32 = 5;

    const UF_IMMUTABLE: u32 = 0x0000_0002;
    const UF_HIDDEN: u32 = 0x0000_8000;
    const SF_IMMUTABLE: u32 = 0x0002_0000;
    const SF_DATALESS: u32 = 0x4000_0000;

    const MNT_LOCAL: u32 = 0x0000_1000;
    const MNT_NOWAIT: c_int = 2;

    const MFSTYPENAMELEN: usize = 16;
    const MAXPATHLEN: usize = 1024;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct AttrList {
        bitmapcount: u16,
        reserved: u16,
        commonattr: u32,
        volattr: u32,
        dirattr: u32,
        fileattr: u32,
        forkattr: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct AttrSet {
        commonattr: u32,
        volattr: u32,
        dirattr: u32,
        fileattr: u32,
        forkattr: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct Fsid {
        val: [i32; 2],
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct StatFs {
        f_bsize: u32,
        f_iosize: i32,
        f_blocks: u64,
        f_bfree: u64,
        f_bavail: u64,
        f_files: u64,
        f_ffree: u64,
        f_fsid: Fsid,
        f_owner: u32,
        f_type: u32,
        f_flags: u32,
        f_fssubtype: u32,
        f_fstypename: [c_char; MFSTYPENAMELEN],
        f_mntonname: [c_char; MAXPATHLEN],
        f_mntfromname: [c_char; MAXPATHLEN],
        f_flags_ext: u32,
        f_reserved: [u32; 7],
    }

    unsafe extern "C" {
        fn open(path: *const c_char, oflag: c_int, ...) -> c_int;
        fn close(fd: c_int) -> c_int;
        fn getattrlistbulk(
            dirfd: c_int,
            alist: *mut AttrList,
            attribute_buffer: *mut c_void,
            buffer_size: usize,
            options: u64,
        ) -> c_int;
        fn statfs(path: *const c_char, buf: *mut StatFs) -> c_int;
        fn getfsstat(buf: *mut StatFs, bufsize: c_int, mode: c_int) -> c_int;
    }

    fn read_u32(buf: &[u8], off: &mut usize) -> Option<u32> {
        let s = buf.get(*off..*off + 4)?;
        *off += 4;
        Some(u32::from_ne_bytes(s.try_into().ok()?))
    }

    fn read_u64(buf: &[u8], off: &mut usize) -> Option<u64> {
        let s = buf.get(*off..*off + 8)?;
        *off += 8;
        Some(u64::from_ne_bytes(s.try_into().ok()?))
    }

    fn read_i64(buf: &[u8], off: &mut usize) -> Option<i64> {
        let s = buf.get(*off..*off + 8)?;
        *off += 8;
        Some(i64::from_ne_bytes(s.try_into().ok()?))
    }

    pub fn list_folder(path: &Path, batch: &mut Batch) -> io::Result<()> {
        batch.clear();
        let c_path = CString::new(path.as_os_str().as_bytes())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid path"))?;
        // SAFETY: c_path is NUL-terminated; O_DIRECTORY | O_NOFOLLOW ensures we only open a real directory.
        let fd = unsafe { open(c_path.as_ptr(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        struct FdGuard(c_int);
        impl Drop for FdGuard {
            fn drop(&mut self) {
                // SAFETY: fd was returned by open() and is owned exclusively by FdGuard.
                unsafe {
                    close(self.0);
                }
            }
        }
        let _guard = FdGuard(fd);

        let mut alist = AttrList {
            bitmapcount: ATTR_BIT_MAP_COUNT,
            reserved: 0,
            commonattr: ATTR_CMN_RETURNED_ATTRS
                | ATTR_CMN_NAME
                | ATTR_CMN_OBJTYPE
                | ATTR_CMN_CRTIME
                | ATTR_CMN_MODTIME
                | ATTR_CMN_FLAGS
                | ATTR_CMN_ERROR,
            volattr: 0,
            dirattr: 0,
            fileattr: ATTR_FILE_LINKCOUNT | ATTR_FILE_DATALENGTH,
            forkattr: 0,
        };
        let mut buf = vec![0u8; 64 * 1024];

        loop {
            // SAFETY: alist is valid, buf has length buf.len(), fd is an open directory descriptor.
            let count = unsafe {
                getattrlistbulk(
                    fd,
                    &mut alist,
                    buf.as_mut_ptr().cast::<c_void>(),
                    buf.len(),
                    FSOPT_NOFOLLOW | FSOPT_PACK_INVAL_ATTRS,
                )
            };
            if count < 0 {
                return Err(io::Error::last_os_error());
            }
            if count == 0 {
                break;
            }
            let mut rec_start = 0usize;
            for _ in 0..count {
                let mut off = rec_start;
                let Some(rec_len) = read_u32(&buf, &mut off) else { break };
                let rec_len = rec_len as usize;
                let Some(rec_end) = rec_start.checked_add(rec_len).filter(|&e| e <= buf.len()) else { break };
                let rec = &buf[..rec_end];

                // XNU getattrlistbulk places ATTR_CMN_RETURNED_ATTRS first, then ATTR_CMN_ERROR (if set),
                // then remaining common/file attributes in ascending bit order.
                let returned = AttrSet {
                    commonattr: read_u32(rec, &mut off).unwrap_or(0),
                    volattr: read_u32(rec, &mut off).unwrap_or(0),
                    dirattr: read_u32(rec, &mut off).unwrap_or(0),
                    fileattr: read_u32(rec, &mut off).unwrap_or(0),
                    forkattr: read_u32(rec, &mut off).unwrap_or(0),
                };
                let attr_err = if returned.commonattr & ATTR_CMN_ERROR != 0 {
                    read_u32(rec, &mut off).unwrap_or(0)
                } else {
                    0
                };
                let mut name_bytes: &[u8] = &[];
                if returned.commonattr & ATTR_CMN_NAME != 0 {
                    let ref_pos = off;
                    let data_off = read_u32(rec, &mut off).unwrap_or(0) as i32;
                    let data_len = read_u32(rec, &mut off).unwrap_or(0) as usize;
                    let name_start = (ref_pos as isize + data_off as isize) as usize;
                    if let Some(raw) = rec.get(name_start..name_start.saturating_add(data_len)) {
                        name_bytes = match raw.iter().position(|&b| b == 0) {
                            Some(nul) => &raw[..nul],
                            None => raw,
                        };
                    }
                }
                let obj_type = if returned.commonattr & ATTR_CMN_OBJTYPE != 0 {
                    read_u32(rec, &mut off).unwrap_or(0)
                } else {
                    0
                };
                let created = if returned.commonattr & ATTR_CMN_CRTIME != 0 {
                    let sec = read_i64(rec, &mut off).unwrap_or(0);
                    let _nsec = read_i64(rec, &mut off).unwrap_or(0);
                    sec.clamp(0, i64::from(u32::MAX)) as u32
                } else {
                    0
                };
                let modified = if returned.commonattr & ATTR_CMN_MODTIME != 0 {
                    let sec = read_i64(rec, &mut off).unwrap_or(0);
                    let _nsec = read_i64(rec, &mut off).unwrap_or(0);
                    sec.clamp(0, i64::from(u32::MAX)) as u32
                } else {
                    0
                };
                let bsd_flags = if returned.commonattr & ATTR_CMN_FLAGS != 0 {
                    read_u32(rec, &mut off).unwrap_or(0)
                } else {
                    0
                };
                let link_count = if returned.fileattr & ATTR_FILE_LINKCOUNT != 0 {
                    read_u32(rec, &mut off).unwrap_or(1)
                } else {
                    1
                };
                let data_len = if returned.fileattr & ATTR_FILE_DATALENGTH != 0 {
                    read_u64(rec, &mut off).unwrap_or(0)
                } else {
                    0
                };

                rec_start = rec_end;
                if attr_err != 0 || name_bytes.is_empty() || name_bytes == b"." || name_bytes == b".." {
                    continue;
                }

                let mut flags = 0u16;
                match obj_type {
                    VDIR => flags |= DIR,
                    VLNK => flags |= LINK,
                    VREG if link_count > 1 => {
                        flags |= HARD_LINK;
                    }
                    _ => {}
                }
                if bsd_flags & UF_HIDDEN != 0 || name_bytes.starts_with(b".") {
                    flags |= HIDDEN;
                }
                if bsd_flags & (UF_IMMUTABLE | SF_IMMUTABLE) != 0 {
                    flags |= READ_ONLY;
                }
                if bsd_flags & SF_DATALESS != 0 {
                    flags |= CLOUD;
                }
                let size = if flags & (DIR | LINK) != 0 { 0 } else { data_len };
                let start = batch.names.len();
                batch.names.extend_from_slice(name_bytes);
                batch.push(start, size, modified, created, flags);
            }
        }
        Ok(())
    }

    fn c_char_buf_to_string(arr: &[c_char]) -> String {
        // SAFETY: macOS statfs strings are NUL-terminated within their fixed-size arrays.
        let bytes: Vec<u8> = arr.iter().take_while(|&&c| c != 0).map(|&c| c as u8).collect();
        String::from_utf8_lossy(&bytes).into_owned()
    }

    fn c_char_buf_to_path(arr: &[c_char]) -> PathBuf {
        let bytes: Vec<u8> = arr.iter().take_while(|&&c| c != 0).map(|&c| c as u8).collect();
        PathBuf::from(OsStr::from_bytes(&bytes))
    }

    fn statfs_to_volume(sf: &StatFs) -> VolumeInfo {
        let fs_type = c_char_buf_to_string(&sf.f_fstypename);
        let mount = c_char_buf_to_path(&sf.f_mntonname);
        let id_raw = (u64::from(sf.f_fsid.val[0] as u32) << 32) | u64::from(sf.f_fsid.val[1] as u32);
        let id = if id_raw != 0 {
            DriveId(id_raw)
        } else {
            // Stable fallback hash of mount path if f_fsid is 0.
            let mut h = 14695981039346656037u64;
            for &b in mount.as_os_str().as_bytes() {
                h ^= u64::from(b);
                h = h.wrapping_mul(1099511628211);
            }
            DriveId(h)
        };
        let label = if mount.as_os_str() == "/" {
            "Macintosh HD".into()
        } else {
            mount.file_name().map_or_else(|| mount.to_string_lossy().into_owned(), |n| n.to_string_lossy().into_owned())
        };
        let bsize = u64::from(sf.f_bsize);
        let total_bytes = sf.f_blocks.saturating_mul(bsize);
        let free_bytes = sf.f_bavail.saturating_mul(bsize);
        let network = sf.f_flags & MNT_LOCAL == 0;
        let removable = mount.starts_with("/Volumes") || network;
        VolumeInfo {
            id,
            label,
            mount,
            file_system: fs_type,
            total_bytes,
            free_bytes,
            medium: Medium::Unknown,
            removable,
            network,
            locked: false,
        }
    }

    pub fn volume_for(path: &Path) -> io::Result<VolumeInfo> {
        let c_path = CString::new(path.as_os_str().as_bytes())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid path"))?;
        let mut sf = MaybeUninit::<StatFs>::zeroed();
        // SAFETY: c_path is NUL-terminated and sf is valid writable StatFs storage.
        let rc = unsafe { statfs(c_path.as_ptr(), sf.as_mut_ptr()) };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: statfs returned 0, so sf is initialized.
        let sf = unsafe { sf.assume_init() };
        Ok(statfs_to_volume(&sf))
    }

    pub fn list_volumes() -> Vec<VolumeInfo> {
        // SAFETY: null buffer queries the number of mounted filesystems.
        let count = unsafe { getfsstat(std::ptr::null_mut(), 0, MNT_NOWAIT) };
        if count <= 0 {
            return Vec::new();
        }
        let mut buf: Vec<StatFs> = vec![unsafe { std::mem::zeroed() }; count as usize];
        let byte_len = (buf.len() * std::mem::size_of::<StatFs>()) as c_int;
        // SAFETY: buf is sized for `count` StatFs structs.
        let got = unsafe { getfsstat(buf.as_mut_ptr(), byte_len, MNT_NOWAIT) };
        if got <= 0 {
            return Vec::new();
        }
        let mut out = Vec::new();
        for sf in &buf[..got as usize] {
            let v = statfs_to_volume(sf);
            let fst = v.file_system.as_str();
            if matches!(fst, "devfs" | "autofs" | "vmfs") {
                continue;
            }
            if v.mount.starts_with("/System/Volumes/") {
                continue;
            }
            out.push(v);
        }
        out
    }

    #[allow(dead_code)]
    pub fn disk_free(path: &Path) -> Option<(u64, u64)> {
        let v = volume_for(path).ok()?;
        Some((v.total_bytes, v.free_bytes))
    }
}

#[cfg(not(target_os = "macos"))]
mod generic {
    use super::*;
    use std::os::unix::fs::MetadataExt;
    use std::time::UNIX_EPOCH;

    pub fn list_folder(path: &Path, batch: &mut Batch) -> io::Result<()> {
        batch.clear();
        for entry in std::fs::read_dir(path)? {
            let Ok(entry) = entry else { continue };
            let name = entry.file_name();
            let raw = name.as_bytes();
            if raw == b"." || raw == b".." {
                continue;
            }
            let Ok(meta) = std::fs::symlink_metadata(entry.path()) else { continue };
            let mut flags = 0u16;
            let ft = meta.file_type();
            if ft.is_symlink() {
                flags |= LINK;
            } else if ft.is_dir() {
                flags |= DIR;
            } else if meta.nlink() > 1 {
                flags |= HARD_LINK;
            }
            if raw.starts_with(b".") {
                flags |= HIDDEN;
            }
            if meta.permissions().readonly() {
                flags |= READ_ONLY;
            }
            let size = if flags & (DIR | LINK) != 0 { 0 } else { meta.len() };
            let modified = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map_or(0, |d| d.as_secs().min(u64::from(u32::MAX)) as u32);
            let created = meta
                .created()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map_or(0, |d| d.as_secs().min(u64::from(u32::MAX)) as u32);
            let start = batch.names.len();
            batch.names.extend_from_slice(raw);
            batch.push(start, size, modified, created, flags);
        }
        Ok(())
    }

    pub fn volume_for(path: &Path) -> io::Result<VolumeInfo> {
        let meta = std::fs::symlink_metadata(path)?;
        Ok(VolumeInfo {
            id: DriveId(meta.dev()),
            label: "/".into(),
            mount: PathBuf::from("/"),
            file_system: String::new(),
            total_bytes: 0,
            free_bytes: 0,
            medium: Medium::Unknown,
            removable: false,
            network: false,
            locked: false,
        })
    }

    pub fn list_volumes() -> Vec<VolumeInfo> {
        volume_for(Path::new("/")).into_iter().collect()
    }

    #[allow(dead_code)]
    pub fn disk_free(_path: &Path) -> Option<(u64, u64)> {
        None
    }
}

#[cfg(target_os = "macos")]
pub(crate) use mac::{list_folder, list_volumes, volume_for};
#[cfg(not(target_os = "macos"))]
pub(crate) use generic::{list_folder, list_volumes, volume_for};

/// Acquires an exclusive non-blocking advisory lock on `.lock` inside `data_dir`.
pub(crate) fn lock_data_dir(data_dir: &Path) -> io::Result<File> {
    use std::os::fd::AsRawFd;
    const LOCK_EX: i32 = 2;
    const LOCK_NB: i32 = 4;
    unsafe extern "C" {
        fn flock(fd: i32, operation: i32) -> i32;
    }
    std::fs::create_dir_all(data_dir)?;
    let lock_path = data_dir.join(".lock");
    let file = OpenOptions::new().read(true).write(true).create(true).truncate(false).open(&lock_path)?;
    // SAFETY: file.as_raw_fd() is a valid open file descriptor held by `file`.
    let rc = unsafe { flock(file.as_raw_fd(), LOCK_EX | LOCK_NB) };
    if rc != 0 {
        return Err(io::Error::from(io::ErrorKind::WouldBlock));
    }
    Ok(file)
}
