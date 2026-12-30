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
use crate::platform::{VolumeInfo, WatchEvent};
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

const IO_REPARSE_TAG_CLOUD_MASK: Dword = 0xFFFF_0FFF;
const IO_REPARSE_TAG_CLOUD_BASE: Dword = 0x9000_001A;
const IO_REPARSE_TAG_SYMLINK: Dword = 0xA000_000C;
const IO_REPARSE_TAG_MOUNT_POINT: Dword = 0xA000_0003;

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
    fn GetVolumePathNameW(
        file_name: *const u16,
        volume_path_name: *mut u16,
        buffer_length: Dword,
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
            let offline_recall = a & (FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_RECALL_ON_OPEN | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS) != 0;
            let is_dir = flags & DIR != 0;
            if a & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
                let tag = data.reserved0;
                if (tag & IO_REPARSE_TAG_CLOUD_MASK) == IO_REPARSE_TAG_CLOUD_BASE {
                    if !is_dir || offline_recall {
                        flags |= CLOUD;
                    }
                } else if tag == IO_REPARSE_TAG_SYMLINK || tag == IO_REPARSE_TAG_MOUNT_POINT || is_dir {
                    flags |= LINK;
                }
            }
            if offline_recall && (!is_dir || (flags & CLOUD == 0)) {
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

pub(crate) fn strip_extended_prefix(path: &Path) -> PathBuf {
    let s = path.to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        PathBuf::from(format!(r"\\{rest}"))
    } else if let Some(rest) = s.strip_prefix(r"\\?\") {
        PathBuf::from(rest)
    } else {
        path.to_path_buf()
    }
}

pub(crate) fn volume_for(path: &Path) -> io::Result<VolumeInfo> {
    let clean = strip_extended_prefix(path);
    let w = wide_null(clean.as_os_str());
    let mut buf = vec![0u16; clean.as_os_str().encode_wide().count() + 16];
    let ok = unsafe { GetVolumePathNameW(w.as_ptr(), buf.as_mut_ptr(), buf.len() as Dword) };
    if ok != 0 {
        let n = buf.iter().position(|&c| c == 0).unwrap_or(0);
        if n > 0 {
            let root = PathBuf::from(std::ffi::OsString::from_wide(&buf[..n]));
            return volume_from_root(&root);
        }
    }
    let s = clean.to_string_lossy();
    if s.len() >= 2 && s.as_bytes()[1] == b':' {
        let root = PathBuf::from(format!("{}:\\", s.as_bytes()[0] as char));
        return volume_from_root(&root);
    }
    volume_from_root(&clean)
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

// ---- Real disk watching via ReadDirectoryChangesW (overlapped, clean cancel) ----

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::JoinHandle;

const FILE_LIST_DIRECTORY: Dword = 0x0001;
const FILE_SHARE_READ: Dword = 0x0000_0001;
const FILE_SHARE_WRITE: Dword = 0x0000_0002;
const FILE_SHARE_DELETE: Dword = 0x0000_0004;
const OPEN_EXISTING: Dword = 3;
const FILE_FLAG_BACKUP_SEMANTICS: Dword = 0x0200_0000;
const FILE_FLAG_OVERLAPPED: Dword = 0x4000_0000;

const FILE_NOTIFY_CHANGE_FILE_NAME: Dword = 0x0000_0001;
const FILE_NOTIFY_CHANGE_DIR_NAME: Dword = 0x0000_0002;
const FILE_NOTIFY_CHANGE_ATTRIBUTES: Dword = 0x0000_0004;
const FILE_NOTIFY_CHANGE_SIZE: Dword = 0x0000_0008;
const FILE_NOTIFY_CHANGE_LAST_WRITE: Dword = 0x0000_0010;
const FILE_NOTIFY_CHANGE_CREATION: Dword = 0x0000_0040;
const WATCH_FILTER: Dword = FILE_NOTIFY_CHANGE_FILE_NAME
    | FILE_NOTIFY_CHANGE_DIR_NAME
    | FILE_NOTIFY_CHANGE_ATTRIBUTES
    | FILE_NOTIFY_CHANGE_SIZE
    | FILE_NOTIFY_CHANGE_LAST_WRITE
    | FILE_NOTIFY_CHANGE_CREATION;

const ERROR_OPERATION_ABORTED: Dword = 995;
const ERROR_IO_PENDING: Dword = 997;
const ERROR_NOTIFY_ENUM_DIR: Dword = 1022;
const WAIT_OBJECT_0: Dword = 0;
const INFINITE: Dword = 0xFFFF_FFFF;

#[repr(C)]
struct Overlapped {
    internal: usize,
    internal_high: usize,
    offset: Dword,
    offset_high: Dword,
    h_event: Handle,
}

unsafe extern "system" {
    fn CreateFileW(
        file_name: *const u16,
        desired_access: Dword,
        share_mode: Dword,
        security_attributes: *const core::ffi::c_void,
        creation_disposition: Dword,
        flags_and_attributes: Dword,
        template_file: Handle,
    ) -> Handle;
    fn ReadDirectoryChangesW(
        directory: Handle,
        buffer: *mut core::ffi::c_void,
        buffer_length: Dword,
        watch_subtree: Bool,
        notify_filter: Dword,
        bytes_returned: *mut Dword,
        overlapped: *mut Overlapped,
        completion_routine: *const core::ffi::c_void,
    ) -> Bool;
    fn CreateEventW(
        event_attributes: *const core::ffi::c_void,
        manual_reset: Bool,
        initial_state: Bool,
        name: *const u16,
    ) -> Handle;
    fn ResetEvent(event: Handle) -> Bool;
    fn SetEvent(event: Handle) -> Bool;
    fn WaitForMultipleObjects(
        count: Dword,
        handles: *const Handle,
        wait_all: Bool,
        milliseconds: Dword,
    ) -> Dword;
    fn GetOverlappedResult(
        file: Handle,
        overlapped: *mut Overlapped,
        number_of_bytes_transferred: *mut Dword,
        wait: Bool,
    ) -> Bool;
    fn CancelIoEx(file: Handle, overlapped: *mut Overlapped) -> Bool;
    fn CloseHandle(object: Handle) -> Bool;
}

struct HandleGuard(Handle);

impl Drop for HandleGuard {
    fn drop(&mut self) {
        if self.0 != 0 && self.0 != INVALID_HANDLE_VALUE {
            // SAFETY: handle is owned exclusively by HandleGuard.
            unsafe {
                CloseHandle(self.0);
            }
        }
    }
}

fn parse_notify_buffer(root: &Path, buf: &[u8], bytes_returned: usize) -> Option<Vec<PathBuf>> {
    if bytes_returned == 0 {
        return None;
    }
    let slice = buf.get(..bytes_returned)?;
    let mut out = Vec::new();
    let mut off = 0usize;
    loop {
        if off + 12 > slice.len() {
            break;
        }
        let next_off = u32::from_le_bytes(slice[off..off + 4].try_into().ok()?) as usize;
        // bytes [off+4..off+8] hold the Action field (create/remove/modify/rename).
        let name_bytes = u32::from_le_bytes(slice[off + 8..off + 12].try_into().ok()?) as usize;
        let name_start = off + 12;
        let name_end = name_start.checked_add(name_bytes)?;
        if name_end > slice.len() || !name_bytes.is_multiple_of(2) {
            break;
        }
        let units: Vec<u16> = slice[name_start..name_end]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|&pair| u16::from_le_bytes(pair))
            .collect();
        let rel = std::ffi::OsString::from_wide(&units);
        if !rel.is_empty() {
            out.push(root.join(rel));
        }
        if next_off == 0 {
            break;
        }
        off = off.checked_add(next_off)?;
        if off >= slice.len() {
            break;
        }
    }
    Some(out)
}

