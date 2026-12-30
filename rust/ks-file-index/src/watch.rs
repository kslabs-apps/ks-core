//! Change notification tracking and safe drive release.
//!
//! Keeps revision numbers, dirty folder sets, and dirty drive sets. Callers wait on [`ChangeLog::wait`]
//! with zero CPU use at rest. On release (`release_drive` / `DBT_DEVICEQUERYREMOVE`), all watch
//! registrations for that drive are dropped immediately so "Safely Remove Hardware" succeeds.

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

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

/// Active watch registrations per drive. Dropping an entry releases all handles for that drive.
#[derive(Default)]
pub(crate) struct WatchTable {
    watched: Mutex<HashMap<DriveId, Vec<PathBuf>>>,
}

impl WatchTable {
    pub fn watch(&self, drive: DriveId, roots: Vec<PathBuf>) {
        let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
        g.insert(drive, roots);
    }

    pub fn release(&self, drive: DriveId) {
        let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
        g.remove(&drive);
    }

    #[allow(dead_code)]
    pub fn is_watched(&self, drive: DriveId) -> bool {
        let g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
        g.contains_key(&drive)
    }

    pub fn clear(&self) {
        let mut g = self.watched.lock().unwrap_or_else(|e| e.into_inner());
        g.clear();
    }
}
