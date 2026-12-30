//! The public data types. All of them are plain values: they hold no lock and no handle.

use std::ffi::OsString;
use std::fmt;
use std::path::PathBuf;
use std::time::Duration;

/// A drive (a volume), known by its own number and never by its letter or mount folder. Stable between
/// two starts of the program and when the drive comes back under another letter.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct DriveId(pub u64);

/// A folder in the list. Cheap to copy and to keep: once the folder is deleted, every call with it answers
/// [`Error::NotFound`], also when its place in memory was used again. Valid until the index is closed.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct FolderId {
    pub drive: DriveId,
    pub(crate) slot: u32,
    pub(crate) stamp: u32,
}

/// What can go wrong. The text of an error never contains a file name or a path.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum Error {
    /// The folder, root or drive is not in the list (or not any more).
    NotFound,
    /// A newer search, `ScanHandle::cancel` or `close` ended the work.
    Cancelled,
    /// The drive is remembered but not connected, or it was let go with `release_drive`.
    NotConnected,
    /// `add_root` with a folder that lies inside a root that exists already.
    AlreadyCovered,
    /// Another `FileIndex` (also of another program) has this data folder open.
    InUse,
    /// The system answered with an error.
    Io(std::io::ErrorKind),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::NotFound => f.write_str("not in the list"),
            Error::Cancelled => f.write_str("cancelled"),
            Error::NotConnected => f.write_str("the drive is not connected"),
            Error::AlreadyCovered => f.write_str("a root covers this folder already"),
            Error::InUse => f.write_str("the data folder is in use"),
            Error::Io(kind) => write!(f, "system error: {kind}"),
        }
    }
}

impl std::error::Error for Error {}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Error::Io(e.kind())
    }
}

pub type Result<T> = std::result::Result<T, Error>;

/// What the system says about a file or folder.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Attributes(pub(crate) u16);

impl Attributes {
    pub fn is_folder(self) -> bool {
        self.has(crate::store::DIR)
    }
    /// Hidden by attribute (Windows, Finder) or by a leading dot (not on Windows).
    pub fn is_hidden(self) -> bool {
        self.has(crate::store::HIDDEN)
    }
    pub fn is_system(self) -> bool {
        self.has(crate::store::SYSTEM)
    }
    pub fn is_read_only(self) -> bool {
        self.has(crate::store::READ_ONLY)
    }
    /// A symbolic link, junction or mount point: listed, never followed, size 0.
    pub fn is_link(self) -> bool {
        self.has(crate::store::LINK)
    }
    /// The content is only in the cloud (OneDrive, iCloud). Opening it would download it.
    pub fn is_cloud_only(self) -> bool {
        self.has(crate::store::CLOUD)
    }
    /// The file has more than one name. Only known on macOS: Windows tells it only when the file is opened.
    pub fn has_other_names(self) -> bool {
        self.has(crate::store::HARD_LINK)
    }
    /// A folder that the system did not let us read.
    pub fn is_denied(self) -> bool {
        self.has(crate::store::DENIED)
    }
    fn has(self, bit: u16) -> bool {
        self.0 & bit != 0
    }
}

/// The sum of everything below a folder.
///
/// **What counts:** every name with its full (logical) size, as the lists of Explorer and Finder show it. A file
/// with several hard links counts once per name, an APFS clone with its full size, a file that is only in the
/// cloud with the size it would have. Links, junctions and other drives mounted inside count 0.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FolderSize {
    pub bytes: u64,
    pub files: u64,
    pub folders: u64,
}

/// One row of a file window.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    /// Exactly the name on the disk, also when it is not valid Unicode. For the screen: [`crate::display_name`].
    pub name: OsString,
    /// Set for folders that can be entered (not for links).
    pub folder: Option<FolderId>,
    /// For a file its size, for a folder the sum of all below it.
    pub size: u64,
    /// For a folder: files and folders below it, all levels. For a file: 0.
    pub files: u64,
    pub folders: u64,
    /// Seconds since 1970 (UTC); 0 when unknown.
    pub modified: i64,
    pub created: i64,
    pub attributes: Attributes,
}

/// The content of one folder.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Listing {
    /// Not set when the listing came straight from the disk (`read_folder`).
    pub folder: Option<FolderId>,
    /// `None` for a root.
    pub parent: Option<FolderId>,
    pub path: PathBuf,
    /// In the order of the disk: the caller sorts.
    pub entries: Vec<Entry>,
    /// `false` while the folder itself was not read yet (scan still running).
    pub read: bool,
}

/// Which letters of the search are found where. The order of the values is the order of the results.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
#[repr(u8)]
pub enum MatchClass {
    /// The whole name, with or without its ending.
    WholeName = 0,
    NameStart = 1,
    /// Every word of the search starts a word of the name.
    WordStart = 2,
    Anywhere = 3,
    /// At least one word is only in the name of a folder above.
    InFolder = 4,
}

