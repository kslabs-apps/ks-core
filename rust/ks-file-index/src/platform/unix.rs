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

use crate::platform::{VolumeInfo, WatchEvent};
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

    // ---- Real disk watching via macOS FSEvents (CoreServices + CoreFoundation) ----

    use std::ffi::CStr;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Condvar, Mutex};
    use std::thread::JoinHandle;

    type CFAllocatorRef = *const c_void;
    type CFArrayRef = *const c_void;
    type CFStringRef = *const c_void;
    type CFRunLoopRef = *mut c_void;
    type CFIndex = isize;
    type CFTimeInterval = f64;
    type CFStringEncoding = u32;
    type Boolean = u8;
    type FSEventStreamRef = *mut c_void;
    type ConstFSEventStreamRef = *const c_void;
    type FSEventStreamEventId = u64;
    type FSEventStreamCreateFlags = u32;
    type FSEventStreamEventFlags = u32;

    const K_CF_STRING_ENCODING_UTF8: CFStringEncoding = 0x0800_0100;
    const K_FS_EVENT_STREAM_EVENT_ID_SINCE_NOW: FSEventStreamEventId = 0xFFFF_FFFF_FFFF_FFFF;
    const K_FS_EVENT_STREAM_CREATE_FLAG_NO_DEFER: FSEventStreamCreateFlags = 0x0000_0002;
    const K_FS_EVENT_STREAM_CREATE_FLAG_FILE_EVENTS: FSEventStreamCreateFlags = 0x0000_0010;

    const K_FS_EVENT_STREAM_EVENT_FLAG_MUST_SCAN_SUB_DIRS: FSEventStreamEventFlags = 0x0000_0001;
    const K_FS_EVENT_STREAM_EVENT_FLAG_USER_DROPPED: FSEventStreamEventFlags = 0x0000_0002;
    const K_FS_EVENT_STREAM_EVENT_FLAG_KERNEL_DROPPED: FSEventStreamEventFlags = 0x0000_0004;
    const K_FS_EVENT_STREAM_EVENT_FLAG_HISTORY_DONE: FSEventStreamEventFlags = 0x0000_0010;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ROOT_CHANGED: FSEventStreamEventFlags = 0x0000_0020;
    const K_FS_EVENT_STREAM_EVENT_FLAG_UNMOUNT: FSEventStreamEventFlags = 0x0000_0080;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_CREATED: FSEventStreamEventFlags = 0x0000_0100;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_REMOVED: FSEventStreamEventFlags = 0x0000_0200;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_INODE_META_MOD: FSEventStreamEventFlags = 0x0000_0400;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_RENAMED: FSEventStreamEventFlags = 0x0000_0800;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_MODIFIED: FSEventStreamEventFlags = 0x0000_1000;
    const K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_IS_DIR: FSEventStreamEventFlags = 0x0002_0000;

    const RESCAN_FLAGS: FSEventStreamEventFlags = K_FS_EVENT_STREAM_EVENT_FLAG_MUST_SCAN_SUB_DIRS
        | K_FS_EVENT_STREAM_EVENT_FLAG_USER_DROPPED
        | K_FS_EVENT_STREAM_EVENT_FLAG_KERNEL_DROPPED
        | K_FS_EVENT_STREAM_EVENT_FLAG_ROOT_CHANGED
        | K_FS_EVENT_STREAM_EVENT_FLAG_UNMOUNT;

    const RELEVANT_ITEM_FLAGS: FSEventStreamEventFlags = K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_CREATED
        | K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_REMOVED
        | K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_INODE_META_MOD
        | K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_RENAMED
        | K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_MODIFIED
        | K_FS_EVENT_STREAM_EVENT_FLAG_ITEM_IS_DIR;

    #[repr(C)]
    struct CFArrayCallBacks {
        version: CFIndex,
        retain: *const c_void,
        release: *const c_void,
        copy_description: *const c_void,
        equal: *const c_void,
    }

    #[repr(C)]
    struct FSEventStreamContext {
        version: CFIndex,
        info: *mut c_void,
        retain: Option<unsafe extern "C" fn(*const c_void) -> *const c_void>,
        release: Option<unsafe extern "C" fn(*const c_void)>,
        copy_description: Option<unsafe extern "C" fn(*const c_void) -> *const c_void>,
    }

    type FSEventStreamCallback = unsafe extern "C" fn(
        stream_ref: ConstFSEventStreamRef,
        client_callback_info: *mut c_void,
        num_events: usize,
        event_paths: *mut c_void,
        event_flags: *const FSEventStreamEventFlags,
        event_ids: *const FSEventStreamEventId,
    );

    #[link(name = "CoreFoundation", kind = "framework")]
    unsafe extern "C" {
        static kCFTypeArrayCallBacks: CFArrayCallBacks;
        static kCFRunLoopDefaultMode: CFStringRef;
        fn CFStringCreateWithBytes(
            alloc: CFAllocatorRef,
            bytes: *const u8,
            num_bytes: CFIndex,
            encoding: CFStringEncoding,
            is_external_representation: Boolean,
        ) -> CFStringRef;
        fn CFArrayCreate(
            allocator: CFAllocatorRef,
            values: *const *const c_void,
            num_values: CFIndex,
            call_backs: *const CFArrayCallBacks,
        ) -> CFArrayRef;
        fn CFRelease(cf: *const c_void);
        fn CFRunLoopGetCurrent() -> CFRunLoopRef;
        fn CFRunLoopRunInMode(
            mode: CFStringRef,
            seconds: CFTimeInterval,
            return_after_source_handled: Boolean,
        ) -> i32;
        fn CFRunLoopStop(rl: CFRunLoopRef);
        fn CFRunLoopWakeUp(rl: CFRunLoopRef);
    }

    #[link(name = "CoreServices", kind = "framework")]
    unsafe extern "C" {
        fn FSEventStreamCreate(
            allocator: CFAllocatorRef,
            callback: FSEventStreamCallback,
            context: *mut FSEventStreamContext,
            paths_to_watch: CFArrayRef,
            since_when: FSEventStreamEventId,
            latency: CFTimeInterval,
            flags: FSEventStreamCreateFlags,
        ) -> FSEventStreamRef;
        fn FSEventStreamScheduleWithRunLoop(
            stream_ref: FSEventStreamRef,
            run_loop: CFRunLoopRef,
            run_loop_mode: CFStringRef,
        );
        fn FSEventStreamStart(stream_ref: FSEventStreamRef) -> Boolean;
        fn FSEventStreamStop(stream_ref: FSEventStreamRef);
        fn FSEventStreamInvalidate(stream_ref: FSEventStreamRef);
        fn FSEventStreamRelease(stream_ref: FSEventStreamRef);
    }

    struct CallbackCtx {
        on_event: Box<dyn Fn(WatchEvent) + Send + 'static>,
    }

    unsafe extern "C" fn fsevents_callback(
        _stream_ref: ConstFSEventStreamRef,
        client_callback_info: *mut c_void,
        num_events: usize,
        event_paths: *mut c_void,
        event_flags: *const FSEventStreamEventFlags,
        _event_ids: *const FSEventStreamEventId,
    ) {
        if client_callback_info.is_null() || event_paths.is_null() || event_flags.is_null() || num_events == 0 {
            return;
        }
        // SAFETY: `client_callback_info` stays valid until after `FSEventStreamInvalidate` and
        // `FSEventStreamRelease`. `event_paths` is `char**` (UseCFTypes not set) and `event_flags`
        // has `num_events` elements for the duration of the callback.
        let ctx = unsafe { &*(client_callback_info as *const CallbackCtx) };
        let paths_ptr = event_paths as *const *const c_char;
        let mut rescan = false;
        let mut paths = Vec::new();
        for i in 0..num_events {
            let flags = unsafe { *event_flags.add(i) };
            if flags & K_FS_EVENT_STREAM_EVENT_FLAG_HISTORY_DONE != 0 {
                continue;
            }
            if flags & RESCAN_FLAGS != 0 {
                rescan = true;
                continue;
            }
            if flags & RELEVANT_ITEM_FLAGS == 0 && flags != 0 {
                continue;
            }
            let cstr_ptr = unsafe { *paths_ptr.add(i) };
            if cstr_ptr.is_null() {
                continue;
            }
            let bytes = unsafe { CStr::from_ptr(cstr_ptr).to_bytes() };
            if !bytes.is_empty() {
                paths.push(PathBuf::from(OsStr::from_bytes(bytes)));
            }
        }
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            if rescan {
                (ctx.on_event)(WatchEvent::Rescan);
            } else if !paths.is_empty() {
                (ctx.on_event)(WatchEvent::Paths(paths));
            }
        }));
    }

    struct WatcherShared {
        stopped: AtomicBool,
        state: Mutex<(bool, Option<usize>)>, // (started, run_loop_ptr)
        cv: Condvar,
    }

    /// Real macOS FSEvents watcher. Dropping stops the stream, wakes the run loop,
    /// joins the watcher thread, and releases all CoreFoundation/FSEvents handles.
    pub(crate) struct DriveWatcher {
        shared: Arc<WatcherShared>,
        thread: Option<JoinHandle<()>>,
    }

    impl DriveWatcher {
        pub fn start(roots: &[PathBuf], on_event: impl Fn(WatchEvent) + Send + 'static) -> Option<Self> {
            if roots.is_empty() {
                return None;
            }
            let owned_roots: Vec<PathBuf> = roots.to_vec();
            let shared = Arc::new(WatcherShared {
                stopped: AtomicBool::new(false),
                state: Mutex::new((false, None)),
                cv: Condvar::new(),
            });
            let shared_bg = Arc::clone(&shared);
            let cb_box: Box<dyn Fn(WatchEvent) + Send + 'static> = Box::new(on_event);

            let thread = std::thread::Builder::new()
                .name("ksfi-watch".into())
                .spawn(move || {
                    let mark_started = |rl: Option<usize>| {
                        let mut g = shared_bg.state.lock().unwrap_or_else(|e| e.into_inner());
                        *g = (true, rl);
                        shared_bg.cv.notify_all();
                    };

                    let mut cf_strings: Vec<CFStringRef> = Vec::with_capacity(owned_roots.len());
                    for root in &owned_roots {
                        let bytes = root.as_os_str().as_bytes();
                        if bytes.is_empty() {
                            continue;
                        }
                        // SAFETY: bytes is a valid slice for the call.
                        let s = unsafe {
                            CFStringCreateWithBytes(
                                std::ptr::null(),
                                bytes.as_ptr(),
                                bytes.len() as CFIndex,
                                K_CF_STRING_ENCODING_UTF8,
                                0,
                            )
                        };
                        if !s.is_null() {
                            cf_strings.push(s);
                        }
                    }
                    if cf_strings.is_empty() {
                        mark_started(None);
                        return;
                    }

                    // SAFETY: cf_strings holds valid CFStringRef pointers; kCFTypeArrayCallBacks retains them.
                    let cf_array = unsafe {
                        CFArrayCreate(
                            std::ptr::null(),
                            cf_strings.as_ptr(),
                            cf_strings.len() as CFIndex,
                            std::ptr::addr_of!(kCFTypeArrayCallBacks),
                        )
                    };
                    for s in cf_strings {
                        // SAFETY: retained by cf_array (or unused if array creation failed).
                        unsafe { CFRelease(s) };
                    }
                    if cf_array.is_null() {
                        mark_started(None);
                        return;
                    }

                    let ctx_ptr = Box::into_raw(Box::new(CallbackCtx { on_event: cb_box }));
                    let mut stream_ctx = FSEventStreamContext {
                        version: 0,
                        info: ctx_ptr.cast::<c_void>(),
                        retain: None,
                        release: None,
                        copy_description: None,
                    };
                    // SAFETY: stream_ctx and cf_array are valid; callback context outlives stream.
                    let stream = unsafe {
                        FSEventStreamCreate(
                            std::ptr::null(),
                            fsevents_callback,
                            &mut stream_ctx,
                            cf_array,
                            K_FS_EVENT_STREAM_EVENT_ID_SINCE_NOW,
                            0.05,
                            K_FS_EVENT_STREAM_CREATE_FLAG_NO_DEFER | K_FS_EVENT_STREAM_CREATE_FLAG_FILE_EVENTS,
                        )
                    };
                    // SAFETY: FSEventStreamCreate retains cf_array internally.
                    unsafe { CFRelease(cf_array) };

                    if stream.is_null() {
                        // SAFETY: stream was not created, safe to reclaim ctx_ptr.
                        drop(unsafe { Box::from_raw(ctx_ptr) });
                        mark_started(None);
                        return;
                    }

                    // SAFETY: current thread's run loop is valid while this thread runs.
                    let run_loop = unsafe { CFRunLoopGetCurrent() };
                    // SAFETY: stream and run_loop are valid on this thread.
                    unsafe {
                        FSEventStreamScheduleWithRunLoop(stream, run_loop, kCFRunLoopDefaultMode);
                    }
                    let ok = unsafe { FSEventStreamStart(stream) };
                    if ok == 0 {
                        unsafe {
                            FSEventStreamInvalidate(stream);
                            FSEventStreamRelease(stream);
                            drop(Box::from_raw(ctx_ptr));
                        }
                        mark_started(None);
                        return;
                    }

                    mark_started(Some(run_loop as usize));
                    while !shared_bg.stopped.load(Ordering::Acquire) {
                        // Short timeout eliminates any CFRunLoopStop-before-Run race while staying idle.
                        unsafe {
                            CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.25, 0);
                        }
                    }

                    // Clear run loop pointer before thread exits so Drop cannot touch a stale CFRunLoopRef.
                    {
                        let mut g = shared_bg.state.lock().unwrap_or_else(|e| e.into_inner());
                        g.1 = None;
                    }
                    // SAFETY: stop, invalidate, and release stream strictly before freeing ctx_ptr.
                    unsafe {
                        FSEventStreamStop(stream);
                        FSEventStreamInvalidate(stream);
                        FSEventStreamRelease(stream);
                        drop(Box::from_raw(ctx_ptr));
                    }
                })
                .ok()?;

            // Wait until the FSEvents stream has been started (or failed to start).
            let mut g = shared.state.lock().unwrap_or_else(|e| e.into_inner());
            while !g.0 {
                g = shared.cv.wait(g).unwrap_or_else(|e| e.into_inner());
            }
            let active = g.1.is_some();
            drop(g);

            if !active {
                let _ = thread.join();
                return None;
            }
            Some(Self { shared, thread: Some(thread) })
        }
    }

    impl Drop for DriveWatcher {
        fn drop(&mut self) {
            self.shared.stopped.store(true, Ordering::Release);
            let mut g = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
            while !g.0 {
                g = self.shared.cv.wait(g).unwrap_or_else(|e| e.into_inner());
            }
            if let Some(addr) = g.1 {
                let rl_ptr = addr as CFRunLoopRef;
                // SAFETY: The watcher thread clears `g.1` while holding `shared.state` before exiting,
                // so `rl_ptr` is guaranteed live for the duration of these thread-safe calls.
                unsafe {
                    CFRunLoopStop(rl_ptr);
                    CFRunLoopWakeUp(rl_ptr);
                }
            }
            drop(g);
            if let Some(th) = self.thread.take() {
                let _ = th.join();
            }
        }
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

    pub(crate) struct DriveWatcher;

    impl DriveWatcher {
        pub fn start(_roots: &[PathBuf], _on_event: impl Fn(WatchEvent) + Send + 'static) -> Option<Self> {
            None
        }
    }
}

#[cfg(target_os = "macos")]
pub(crate) use mac::{DriveWatcher, list_folder, list_volumes, volume_for};
#[cfg(not(target_os = "macos"))]
pub(crate) use generic::{DriveWatcher, list_folder, list_volumes, volume_for};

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
