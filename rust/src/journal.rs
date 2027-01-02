//! Privacy-first local issue ledger (`D113/D114`, Spec 96).
//!
//! Zero-network, standard-library-only ledger stored inside `<app_data_dir>/ledger/`
//! as two strict JSONL files:
//!
//! 1. **`fault-journal.jsonl`** ([`FaultJournal`]):
//!    - Records only fixed [`EventCode`] values, counts, and optional anonymized [`DurationBucket`]s.
//!    - **15-day rolling prune** ([`MAX_AGE_DAYS`] = 15, [`MAX_AGE_SECS`]).
//!    - **5 MiB cap** ([`MAX_BYTES`], oldest dropped first).
//!    - **Nothing private**: zero paths, zero filenames, zero amounts, zero free text, zero PII.
//!      Lines with unknown keys, invalid codes, or extra fields are silently dropped on decode.
//!    - **Off switch**: when `enabled == false`, nothing is recorded.
//!
//! 2. **`user-notes.jsonl`** ([`UserNotesJournal`]):
//!    - Stores user-entered notes with [`NoteKind`] (`Bug | UxPolish | Idea`),
//!      [`NoteStatus`] (`Open | Harvested`), and auto-tagged `app` / `version` / `platform` / `screen_id`.
//!    - **Never auto-pruned before harvest-ack**: `Open` entries survive indefinitely past 15 days
//!      until explicitly marked `Harvested` via [`UserNotesJournal::harvest_ack`].

use std::fmt::Write as _;
use std::fs::{self, OpenOptions};
use std::io::{self, Write as _};
use std::path::{Path, PathBuf};

use crate::atomic::write_atomic;

/// Subdirectory under `<app_data_dir>` holding the ledger JSONL files.
pub const LEDGER_DIR_NAME: &str = "ledger";
/// Filename for auto-caught fault telemetry.
pub const FAULT_JOURNAL_FILE: &str = "fault-journal.jsonl";
/// Filename for offline user-submitted issue/idea notes.
pub const USER_NOTES_FILE: &str = "user-notes.jsonl";

/// Maximum age in days for `fault-journal.jsonl` entries (`D113`).
pub const MAX_AGE_DAYS: i64 = 15;
/// Maximum age in seconds for `fault-journal.jsonl` entries (`15 * 24 * 60 * 60`).
pub const MAX_AGE_SECS: i64 = MAX_AGE_DAYS * 24 * 60 * 60;
/// Maximum encoded size in bytes for `fault-journal.jsonl` (`5 MiB`).
pub const MAX_BYTES: usize = 5 * 1024 * 1024;

/// Returns `<app_data_dir>/ledger`.
pub fn ledger_dir(app_data_dir: &Path) -> PathBuf {
    app_data_dir.join(LEDGER_DIR_NAME)
}

/// Fixed, privacy-safe event codes accepted by [`FaultJournal`].
///
/// Includes the proven `D113/D114` Kosh Explorer codes plus shared Spec 96 fault codes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum EventCode {
    OpDiskFull,
    OpDriveRemoved,
    OpVerifyMismatch,
    OpSourceChanged,
    OpPermissionDenied,
    OpInUse,
    OpLinkNotPermitted,
    OpAppExecLinkSkipped,
    OpCloudHydrateDeclined,
    OpReadOnlyDeclined,
    OpRecycleUnavailable,
    OpInvalidName,
    ShellHelperTimeout,
    ShellHelperCrashed,
    ShellHelperInvalidResponse,
    WatchQueryRemoveReleased,
    WatchOverflowRescan,
    SettingsRecovered,
    IndexRecovered,
    SlowOpen,
    DbLockRetry,
    DecodeFallback,
}

impl EventCode {
    pub const fn as_str(self) -> &'static str {
        match self {
            EventCode::OpDiskFull => "OP_DISK_FULL",
            EventCode::OpDriveRemoved => "OP_DRIVE_REMOVED",
            EventCode::OpVerifyMismatch => "OP_VERIFY_MISMATCH",
            EventCode::OpSourceChanged => "OP_SOURCE_CHANGED",
            EventCode::OpPermissionDenied => "OP_PERMISSION_DENIED",
            EventCode::OpInUse => "OP_IN_USE",
            EventCode::OpLinkNotPermitted => "OP_LINK_NOT_PERMITTED",
            EventCode::OpAppExecLinkSkipped => "OP_APP_EXEC_LINK_SKIPPED",
            EventCode::OpCloudHydrateDeclined => "OP_CLOUD_HYDRATE_DECLINED",
            EventCode::OpReadOnlyDeclined => "OP_READ_ONLY_DECLINED",
            EventCode::OpRecycleUnavailable => "OP_RECYCLE_UNAVAILABLE",
            EventCode::OpInvalidName => "OP_INVALID_NAME",
            EventCode::ShellHelperTimeout => "SHELL_HELPER_TIMEOUT",
            EventCode::ShellHelperCrashed => "SHELL_HELPER_CRASHED",
            EventCode::ShellHelperInvalidResponse => "SHELL_HELPER_INVALID_RESPONSE",
            EventCode::WatchQueryRemoveReleased => "WATCH_QUERY_REMOVE_RELEASED",
            EventCode::WatchOverflowRescan => "WATCH_OVERFLOW_RESCAN",
            EventCode::SettingsRecovered => "SETTINGS_RECOVERED",
            EventCode::IndexRecovered => "INDEX_RECOVERED",
            EventCode::SlowOpen => "SLOW_OPEN_MS",
            EventCode::DbLockRetry => "DB_LOCK_RETRY",
            EventCode::DecodeFallback => "DECODE_FALLBACK",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "OP_DISK_FULL" => EventCode::OpDiskFull,
            "OP_DRIVE_REMOVED" => EventCode::OpDriveRemoved,
            "OP_VERIFY_MISMATCH" => EventCode::OpVerifyMismatch,
            "OP_SOURCE_CHANGED" => EventCode::OpSourceChanged,
            "OP_PERMISSION_DENIED" => EventCode::OpPermissionDenied,
            "OP_IN_USE" => EventCode::OpInUse,
            "OP_LINK_NOT_PERMITTED" => EventCode::OpLinkNotPermitted,
            "OP_APP_EXEC_LINK_SKIPPED" => EventCode::OpAppExecLinkSkipped,
            "OP_CLOUD_HYDRATE_DECLINED" => EventCode::OpCloudHydrateDeclined,
            "OP_READ_ONLY_DECLINED" => EventCode::OpReadOnlyDeclined,
            "OP_RECYCLE_UNAVAILABLE" => EventCode::OpRecycleUnavailable,
            "OP_INVALID_NAME" => EventCode::OpInvalidName,
            "SHELL_HELPER_TIMEOUT" => EventCode::ShellHelperTimeout,
            "SHELL_HELPER_CRASHED" => EventCode::ShellHelperCrashed,
            "SHELL_HELPER_INVALID_RESPONSE" => EventCode::ShellHelperInvalidResponse,
            "WATCH_QUERY_REMOVE_RELEASED" => EventCode::WatchQueryRemoveReleased,
            "WATCH_OVERFLOW_RESCAN" => EventCode::WatchOverflowRescan,
            "SETTINGS_RECOVERED" => EventCode::SettingsRecovered,
            "INDEX_RECOVERED" => EventCode::IndexRecovered,
            "SLOW_OPEN_MS" => EventCode::SlowOpen,
            "DB_LOCK_RETRY" => EventCode::DbLockRetry,
            "DECODE_FALLBACK" => EventCode::DecodeFallback,
            _ => return None,
        })
    }
}

