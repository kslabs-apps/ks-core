//! Full implementation of [`FileIndex`], [`Searcher`], and [`ScanHandle`].

use std::collections::{HashMap, HashSet, VecDeque};
use std::ffi::OsStr;
use std::fs::File;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::name;
use crate::platform::{self, VolumeInfo, WatchEvent};
use crate::save::{self, SavedDrive};
use crate::scan::{self, ScanState, WorkItem, WorkQueue};
use crate::search::{self, SearchDrive};
use crate::store::{Batch, DIR, NONE, READ, Store};
use crate::types::*;
use crate::watch::{ChangeLog, WatchTable};

struct DriveRecord {
    id: DriveId,
    label: String,
    mount: Option<PathBuf>,
    last_mount: PathBuf,
    file_system: String,
    total_bytes: u64,
    free_bytes: Option<u64>,
    medium: Medium,
    removable: bool,
    network: bool,
    locked: bool,
    roots: Vec<PathBuf>,
    scanned: i64,
    dirty: bool,
    released: bool,
    needs_scan: bool,
    needs_compare: bool,
    store: Store,
    dir_area: Vec<u8>,
    dir_area_dirty: bool,
    active_scan: Option<Arc<ScanState>>,
}

impl DriveRecord {
    fn ensure_dir_area(&mut self) {
        if self.dir_area_dirty || self.dir_area.len() != self.store.dirs.len() {
            self.dir_area = search::compute_dir_area(&self.store);
            self.dir_area_dirty = false;
        }
    }

    fn list_state(&self) -> ListState {
        if self.roots.is_empty() {
            ListState::NotIndexed
        } else if let Some(sc) = &self.active_scan
            && !sc.finished.load(Ordering::Acquire)
        {
            let p = sc.snapshot();
            ListState::Scanning { files: p.files, folders: p.folders }
        } else if self.needs_scan {
            ListState::NeedsScan
        } else if self.needs_compare {
            ListState::NeedsCompare
        } else {
            ListState::Ready
        }
    }

    fn to_info(&self) -> DriveInfo {
        let sums = self.store.sums();
        DriveInfo {
            id: self.id,
            label: self.label.clone(),
            mount: self.mount.clone(),
            last_mount: self.last_mount.clone(),
            file_system: self.file_system.clone(),
            total_bytes: self.total_bytes,
            free_bytes: self.free_bytes,
            medium: self.medium,
            removable: self.removable,
            network: self.network,
            locked: self.locked,
            list: self.list_state(),
            roots: self.roots.clone(),
            files: u64::from(sums.files),
            folders: u64::from(sums.folders),
            scanned: self.scanned,
        }
    }

    fn to_saved(&self) -> SavedDrive {
        SavedDrive {
            id: self.id,
            label: self.label.clone(),
            last_mount: self.last_mount.clone(),
            file_system: self.file_system.clone(),
            total_bytes: self.total_bytes,
            medium: self.medium,
            removable: self.removable,
            network: self.network,
            scanned: self.scanned,
            roots: self.roots.clone(),
            store: self.store.clone(),
        }
    }
}

struct State {
    drives: HashMap<DriveId, DriveRecord>,
}

struct Inner {
    data_dir: PathBuf,
    canon_data_dir: PathBuf,
    _lock: Mutex<Option<File>>,
    state: RwLock<State>,
    changes: ChangeLog,
    watches: WatchTable,
    closed: AtomicBool,
    ticket_gen: AtomicU32,
}

impl Inner {
    fn next_ticket(&self) -> u32 {
        self.ticket_gen.fetch_add(1, Ordering::Relaxed).wrapping_add(1)
    }

    fn start_watch(self: &Arc<Self>, drive: DriveId, roots: Vec<PathBuf>) {
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        let weak = Arc::downgrade(self);
        self.watches.watch_with(drive, roots, move |ev| {
            if let Some(inner) = weak.upgrade() {
                inner.handle_watch_event(drive, ev);
            }
        });
    }

