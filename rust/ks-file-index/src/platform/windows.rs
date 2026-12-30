//! Windows platform layer (zero-dependency `extern "system"` declarations).
//!
//! Uses `FindFirstFileExW` with `FindExInfoBasic` and `FIND_FIRST_EX_LARGE_FETCH` (no short names,
//! never opens files), respects cloud-only attributes (`FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS`,
//! `FILE_ATTRIBUTE_OFFLINE`, `IO_REPARSE_TAG_CLOUD*`), and never follows junctions or symlinks.

use std::ffi::OsStr;
use std::fs::{File, OpenOptions};
use std::io;
use std::os::windows::ffi::{OsStrExt, OsStringExt};
use std::path::{Path, PathBuf};

use crate::name;
use crate::platform::VolumeInfo;
use crate::store::{Batch, CLOUD, DIR, HIDDEN, LINK, READ_ONLY, SYSTEM};
use crate::types::{DriveId, Medium};

type Handle = isize;
type Bool = i32;
type Dword = u32;

const INVALID_HANDLE_VALUE: Handle = -1;
const ERROR_NO_MORE_FILES: Dword = 18;
const ERROR_FILE_NOT_FOUND: Dword = 2;

const FILE_ATTRIBUTE_READONLY: Dword = 0x0000_0001;
const FILE_ATTRIBUTE_HIDDEN: Dword = 0x0000_0002;
const FILE_ATTRIBUTE_SYSTEM: Dword = 0x0000_0004;
const FILE_ATTRIBUTE_DIRECTORY: Dword = 0x0000_0010;
const FILE_ATTRIBUTE_REPARSE_POINT: Dword = 0x0000_0400;
const FILE_ATTRIBUTE_OFFLINE: Dword = 0x0000_1000;
const FILE_ATTRIBUTE_RECALL_ON_OPEN: Dword = 0x0004_0000;
const FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS: Dword = 0x0040_0000;

const IO_REPARSE_TAG_CLOUD_MASK: Dword = 0xFFFF_F000;
const IO_REPARSE_TAG_CLOUD_BASE: Dword = 0x9000_0000;

const FIND_EX_INFO_BASIC: i32 = 1;
const FIND_EX_SEARCH_NAME_MATCH: i32 = 0;
const FIND_FIRST_EX_LARGE_FETCH: Dword = 2;

const DRIVE_REMOVABLE: Dword = 2;
const DRIVE_REMOTE: Dword = 4;

const EPOCH_DIFF_SECS: i64 = 11_644_473_600;

#[repr(C)]
#[derive(Clone, Copy)]
struct FileTime {
    low: Dword,
    high: Dword,
}

#[repr(C)]
struct Win32FindDataW {
    file_attributes: Dword,
    creation_time: FileTime,
    last_access_time: FileTime,
    last_write_time: FileTime,
    file_size_high: Dword,
    file_size_low: Dword,
    reserved0: Dword,
    reserved1: Dword,
    file_name: [u16; 260],
    alternate_file_name: [u16; 14],
}

unsafe extern "system" {
    fn FindFirstFileExW(
        file_name: *const u16,
        info_level_id: i32,
        find_file_data: *mut Win32FindDataW,
        search_op: i32,
        search_filter: *const core::ffi::c_void,
        additional_flags: Dword,
    ) -> Handle;
    fn FindNextFileW(find_file: Handle, find_file_data: *mut Win32FindDataW) -> Bool;
    fn FindClose(find_file: Handle) -> Bool;
    fn GetLogicalDrives() -> Dword;
    fn GetDriveTypeW(root_path: *const u16) -> Dword;
    fn GetVolumeInformationW(
        root_path: *const u16,
        volume_name_buf: *mut u16,
        volume_name_size: Dword,
        volume_serial_number: *mut Dword,
        max_component_len: *mut Dword,
        file_system_flags: *mut Dword,
        file_system_name_buf: *mut u16,
        file_system_name_size: Dword,
    ) -> Bool;
    fn GetDiskFreeSpaceExW(
        directory_name: *const u16,
        free_bytes_available_to_caller: *mut u64,
        total_number_of_bytes: *mut u64,
        total_number_of_free_bytes: *mut u64,
    ) -> Bool;
    fn GetLastError() -> Dword;
}

fn wide_null(s: &OsStr) -> Vec<u16> {
    s.encode_wide().chain(Some(0)).collect()
}