/// Anonymized coarse duration buckets so raw timings never leak file sizes or device fingerprints.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum DurationBucket {
    Lt100Ms,
    Ms100To500,
    Ms500To2000,
    Ms2000To10000,
    Gte10000Ms,
}

impl DurationBucket {
    pub const fn from_ms(ms: u64) -> Self {
        if ms < 100 {
            DurationBucket::Lt100Ms
        } else if ms < 500 {
            DurationBucket::Ms100To500
        } else if ms < 2_000 {
            DurationBucket::Ms500To2000
        } else if ms < 10_000 {
            DurationBucket::Ms2000To10000
        } else {
            DurationBucket::Gte10000Ms
        }
    }

    pub const fn as_str(self) -> &'static str {
        match self {
            DurationBucket::Lt100Ms => "LT_100_MS",
            DurationBucket::Ms100To500 => "MS_100_500",
            DurationBucket::Ms500To2000 => "MS_500_2000",
            DurationBucket::Ms2000To10000 => "MS_2000_10000",
            DurationBucket::Gte10000Ms => "GTE_10000_MS",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "LT_100_MS" => DurationBucket::Lt100Ms,
            "MS_100_500" => DurationBucket::Ms100To500,
            "MS_500_2000" => DurationBucket::Ms500To2000,
            "MS_2000_10000" => DurationBucket::Ms2000To10000,
            "GTE_10000_MS" => DurationBucket::Gte10000Ms,
            _ => return None,
        })
    }
}

/// One anonymized entry in `fault-journal.jsonl`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FaultEntry {
    pub timestamp: i64,
    pub code: EventCode,
    pub count: u32,
    pub bucket: Option<DurationBucket>,
}

impl FaultEntry {
    fn encode_into(&self, out: &mut String) {
        out.push_str("{\"ts\":");
        let _ = write!(out, "{}", self.timestamp);
        out.push_str(",\"code\":\"");
        out.push_str(self.code.as_str());
        out.push_str("\",\"count\":");
        let _ = write!(out, "{}", self.count);
        if let Some(bucket) = self.bucket {
            out.push_str(",\"bucket\":\"");
            out.push_str(bucket.as_str());
            out.push('"');
        }
        out.push_str("}\n");
    }

    fn encoded_len(&self) -> usize {
        // {"ts":<ts>,"code":"<code>","count":<cnt>}\n
        let mut len = 6 + i64_dec_len(self.timestamp) + 9 + self.code.as_str().len() + 10 + u32_dec_len(self.count) + 2;
        if let Some(bucket) = self.bucket {
            // ,"bucket":"<bucket>"
            len += 11 + bucket.as_str().len() + 1;
        }
        len
    }

    fn decode_line(line: &str) -> Option<Self> {
        let pairs = parse_flat_json_object(line)?;
        let mut ts: Option<i64> = None;
        let mut code: Option<EventCode> = None;
        let mut count: Option<u32> = None;
        let mut bucket: Option<DurationBucket> = None;

        for (k, v) in pairs {
            match k.as_str() {
                "ts" => {
                    if ts.is_some() {
                        return None;
                    }
                    ts = Some(v.as_i64()?);
                }
                "code" => {
                    if code.is_some() {
                        return None;
                    }
                    code = Some(EventCode::parse(v.as_str()?)?);
                }
                "count" => {
                    if count.is_some() {
                        return None;
                    }
                    let n = v.as_i64()?;
                    count = Some(u32::try_from(n).ok()?);
                }
                "bucket" => {
                    if bucket.is_some() {
                        return None;
                    }
                    bucket = Some(DurationBucket::parse(v.as_str()?)?);
                }
                // Reject any unknown key so paths, filenames, amounts, free text, or PII
                // can never enter the fault journal.
                _ => return None,
            }
        }

        Some(FaultEntry {
            timestamp: ts?,
            code: code?,
            count: count?,
            bucket,
        })
    }
}

/// Rolling, privacy-first fault telemetry journal (`fault-journal.jsonl`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FaultJournal {
    pub enabled: bool,
    pub entries: Vec<FaultEntry>,
}

impl Default for FaultJournal {
    fn default() -> Self {
        Self {
            enabled: true,
            entries: Vec::new(),
        }
    }
}

impl FaultJournal {
    pub fn record(&mut self, now_secs: i64, code: EventCode) {
        self.record_with_bucket(now_secs, code, None);
    }

    pub fn record_with_duration_ms(&mut self, now_secs: i64, code: EventCode, duration_ms: u64) {
        self.record_with_bucket(now_secs, code, Some(DurationBucket::from_ms(duration_ms)));
    }

    pub fn record_with_bucket(&mut self, now_secs: i64, code: EventCode, bucket: Option<DurationBucket>) {
        if !self.enabled {
            return;
        }
        self.entries.push(FaultEntry {
            timestamp: now_secs,
            code,
            count: 1,
            bucket,
        });
        self.prune(now_secs);
    }