    fn handle_watch_event(&self, drive: DriveId, ev: WatchEvent) {
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        let paths = match ev {
            WatchEvent::Rescan => {
                let mut g = self.state.write().unwrap_or_else(|e| e.into_inner());
                if let Some(rec) = g.drives.get_mut(&drive)
                    && !rec.released
                {
                    rec.needs_compare = true;
                    rec.dirty = true;
                }
                drop(g);
                self.changes.mark_drive(drive);
                return;
            }
            WatchEvent::Paths(p) => p,
        };

        // Ignore changes inside our own data folder to prevent self-feedback loops.
        let filtered: Vec<PathBuf> = paths
            .into_iter()
            .filter(|p| !p.starts_with(&self.data_dir) && !p.starts_with(&self.canon_data_dir))
            .collect();
        if filtered.is_empty() {
            return;
        }

        // Resolve affected folder slots under a brief read lock, never doing disk I/O while locked.
        let mut queue: VecDeque<(u32, u32, PathBuf)> = VecDeque::new();
        let mut seen: HashSet<u32> = HashSet::new();
        {
            let g = self.state.read().unwrap_or_else(|e| e.into_inner());
            let Some(rec) = g.drives.get(&drive) else { return };
            if rec.released || rec.mount.is_none() {
                return;
            }
            let loose = cfg!(windows);
            for path in &filtered {
                for candidate in [Some(path.as_path()), path.parent()].into_iter().flatten() {
                    if let Some((slot, stamp, fpath)) = resolve_deepest_folder(&rec.store, candidate, loose)
                        && seen.insert(slot)
                    {
                        queue.push_back((slot, stamp, fpath));
                    }
                }
            }
        }
        if queue.is_empty() {
            return;
        }

        const MAX_FOLDERS_PER_EVENT: usize = 256;
        let mut processed = 0usize;
        let mut batch = Batch::default();
        let mut subs = Vec::new();
        let mut changed_folders: Vec<FolderId> = Vec::new();
        let mut overflow = false;

        while let Some((slot, stamp, fpath)) = queue.pop_front() {
            if self.closed.load(Ordering::Acquire) {
                return;
            }
            if processed >= MAX_FOLDERS_PER_EVENT {
                overflow = true;
                break;
            }
            processed += 1;
            match platform::list_folder(&fpath, &mut batch) {
                Ok(()) => {
                    let ticket = self.next_ticket();
                    let mut g = self.state.write().unwrap_or_else(|e| e.into_inner());
                    let Some(rec) = g.drives.get_mut(&drive) else { return };
                    if rec.released || !rec.store.alive(slot, stamp) {
                        continue;
                    }
                    subs.clear();
                    if let Some(changed) = rec.store.apply(slot, &batch, ticket, &mut subs)
                        && changed
                    {
                        rec.dir_area_dirty = true;
                        rec.dirty = true;
                        changed_folders.push(FolderId { drive, slot, stamp });
                        for sub in &subs {
                            let entry = rec.store.dirs[sub.slot as usize].entry;
                            let unread = rec.store.flags[entry as usize] & READ == 0;
                            if (sub.new || unread) && seen.insert(sub.slot) {
                                let sub_name = name::from_bytes(batch.name(&batch.items[sub.item as usize]));
                                queue.push_back((sub.slot, sub.stamp, fpath.join(sub_name)));
                            }
                        }
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    // Folder vanished between event and read: ensure its parent is refreshed.
                    let g = self.state.read().unwrap_or_else(|e| e.into_inner());
                    let Some(rec) = g.drives.get(&drive) else { return };
                    if rec.store.alive(slot, stamp) {
                        let parent_slot = rec.store.parent_of(slot);
                        if parent_slot != NONE && seen.insert(parent_slot) {
                            let pstamp = rec.store.dirs[parent_slot as usize].stamp;
                            let ppath = search::folder_path(&rec.store, parent_slot);
                            queue.push_back((parent_slot, pstamp, ppath));
                        }
                    }
                    drop(g);
                }
                Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => {
                    let mut g = self.state.write().unwrap_or_else(|e| e.into_inner());
                    if let Some(rec) = g.drives.get_mut(&drive)
                        && rec.store.alive(slot, stamp)
                        && rec.store.set_denied(slot)
                    {
                        rec.dirty = true;
                        changed_folders.push(FolderId { drive, slot, stamp });
                    }
                }
                Err(_) => {}
            }
        }

        if overflow {
            let mut g = self.state.write().unwrap_or_else(|e| e.into_inner());
            if let Some(rec) = g.drives.get_mut(&drive) {
                rec.needs_compare = true;
                rec.dirty = true;
            }
            drop(g);
            self.changes.mark_drive(drive);
        }
        for fid in changed_folders {
            self.changes.mark_folder(fid);
        }
    }

    fn sync_volumes(self: &Arc<Self>) -> DriveEvents {
        let vols = platform::list_volumes();
        let mut by_id: HashMap<DriveId, VolumeInfo> = HashMap::new();
        for v in vols {
            by_id.insert(v.id, v);
        }
        let mut events = DriveEvents::default();
        let mut to_watch: Vec<(DriveId, Vec<PathBuf>)> = Vec::new();
        let mut to_release: Vec<DriveId> = Vec::new();
        let mut g = self.state.write().unwrap_or_else(|e| e.into_inner());
        for (id, rec) in g.drives.iter_mut() {
            if let Some(v) = by_id.remove(id) {
                let was_offline = rec.mount.is_none();
                rec.mount = Some(v.mount.clone());
                rec.last_mount = v.mount;
                rec.label = v.label;
                rec.file_system = v.file_system;
                rec.total_bytes = v.total_bytes;
                rec.free_bytes = Some(v.free_bytes);
                rec.removable = v.removable;
                rec.network = v.network;
                rec.locked = v.locked;
                if was_offline {
                    events.connected.push(*id);
                    if !rec.roots.is_empty() && !rec.released {
                        rec.needs_compare = true;
                        to_watch.push((*id, rec.roots.clone()));
                    }
                    self.changes.mark_drive(*id);
                }
            } else if rec.mount.is_some() {
                rec.mount = None;
                rec.free_bytes = None;
                if let Some(sc) = rec.active_scan.take() {
                    sc.cancel.store(true, Ordering::Release);
                    sc.finish(true);
                }
                to_release.push(*id);
                rec.dirty = true;
                events.disconnected.push(*id);
                self.changes.mark_drive(*id);
            }
        }
        for (id, v) in by_id {
            events.connected.push(id);
            g.drives.insert(
                id,
                DriveRecord {
                    id,
                    label: v.label,
                    mount: Some(v.mount.clone()),
                    last_mount: v.mount,
                    file_system: v.file_system,
                    total_bytes: v.total_bytes,
                    free_bytes: Some(v.free_bytes),
                    medium: v.medium,
                    removable: v.removable,
                    network: v.network,
                    locked: v.locked,
                    roots: Vec::new(),
                    scanned: 0,
                    dirty: false,
                    released: false,
                    needs_scan: false,
                    needs_compare: false,
                    store: Store::default(),
                    dir_area: Vec::new(),
                    dir_area_dirty: true,
                    active_scan: None,
                },
            );
            self.changes.mark_drive(id);
        }
        drop(g);
        // Always start/stop watchers outside the state lock to prevent lock-order deadlocks.
        for id in to_release {
            self.watches.release(id);
        }
        for (id, roots) in to_watch {
            self.start_watch(id, roots);
        }
        events
    }
}

/// Resolves the deepest folder in `store` matching `path` (or an ancestor of `path`).
fn resolve_deepest_folder(store: &Store, path: &Path, loose: bool) -> Option<(u32, u32, PathBuf)> {
    for &root_slot in &store.roots {
        let entry = store.dirs[root_slot as usize].entry;
        let root_path = PathBuf::from(name::from_bytes(store.raw_name(entry)));
        let Ok(rel) = path.strip_prefix(&root_path) else {
            continue;
        };
        let mut cur = root_slot;
        let mut cur_path = root_path;
        for comp in rel.components() {
            let bytes = name::to_bytes(comp.as_os_str());
            match store.sub_folder(cur, &bytes, loose) {
                Some(next) => {
                    cur = next;
                    cur_path.push(comp.as_os_str());
                }
                None => break,
            }
        }
        let stamp = store.dirs[cur as usize].stamp;
        if stamp != 0 {
            return Some((cur, stamp, cur_path));
        }
    }
    None
}

/// All lists of one app. Cloning gives a second handle to the same index.
#[derive(Clone)]
pub struct FileIndex {
    inner: Arc<Inner>,
}

impl FileIndex {
    pub fn open(data_folder: &Path) -> Result<FileIndex> {
        let lock = platform::lock_data_dir(data_folder).map_err(|e| {
            if e.kind() == std::io::ErrorKind::WouldBlock {
                Error::InUse
            } else {
                Error::Io(e.kind())
            }
        })?;

        let mut drives = HashMap::new();
        for saved in save::load_all(data_folder) {
            let mut rec = DriveRecord {
                id: saved.id,
                label: saved.label,
                mount: None,
                last_mount: saved.last_mount,
                file_system: saved.file_system,
                total_bytes: saved.total_bytes,
                free_bytes: None,
                medium: saved.medium,
                removable: saved.removable,
                network: saved.network,
                locked: false,
                roots: saved.roots,
                scanned: saved.scanned,
                dirty: false,
                released: false,
                needs_scan: saved.scanned == 0,
                needs_compare: saved.scanned != 0,
                store: saved.store,
                dir_area: Vec::new(),
                dir_area_dirty: true,
                active_scan: None,
            };
            rec.ensure_dir_area();
            drives.insert(rec.id, rec);
        }

        let canon_data_dir = std::fs::canonicalize(data_folder).unwrap_or_else(|_| data_folder.to_path_buf());
        let inner = Arc::new(Inner {
            data_dir: data_folder.to_path_buf(),
            canon_data_dir,
            _lock: Mutex::new(Some(lock)),
            state: RwLock::new(State { drives }),
            changes: ChangeLog::default(),
            watches: WatchTable::default(),
            closed: AtomicBool::new(false),
            ticket_gen: AtomicU32::new(1),
        });
        inner.sync_volumes();
        Ok(FileIndex { inner })
    }