/// Ensures extended-length `\\?\` prefix so paths >260 characters work without truncation.
fn extended_pattern(dir: &Path) -> Vec<u16> {
    let raw: Vec<u16> = dir.as_os_str().encode_wide().collect();
    let mut out = Vec::with_capacity(raw.len() + 12);
    let has_prefix = raw.len() >= 4
        && raw[0] == b'\\' as u16
        && raw[1] == b'\\' as u16
        && raw[2] == b'?' as u16
        && raw[3] == b'\\' as u16;
    if !has_prefix {
        if raw.len() >= 2 && raw[0] == b'\\' as u16 && raw[1] == b'\\' as u16 {
            out.extend([b'\\' as u16, b'\\' as u16, b'?' as u16, b'\\' as u16, b'U' as u16, b'N' as u16, b'C' as u16, b'\\' as u16]);
            out.extend_from_slice(&raw[2..]);
        } else {
            out.extend([b'\\' as u16, b'\\' as u16, b'?' as u16, b'\\' as u16]);
            out.extend_from_slice(&raw);
        }
    } else {
        out.extend_from_slice(&raw);
    }
    if out.last().copied() != Some(b'\\' as u16) {
        out.push(b'\\' as u16);
    }
    out.push(b'*' as u16);
    out.push(0);
    out
}

fn filetime_to_unix_u32(ft: FileTime) -> u32 {
    let ticks = (u64::from(ft.high) << 32) | u64::from(ft.low);
    let secs = (ticks / 10_000_000) as i64 - EPOCH_DIFF_SECS;
    secs.clamp(0, i64::from(u32::MAX)) as u32
}

pub(crate) fn list_folder(path: &Path, batch: &mut Batch) -> io::Result<()> {
    batch.clear();
    let pat = extended_pattern(path);
    let mut data: Win32FindDataW = unsafe { std::mem::zeroed() };
    // SAFETY: pat is NUL-terminated UTF-16 and data is properly sized Win32FindDataW.
    let h = unsafe {
        FindFirstFileExW(
            pat.as_ptr(),
            FIND_EX_INFO_BASIC,
            &mut data,
            FIND_EX_SEARCH_NAME_MATCH,
            core::ptr::null(),
            FIND_FIRST_EX_LARGE_FETCH,
        )
    };
    if h == INVALID_HANDLE_VALUE {
        let err = unsafe { GetLastError() };
        if err == ERROR_FILE_NOT_FOUND {
            return Ok(());
        }
        return Err(io::Error::from_raw_os_error(err as i32));
    }
    struct FindGuard(Handle);
    impl Drop for FindGuard {
        fn drop(&mut self) {
            // SAFETY: handle returned by FindFirstFileExW, owned exclusively by FindGuard.
            unsafe {
                FindClose(self.0);
            }
        }
    }
    let _guard = FindGuard(h);

    loop {
        let len = data.file_name.iter().position(|&c| c == 0).unwrap_or(data.file_name.len());
        let name_wide = &data.file_name[..len];
        let is_dot = len == 1 && name_wide[0] == b'.' as u16;
        let is_dotdot = len == 2 && name_wide[0] == b'.' as u16 && name_wide[1] == b'.' as u16;
        if len > 0 && !is_dot && !is_dotdot {
            let a = data.file_attributes;
            let mut flags = 0u16;
            if a & FILE_ATTRIBUTE_DIRECTORY != 0 {
                flags |= DIR;
            }
            if a & FILE_ATTRIBUTE_HIDDEN != 0 {
                flags |= HIDDEN;
            }
            if a & FILE_ATTRIBUTE_SYSTEM != 0 {
                flags |= SYSTEM;
            }
            if a & FILE_ATTRIBUTE_READONLY != 0 {
                flags |= READ_ONLY;
            }
            if a & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
                let tag = data.reserved0;
                if (tag & IO_REPARSE_TAG_CLOUD_MASK) == IO_REPARSE_TAG_CLOUD_BASE {
                    flags |= CLOUD;
                } else {
                    flags |= LINK;
                }
            }
            if a & (FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_RECALL_ON_OPEN | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS) != 0 {
                flags |= CLOUD;
            }
            let size = if flags & (DIR | LINK) != 0 {
                0
            } else {
                (u64::from(data.file_size_high) << 32) | u64::from(data.file_size_low)
            };
            let modified = filetime_to_unix_u32(data.last_write_time);
            let created = filetime_to_unix_u32(data.creation_time);
            let start = batch.names.len();
            name::wtf8_push(&mut batch.names, name_wide.iter().copied());
            batch.push(start, size, modified, created, flags);
        }
        // SAFETY: h is an open find handle and data is valid writable memory.
        if unsafe { FindNextFileW(h, &mut data) } == 0 {
            let err = unsafe { GetLastError() };
            if err == ERROR_NO_MORE_FILES {
                break;
            }
            return Err(io::Error::from_raw_os_error(err as i32));
        }
    }
    Ok(())
}

