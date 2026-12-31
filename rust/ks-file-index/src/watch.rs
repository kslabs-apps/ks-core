//! Change notification tracking and safe drive release.
//!
//! Keeps revision numbers, dirty folder sets, and dirty drive sets. Callers wait on [`ChangeLog::wait`]
//! with zero CPU use at rest. On release (`release_drive` / `DBT_DEVICEQUERYREMOVE`), all watch
//! registrations for that drive are dropped immediately so "Safely Remove Hardware" succeeds.

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

use crate::platform::{DriveWatcher, WatchEvent};
use crate::types::{Changes, DriveId, FolderId};

#[derive(Default)]
struct LogInner {
    revision: u64,
    everything_rev: u64,
    folders: Vec<(u64, FolderId)>,
    drives: Vec<(u64, DriveId)>,
    closed: bool,
}

const MAX_LOG: usize = 4096;

#[derive(Default)]
pub(crate) struct ChangeLog {
    inner: Mutex<LogInner>,
    cv: Condvar,
}

impl ChangeLog {
    #[allow(dead_code)]
    pub fn mark_everything(&self) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.revision += 1;
        g.everything_rev = g.revision;
        g.folders.clear();
        g.drives.clear();
        self.cv.notify_all();
    }

    pub fn mark_folder(&self, folder: FolderId) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.revision += 1;
        let rev = g.revision;
        if g.folders.len() >= MAX_LOG {
            g.everything_rev = rev;
            g.folders.clear();
        } else {
            g.folders.push((rev, folder));
        }
        self.cv.notify_all();
    }

    pub fn mark_drive(&self, drive: DriveId) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.revision += 1;
        let rev = g.revision;
        if g.drives.len() >= MAX_LOG {
            g.everything_rev = rev;
            g.drives.clear();
        } else {
            g.drives.push((rev, drive));
        }
        self.cv.notify_all();
    }

    pub fn close(&self) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.closed = true;
        self.cv.notify_all();
    }

    pub fn since(&self, rev: u64) -> Changes {
        let g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        Self::build(&g, rev)
    }

    pub fn wait(&self, rev: u64, longest: Duration) -> Changes {
        let deadline = Instant::now() + longest;
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            let c = Self::build(&g, rev);
            if !c.is_empty() || g.closed {
                return c;
            }
            let now = Instant::now();
            if now >= deadline {
                return c;
            }
            let (ng, _) = self.cv.wait_timeout(g, deadline - now).unwrap_or_else(|e| e.into_inner());
            g = ng;
        }
    }

    fn build(g: &LogInner, rev: u64) -> Changes {
        if rev == 0 || g.everything_rev > rev {
            return Changes {
                revision: g.revision,
                everything: true,
                folders: Vec::new(),
                drives: Vec::new(),
            };
        }
        if g.revision <= rev {
            return Changes {
                revision: g.revision,
                everything: false,
                folders: Vec::new(),
                drives: Vec::new(),
            };
        }
        let mut fset = HashSet::new();
        let mut folders = Vec::new();
        for &(r, fid) in &g.folders {
            if r > rev && fset.insert(fid) {
                folders.push(fid);
            }
        }
        let mut dset = HashSet::new();
        let mut drives = Vec::new();
        for &(r, did) in &g.drives {
            if r > rev && dset.insert(did) {
                drives.push(did);
            }
        }
        Changes { revision: g.revision, everything: false, folders, drives }
    }
}

struct WatchEntry {
    roots: Vec<PathBuf>,
    watcher: Option<DriveWatcher>,
}

/// Active real OS watch registrations per drive (`FSEvents` on macOS, `ReadDirectoryChangesW` on Windows).
/// Dropping an entry stops its thread and releases all OS handles for that drive immediately,
/// always outside the mutex so teardown can never deadlock.
#[derive(Default)]
pub(crate) struct WatchTable {
    watched: Mutex<HashMap<DriveId, WatchEntry>>,
}

impl WatchTable {
    /// Registers or updates watching for `drive`. Skips restarting if `roots` is unchanged and active.
    pub fn watch_with(
        &self,
        drive: DriveId,
        roots: Vec<PathBuf>,
        on_event: impl Fn(WatchEvent) + Send + 'static,
    ) {
        if roots.is_empty() {
            self.release(drive);
            return;
        }
        let old = {
            let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(cur) = g.get(&drive)
                && cur.roots == roots
                && cur.watcher.is_some()
            {
                return;
            }
            g.remove(&drive)
        };
        // Join/stop the previous watcher outside the lock.
        drop(old);
        let watcher = DriveWatcher::start(&roots, on_event);
        let replaced = {
            let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
            g.insert(drive, WatchEntry { roots, watcher })
        };
        drop(replaced);
    }

    pub fn release(&self, drive: DriveId) {
        let removed = {
            let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
            g.remove(&drive)
        };
        drop(removed);
    }

    #[allow(dead_code)]
    pub fn is_watched(&self, drive: DriveId) -> bool {
        let g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
        g.get(&drive).is_some_and(|e| e.watcher.is_some())
    }

    pub fn clear(&self) {
        let drained: Vec<_> = {
            let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
            g.drain().collect()
        };
        drop(drained);
    }
}

impl Drop for WatchTable {
    fn drop(&mut self) {
        self.clear();
    }
}