    pub fn add_root(&self, path: &Path) -> Result<DriveId> {
        if self.inner.closed.load(Ordering::Acquire) {
            return Err(Error::Cancelled);
        }
        let meta = std::fs::symlink_metadata(path).map_err(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                Error::NotFound
            } else {
                Error::Io(e.kind())
            }
        })?;
        if !meta.is_dir() {
            return Err(Error::NotFound);
        }
        let canon = strip_win_prefix(&std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf()));
        let vol = platform::volume_for(&canon)?;
        let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
        let rec = g.drives.entry(vol.id).or_insert_with(|| DriveRecord {
            id: vol.id,
            label: vol.label.clone(),
            mount: Some(vol.mount.clone()),
            last_mount: vol.mount.clone(),
            file_system: vol.file_system.clone(),
            total_bytes: vol.total_bytes,
            free_bytes: Some(vol.free_bytes),
            medium: vol.medium,
            removable: vol.removable,
            network: vol.network,
            locked: vol.locked,
            roots: Vec::new(),
            scanned: 0,
            dirty: false,
            released: false,
            needs_scan: true,
            needs_compare: false,
            store: Store::default(),
            dir_area: Vec::new(),
            dir_area_dirty: true,
            active_scan: None,
        });
        rec.mount = Some(vol.mount.clone());
        rec.last_mount = vol.mount;
        rec.free_bytes = Some(vol.free_bytes);

        if rec.roots.iter().any(|r| r == &canon) {
            return Ok(vol.id);
        }
        if rec.roots.iter().any(|r| canon.starts_with(r)) {
            return Err(Error::AlreadyCovered);
        }
        // Absorb any existing roots strictly inside the new one.
        let inside_existing: Vec<PathBuf> = rec.roots.iter().filter(|r| r.starts_with(&canon)).cloned().collect();
        for old in inside_existing {
            rec.roots.retain(|r| r != &old);
            if let Some(slot) = find_root_slot(&rec.store, &old) {
                rec.store.remove_dir(slot);
            }
        }
        rec.store.add_root(&name::to_bytes(canon.as_os_str()));
        rec.roots.push(canon);
        rec.dir_area_dirty = true;
        rec.dirty = true;
        if rec.scanned == 0 {
            rec.needs_scan = true;
        } else {
            rec.needs_compare = true;
        }
        let watch_roots = (!rec.released).then(|| rec.roots.clone());
        let id = vol.id;
        drop(g);
        if let Some(roots) = watch_roots {
            self.inner.start_watch(id, roots);
        }
        self.inner.changes.mark_drive(id);
        Ok(id)
    }

    pub fn remove_root(&self, path: &Path) -> Result<()> {
        if self.inner.closed.load(Ordering::Acquire) {
            return Err(Error::Cancelled);
        }
        let canon = strip_win_prefix(&std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf()));
        let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
        let mut removed_info = None;
        for rec in g.drives.values_mut() {
            if let Some(pos) = rec.roots.iter().position(|r| r == path || r == &canon) {
                let removed = rec.roots.remove(pos);
                if let Some(slot) = find_root_slot(&rec.store, &removed) {
                    rec.store.remove_dir(slot);
                }
                rec.dir_area_dirty = true;
                rec.dirty = true;
                removed_info = Some((rec.id, rec.roots.clone(), rec.released));
                break;
            }
        }
        drop(g);
        if let Some((id, roots, released)) = removed_info {
            if released || roots.is_empty() {
                self.inner.watches.release(id);
            } else {
                self.inner.start_watch(id, roots);
            }
            self.inner.changes.mark_drive(id);
            return Ok(());
        }
        Err(Error::NotFound)
    }

    pub fn scan(&self, drive: DriveId, pace: Pace) -> Result<ScanHandle> {
        if self.inner.closed.load(Ordering::Acquire) {
            return Err(Error::Cancelled);
        }
        let (initial, medium, sc) = {
            let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
            let rec = g.drives.get_mut(&drive).ok_or(Error::NotFound)?;
            if rec.mount.is_none() || rec.released {
                return Err(Error::NotConnected);
            }
            if let Some(existing) = &rec.active_scan
                && !existing.finished.load(Ordering::Acquire)
            {
                return Ok(ScanHandle { state: Arc::clone(existing) });
            }
            let sc = scan::new_state();
            let mut initial = Vec::new();
            for &slot in &rec.store.roots {
                let stamp = rec.store.dirs[slot as usize].stamp;
                let entry = rec.store.dirs[slot as usize].entry;
                let path = PathBuf::from(name::from_bytes(rec.store.raw_name(entry)));
                initial.push(WorkItem { slot, stamp, path });
            }
            rec.active_scan = Some(Arc::clone(&sc));
            (initial, rec.medium, sc)
        };

        let inner = Arc::clone(&self.inner);
        let sc_bg = Arc::clone(&sc);
        std::thread::spawn(move || {
            let queue = Arc::new(WorkQueue::new(initial));
            let workers = scan::reader_count(medium, pace);
            let disconnected = AtomicBool::new(false);

            std::thread::scope(|scope| {
                for _ in 0..workers {
                    let q = Arc::clone(&queue);
                    let inner_w = Arc::clone(&inner);
                    let sc_w = Arc::clone(&sc_bg);
                    let disc_w = &disconnected;
                    scope.spawn(move || {
                        let mut batch = Batch::default();
                        let mut subs = Vec::new();
                        while let Some(item) = q.pop(&sc_w.cancel) {
                            if inner_w.closed.load(Ordering::Acquire) {
                                sc_w.cancel.store(true, Ordering::Release);
                                q.stop();
                                break;
                            }
                            let res = platform::list_folder(&item.path, &mut batch);
                            let mut next_items = Vec::new();
                            match res {
                                Ok(()) => {
                                    let file_count = batch.items.iter().filter(|i| i.flags & DIR == 0).count() as u64;
                                    sc_w.files.fetch_add(file_count, Ordering::Relaxed);
                                    sc_w.folders.fetch_add(1, Ordering::Relaxed);
                                    let ticket = inner_w.next_ticket();
                                    let mut g = inner_w.state.write().unwrap_or_else(|e| e.into_inner());
                                    if let Some(rec) = g.drives.get_mut(&drive)
                                        && rec.store.alive(item.slot, item.stamp)
                                    {
                                        subs.clear();
                                        if let Some(changed) = rec.store.apply(item.slot, &batch, ticket, &mut subs) {
                                            if changed {
                                                rec.dir_area_dirty = true;
                                                rec.dirty = true;
                                                inner_w.changes.mark_folder(FolderId {
                                                    drive,
                                                    slot: item.slot,
                                                    stamp: item.stamp,
                                                });
                                            }
                                            for sub in &subs {
                                                let sub_name = name::from_bytes(batch.name(&batch.items[sub.item as usize]));
                                                next_items.push(WorkItem {
                                                    slot: sub.slot,
                                                    stamp: sub.stamp,
                                                    path: item.path.join(sub_name),
                                                });
                                            }
                                        }
                                    }
                                }
                                Err(e) if scan::is_disconnect_error(&e) => {
                                    disc_w.store(true, Ordering::Release);
                                    sc_w.cancel.store(true, Ordering::Release);
                                    q.stop();
                                    break;
                                }
                                Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => {
                                    sc_w.denied.fetch_add(1, Ordering::Relaxed);
                                    let mut g = inner_w.state.write().unwrap_or_else(|e| e.into_inner());
                                    if let Some(rec) = g.drives.get_mut(&drive)
                                        && rec.store.alive(item.slot, item.stamp)
                                    {
                                        rec.store.set_denied(item.slot);
                                    }
                                }
                                Err(_) => {
                                    sc_w.denied.fetch_add(1, Ordering::Relaxed);
                                }
                            }
                            q.complete(next_items);
                        }
                    });
                }
            });

            let was_cancelled = sc_bg.cancel.load(Ordering::Acquire);
            let was_disc = disconnected.load(Ordering::Acquire);
            let saved_opt = {
                let mut g = inner.state.write().unwrap_or_else(|e| e.into_inner());
                if let Some(rec) = g.drives.get_mut(&drive) {
                    rec.store.shrink();
                    rec.ensure_dir_area();
                    if !was_cancelled && !was_disc {
                        rec.needs_scan = false;
                        rec.needs_compare = false;
                        rec.scanned = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .map_or(0, |d| d.as_secs() as i64);
                    }
                    rec.dirty = true;
                    inner.changes.mark_drive(drive);
                    Some(rec.to_saved())
                } else {
                    None
                }
            };
            if let Some(snap) = saved_opt
                && !was_cancelled
                && !was_disc
            {
                let _ = save::save_drive(&inner.data_dir, &snap);
                let mut g = inner.state.write().unwrap_or_else(|e| e.into_inner());
                if let Some(rec) = g.drives.get_mut(&drive) {
                    rec.dirty = false;
                }
            }
            sc_bg.finish(was_disc);
        });

        Ok(ScanHandle { state: sc })
    }

    pub fn searcher(&self) -> Searcher {
        Searcher { inner: Arc::clone(&self.inner), generation: Arc::new(AtomicU64::new(0)) }
    }

    pub fn folder(&self, path: &Path) -> Result<FolderId> {
        let path = strip_win_prefix(path);
        let path = path.as_path();
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let loose = cfg!(windows);
        for rec in g.drives.values() {
            for &root_slot in &rec.store.roots {
                let entry = rec.store.dirs[root_slot as usize].entry;
                let root_path = PathBuf::from(name::from_bytes(rec.store.raw_name(entry)));
                let Ok(rel) = path.strip_prefix(&root_path) else {
                    continue;
                };
                let mut cur = root_slot;
                let mut ok = true;
                for comp in rel.components() {
                    let bytes = name::to_bytes(comp.as_os_str());
                    match rec.store.sub_folder(cur, &bytes, loose) {
                        Some(next) => cur = next,
                        None => {
                            ok = false;
                            break;
                        }
                    }
                }
                if ok {
                    return Ok(FolderId {
                        drive: rec.id,
                        slot: cur,
                        stamp: rec.store.dirs[cur as usize].stamp,
                    });
                }
            }
        }
        Err(Error::NotFound)
    }

    pub fn path(&self, folder: FolderId) -> Result<PathBuf> {
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let rec = g.drives.get(&folder.drive).ok_or(Error::NotFound)?;
        if !rec.store.alive(folder.slot, folder.stamp) {
            return Err(Error::NotFound);
        }
        Ok(search::folder_path(&rec.store, folder.slot))
    }

    pub fn children(&self, folder: FolderId) -> Result<Listing> {
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let rec = g.drives.get(&folder.drive).ok_or(Error::NotFound)?;
        if !rec.store.alive(folder.slot, folder.stamp) {
            return Err(Error::NotFound);
        }
        let parent_slot = rec.store.parent_of(folder.slot);
        let parent = (parent_slot != NONE).then(|| FolderId {
            drive: folder.drive,
            slot: parent_slot,
            stamp: rec.store.dirs[parent_slot as usize].stamp,
        });
        let path = search::folder_path(&rec.store, folder.slot);
        let read = rec.store.flags[rec.store.dirs[folder.slot as usize].entry as usize] & READ != 0;
        let mut entries = Vec::new();
        for e in rec.store.children(folder.slot) {
            let is_dir = rec.store.is_dir(e);
            let (fid, size, files, folders) = if is_dir {
                let s = rec.store.size[e as usize];
                let sums = rec.store.dirs[s as usize].sums;
                (
                    Some(FolderId { drive: folder.drive, slot: s, stamp: rec.store.dirs[s as usize].stamp }),
                    sums.bytes,
                    u64::from(sums.files),
                    u64::from(sums.folders),
                )
            } else {
                (None, rec.store.file_size(e), 0, 0)
            };
            entries.push(Entry {
                name: name::from_bytes(rec.store.raw_name(e)),
                folder: fid,
                size,
                files,
                folders,
                modified: i64::from(rec.store.modified[e as usize]),
                created: i64::from(rec.store.created[e as usize]),
                attributes: Attributes(rec.store.flags[e as usize]),
            });
        }
        Ok(Listing { folder: Some(folder), parent, path, entries, read })
    }

    pub fn folder_size(&self, folder: FolderId) -> Result<FolderSize> {
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let rec = g.drives.get(&folder.drive).ok_or(Error::NotFound)?;
        if !rec.store.alive(folder.slot, folder.stamp) {
            return Err(Error::NotFound);
        }
        let s = rec.store.dirs[folder.slot as usize].sums;
        Ok(FolderSize { bytes: s.bytes, files: u64::from(s.files), folders: u64::from(s.folders) })
    }

    pub fn read_folder(&self, path: &Path) -> Result<Listing> {
        let mut batch = Batch::default();
        platform::list_folder(path, &mut batch)?;
        let entries = batch
            .items
            .iter()
            .map(|it| Entry {
                name: name::from_bytes(batch.name(it)),
                folder: None,
                size: it.size,
                files: 0,
                folders: 0,
                modified: i64::from(it.modified),
                created: i64::from(it.created),
                attributes: Attributes(it.flags),
            })
            .collect();
        Ok(Listing { folder: None, parent: None, path: path.to_path_buf(), entries, read: true })
    }

    pub fn refresh(&self, folder: FolderId) -> Result<()> {
        let path = self.path(folder)?;
        let mut batch = Batch::default();
        platform::list_folder(&path, &mut batch)?;
        let ticket = self.inner.next_ticket();
        let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
        let rec = g.drives.get_mut(&folder.drive).ok_or(Error::NotFound)?;
        if !rec.store.alive(folder.slot, folder.stamp) {
            return Err(Error::NotFound);
        }
        let mut subs = Vec::new();
        if rec.store.apply(folder.slot, &batch, ticket, &mut subs) == Some(true) {
            rec.dir_area_dirty = true;
            rec.dirty = true;
            self.inner.changes.mark_folder(folder);
        }
        Ok(())
    }

    pub fn changes(&self, revision: u64) -> Changes {
        self.inner.changes.since(revision)
    }

    pub fn wait_changes(&self, revision: u64, longest: Duration) -> Changes {
        self.inner.changes.wait(revision, longest)
    }

    pub fn drives(&self) -> Vec<DriveInfo> {
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let mut out: Vec<DriveInfo> = g.drives.values().map(DriveRecord::to_info).collect();
        out.sort_by_key(|d| d.id);
        out
    }

    pub fn refresh_drives(&self) -> DriveEvents {
        self.inner.sync_volumes()
    }

    pub fn release_drive(&self, drive: DriveId) -> Result<()> {
        let sc = {
            let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
            let rec = g.drives.get_mut(&drive).ok_or(Error::NotFound)?;
            rec.released = true;
            rec.active_scan.clone()
        };
        self.inner.watches.release(drive);
        if let Some(s) = sc {
            s.cancel.store(true, Ordering::Release);
            s.wait();
        }
        self.inner.changes.mark_drive(drive);
        Ok(())
    }

    pub fn resume_drive(&self, drive: DriveId) -> Result<()> {
        let watch_roots = {
            let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
            let rec = g.drives.get_mut(&drive).ok_or(Error::NotFound)?;
            rec.released = false;
            if rec.mount.is_some() && !rec.roots.is_empty() {
                rec.needs_compare = true;
                Some(rec.roots.clone())
            } else {
                None
            }
        };
        if let Some(roots) = watch_roots {
            self.inner.start_watch(drive, roots);
        }
        self.inner.changes.mark_drive(drive);
        Ok(())
    }

    pub fn set_device_window(&self, window: isize) {
        let _ = window;
    }

    /// # Safety
    /// Caller must pass the raw `wparam` and `lparam` of an active `WM_DEVICECHANGE` message.
    #[allow(unsafe_code)]
    pub unsafe fn device_message(&self, wparam: usize, lparam: isize) -> Option<DriveEvents> {
        let _ = (wparam, lparam);
        None
    }

    pub fn forget_drive(&self, drive: DriveId) -> Result<()> {
        let sc = {
            let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
            let rec = g.drives.get_mut(&drive).ok_or(Error::NotFound)?;
            rec.roots.clear();
            rec.store = Store::default();
            rec.dir_area.clear();
            rec.dir_area_dirty = false;
            rec.scanned = 0;
            rec.dirty = false;
            rec.needs_scan = false;
            rec.needs_compare = false;
            rec.active_scan.take()
        };
        self.inner.watches.release(drive);
        if let Some(s) = sc {
            s.cancel.store(true, Ordering::Release);
            s.wait();
        }
        let _ = save::remove_drive(&self.inner.data_dir, drive);
        self.inner.changes.mark_drive(drive);
        Ok(())
    }

    pub fn save(&self) -> Result<()> {
        let snaps: Vec<SavedDrive> = {
            let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
            g.drives.values().filter(|d| d.dirty && !d.roots.is_empty()).map(DriveRecord::to_saved).collect()
        };
        for snap in snaps {
            save::save_drive(&self.inner.data_dir, &snap)?;
            let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
            if let Some(rec) = g.drives.get_mut(&snap.id) {
                rec.dirty = false;
            }
        }
        Ok(())
    }

    pub fn close(&self) -> Result<()> {
        self.inner.closed.store(true, Ordering::Release);
        self.inner.watches.clear();
        let scans: Vec<Arc<ScanState>> = {
            let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
            g.drives.values().filter_map(|d| d.active_scan.clone()).collect()
        };
        for sc in &scans {
            sc.cancel.store(true, Ordering::Release);
        }
        for sc in &scans {
            sc.wait();
        }
        let res = self.save();
        self.inner.changes.close();
        if let Ok(mut lk) = self.inner._lock.lock() {
            lk.take();
        }
        res
    }
}

