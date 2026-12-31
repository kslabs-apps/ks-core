//! Platform layer: the only module in `ks-file-index` allowed to use `unsafe`.
//!
//! All system calls are declared by hand (zero external dependencies). Never opens a file for reading,
//! never follows symlinks/junctions, and never hydrates cloud-only placeholders.

#![allow(unsafe_code)]

use std::path::{Path, PathBuf};

use crate::types::{DriveId, Medium};

#[derive(Clone, Debug)]
pub(crate) struct VolumeInfo {
    pub id: DriveId,
    pub label: String,
    pub mount: PathBuf,
    pub file_system: String,
    pub total_bytes: u64,
    pub free_bytes: u64,
    pub medium: Medium,
    pub removable: bool,
    pub network: bool,
    pub locked: bool,
}

#[derive(Debug)]
pub(crate) enum WatchEvent {
    /// Specific file or folder paths reported as created, removed, renamed, or changed.
    Paths(Vec<PathBuf>),
    /// Coalesced, overflow, root-changed, or unmount event: compare/rescan the watched roots.
    Rescan,
}

#[cfg(unix)]
mod unix;
#[cfg(windows)]
mod windows;

#[cfg(unix)]
pub(crate) use unix::{DriveWatcher, list_folder, list_volumes, lock_data_dir, volume_for};
#[cfg(windows)]
pub(crate) use windows::{DriveWatcher, list_folder, list_volumes, lock_data_dir, volume_for};

/// Ensures a folder's path is valid on disk and returns whether it exists.
#[allow(dead_code)]
pub(crate) fn is_directory(path: &Path) -> bool {
    std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_dir())
}
