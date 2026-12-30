//! The public calls. First commit: signatures only, every body answers `Error::NotFound` or an empty value.

use std::ffi::OsStr;
use std::path::Path;
use std::time::Duration;

use crate::types::*;

/// All lists of one app. Cloning gives a second handle to the same index.
#[derive(Clone)]
pub struct FileIndex {}

impl FileIndex {
    /// Opens the data folder (made when missing, readable only by this account) and loads the saved list of every
    /// drive. Damaged or old lists never fail this call: that drive then says [`ListState::NeedsScan`].
    /// Drives that are connected and have a list are watched from here on.
    ///
    /// Errors: [`Error::InUse`], [`Error::Io`].
    pub fn open(data_folder: &Path) -> Result<FileIndex> {
        let _ = data_folder;
        Ok(FileIndex {})
    }

    /// Adds a folder or a whole drive (`C:\`, `/Users/me`, `/Volumes/X`) and watches it. Does not scan: the drive
    /// says [`ListState::NeedsScan`], or [`ListState::NeedsCompare`] when its list was remembered. A root that
    /// exists already is fine and changes nothing; roots inside the new one are taken over by it.
    ///
    /// Errors: [`Error::AlreadyCovered`], [`Error::NotFound`] (no such folder), [`Error::Io`].
    pub fn add_root(&self, path: &Path) -> Result<DriveId> {
        let _ = path;
        Err(Error::NotFound)
    }

    /// Takes a root and everything below it out of the list. The files stay, of course. The drive stays listed
    /// when other roots are on it.
    pub fn remove_root(&self, path: &Path) -> Result<()> {
        let _ = path;
        Err(Error::NotFound)
    }

    /// Reads all roots of a drive in the background and compares them with the list, which stays usable and gets
    /// right folder by folder. The list is saved at the end. A scan of this drive that runs already is given back.
    ///
    /// Errors: [`Error::NotFound`], [`Error::NotConnected`].
    pub fn scan(&self, drive: DriveId, pace: Pace) -> Result<ScanHandle> {
        let _ = (drive, pace);
        Err(Error::NotFound)
    }

    /// A searcher for one search field.
    pub fn searcher(&self) -> Searcher {
        Searcher {}
    }

    /// The folder with this path, from the list alone. On Windows capital letters do not matter.
    pub fn folder(&self, path: &Path) -> Result<FolderId> {
        let _ = path;
        Err(Error::NotFound)
    }

    /// The path of a folder. For a drive that is not connected: where it was last.
    pub fn path(&self, folder: FolderId) -> Result<std::path::PathBuf> {
        let _ = folder;
        Err(Error::NotFound)
    }

    /// The content of a folder for a file window, from the list alone, with the sum of each folder in it. Works for
    /// drives that are not connected, too.
    pub fn children(&self, folder: FolderId) -> Result<Listing> {
        let _ = folder;
        Err(Error::NotFound)
    }

    /// The sum of all below a folder. Costs nothing: it is kept with every change. While the drive is
    /// [`ListState::Scanning`] for the first time it is what was found so far.
    pub fn folder_size(&self, folder: FolderId) -> Result<FolderSize> {
        let _ = folder;
        Err(Error::NotFound)
    }

    /// Lists any folder straight from the disk, also outside of all roots: for a file window that shows a place that
    /// is not in the list. Folders in it have size 0 and no `folder`. Waits for the disk.
    pub fn read_folder(&self, path: &Path) -> Result<Listing> {
        let _ = path;
        Err(Error::NotFound)
    }

    /// Reads one folder of the list again now, and all new folders in it. For the app's own copy, rename or delete, so
    /// that the window need not wait for the watcher. Waits for the disk.
    pub fn refresh(&self, folder: FolderId) -> Result<()> {
        let _ = folder;
        Err(Error::NotFound)
    }

    /// What changed since `revision` (from the last [`Changes`]; 0 at the start, which answers `everything`).
    /// Does not wait.
    pub fn changes(&self, revision: u64) -> Changes {
        let _ = revision;
        Changes::default()
    }

    /// Like [`FileIndex::changes`], but waits until there is something or `longest` is over. No work while it waits.
    pub fn wait_changes(&self, revision: u64, longest: Duration) -> Changes {
        let _ = longest;
        self.changes(revision)
    }

    /// All connected drives and all remembered ones. Asks the system for free space, so call it from a worker.
    pub fn drives(&self) -> Vec<DriveInfo> {
        Vec::new()
    }

    /// Looks which drives came and went. Call it when the system says so (`DBT_DEVICEARRIVAL`,
    /// `DBT_DEVICEREMOVECOMPLETE`; on the Mac a mount notice). On Windows `device_message` does it for you.
    pub fn refresh_drives(&self) -> DriveEvents {
        DriveEvents::default()
    }