fn strip_win_prefix(path: &Path) -> PathBuf {
    let s = path.to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        PathBuf::from(format!(r"\\{rest}"))
    } else if let Some(rest) = s.strip_prefix(r"\\?\") {
        PathBuf::from(rest)
    } else {
        path.to_path_buf()
    }
}

fn find_root_slot(store: &Store, path: &Path) -> Option<u32> {
    let want = name::to_bytes(path.as_os_str());
    store
        .roots
        .iter()
        .copied()
        .find(|&s| store.raw_name(store.dirs[s as usize].entry) == want.as_slice())
}

/// For one search field. A new `search` ends the one that still runs on the same searcher (or a clone of it).
#[derive(Clone)]
pub struct Searcher {
    inner: Arc<Inner>,
    generation: Arc<AtomicU64>,
}

impl Searcher {
    pub fn search(&self, text: &str, filter: &Filter, limit: usize) -> Result<SearchResult> {
        if self.inner.closed.load(Ordering::Acquire) {
            return Err(Error::Cancelled);
        }
        let my_gen = self.generation.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        // Ensure dir_area caches are fresh under a brief read/write check.
        {
            let needs_update = {
                let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
                g.drives.values().any(|d| d.dir_area_dirty)
            };
            if needs_update {
                let mut g = self.inner.state.write().unwrap_or_else(|e| e.into_inner());
                for rec in g.drives.values_mut() {
                    rec.ensure_dir_area();
                }
            }
        }
        let g = self.inner.state.read().unwrap_or_else(|e| e.into_inner());
        let drives: Vec<SearchDrive<'_>> = g
            .drives
            .values()
            .map(|rec| SearchDrive {
                id: rec.id,
                connected: rec.mount.is_some(),
                store: &rec.store,
                dir_area: &rec.dir_area,
            })
            .collect();
        search::run_search(&drives, text, filter, limit, &self.generation, my_gen)
    }

    pub fn cancel(&self) {
        self.generation.fetch_add(1, Ordering::AcqRel);
    }
}

/// A scan in the background. Dropping the handle does not stop it.
#[derive(Clone)]
pub struct ScanHandle {
    state: Arc<ScanState>,
}

impl ScanHandle {
    pub fn progress(&self) -> ScanProgress {
        self.state.snapshot()
    }

    pub fn cancel(&self) {
        self.state.cancel.store(true, Ordering::Release);
    }

    pub fn wait(&self) -> Result<ScanProgress> {
        self.state.wait();
        if self.state.disconnected.load(Ordering::Acquire) {
            return Err(Error::NotConnected);
        }
        if self.state.cancel.load(Ordering::Acquire) {
            return Err(Error::Cancelled);
        }
        Ok(self.state.snapshot())
    }
}

pub fn display_name(name: &OsStr) -> String {
    crate::name::display_name(name)
}

pub fn kind_of(name: &OsStr) -> Option<Kind> {
    crate::search::kind_of(name)
}