struct RootWatch {
    stopped: Arc<AtomicBool>,
    stop_event: Handle,
    thread: Option<JoinHandle<()>>,
}

/// Real Windows `ReadDirectoryChangesW` watcher (overlapped I/O with `CancelIoEx`).
/// Dropping cancels pending I/O, joins every thread, and closes all directory/event handles
/// immediately so "Safely Remove Hardware" / `DBT_DEVICEQUERYREMOVE` succeeds.
pub(crate) struct DriveWatcher {
    watchers: Vec<RootWatch>,
}

impl DriveWatcher {
    pub fn start(roots: &[PathBuf], on_event: impl Fn(WatchEvent) + Send + 'static) -> Option<Self> {
        if roots.is_empty() {
            return None;
        }
        let cb: Arc<dyn Fn(WatchEvent) + Send + Sync + 'static> = {
            // Wrap Fn (not necessarily Sync) in a Mutex so multiple root threads can share it safely.
            let m = std::sync::Mutex::new(on_event);
            Arc::new(move |ev| {
                let g = m.lock().unwrap_or_else(|e| e.into_inner());
                g(ev);
            })
        };
        let mut watchers = Vec::with_capacity(roots.len());
        for root in roots {
            let root_owned = root.clone();
            let mut wide_root = extended_pattern(root);
            // extended_pattern appends "\*\0"; drop the trailing "\*" so we open the directory itself.
            if wide_root.len() >= 3
                && wide_root[wide_root.len() - 3] == b'\\' as u16
                && wide_root[wide_root.len() - 2] == b'*' as u16
            {
                let new_len = wide_root.len() - 3;
                let keep_slash = new_len > 0 && wide_root[new_len - 1] == b':' as u16;
                wide_root.truncate(if keep_slash { new_len + 1 } else { new_len });
                wide_root.push(0);
            }
            // SAFETY: wide_root is NUL-terminated UTF-16. Share flags allow concurrent renames/deletes.
            let dir_h = unsafe {
                CreateFileW(
                    wide_root.as_ptr(),
                    FILE_LIST_DIRECTORY,
                    FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                    core::ptr::null(),
                    OPEN_EXISTING,
                    FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OVERLAPPED,
                    0,
                )
            };
            if dir_h == INVALID_HANDLE_VALUE {
                continue;
            }
            // Manual-reset stop event and I/O completion event.
            let stop_ev = unsafe { CreateEventW(core::ptr::null(), 1, 0, core::ptr::null()) };
            let io_ev = unsafe { CreateEventW(core::ptr::null(), 1, 0, core::ptr::null()) };
            if stop_ev == 0 || io_ev == 0 {
                let _g1 = HandleGuard(dir_h);
                let _g2 = HandleGuard(stop_ev);
                let _g3 = HandleGuard(io_ev);
                continue;
            }
            let stopped = Arc::new(AtomicBool::new(false));
            let stopped_bg = Arc::clone(&stopped);
            let cb_bg = Arc::clone(&cb);
            let thread = std::thread::Builder::new()
                .name("ksfi-watch-win".into())
                .spawn(move || {
                    let dir_guard = HandleGuard(dir_h);
                    let _stop_guard = HandleGuard(stop_ev);
                    let io_guard = HandleGuard(io_ev);
                    // 4-byte aligned 64 KiB buffer for FILE_NOTIFY_INFORMATION.
                    let mut aligned_buf = vec![0u32; 16 * 1024];
                    let byte_len = (aligned_buf.len() * 4) as Dword;
                    let mut overlapped = Overlapped {
                        internal: 0,
                        internal_high: 0,
                        offset: 0,
                        offset_high: 0,
                        h_event: io_guard.0,
                    };
                    let handles = [stop_ev, io_guard.0];
                    while !stopped_bg.load(Ordering::Acquire) {
                        unsafe {
                            ResetEvent(io_guard.0);
                        }
                        overlapped.internal = 0;
                        overlapped.internal_high = 0;
                        overlapped.offset = 0;
                        overlapped.offset_high = 0;
                        let mut dummy = 0u32;
                        let ok = unsafe {
                            ReadDirectoryChangesW(
                                dir_guard.0,
                                aligned_buf.as_mut_ptr().cast::<core::ffi::c_void>(),
                                byte_len,
                                1,
                                WATCH_FILTER,
                                &mut dummy,
                                &mut overlapped,
                                core::ptr::null(),
                            )
                        };
                        if ok == 0 {
                            let err = unsafe { GetLastError() };
                            if err != ERROR_IO_PENDING {
                                if err == ERROR_NOTIFY_ENUM_DIR {
                                    cb_bg(WatchEvent::Rescan);
                                    continue;
                                }
                                break;
                            }
                        }
                        let wait = unsafe { WaitForMultipleObjects(2, handles.as_ptr(), 0, INFINITE) };
                        if wait == WAIT_OBJECT_0 || stopped_bg.load(Ordering::Acquire) {
                            // Cancel pending I/O and drain completion before `aligned_buf` is freed.
                            unsafe {
                                CancelIoEx(dir_guard.0, &mut overlapped);
                                let mut done = 0u32;
                                GetOverlappedResult(dir_guard.0, &mut overlapped, &mut done, 1);
                            }
                            break;
                        }
                        if wait != WAIT_OBJECT_0 + 1 {
                            unsafe {
                                CancelIoEx(dir_guard.0, &mut overlapped);
                                let mut done = 0u32;
                                GetOverlappedResult(dir_guard.0, &mut overlapped, &mut done, 1);
                            }
                            break;
                        }
                        let mut bytes_returned = 0u32;
                        let res = unsafe {
                            GetOverlappedResult(dir_guard.0, &mut overlapped, &mut bytes_returned, 0)
                        };
                        if res == 0 {
                            let err = unsafe { GetLastError() };
                            if err == ERROR_OPERATION_ABORTED {
                                break;
                            }
                            if err == ERROR_NOTIFY_ENUM_DIR {
                                cb_bg(WatchEvent::Rescan);
                                continue;
                            }
                            break;
                        }
                        // SAFETY: aligned_buf is initialized u32 memory of length byte_len.
                        let bytes = unsafe {
                            core::slice::from_raw_parts(aligned_buf.as_ptr().cast::<u8>(), byte_len as usize)
                        };
                        match parse_notify_buffer(&root_owned, bytes, bytes_returned as usize) {
                            None => cb_bg(WatchEvent::Rescan),
                            Some(paths) if !paths.is_empty() => cb_bg(WatchEvent::Paths(paths)),
                            Some(_) => {}
                        }
                    }
                })
                .ok();
            if let Some(th) = thread {
                watchers.push(RootWatch { stopped, stop_event: stop_ev, thread: Some(th) });
            } else {
                let _g1 = HandleGuard(dir_h);
                let _g2 = HandleGuard(stop_ev);
                let _g3 = HandleGuard(io_ev);
            }
        }
        (!watchers.is_empty()).then_some(Self { watchers })
    }
}

impl Drop for DriveWatcher {
    fn drop(&mut self) {
        for w in &self.watchers {
            w.stopped.store(true, Ordering::Release);
            // SAFETY: stop_event stays valid until `w.thread` finishes and closes it via HandleGuard.
            unsafe {
                SetEvent(w.stop_event);
            }
        }
        for w in &mut self.watchers {
            if let Some(th) = w.thread.take() {
                let _ = th.join();
            }
        }
    }
}