fn volume_from_root(root: &Path) -> io::Result<VolumeInfo> {
    let w = wide_null(root.as_os_str());
    let dtype = unsafe { GetDriveTypeW(w.as_ptr()) };
    let mut label_buf = [0u16; 261];
    let mut fs_buf = [0u16; 261];
    let mut serial = 0u32;
    let mut max_comp = 0u32;
    let mut fs_flags = 0u32;
    let ok = unsafe {
        GetVolumeInformationW(
            w.as_ptr(),
            label_buf.as_mut_ptr(),
            label_buf.len() as Dword,
            &mut serial,
            &mut max_comp,
            &mut fs_flags,
            fs_buf.as_mut_ptr(),
            fs_buf.len() as Dword,
        )
    };
    let locked = ok == 0;
    let label = if ok != 0 {
        let n = label_buf.iter().position(|&c| c == 0).unwrap_or(0);
        std::ffi::OsString::from_wide(&label_buf[..n]).to_string_lossy().into_owned()
    } else {
        String::new()
    };
    let file_system = if ok != 0 {
        let n = fs_buf.iter().position(|&c| c == 0).unwrap_or(0);
        std::ffi::OsString::from_wide(&fs_buf[..n]).to_string_lossy().into_owned()
    } else {
        String::new()
    };
    let mut free_avail = 0u64;
    let mut total = 0u64;
    let mut total_free = 0u64;
    let got_space = unsafe { GetDiskFreeSpaceExW(w.as_ptr(), &mut free_avail, &mut total, &mut total_free) } != 0;
    let id = if serial != 0 {
        DriveId(u64::from(serial))
    } else {
        let mut h = 14695981039346656037u64;
        for u in root.as_os_str().encode_wide() {
            h ^= u64::from(u);
            h = h.wrapping_mul(1099511628211);
        }
        DriveId(h)
    };
    Ok(VolumeInfo {
        id,
        label,
        mount: root.to_path_buf(),
        file_system,
        total_bytes: if got_space { total } else { 0 },
        free_bytes: if got_space { free_avail } else { 0 },
        medium: Medium::Unknown,
        removable: dtype == DRIVE_REMOVABLE,
        network: dtype == DRIVE_REMOTE,
        locked,
    })
}

pub(crate) fn volume_for(path: &Path) -> io::Result<VolumeInfo> {
    let s = path.to_string_lossy();
    if s.len() >= 2 && s.as_bytes()[1] == b':' {
        let root = PathBuf::from(format!("{}:\\", s.as_bytes()[0] as char));
        return volume_from_root(&root);
    }
    volume_from_root(path)
}

pub(crate) fn list_volumes() -> Vec<VolumeInfo> {
    let mask = unsafe { GetLogicalDrives() };
    let mut out = Vec::new();
    for i in 0..26u8 {
        if mask & (1 << i) == 0 {
            continue;
        }
        let letter = (b'A' + i) as char;
        let root = PathBuf::from(format!("{letter}:\\"));
        if let Ok(v) = volume_from_root(&root) {
            out.push(v);
        }
    }
    out
}

#[allow(dead_code)]
pub(crate) fn disk_free(path: &Path) -> Option<(u64, u64)> {
    let w = wide_null(path.as_os_str());
    let mut free_avail = 0u64;
    let mut total = 0u64;
    let mut total_free = 0u64;
    let ok = unsafe { GetDiskFreeSpaceExW(w.as_ptr(), &mut free_avail, &mut total, &mut total_free) };
    (ok != 0).then_some((total, free_avail))
}

pub(crate) fn lock_data_dir(data_dir: &Path) -> io::Result<File> {
    use std::os::windows::fs::OpenOptionsExt;
    std::fs::create_dir_all(data_dir)?;
    let lock_path = data_dir.join(".lock");
    OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .share_mode(0) // exclusive lock on Windows
        .open(&lock_path)
}