    /// Applies the 15-day rolling age cutoff and the 5 MiB size cap (oldest entries dropped first).
    pub fn prune(&mut self, now_secs: i64) {
        let cutoff = now_secs.saturating_sub(MAX_AGE_SECS);
        self.entries.retain(|e| e.timestamp >= cutoff);

        let mut total_bytes: usize = self.entries.iter().map(FaultEntry::encoded_len).sum();
        let mut drop_count = 0usize;
        while total_bytes > MAX_BYTES && drop_count < self.entries.len() {
            total_bytes = total_bytes.saturating_sub(self.entries[drop_count].encoded_len());
            drop_count += 1;
        }
        if drop_count > 0 {
            self.entries.drain(0..drop_count);
        }
    }

    pub fn encode_jsonl(&self) -> String {
        let mut out = String::new();
        for e in &self.entries {
            e.encode_into(&mut out);
        }
        out
    }

    /// Strictly parses JSONL lines with only known keys and valid [`EventCode`] / [`DurationBucket`]
    /// values. Anything else is silently dropped, then pruned to 15 days and 5 MiB.
    pub fn decode_jsonl(raw: &str, now_secs: i64) -> Self {
        Self::decode_jsonl_bytes(raw.as_bytes(), now_secs)
    }

    /// Splits bytes on `\n` and decodes each line with strict UTF-8, silently dropping invalid-UTF-8
    /// or malformed lines so one damaged byte never blocks reading valid entries.
    fn decode_jsonl_bytes(raw: &[u8], now_secs: i64) -> Self {
        let mut j = Self::default();
        for raw_line in split_raw_lines(raw) {
            let Ok(text) = std::str::from_utf8(raw_line) else {
                continue;
            };
            let trimmed = text.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Some(entry) = FaultEntry::decode_line(trimmed) {
                j.entries.push(entry);
            }
        }
        j.prune(now_secs);
        j
    }

    /// Loads `<dir>/fault-journal.jsonl`, returning an empty enabled journal if absent.
    pub fn load(dir: &Path, now_secs: i64) -> io::Result<Self> {
        let path = dir.join(FAULT_JOURNAL_FILE);
        match fs::read(path) {
            Ok(raw) => Ok(Self::decode_jsonl_bytes(&raw, now_secs)),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(Self::default()),
            Err(err) => Err(err),
        }
    }

    /// Atomically writes `<dir>/fault-journal.jsonl`.
    pub fn save(&self, dir: &Path) -> io::Result<()> {
        fs::create_dir_all(dir)?;
        let path = dir.join(FAULT_JOURNAL_FILE);
        write_atomic(&path, self.encode_jsonl().as_bytes())
    }
}

/// Classification for an offline user note in `user-notes.jsonl`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum NoteKind {
    Bug,
    UxPolish,
    Idea,
}

impl NoteKind {
    pub const fn as_str(self) -> &'static str {
        match self {
            NoteKind::Bug => "bug",
            NoteKind::UxPolish => "ux_polish",
            NoteKind::Idea => "idea",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "bug" => NoteKind::Bug,
            "ux_polish" => NoteKind::UxPolish,
            "idea" => NoteKind::Idea,
            _ => return None,
        })
    }
}

/// Harvest lifecycle state for a note in `user-notes.jsonl`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum NoteStatus {
    Open,
    Harvested,
}

impl NoteStatus {
    pub const fn as_str(self) -> &'static str {
        match self {
            NoteStatus::Open => "open",
            NoteStatus::Harvested => "harvested",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "open" => NoteStatus::Open,
            "harvested" => NoteStatus::Harvested,
            _ => return None,
        })
    }
}

/// Auto-tagged metadata attached to every new [`UserNote`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NoteMeta {
    pub app: String,
    pub version: String,
    pub platform: String,
    pub screen_id: String,
}

/// One offline user note entry in `user-notes.jsonl`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UserNote {
    pub id: String,
    pub timestamp: i64,
    pub kind: NoteKind,
    pub status: NoteStatus,
    pub app: String,
    pub version: String,
    pub platform: String,
    pub screen_id: String,
    pub text: String,
    pub harvested_at: Option<i64>,
}

impl UserNote {
    fn encode_into(&self, out: &mut String) {
        out.push_str("{\"id\":");
        push_json_string(out, &self.id);
        out.push_str(",\"ts\":");
        let _ = write!(out, "{}", self.timestamp);
        out.push_str(",\"kind\":");
        push_json_string(out, self.kind.as_str());
        out.push_str(",\"status\":");
        push_json_string(out, self.status.as_str());
        out.push_str(",\"app\":");
        push_json_string(out, &self.app);
        out.push_str(",\"version\":");
        push_json_string(out, &self.version);
        out.push_str(",\"platform\":");
        push_json_string(out, &self.platform);
        out.push_str(",\"screen_id\":");
        push_json_string(out, &self.screen_id);
        out.push_str(",\"text\":");
        push_json_string(out, &self.text);
        if let Some(harvested_at) = self.harvested_at {
            out.push_str(",\"harvested_at\":");
            let _ = write!(out, "{harvested_at}");
        }
        out.push_str("}\n");
    }

    fn decode_line(line: &str) -> Option<Self> {
        let pairs = parse_flat_json_object(line)?;
        let mut id: Option<String> = None;
        let mut ts: Option<i64> = None;
        let mut kind: Option<NoteKind> = None;
        let mut status: Option<NoteStatus> = None;
        let mut app: Option<String> = None;
        let mut version: Option<String> = None;
        let mut platform: Option<String> = None;
        let mut screen_id: Option<String> = None;
        let mut text: Option<String> = None;
        let mut harvested_at: Option<i64> = None;

        for (k, v) in pairs {
            match k.as_str() {
                "id" => id = Some(v.into_string()?),
                "ts" => ts = Some(v.as_i64()?),
                "kind" => kind = Some(NoteKind::parse(v.as_str()?)?),
                "status" => status = Some(NoteStatus::parse(v.as_str()?)?),
                "app" => app = Some(v.into_string()?),
                "version" => version = Some(v.into_string()?),
                "platform" => platform = Some(v.into_string()?),
                "screen_id" => screen_id = Some(v.into_string()?),
                "text" => text = Some(v.into_string()?),
                "harvested_at" => harvested_at = Some(v.as_i64()?),
                _ => return None,
            }
        }

        Some(UserNote {
            id: id?,
            timestamp: ts?,
            kind: kind?,
            status: status?,
            app: app?,
            version: version?,
            platform: platform?,
            screen_id: screen_id?,
            text: text?,
            harvested_at,
        })
    }
}