    /// Lets go of a drive at once: stops its scan, closes every handle on it, and waits until that is done. The list
    /// stays and can be searched. For "Safely remove". Nothing is opened on it again before
    /// [`FileIndex::resume_drive`], or until it was gone and is back.
    pub fn release_drive(&self, drive: DriveId) -> Result<()> {
        let _ = drive;
        Err(Error::NotFound)
    }

    /// Watches a drive again after [`FileIndex::release_drive`], when the removal did not take place.
    pub fn resume_drive(&self, drive: DriveId) -> Result<()> {
        let _ = drive;
        Err(Error::NotFound)
    }

    /// Windows: tells the index which window of the app gets `WM_DEVICECHANGE` (its `HWND` as a number). From then on
    /// the system asks this window before it removes a drive that is watched. Hand every such message to
    /// [`FileIndex::device_message`]. 0 ends it; call that before the window is destroyed. Elsewhere: does nothing.
    pub fn set_device_window(&self, window: isize) {
        let _ = window;
    }

    /// Windows: the answer to `WM_DEVICECHANGE`, from the window procedure of the window of
    /// [`FileIndex::set_device_window`]. `DBT_DEVICEQUERYREMOVE` lets the drive go before it returns, the failed and the
    /// finished removal and a new drive are handled, too. Return `TRUE` to Windows in every case. Elsewhere: `None`.
    ///
    /// # Safety
    /// `wparam` and `lparam` must be those of the `WM_DEVICECHANGE` message that is being handled right now: `lparam`
    /// is used as a pointer.
    #[allow(unsafe_code)]
    pub unsafe fn device_message(&self, wparam: usize, lparam: isize) -> Option<DriveEvents> {
        let _ = (wparam, lparam);
        None
    }

    /// Forgets a drive: its list goes from the memory and from the data folder, at once. If it is connected it is
    /// [`ListState::NotIndexed`] afterwards.
    pub fn forget_drive(&self, drive: DriveId) -> Result<()> {
        let _ = drive;
        Err(Error::NotFound)
    }

    /// Saves the lists that changed. Happens by itself after a scan, when a drive goes, and in `close`.
    pub fn save(&self) -> Result<()> {
        Ok(())
    }

    /// Ends searches, scans and watching, waits for their threads and saves. Other clones answer
    /// [`Error::Cancelled`] or an empty value afterwards. Without this call nothing is saved, and the next start
    /// compares again.
    pub fn close(&self) -> Result<()> {
        Ok(())
    }
}

/// For one search field. A new `search` ends the one that still runs on the same searcher (or a clone of it).
#[derive(Clone)]
pub struct Searcher {}

impl Searcher {
    /// Searches all lists. Waits for the result, so call it from a worker thread, once for each key.
    ///
    /// `text`: words in any order, each must be in the name or in the name of a folder above. `"exact words"`,
    /// `*.apk`, `img_??.jpg`, `>1GB`, `<10MB`, `in:E:`, `in:"D:\My films"`. Capital letters do not matter, and neither
    /// does how a sign is stored (NFC, NFD, nukta letters). Letters without an accent also find those with one, not the
    /// other way round. Empty text: everything that `filter` lets through.
    ///
    /// Errors: [`Error::Cancelled`] when a newer search began: throw the answer away.
    pub fn search(&self, text: &str, filter: &Filter, limit: usize) -> Result<SearchResult> {
        let _ = (text, filter, limit);
        Err(Error::Cancelled)
    }

    /// Ends the running search, for example when the field is emptied.
    pub fn cancel(&self) {}
}

/// A scan in the background. Dropping the handle does not stop it.
#[derive(Clone)]
pub struct ScanHandle {}

impl ScanHandle {
    pub fn progress(&self) -> ScanProgress {
        ScanProgress::default()
    }

    /// Stops it soon (after the folders being read now). What was found stays.
    pub fn cancel(&self) {}

    /// Waits for the end. Errors: [`Error::Cancelled`], [`Error::NotConnected`] (drive pulled out).
    pub fn wait(&self) -> Result<ScanProgress> {
        Ok(self.progress())
    }
}

/// The name for the screen: hidden signs that turn the direction of writing (they can make `...gpj.exe` look like a
/// picture) are shown as `[U+202E]`, parts that are not Unicode as `\u{FFFD}`.
pub fn display_name(name: &OsStr) -> String {
    name.to_string_lossy().into_owned()
}

/// The kind of a file by its real ending. `None`: none of the buttons.
pub fn kind_of(name: &OsStr) -> Option<Kind> {
    let _ = name;
    None
}