/// The kinds of the buttons above the results. Decided by the real ending of the name.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum Kind {
    Photos,
    Films,
    Music,
    Documents,
    Apks,
    Archives,
    Folders,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Sort {
    /// Best match first ([`MatchClass`], then the person's folders before those of the system, then short names).
    #[default]
    Best,
    Name,
    Size,
    Modified,
}

/// What a search is limited to. `Filter::default()` limits nothing but leaves out system files.
#[derive(Clone, Debug, Default)]
pub struct Filter {
    pub drive: Option<DriveId>,
    /// Only below this folder.
    pub inside: Option<FolderId>,
    pub kind: Option<Kind>,
    /// Without the dot, for example `["apk", "tar.gz"]`. Empty: all. Only files.
    pub endings: Vec<String>,
    /// Both ends count. With a size limit only files are found.
    pub min_size: Option<u64>,
    pub max_size: Option<u64>,
    /// Also files of the system (`C:\Windows`, `/System`, `Library`, recycle bin ...).
    pub show_system: bool,
    /// Leave out drives that are remembered but not connected.
    pub only_connected: bool,
    pub sort: Sort,
    /// Turns the order round. Not used for `Sort::Best`.
    pub descending: bool,
}

/// One result.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hit {
    pub name: OsString,
    /// The folder it is in. For a drive that is not connected: where it was last.
    pub place: PathBuf,
    pub parent: Option<FolderId>,
    /// Set when the result is itself a folder.
    pub folder: Option<FolderId>,
    pub drive: DriveId,
    pub connected: bool,
    /// For a folder the sum of all below it.
    pub size: u64,
    pub modified: i64,
    pub attributes: Attributes,
    pub class: MatchClass,
}

impl Hit {
    pub fn path(&self) -> PathBuf {
        self.place.join(&self.name)
    }
}

#[derive(Clone, Debug, Default)]
pub struct SearchResult {
    /// At most `limit`.
    pub hits: Vec<Hit>,
    /// All that match, also beyond `limit`.
    pub total: u64,
    pub took: Duration,
}

/// The kind of disk. It decides how many readers a scan uses.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Medium {
    /// Turns: one reader.
    HardDisk,
    /// Several readers.
    Ssd,
    /// The system does not say: one reader, a second one when that proves faster.
    #[default]
    Unknown,
}

/// What the list of a drive is worth at the moment.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ListState {
    /// The drive has no root in this index: it is only shown because it is connected.
    NotIndexed,
    /// No usable list: never scanned, or the saved list was damaged or of an old version. Call `scan`.
    NeedsScan,
    /// Usable, but changes may have been missed. Call `scan` (quiet).
    NeedsCompare,
    /// A scan runs. The list can be searched all the time.
    Scanning { files: u64, folders: u64 },
    /// Right, and kept right by watching.
    Ready,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DriveInfo {
    pub id: DriveId,
    pub label: String,
    /// Where it is now, for example `E:\`. `None`: not connected.
    pub mount: Option<PathBuf>,
    /// Where it was last.
    pub last_mount: PathBuf,
    pub file_system: String,
    pub total_bytes: u64,
    /// `None` when not connected.
    pub free_bytes: Option<u64>,
    pub medium: Medium,
    /// Can be unplugged.
    pub removable: bool,
    /// Network share (SMB, NFS, WebDAV). Added only by hand, never automatically scanned.
    pub network: bool,
    /// Letter given, but the drive cannot be read (BitLocker not opened, no card in the reader).
    pub locked: bool,
    pub list: ListState,
    pub roots: Vec<PathBuf>,
    pub files: u64,
    pub folders: u64,
    /// Seconds since 1970 of the last complete scan; 0: never.
    pub scanned: i64,
}

/// What `refresh_drives` found.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct DriveEvents {
    /// Came back or are new. A remembered drive is being watched again; call `scan` for it. A new one: `add_root`.
    pub connected: Vec<DriveId>,
    pub disconnected: Vec<DriveId>,
}

/// What changed since a revision.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Changes {
    /// Give this to the next call.
    pub revision: u64,
    /// Too much changed to name it all (a scan, for example): read again whatever is on the screen.
    pub everything: bool,
    /// Folders whose direct content changed. The sums of all folders above them may have changed too.
    pub folders: Vec<FolderId>,
    /// Drives that came, went, or changed their [`ListState`].
    pub drives: Vec<DriveId>,
}

impl Changes {
    pub fn is_empty(&self) -> bool {
        !self.everything && self.folders.is_empty() && self.drives.is_empty()
    }
}

/// Numbers of a scan, at any time.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct ScanProgress {
    pub files: u64,
    pub folders: u64,
    /// Folders the system did not let us read.
    pub denied: u64,
    pub finished: bool,
}

/// How thorough a scan disturbs others.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Pace {
    /// As fast as the disk allows: the first scan, or the person waits for it.
    #[default]
    Fast,
    /// Behind a list that is already on the screen: at most two readers.
    Quiet,
}