/// Offline user-notes journal (`user-notes.jsonl`).
///
/// Entries with [`NoteStatus::Open`] are **never** auto-pruned before harvest-ack.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct UserNotesJournal {
    pub entries: Vec<UserNote>,
}

impl UserNotesJournal {
    /// Adds a new [`NoteStatus::Open`] note auto-tagged with `meta`.
    pub fn add(&mut self, now_secs: i64, kind: NoteKind, meta: &NoteMeta, note: &str) -> &UserNote {
        let mut seq = self.entries.len() + 1;
        let id = loop {
            let candidate = format!("{now_secs}-{seq}");
            if !self.entries.iter().any(|e| e.id == candidate) {
                break candidate;
            }
            seq += 1;
        };
        self.entries.push(UserNote {
            id,
            timestamp: now_secs,
            kind,
            status: NoteStatus::Open,
            app: meta.app.clone(),
            version: meta.version.clone(),
            platform: meta.platform.clone(),
            screen_id: meta.screen_id.clone(),
            text: note.to_owned(),
            harvested_at: None,
        });
        self.entries.last().expect("entry just pushed")
    }

    /// Returns all notes that have not yet been harvest-acknowledged.
    pub fn open_notes(&self) -> Vec<&UserNote> {
        self.entries.iter().filter(|e| e.status == NoteStatus::Open).collect()
    }

    /// Marks matching [`NoteStatus::Open`] notes as [`NoteStatus::Harvested`]
    /// and stamps `harvested_at`. Returns the number of notes transitioned.
    pub fn harvest_ack(&mut self, ids: &[&str], harvested_at_secs: i64) -> usize {
        let mut acked = 0usize;
        for entry in &mut self.entries {
            if entry.status == NoteStatus::Open && ids.contains(&entry.id.as_str()) {
                entry.status = NoteStatus::Harvested;
                entry.harvested_at = Some(harvested_at_secs);
                acked += 1;
            }
        }
        acked
    }

    /// Prunes only [`NoteStatus::Harvested`] notes older than `max_age_secs`.
    /// [`NoteStatus::Open`] notes are **never** removed by this method.
    pub fn prune_harvested(&mut self, now_secs: i64, max_age_secs: i64) -> usize {
        let cutoff = now_secs.saturating_sub(max_age_secs);
        let before = self.entries.len();
        self.entries
            .retain(|e| e.status == NoteStatus::Open || e.timestamp >= cutoff);
        before - self.entries.len()
    }

    pub fn encode_jsonl(&self) -> String {
        let mut out = String::new();
        for e in &self.entries {
            e.encode_into(&mut out);
        }
        out
    }

    /// Parses valid JSONL note lines; silently skips malformed lines without touching valid notes.
    pub fn decode_jsonl(raw: &str) -> Self {
        Self::decode_jsonl_bytes(raw.as_bytes()).0
    }

    fn decode_jsonl_bytes(raw: &[u8]) -> (Self, Vec<Vec<u8>>) {
        let mut entries = Vec::new();
        let mut rejected = Vec::new();
        for raw_line in split_raw_lines(raw) {
            let Ok(text) = std::str::from_utf8(raw_line) else {
                rejected.push(raw_line.to_vec());
                continue;
            };
            let trimmed = text.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Some(note) = UserNote::decode_line(trimmed) {
                entries.push(note);
            } else {
                rejected.push(raw_line.to_vec());
            }
        }
        (Self { entries }, rejected)
    }

    /// Loads `<dir>/user-notes.jsonl`, returning an empty journal if absent.
    /// Always read-only: never writes a `.corrupt` sidecar during load (`D113`).
    pub fn load(dir: &Path) -> io::Result<Self> {
        let path = dir.join(USER_NOTES_FILE);
        match fs::read(path) {
            Ok(raw) => Ok(Self::decode_jsonl_bytes(&raw).0),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(Self::default()),
            Err(err) => Err(err),
        }
    }

    /// Atomically writes `<dir>/user-notes.jsonl`, first preserving any unreadable non-empty lines
    /// (including invalid UTF-8 bytes verbatim) from the existing file into a symlink-checked,
    /// deduplicated, `MAX_BYTES`-capped `user-notes.jsonl.corrupt`.
    pub fn save(&self, dir: &Path) -> io::Result<()> {
        let _ = self.save_with_status(dir)?;
        Ok(())
    }

    /// Same as [`Self::save`], returning [`SaveNotesResult`] so callers can surface when the
    /// 5 MiB `user-notes.jsonl.corrupt` sidecar cap is reached.
    pub fn save_with_status(&self, dir: &Path) -> io::Result<SaveNotesResult> {
        self.save_with_writer(dir, write_atomic)
    }

    fn save_with_writer<F>(&self, dir: &Path, writer: F) -> io::Result<SaveNotesResult>
    where
        F: FnOnce(&Path, &[u8]) -> io::Result<()>,
    {
        if let Ok(meta) = fs::symlink_metadata(dir)
            && meta.file_type().is_symlink()
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "ledgerDir must not be a symlink",
            ));
        }
        fs::create_dir_all(dir)?;
        let path = dir.join(USER_NOTES_FILE);
        let mut status = SaveNotesResult::default();
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.file_type().is_symlink() => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "user-notes.jsonl must not be a symlink",
                ));
            }
            Ok(meta) if meta.file_type().is_file() => {
                let raw = fs::read(&path)?;
                let (_, rejected) = Self::decode_jsonl_bytes(&raw);
                if !rejected.is_empty() {
                    let slices: Vec<&[u8]> = rejected.iter().map(Vec::as_slice).collect();
                    status = append_corrupt_sidecar_bytes(dir, USER_NOTES_FILE, &slices)?;
                }
            }
            Ok(_) => {}
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(err),
        }
        writer(&path, self.encode_jsonl().as_bytes())?;
        Ok(status)
    }
}

/// Outcome details returned by [`UserNotesJournal::save_with_status`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct SaveNotesResult {
    pub corrupt_sidecar_full: bool,
    pub corrupt_lines_written: usize,
    pub corrupt_lines_dropped: usize,
}

fn split_raw_lines(raw: &[u8]) -> Vec<&[u8]> {
    raw.split(|&b| b == b'\n')
        .map(|line| line.trim_ascii())
        .filter(|line| !line.is_empty())
        .collect()
}

