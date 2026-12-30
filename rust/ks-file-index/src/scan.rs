//! Background scanner with adaptive concurrency (`HardDisk`: 1 reader, `Ssd`: up to 4, `Unknown`: 1–2).

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use crate::types::{Medium, Pace, ScanProgress};

/// Shared cancellation and progress state for one running scan.
#[derive(Default)]
pub(crate) struct ScanState {
    pub cancel: AtomicBool,
    pub files: AtomicU64,
    pub folders: AtomicU64,
    pub denied: AtomicU64,
    pub finished: AtomicBool,
    pub disconnected: AtomicBool,
    pub done_cond: (Mutex<bool>, std::sync::Condvar),
}

impl ScanState {
    pub fn snapshot(&self) -> ScanProgress {
        ScanProgress {
            files: self.files.load(Ordering::Relaxed),
            folders: self.folders.load(Ordering::Relaxed),
            denied: self.denied.load(Ordering::Relaxed),
            finished: self.finished.load(Ordering::Acquire),
        }
    }

    pub fn finish(&self, disconnected: bool) {
        if disconnected {
            self.disconnected.store(true, Ordering::Release);
        }
        self.finished.store(true, Ordering::Release);
        let (lock, cv) = &self.done_cond;
        let mut done = lock.lock().unwrap_or_else(|e| e.into_inner());
        *done = true;
        cv.notify_all();
    }

    pub fn wait(&self) {
        let (lock, cv) = &self.done_cond;
        let mut done = lock.lock().unwrap_or_else(|e| e.into_inner());
        while !*done {
            done = cv.wait(done).unwrap_or_else(|e| e.into_inner());
        }
    }
}

pub(crate) fn reader_count(medium: Medium, pace: Pace) -> usize {
    match (medium, pace) {
        (Medium::HardDisk, _) => 1,
        (Medium::Ssd, Pace::Fast) => 4,
        (Medium::Ssd, Pace::Quiet) => 2,
        (Medium::Unknown, Pace::Fast) => 2,
        (Medium::Unknown, Pace::Quiet) => 1,
    }
}

/// Work queue item: a directory slot to read from disk.
pub(crate) struct WorkItem {
    pub slot: u32,
    pub stamp: u32,
    pub path: PathBuf,
}

/// Simple shared work queue for parallel folder reading without holding the store lock during disk I/O.
pub(crate) struct WorkQueue {
    inner: Mutex<QueueInner>,
    cv: std::sync::Condvar,
}

struct QueueInner {
    items: VecDeque<WorkItem>,
    active: usize,
    closed: bool,
}

impl WorkQueue {
    pub fn new(initial: Vec<WorkItem>) -> Self {
        Self {
            inner: Mutex::new(QueueInner { items: VecDeque::from(initial), active: 0, closed: false }),
            cv: std::sync::Condvar::new(),
        }
    }

    pub fn pop(&self, cancel: &AtomicBool) -> Option<WorkItem> {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if cancel.load(Ordering::Relaxed) || g.closed {
                return None;
            }
            if let Some(item) = g.items.pop_front() {
                g.active += 1;
                return Some(item);
            }
            if g.active == 0 {
                g.closed = true;
                self.cv.notify_all();
                return None;
            }
            g = self.cv.wait(g).unwrap_or_else(|e| e.into_inner());
        }
    }

    pub fn complete(&self, more: Vec<WorkItem>) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.active = g.active.saturating_sub(1);
        for item in more {
            g.items.push_back(item);
        }
        if g.items.is_empty() && g.active == 0 {
            g.closed = true;
        }
        self.cv.notify_all();
    }

    pub fn stop(&self) {
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.closed = true;
        g.items.clear();
        self.cv.notify_all();
    }
}

pub(crate) fn is_disconnect_error(err: &std::io::Error) -> bool {
    #[cfg(windows)]
    {
        matches!(err.raw_os_error(), Some(15 | 21 | 55 | 1167 | 433))
    }
    #[cfg(unix)]
    {
        matches!(err.raw_os_error(), Some(5 | 6 | 19 | 57)) // EIO, ENXIO, ENODEV, ENOTCONN
    }
}

pub(crate) fn new_state() -> Arc<ScanState> {
    Arc::new(ScanState::default())
}
