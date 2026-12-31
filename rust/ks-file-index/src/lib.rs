//! `ks-file-index`: names, places, sizes and dates of all files of a drive, in memory, searched in milliseconds.
//!
//! No window, no network, no log of names, no third-party dependency (reuses `ks-utility` for SHA-256). It never opens a file, never writes on a drive it lists
//! (only into its own data folder), never follows a link and never makes a cloud service download anything.
//!
//! # In short
//! ```no_run
//! use ks_file_index::{FileIndex, Filter, Pace};
//! # fn main() -> ks_file_index::Result<()> {
//! let index = FileIndex::open("data folder of the app".as_ref())?; // saved lists are usable at once
//! let drive = index.add_root(r"C:\".as_ref())?;
//! let scan = index.scan(drive, Pace::Quiet)?;      // runs in the background, results at once
//!
//! let searcher = index.searcher();                 // one for each search field
//! let found = searcher.search("wedding 2019 >1GB", &Filter::default(), 200)?;
//!
//! let root = index.folder(r"C:\".as_ref())?;
//! let rows = index.children(root)?;                // with the sum of each folder
//! scan.wait()?;
//! index.close()?;                                  // stops everything and saves
//! # Ok(()) }
//! ```
//!
//! # Threads
//! [`FileIndex`] and [`Searcher`] can be cloned and used from every thread. No call does work on the disk under a lock
//! that a search needs. `search`, `children`, `folder_size` and `changes` are fast enough for a worker thread of
//! a window; do not call them from the drawing thread, a write may hold them up for some milliseconds.

#![deny(unsafe_code)]

mod index;
mod name;
mod platform;
mod query;
mod save;
mod scan;
mod search;
mod store;
mod tables;
mod types;
mod watch;

pub use index::{FileIndex, ScanHandle, Searcher, display_name, kind_of};
pub use types::*;