#[cfg(test)]
fn append_corrupt_sidecar(dir: &Path, file_name: &str, lines: &[&str]) -> io::Result<SaveNotesResult> {
    let raw: Vec<&[u8]> = lines.iter().map(|s| s.as_bytes()).collect();
    append_corrupt_sidecar_bytes(dir, file_name, &raw)
}

fn append_corrupt_sidecar_bytes(
    dir: &Path,
    file_name: &str,
    lines: &[&[u8]],
) -> io::Result<SaveNotesResult> {
    use std::collections::HashSet;

    let sidecar = dir.join(format!("{file_name}.corrupt"));
    let (exists, current_size) = match fs::symlink_metadata(&sidecar) {
        Ok(meta) if meta.file_type().is_symlink() => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "corrupt sidecar must not be a symlink",
            ));
        }
        Ok(meta) => (true, usize::try_from(meta.len()).unwrap_or(usize::MAX)),
        Err(err) if err.kind() == io::ErrorKind::NotFound => (false, 0),
        Err(err) => return Err(err),
    };
    let mut existing: HashSet<Vec<u8>> = HashSet::new();
    if exists && current_size > 0 {
        let existing_raw = fs::read(&sidecar)?;
        for line in split_raw_lines(&existing_raw) {
            existing.insert(line.to_vec());
        }
    }
    let mut to_append: Vec<&[u8]> = Vec::new();
    for &line in lines {
        if line.is_empty() {
            continue;
        }
        if existing.insert(line.to_vec()) {
            to_append.push(line);
        }
    }
    if to_append.is_empty() {
        return Ok(SaveNotesResult::default());
    }
    let remaining = MAX_BYTES.saturating_sub(current_size);
    if remaining == 0 {
        eprintln!(
            "ks-utility journal: {file_name}.corrupt reached {MAX_BYTES} byte cap; {} corrupt line(s) dropped",
            to_append.len()
        );
        return Ok(SaveNotesResult {
            corrupt_sidecar_full: true,
            corrupt_lines_written: 0,
            corrupt_lines_dropped: to_append.len(),
        });
    }
    let mut payload = Vec::new();
    for line in &to_append {
        payload.extend_from_slice(line);
        payload.push(b'\n');
    }
    let cap_reached = payload.len() > remaining;
    let to_write = &payload[..payload.len().min(remaining)];
    let mut file = OpenOptions::new().create(true).append(true).open(&sidecar)?;
    file.write_all(to_write)?;
    if cap_reached {
        let mut used = 0usize;
        let mut complete = 0usize;
        for line in &to_append {
            let needed = line.len().saturating_add(1);
            if used.saturating_add(needed) <= remaining {
                used += needed;
                complete += 1;
            } else {
                break;
            }
        }
        let dropped = to_append.len() - complete;
        eprintln!(
            "ks-utility journal: {file_name}.corrupt reached {MAX_BYTES} byte cap; {dropped} corrupt line(s) dropped"
        );
        return Ok(SaveNotesResult {
            corrupt_sidecar_full: true,
            corrupt_lines_written: complete,
            corrupt_lines_dropped: dropped,
        });
    }
    Ok(SaveNotesResult {
        corrupt_sidecar_full: false,
        corrupt_lines_written: to_append.len(),
        corrupt_lines_dropped: 0,
    })
}

// ---------------------------------------------------------------------------
// Minimal std-only JSON helpers (flat objects with string / integer values)
// ---------------------------------------------------------------------------

fn i64_dec_len(mut n: i64) -> usize {
    if n == 0 {
        return 1;
    }
    let mut len = if n < 0 { 1 } else { 0 };
    if n == i64::MIN {
        return 20;
    }
    if n < 0 {
        n = -n;
    }
    while n > 0 {
        len += 1;
        n /= 10;
    }
    len
}

fn u32_dec_len(mut n: u32) -> usize {
    if n == 0 {
        return 1;
    }
    let mut len = 0;
    while n > 0 {
        len += 1;
        n /= 10;
    }
    len
}

fn push_json_string(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\x08' => out.push_str("\\b"),
            '\x0c' => out.push_str("\\f"),
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

#[derive(Debug)]
enum JsonScalar {
    Str(String),
    Int(i64),
}

impl JsonScalar {
    fn as_str(&self) -> Option<&str> {
        match self {
            JsonScalar::Str(s) => Some(s.as_str()),
            JsonScalar::Int(_) => None,
        }
    }

    fn into_string(self) -> Option<String> {
        match self {
            JsonScalar::Str(s) => Some(s),
            JsonScalar::Int(_) => None,
        }
    }

    fn as_i64(&self) -> Option<i64> {
        match self {
            JsonScalar::Int(n) => Some(*n),
            JsonScalar::Str(_) => None,
        }
    }
}

fn parse_flat_json_object(input: &str) -> Option<Vec<(String, JsonScalar)>> {
    let mut parser = JsonCursor::new(input);
    parser.skip_ws();
    parser.expect_byte(b'{')?;
    parser.skip_ws();

    let mut pairs = Vec::new();
    if parser.peek_byte() == Some(b'}') {
        parser.pos += 1;
        parser.skip_ws();
        return parser.is_eof().then_some(pairs);
    }

    loop {
        parser.skip_ws();
        let key = parser.parse_string()?;
        parser.skip_ws();
        parser.expect_byte(b':')?;
        parser.skip_ws();
        let val = if parser.peek_byte() == Some(b'"') {
            JsonScalar::Str(parser.parse_string()?)
        } else {
            JsonScalar::Int(parser.parse_i64()?)
        };
        pairs.push((key, val));
        parser.skip_ws();
        match parser.peek_byte()? {
            b',' => {
                parser.pos += 1;
            }
            b'}' => {
                parser.pos += 1;
                parser.skip_ws();
                return parser.is_eof().then_some(pairs);
            }
            _ => return None,
        }
    }
}

struct JsonCursor<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> JsonCursor<'a> {
    fn new(s: &'a str) -> Self {
        Self {
            bytes: s.as_bytes(),
            pos: 0,
        }
    }

    fn is_eof(&self) -> bool {
        self.pos >= self.bytes.len()
    }

    fn peek_byte(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn next_byte(&mut self) -> Option<u8> {
        let b = self.peek_byte()?;
        self.pos += 1;
        Some(b)
    }

    fn expect_byte(&mut self, expected: u8) -> Option<()> {
        (self.next_byte()? == expected).then_some(())
    }

    fn skip_ws(&mut self) {
        while matches!(self.peek_byte(), Some(b' ' | b'\t' | b'\r' | b'\n')) {
            self.pos += 1;
        }
    }

    fn parse_i64(&mut self) -> Option<i64> {
        let start = self.pos;
        if self.peek_byte() == Some(b'-') {
            self.pos += 1;
        }
        let digits_start = self.pos;
        while matches!(self.peek_byte(), Some(b'0'..=b'9')) {
            self.pos += 1;
        }
        if self.pos == digits_start {
            return None;
        }
        let s = std::str::from_utf8(&self.bytes[start..self.pos]).ok()?;
        s.parse::<i64>().ok()
    }

    fn parse_hex4(&mut self) -> Option<u16> {
        if self.pos + 4 > self.bytes.len() {
            return None;
        }
        let s = std::str::from_utf8(&self.bytes[self.pos..self.pos + 4]).ok()?;
        self.pos += 4;
        u16::from_str_radix(s, 16).ok()
    }

    fn parse_string(&mut self) -> Option<String> {
        self.expect_byte(b'"')?;
        let mut out = String::new();
        while let Some(b) = self.peek_byte() {
            if b == b'"' {
                self.pos += 1;
                return Some(out);
            }
            if b == b'\\' {
                self.pos += 1;
                let esc = self.next_byte()?;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'b' => out.push('\x08'),
                    b'f' => out.push('\x0c'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        let code = self.parse_hex4()?;
                        if (0xD800..=0xDBFF).contains(&code) {
                            self.expect_byte(b'\\')?;
                            self.expect_byte(b'u')?;
                            let low = self.parse_hex4()?;
                            if !(0xDC00..=0xDFFF).contains(&low) {
                                return None;
                            }
                            let combined =
                                0x10000 + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                            out.push(char::from_u32(combined)?);
                        } else {
                            out.push(char::from_u32(code as u32)?);
                        }
                    }
                    _ => return None,
                }
            } else {
                let rest = std::str::from_utf8(&self.bytes[self.pos..]).ok()?;
                let ch = rest.chars().next()?;
                if (ch as u32) < 0x20 {
                    return None;
                }
                out.push(ch);
                self.pos += ch.len_utf8();
            }
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn temp_dir(label: &str) -> PathBuf {
        static N: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "ks-utility-journal-{label}-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn fault_journal_enforces_15_day_rolling_prune() {
        let now = 2_000_000_000i64;
        let mut j = FaultJournal::default();
        j.entries.push(FaultEntry {
            timestamp: now - MAX_AGE_SECS - 1,
            code: EventCode::OpDiskFull,
            count: 1,
            bucket: None,
        });
        j.entries.push(FaultEntry {
            timestamp: now - MAX_AGE_SECS,
            code: EventCode::DbLockRetry,
            count: 1,
            bucket: Some(DurationBucket::Ms100To500),
        });
        j.record_with_duration_ms(now, EventCode::SlowOpen, 2_500);

        assert_eq!(j.entries.len(), 2);
        assert_eq!(j.entries[0].code, EventCode::DbLockRetry);
        assert_eq!(j.entries[0].bucket, Some(DurationBucket::Ms100To500));
        assert_eq!(j.entries[1].code, EventCode::SlowOpen);
        assert_eq!(j.entries[1].bucket, Some(DurationBucket::Ms2000To10000));
    }

    #[test]
    fn fault_journal_enforces_5_mib_cap_dropping_oldest() {
        let now = 2_000_000_000i64;
        let mut j = FaultJournal::default();
        // ~62 bytes per line -> 95_000 entries > 5 MiB.
        for i in 0..95_000u32 {
            j.entries.push(FaultEntry {
                timestamp: now,
                code: EventCode::ShellHelperTimeout,
                count: i,
                bucket: Some(DurationBucket::Gte10000Ms),
            });
        }
        j.prune(now);

        let encoded = j.encode_jsonl();
        assert!(encoded.len() <= MAX_BYTES, "encoded size {} exceeded {}", encoded.len(), MAX_BYTES);
        assert!(!j.entries.is_empty());
        // Oldest entries (starting at count=0) must be dropped; newest must remain.
        assert!(j.entries[0].count > 0);
        assert_eq!(j.entries.last().unwrap().count, 94_999);
    }

    #[test]
    fn fault_journal_off_switch_blocks_recording() {
        let now = 2_000_000_000i64;
        let mut j = FaultJournal {
            enabled: false,
            entries: Vec::new(),
        };
        j.record(now, EventCode::OpDiskFull);
        j.record_with_duration_ms(now, EventCode::SlowOpen, 3_000);
        assert!(j.entries.is_empty());
    }

    #[test]
    fn fault_journal_rejects_paths_filenames_amounts_and_free_text() {
        let now = 2_000_000_000i64;
        let raw = format!(
            concat!(
                "{{\"ts\":{now},\"code\":\"OP_DISK_FULL\",\"count\":1,\"path\":\"/Users/secret/file.pdf\"}}\n",
                "{{\"ts\":{now},\"code\":\"OP_IN_USE\",\"count\":1,\"note\":\"paid Rs 5000\"}}\n",
                "{{\"ts\":{now},\"code\":\"/Users/secret/file.pdf\",\"count\":1}}\n",
                "{{\"ts\":{now},\"code\":\"UNKNOWN_CODE\",\"count\":1}}\n",
                "{now} /Users/secret/file.pdf 1\n",
                "{{\"ts\":{now},\"code\":\"DECODE_FALLBACK\",\"count\":2,\"bucket\":\"MS_500_2000\"}}\n",
                "{{\"ts\":{now},\"code\":\"DECODE_FALLBACK\",\"count\":1,\"bucket\":\"raw_987ms\"}}\n"
            ),
            now = now
        );
        let j = FaultJournal::decode_jsonl(&raw, now);
        assert_eq!(j.entries.len(), 1);
        assert_eq!(j.entries[0].code, EventCode::DecodeFallback);
        assert_eq!(j.entries[0].count, 2);
        assert_eq!(j.entries[0].bucket, Some(DurationBucket::Ms500To2000));

        let roundtrip = FaultJournal::decode_jsonl(&j.encode_jsonl(), now);
        assert_eq!(roundtrip, j);
    }

    #[test]
    fn fault_journal_encoded_len_matches_actual_output() {
        let samples = [
            FaultEntry {
                timestamp: 0,
                code: EventCode::OpDiskFull,
                count: 0,
                bucket: None,
            },
            FaultEntry {
                timestamp: 1_750_000_000,
                code: EventCode::ShellHelperInvalidResponse,
                count: 42_000,
                bucket: Some(DurationBucket::Ms2000To10000),
            },
            FaultEntry {
                timestamp: -123,
                code: EventCode::DecodeFallback,
                count: u32::MAX,
                bucket: Some(DurationBucket::Lt100Ms),
            },
        ];
        for entry in samples {
            let mut buf = String::new();
            entry.encode_into(&mut buf);
            assert_eq!(entry.encoded_len(), buf.len(), "mismatch for {buf:?}");
        }
    }

    #[test]
    fn user_notes_survive_past_15_days_until_harvest_ack() {
        let t0 = 1_700_000_000i64;
        let t_later = t0 + MAX_AGE_SECS * 3; // 45 days later
        let meta = NoteMeta {
            app: "dhan-khata".into(),
            version: "2.5.0".into(),
            platform: "macos".into(),
            screen_id: "settings_ledger".into(),
        };

        let mut notes = UserNotesJournal::default();
        let id1 = notes
            .add(t0, NoteKind::Bug, &meta, "Button overlaps on small \"window\"\nलाइन 2")
            .id
            .clone();
        let id2 = notes
            .add(t0 + 5, NoteKind::UxPolish, &meta, "Add quick filter")
            .id
            .clone();
        let id3 = notes
            .add(t_later, NoteKind::Idea, &meta, "Export CSV")
            .id
            .clone();

        // Even 45 days later, open notes must NEVER be pruned.
        assert_eq!(notes.prune_harvested(t_later, MAX_AGE_SECS), 0);
        assert_eq!(notes.open_notes().len(), 3);

        // Harvest-ack only note 1; note 2 (still open, 45d old) survives pruning!
        assert_eq!(notes.harvest_ack(&[id1.as_str()], t_later), 1);
        assert_eq!(notes.entries[0].harvested_at, Some(t_later));
        assert_eq!(notes.harvest_ack(&[id1.as_str()], t_later + 1), 0);
        assert_eq!(notes.open_notes().len(), 2);

        assert_eq!(notes.prune_harvested(t_later, MAX_AGE_SECS), 1);
        let remaining_ids: Vec<&str> = notes.entries.iter().map(|e| e.id.as_str()).collect();
        assert_eq!(remaining_ids, vec![id2.as_str(), id3.as_str()]);

        // Round-trip via JSONL file preserves escaping & auto-tags.
        let dir = temp_dir("notes");
        notes.add(t_later, NoteKind::Bug, &meta, "Quoted \"hi\" \\ slash\tनमस्ते");
        assert!(notes.encode_jsonl().contains("\"text\":"));
        assert!(!notes.encode_jsonl().contains("\"harvested_at\":"));
        notes.save(&dir).unwrap();
        let loaded = UserNotesJournal::load(&dir).unwrap();
        assert_eq!(loaded, notes);
        assert_eq!(loaded.entries[0].app, "dhan-khata");
        assert_eq!(loaded.entries[0].version, "2.5.0");
        assert_eq!(loaded.entries[0].platform, "macos");
        assert_eq!(loaded.entries[0].screen_id, "settings_ledger");
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn disk_load_and_save_round_trip() {
        let dir = temp_dir("fault-disk");
        let ledger = ledger_dir(&dir);
        let now = 2_000_000_000i64;

        // Missing file returns empty default.
        let empty = FaultJournal::load(&ledger, now).unwrap();
        assert!(empty.enabled);
        assert!(empty.entries.is_empty());

        let mut j = FaultJournal::default();
        j.record_with_duration_ms(now, EventCode::SlowOpen, 20);
        j.record(now, EventCode::SettingsRecovered);
        j.save(&ledger).unwrap();

        let loaded = FaultJournal::load(&ledger, now).unwrap();
        assert_eq!(loaded, j);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn load_is_read_only_and_save_preserves_user_note_corrupt_lines_once_with_cap() {
        let dir = temp_dir("corrupt-sidecar");
        let now = 2_000_000_000i64;

        // Fault journal is D113 telemetry: malformed lines never create a .corrupt sidecar.
        let valid_fault = format!("{{\"ts\":{now},\"code\":\"DB_LOCK_RETRY\",\"count\":2}}");
        let fault_path = dir.join(FAULT_JOURNAL_FILE);
        fs::write(&fault_path, format!("{valid_fault}\nnot-json-fault\n")).unwrap();
        let fj = FaultJournal::load(&dir, now).unwrap();
        assert_eq!(fj.entries.len(), 1);
        fj.save(&dir).unwrap();
        assert!(!dir.join(format!("{FAULT_JOURNAL_FILE}.corrupt")).exists());

        // User notes: repeated loads never create .corrupt; first save writes it once; second save does not duplicate.
        let valid_note = format!(
            "{{\"id\":\"n-ok\",\"ts\":{now},\"kind\":\"idea\",\"status\":\"open\",\"app\":\"agni-forge\",\"version\":\"1.0\",\"platform\":\"macos\",\"screen_id\":\"settings\",\"text\":\"Valid\"}}"
        );
        let corrupt_note = "not-json-note";
        let notes_path = dir.join(USER_NOTES_FILE);
        fs::write(&notes_path, format!("{valid_note}\n{corrupt_note}\n")).unwrap();
        let sidecar = dir.join(format!("{USER_NOTES_FILE}.corrupt"));

        let mut notes = UserNotesJournal::load(&dir).unwrap();
        for _ in 0..5 {
            notes = UserNotesJournal::load(&dir).unwrap();
            assert_eq!(notes.entries.len(), 1);
            assert!(!sidecar.exists(), "load must be read-only");
        }

        notes.save(&dir).unwrap();
        assert_eq!(fs::read_to_string(&sidecar).unwrap(), format!("{corrupt_note}\n"));
        notes.save(&dir).unwrap();
        assert_eq!(fs::read_to_string(&sidecar).unwrap(), format!("{corrupt_note}\n"));

        // Enforce MAX_BYTES cap.
        let cap_dir = temp_dir("corrupt-cap");
        let cap_sidecar = cap_dir.join(format!("{USER_NOTES_FILE}.corrupt"));
        fs::write(&cap_sidecar, vec![b'x'; MAX_BYTES - 4]).unwrap();
        let cap_status = append_corrupt_sidecar(&cap_dir, USER_NOTES_FILE, &["0123456789"]).unwrap();
        assert!(cap_status.corrupt_sidecar_full);
        assert_eq!(cap_status.corrupt_lines_dropped, 1);
        assert_eq!(fs::metadata(&cap_sidecar).unwrap().len() as usize, MAX_BYTES);

        fs::remove_dir_all(&dir).unwrap();
        fs::remove_dir_all(&cap_dir).unwrap();
    }

    // issue: KU-090
    #[test]
    fn fault_and_notes_survive_invalid_utf8_byte_and_preserve_raw_bad_line() {
        let dir = temp_dir("invalid-utf8");
        let now = 2_000_000_000i64;

        // Fault journal: 1 good line + 1 line holding raw 0xFF byte.
        let mut fault_bytes =
            format!("{{\"ts\":{now},\"code\":\"DB_LOCK_RETRY\",\"count\":1}}\n").into_bytes();
        fault_bytes.extend_from_slice(b"bad\xffline\n");
        fs::write(dir.join(FAULT_JOURNAL_FILE), &fault_bytes).unwrap();

        let mut fj = FaultJournal::load(&dir, now).unwrap();
        assert_eq!(fj.entries.len(), 1);
        assert_eq!(fj.entries[0].code, EventCode::DbLockRetry);
        fj.record(now, EventCode::OpInUse);
        fj.save(&dir).unwrap();
        assert_eq!(FaultJournal::load(&dir, now).unwrap().entries.len(), 2);
        assert!(!dir.join(format!("{FAULT_JOURNAL_FILE}.corrupt")).exists());

        // User notes: 1 good line + 1 line holding raw 0xFF byte.
        let mut note_bytes = format!(
            "{{\"id\":\"n-ok\",\"ts\":{now},\"kind\":\"bug\",\"status\":\"open\",\"app\":\"kosh-explorer\",\"version\":\"0.1\",\"platform\":\"macos\",\"screen_id\":\"browser\",\"text\":\"Good\"}}\n"
        )
        .into_bytes();
        let bad_raw = b"corr\xffupt\n";
        note_bytes.extend_from_slice(bad_raw);
        fs::write(dir.join(USER_NOTES_FILE), &note_bytes).unwrap();

        let sidecar = dir.join(format!("{USER_NOTES_FILE}.corrupt"));
        let mut notes = UserNotesJournal::load(&dir).unwrap();
        assert_eq!(notes.entries.len(), 1);
        assert_eq!(notes.entries[0].id, "n-ok");
        assert!(!sidecar.exists(), "load must stay read-only");

        let meta = NoteMeta {
            app: "kosh-explorer".into(),
            version: "0.1".into(),
            platform: "macos".into(),
            screen_id: "browser".into(),
        };
        notes.add(now + 1, NoteKind::Idea, &meta, "Saved after bad byte");
        let status = notes.save_with_status(&dir).unwrap();
        assert!(!status.corrupt_sidecar_full);
        assert_eq!(status.corrupt_lines_written, 1);
        assert_eq!(status.corrupt_lines_dropped, 0);
        assert_eq!(fs::read(&sidecar).unwrap(), bad_raw);
        assert_eq!(UserNotesJournal::load(&dir).unwrap().entries.len(), 2);

        fs::remove_dir_all(&dir).unwrap();
    }

    // issue: KU-091
    #[test]
    fn user_notes_dedup_corrupt_on_retry_and_report_full_sidecar() {
        let dir = temp_dir("k2-dedup-full");
        let now = 2_000_000_000i64;
        let valid_note = format!(
            "{{\"id\":\"n-1\",\"ts\":{now},\"kind\":\"bug\",\"status\":\"open\",\"app\":\"karya-code\",\"version\":\"1.10\",\"platform\":\"macos\",\"screen_id\":\"editor\",\"text\":\"Keep\"}}\n"
        );
        let bad_raw = b"bad\xff\n";
        let mut content = valid_note.into_bytes();
        content.extend_from_slice(b"not-json\n");
        content.extend_from_slice(bad_raw);
        fs::write(dir.join(USER_NOTES_FILE), &content).unwrap();

        let sidecar = dir.join(format!("{USER_NOTES_FILE}.corrupt"));
        let notes = UserNotesJournal::load(&dir).unwrap();

        // Main writer fails twice before succeeding: sidecar holds exactly 1 copy of each corrupt line.
        for _ in 0..2 {
            let err = notes.save_with_writer(&dir, |_, _| {
                Err(io::Error::other("simulated write failure"))
            });
            assert!(err.is_err());
        }
        let mut expected = b"not-json\n".to_vec();
        expected.extend_from_slice(bad_raw);
        assert_eq!(fs::read(&sidecar).unwrap(), expected);

        let ok_status = notes.save_with_status(&dir).unwrap();
        assert!(!ok_status.corrupt_sidecar_full);
        assert_eq!(ok_status.corrupt_lines_written, 0);
        assert_eq!(ok_status.corrupt_lines_dropped, 0);
        assert_eq!(fs::read(&sidecar).unwrap(), expected);

        // Full 5 MiB sidecar reports corrupt_sidecar_full = true.
        let cap_dir = temp_dir("k2-full");
        let cap_sidecar = cap_dir.join(format!("{USER_NOTES_FILE}.corrupt"));
        fs::write(&cap_sidecar, vec![b'z'; MAX_BYTES]).unwrap();
        let full_status =
            append_corrupt_sidecar(&cap_dir, USER_NOTES_FILE, &["new-corrupt-line"]).unwrap();
        assert!(full_status.corrupt_sidecar_full);
        assert_eq!(full_status.corrupt_lines_written, 0);
        assert_eq!(full_status.corrupt_lines_dropped, 1);
        assert_eq!(fs::metadata(&cap_sidecar).unwrap().len() as usize, MAX_BYTES);

        fs::remove_dir_all(&dir).unwrap();
        fs::remove_dir_all(&cap_dir).unwrap();
    }
}
