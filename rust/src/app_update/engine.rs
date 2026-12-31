//! Shared app update engine (Page 55: one updater in KS Core).
//!
//! Pure standard library at its core so every Rust app can share the same check, rollback
//! detection, retry/resume, verification, and hand-off rules without pulling an async runtime
//! or TLS stack into `ks-utility`.
//!
//! - Always available: [`UpdateConfig`], [`Progress`], [`Page`], [`NetError`],
//!   [`DownloadResult`], [`UpdateNet`], [`CheckOutcome`], [`CheckResult`], [`check`],
//!   [`rolled_back`], [`clear_rolled_back`].
//! - Behind `signed-update`: [`Verified`], [`Trouble`], [`Handed`], [`why_key`],
//!   [`download`], [`install`], [`handed_from`].
//! - Behind `curl-transport`: [`CurlTransport`] (system `/usr/bin/curl` on Unix,
//!   `System32\curl.exe` on Windows).

use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::time::{Duration, SystemTime};

use super::json::Json;
use super::manifest::{self, MANIFEST_URL, ManifestOutcome, Offer, safe_segment};
use super::{
    BUSY_BACKOFF_MAX, MANIFEST_MAX_BYTES, MAX_RESPONSE_BYTES, Platform, Repo, busy_backoff,
    confirm, is_dev_build, is_newer, is_rate_limited, parse_releases, parse_version, pick_asset,
    tag_version,
};

#[cfg(feature = "curl-transport")]
pub use super::curl::CurlTransport;

#[cfg(feature = "signed-update")]
use super::{install, signature};
#[cfg(feature = "signed-update")]
use crate::atomic::write_atomic;
#[cfg(feature = "signed-update")]
use crate::sha256::{sha256_file, sha256_matches};

/// Default maximum size of `SHA256SUMS` or `SHA256SUMS.sig`.
pub const DEFAULT_MAX_SUMS_BYTES: usize = 64 * 1024;
/// Default maximum size of a downloaded installer (512 MiB).
pub const DEFAULT_MAX_INSTALLER_BYTES: u64 = 512 * 1024 * 1024;

/// Static configuration supplied by the host app.
#[derive(Clone, Debug)]
pub struct UpdateConfig {
    /// App id inside `updates.json` (`apps.<app>`).
    pub app: String,
    /// Part inside the app entry (`app`, `client`, `server`).
    pub part: String,
    /// Human-readable app name (for macOS quarantine attribution).
    pub app_name: String,
    /// GitHub repository holding the releases.
    pub repo: Repo,
    /// Primary manifest URL (defaults to [`MANIFEST_URL`]).
    pub manifest_url: String,
    /// Maximum bytes accepted for `SHA256SUMS` and `SHA256SUMS.sig`.
    pub max_sums_bytes: usize,
    /// Maximum bytes accepted for an installer download.
    pub max_installer_bytes: u64,
    /// Backoff delays between transient retry attempts.
    pub retry_delays: Vec<Duration>,
}

impl UpdateConfig {
    /// Builds a configuration with KS-Suite defaults for manifest URL, size limits, and retries.
    pub fn new(
        app: impl Into<String>,
        part: impl Into<String>,
        app_name: impl Into<String>,
        repo: Repo,
    ) -> Self {
        Self {
            app: app.into(),
            part: part.into(),
            app_name: app_name.into(),
            repo,
            manifest_url: MANIFEST_URL.to_owned(),
            max_sums_bytes: DEFAULT_MAX_SUMS_BYTES,
            max_installer_bytes: DEFAULT_MAX_INSTALLER_BYTES,
            retry_delays: vec![Duration::from_millis(500), Duration::from_millis(1_500)],
        }
    }
}

/// Thread-safe progress percentage (`0..=100`) and cancellation flag.
#[derive(Debug, Default)]
pub struct Progress {
    percent: AtomicU8,
    stopped: AtomicBool,
}

impl Progress {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn percent(&self) -> u8 {
        self.percent.load(Ordering::Relaxed)
    }

    pub fn set_percent(&self, value: u8) {
        self.percent.store(value.min(100), Ordering::Relaxed);
    }

    pub fn stop(&self) {
        self.stopped.store(true, Ordering::Release);
    }

    pub fn is_stopped(&self) -> bool {
        self.stopped.load(Ordering::Acquire)
    }
}

/// Response to a small metadata fetch ([`UpdateNet::page`]).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Page {
    pub status: u16,
    pub body: Vec<u8>,
    pub etag: Option<String>,
    pub retry_after: Option<Duration>,
    pub unchanged: bool,
}

impl Page {
    pub fn ok(body: Vec<u8>) -> Self {
        Self { status: 200, body, etag: None, retry_after: None, unchanged: false }
    }

    pub fn not_modified(etag: Option<String>) -> Self {
        Self { status: 304, body: Vec::new(), etag, retry_after: None, unchanged: true }
    }
}

/// Network or cancellation error returned by [`UpdateNet`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum NetError {
    Stopped,
    Http {
        status: u16,
        retry_after: Option<Duration>,
        detail: String,
    },
    Io(String),
}

impl NetError {
    /// True for errors that may succeed on retry (transient I/O, `408`, `429`, `5xx`).
    pub fn is_retryable(&self) -> bool {
        match self {
            NetError::Stopped => false,
            NetError::Http { status, .. } => {
                *status == 408 || *status == 429 || (500..=599).contains(status)
            }
            NetError::Io(_) => true,
        }
    }
}

impl fmt::Display for NetError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            NetError::Stopped => write!(f, "stopped"),
            NetError::Http { status, detail, .. } => {
                if detail.is_empty() {
                    write!(f, "HTTP {status}")
                } else {
                    write!(f, "HTTP {status}: {detail}")
                }
            }
            NetError::Io(detail) => write!(f, "{detail}"),
        }
    }
}

impl std::error::Error for NetError {}

/// Outcome of a single [`UpdateNet::download`] attempt.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DownloadResult {
    /// Bytes present in `part` after the attempt finished.
    pub bytes: u64,
    /// True when the server answered `206 Partial Content` and bytes were appended to `resume_from`.
    pub resumed: bool,
    /// True when the server ignored or rejected `Range` (`200` / `416` / mismatch) and restarted from 0.
    pub restarted: bool,
}

/// Blocking HTTP transport implemented by the host app or [`CurlTransport`].
pub trait UpdateNet: Send + Sync {
    /// Fetches a small response body (manifest, releases API, `SHA256SUMS`, `SHA256SUMS.sig`).
    fn page(
        &self,
        url: &str,
        headers: &[(&str, &str)],
        max: usize,
        progress: &Progress,
    ) -> Result<Page, NetError>;

    /// Downloads `url` into `part`, requesting `Range: bytes=<resume_from>-` when `resume_from > 0`.
    fn download(
        &self,
        url: &str,
        part: &Path,
        resume_from: u64,
        max: u64,
        progress: &Progress,
    ) -> Result<DownloadResult, NetError>;
}

/// Outcome of checking for a newer version.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CheckOutcome {
    Available(Offer),
    UpToDate,
    Busy { retry_after: Option<Duration> },
    CouldNotCheck,
}

/// Result of [`check`], carrying the ETag to persist (only from the primary manifest) and timestamp.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CheckResult {
    pub outcome: CheckOutcome,
    pub etag: Option<String>,
    pub at: SystemTime,
}

fn is_valid_hex64(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn valid_known_offer(known: Option<&Offer>, platform: Platform) -> Option<&Offer> {
    let offer = known?;
    parse_version(&offer.version)?;
    if !safe_segment(&offer.tag) || !safe_segment(&offer.asset) {
        return None;
    }
    if tag_version(&offer.tag, platform).as_deref() != Some(offer.version.as_str()) {
        return None;
    }
    if offer.sha256.as_deref().is_some_and(|h| !is_valid_hex64(h)) {
        return None;
    }
    Some(offer)
}

fn keep_newer_or_up_to_date(known: Option<&Offer>, current_version: &str) -> CheckOutcome {
    if let Some(k) = known
        && is_newer(&k.version, current_version)
    {
        return CheckOutcome::Available(k.clone());
    }
    CheckOutcome::UpToDate
}

fn record_refusal(
    refused: &mut bool,
    max_retry_after: &mut Option<Duration>,
    retry_after: Option<Duration>,
) {
    *refused = true;
    if let Some(d) = retry_after {
        *max_retry_after = Some(max_retry_after.map_or(d, |cur| cur.max(d)));
    }
}

/// Checks for an update against `config.manifest_url`, honoring `If-None-Match` / `304 Not Modified`
/// (preserving a previously known newer offer), rate limits (`403`/`429`), and — only when `asked`
/// is true — falling back to GitHub's releases API without ever overwriting a newer known offer
/// with an older fallback copy (Finding 13).
#[allow(clippy::too_many_arguments)]
pub fn check(
    config: &UpdateConfig,
    net: &dyn UpdateNet,
    platform: Platform,
    current_version: &str,
    known: Option<&Offer>,
    etag: Option<&str>,
    asked: bool,
    now: SystemTime,
) -> CheckResult {
    if is_dev_build(current_version) || parse_version(current_version).is_none() {
        return CheckResult { outcome: CheckOutcome::UpToDate, etag: None, at: now };
    }

    let valid_known = valid_known_offer(known, platform);
    let send_etag = etag
        .map(str::trim)
        .filter(|e| !e.is_empty() && (known.is_none() || valid_known.is_some()));
    let progress = Progress::new();

    let mut headers = vec![
        ("Accept", "application/json"),
        ("User-Agent", config.repo.name()),
    ];
    if let Some(e) = send_etag {
        headers.push(("If-None-Match", e));
    }

    let mut refused = false;
    let mut max_retry_after: Option<Duration> = None;

    match net.page(&config.manifest_url, &headers, MANIFEST_MAX_BYTES, &progress) {
        Ok(page) if page.unchanged || page.status == 304 => {
            if send_etag.is_some() {
                if let Some(k) = valid_known {
                    let outcome = if is_newer(&k.version, current_version) {
                        CheckOutcome::Available(k.clone())
                    } else {
                        CheckOutcome::UpToDate
                    };
                    return CheckResult {
                        outcome,
                        etag: page.etag.or_else(|| send_etag.map(str::to_owned)),
                        at: now,
                    };
                } else if known.is_none() {
                    return CheckResult {
                        outcome: CheckOutcome::UpToDate,
                        etag: page.etag.or_else(|| send_etag.map(str::to_owned)),
                        at: now,
                    };
                }
            }
        }
        Ok(page) if is_rate_limited(page.status) => {
            record_refusal(&mut refused, &mut max_retry_after, page.retry_after);
        }
        Ok(page) if page.status == 200 => {
            if let Ok(body) = std::str::from_utf8(&page.body) {
                match manifest::read_manifest(body, &config.app, &config.part, platform, current_version) {
                    ManifestOutcome::Available(offer) => {
                        return CheckResult {
                            outcome: CheckOutcome::Available(offer),
                            etag: page.etag,
                            at: now,
                        };
                    }
                    ManifestOutcome::UpToDate => {
                        return CheckResult {
                            outcome: CheckOutcome::UpToDate,
                            etag: page.etag,
                            at: now,
                        };
                    }
                    ManifestOutcome::CouldNotCheck => {}
                }
            }
        }
        Ok(_) => {}
        Err(NetError::Stopped) => {
            return CheckResult {
                outcome: CheckOutcome::CouldNotCheck,
                etag: etag.map(str::to_owned),
                at: now,
            };
        }
        Err(NetError::Http { status, retry_after, .. }) if is_rate_limited(status) => {
            record_refusal(&mut refused, &mut max_retry_after, retry_after);
        }
        Err(_) => {}
    }

    if asked {
        let api_url = config.repo.releases_api_url();
        let owned_headers = config.repo.request_headers();
        let api_headers: Vec<(&str, &str)> =
            owned_headers.iter().map(|(k, v)| (*k, v.as_str())).collect();

        match net.page(&api_url, &api_headers, MAX_RESPONSE_BYTES, &progress) {
            Ok(page) if is_rate_limited(page.status) => {
                record_refusal(&mut refused, &mut max_retry_after, page.retry_after);
            }
            Ok(page) if page.status == 200 => {
                if let Ok(body) = std::str::from_utf8(&page.body) {
                    if let Some(tr) = parse_releases(body, &config.repo, platform) {
                        if let Some(asset) = pick_asset(&tr.release.assets, platform, &config.repo) {
                            if safe_segment(&tr.tag) && safe_segment(&asset.name) {
                                let candidate = Offer {
                                    version: tr.release.version,
                                    tag: tr.tag,
                                    asset: asset.name.clone(),
                                    sha256: Some(asset.sha256.clone()),
                                    summary: Vec::new(),
                                };
                                // Finding 13: never overwrite a newer known offer with an older fallback.
                                let outcome = if let Some(k) = valid_known
                                    && is_newer(&k.version, &candidate.version)
                                    && is_newer(&k.version, current_version)
                                {
                                    CheckOutcome::Available(k.clone())
                                } else if is_newer(&candidate.version, current_version) {
                                    CheckOutcome::Available(candidate)
                                } else {
                                    keep_newer_or_up_to_date(valid_known, current_version)
                                };
                                return CheckResult { outcome, etag: None, at: now };
                            }
                        } else {
                            return CheckResult {
                                outcome: keep_newer_or_up_to_date(valid_known, current_version),
                                etag: None,
                                at: now,
                            };
                        }
                    } else if platform == Platform::MacosX64
                        && Json::parse(body).is_some_and(|v| v.as_array().is_some())
                    {
                        return CheckResult {
                            outcome: keep_newer_or_up_to_date(valid_known, current_version),
                            etag: None,
                            at: now,
                        };
                    }
                }
            }
            Ok(_) => {}
            Err(NetError::Http { status, retry_after, .. }) if is_rate_limited(status) => {
                record_refusal(&mut refused, &mut max_retry_after, retry_after);
            }
            Err(_) => {}
        }
    }

    if refused {
        let wait = busy_backoff(1, max_retry_after).min(BUSY_BACKOFF_MAX);
        return CheckResult {
            outcome: CheckOutcome::Busy { retry_after: Some(wait) },
            etag: etag.map(str::to_owned),
            at: now,
        };
    }

    CheckResult {
        outcome: CheckOutcome::CouldNotCheck,
        etag: etag.map(str::to_owned),
        at: now,
    }
}

/// Path to the Windows `failed-install.json` marker written by `shared/app-update/windows-relaunch.ps1`.
pub fn windows_failed_install_path(app_key: &str) -> Option<PathBuf> {
    confirm::failed_install_path(app_key)
}

/// Reads rollback/failure markers from explicit file paths (Mac `failed-update.json` and
/// optional Windows `failed-install.json`), preserving optional `reason` and clearing stale
/// or corrupt markers.
pub fn rolled_back_reason_at(
    mac_file: &Path,
    win_file: Option<&Path>,
    current_version: &str,
) -> Option<(String, Option<String>)> {
    let current_valid = parse_version(current_version).is_some();

    if mac_file.exists() {
        match confirm::failed_update_in(mac_file) {
            Some(failed) => {
                if !current_valid || is_newer(&failed.version, current_version) {
                    let reason = confirm::failed_update_reason_in(mac_file);
                    return Some((failed.version, reason));
                }
                let _ = fs::remove_file(mac_file);
            }
            None => {
                let _ = fs::remove_file(mac_file);
            }
        }
    }

    if let Some(win_path) = win_file
        && win_path.exists()
    {
        match confirm::failed_install_in(win_path) {
            Some(failed) => {
                if !failed.version.is_empty() {
                    if !current_valid || is_newer(&failed.version, current_version) {
                        return Some((failed.version, Some(failed.reason)));
                    }
                    let _ = fs::remove_file(win_path);
                } else if !failed.reason.is_empty() {
                    return Some((String::new(), Some(failed.reason)));
                } else {
                    let _ = fs::remove_file(win_path);
                }
            }
            None => {
                let _ = fs::remove_file(win_path);
            }
        }
    }

    None
}

/// Reads rollback/failure markers from explicit file paths (Mac `failed-update.json` and
/// optional Windows `failed-install.json`) and clears stale or corrupt markers.
pub fn rolled_back_at(
    mac_file: &Path,
    win_file: Option<&Path>,
    current_version: &str,
) -> Option<String> {
    rolled_back_reason_at(mac_file, win_file, current_version).map(|(value, _)| value)
}

/// Reads `confirm::failed_update(app_id)` (Mac `mac-swap.sh`) and Windows `failed-install.json`
/// (`windows-relaunch.ps1`), returning `(version, reason)` (`""` when version is unknown) and clearing stale markers.
pub fn rolled_back_reason(app_id: &str, current_version: &str) -> Option<(String, Option<String>)> {
    let mac_file = confirm::failed_path(app_id, &confirm::user_home());
    let win_file = confirm::failed_install_path(app_id);
    rolled_back_reason_at(&mac_file, win_file.as_deref(), current_version)
}

/// Reads `confirm::failed_update(app_id)` (Mac `mac-swap.sh`) and Windows `failed-install.json`
/// (`windows-relaunch.ps1`), clearing stale or unreadable markers.
pub fn rolled_back(app_id: &str, current_version: &str) -> Option<String> {
    rolled_back_reason(app_id, current_version).map(|(value, _)| value)
}

/// Clears both Mac `failed-update.json` and Windows `failed-install.json` markers for `app_id`.
pub fn clear_rolled_back(app_id: &str) {
    confirm::clear_failed_update(app_id);
    confirm::clear_failed_install(app_id);
}

// ---- Signed download and install (feature `signed-update`). ----

/// A verified installer together with the signed `SHA256SUMS` and `SHA256SUMS.sig` that vouch for it.
#[cfg(feature = "signed-update")]
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Verified {
    pub file: PathBuf,
    pub sums: Vec<u8>,
    pub signature: String,
}

/// Plain failure category returned by [`download`] and [`install`].
#[cfg(feature = "signed-update")]
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Trouble {
    Stopped,
    Download(String),
    Damaged,
    NotVerified,
    Open(String),
}

#[cfg(feature = "signed-update")]
impl fmt::Display for Trouble {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Trouble::Stopped => write!(f, "stopped"),
            Trouble::Download(detail) => write!(f, "download failed: {detail}"),
            Trouble::Damaged => write!(f, "download damaged (checksum mismatch)"),
            Trouble::NotVerified => write!(f, "update could not be verified"),
            Trouble::Open(detail) => write!(f, "could not open installer: {detail}"),
        }
    }
}

#[cfg(feature = "signed-update")]
impl std::error::Error for Trouble {}

/// Result of handing a verified update to the platform installer.
#[cfg(feature = "signed-update")]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Handed {
    /// Language key describing what happened (`common.appUpdate.installing`, `openedMacCloses`, `openedWindows`).
    pub said: &'static str,
    /// When handed to the system instead of replacing in place, why (Finding 7).
    pub why: Option<install::Why>,
    /// How long the app should show `said` before quitting.
    pub quit_after: Duration,
}

/// Maps an [`install::Why`] to its exact `common.appUpdate.why*` key in `lang/common/{en,hi}.json`.
#[cfg(feature = "signed-update")]
pub fn why_key(why: install::Why) -> Option<&'static str> {
    match why {
        install::Why::QuarantineRemains => Some("common.appUpdate.whyQuarantineRemains"),
        install::Why::NotWritable => Some("common.appUpdate.whyNotWritable"),
        install::Why::Translocated => Some("common.appUpdate.whyTranslocated"),
        install::Why::DiskImage => Some("common.appUpdate.whyDiskImage"),
        install::Why::NotPackaged => Some("common.appUpdate.whyNotPackaged"),
        install::Why::DevBuild => Some("common.appUpdate.whyDevBuild"),
        install::Why::NotMac | install::Why::NotSigned => None,
    }
}

/// Maps an [`install::Installation`] to [`Handed`], preserving `why` (Finding 7).
#[cfg(feature = "signed-update")]
pub fn handed_from(installation: install::Installation) -> Handed {
    match installation {
        install::Installation::Installing => Handed {
            said: "common.appUpdate.installing",
            why: None,
            quit_after: install::INSTALL_QUIT_AFTER,
        },
        install::Installation::Handed { how: install::Opened::Mac, why } => Handed {
            said: "common.appUpdate.openedMacCloses",
            why: Some(why),
            quit_after: install::MAC_QUIT_AFTER,
        },
        install::Installation::Handed { how: install::Opened::Windows, why } => Handed {
            said: "common.appUpdate.openedWindows",
            why: Some(why),
            quit_after: Duration::ZERO,
        },
    }
}

#[cfg(feature = "signed-update")]
fn sidecar_path(dir: &Path, asset: &str, suffix: &str) -> PathBuf {
    dir.join(format!("{asset}.{suffix}"))
}

#[cfg(feature = "signed-update")]
fn sleep_interruptible(duration: Duration, progress: &Progress) -> bool {
    let mut left = duration;
    let step = Duration::from_millis(25);
    while !left.is_zero() {
        if progress.is_stopped() {
            return false;
        }
        let slice = left.min(step);
        std::thread::sleep(slice);
        left = left.saturating_sub(slice);
    }
    !progress.is_stopped()
}

#[cfg(feature = "signed-update")]
fn retry_with_backoff<T>(
    delays: &[Duration],
    progress: &Progress,
    mut f: impl FnMut() -> Result<T, NetError>,
) -> Result<T, Trouble> {
    for attempt in 0..=delays.len() {
        if progress.is_stopped() {
            return Err(Trouble::Stopped);
        }
        match f() {
            Ok(v) => return Ok(v),
            Err(NetError::Stopped) => return Err(Trouble::Stopped),
            Err(e) => {
                if progress.is_stopped() {
                    return Err(Trouble::Stopped);
                }
                if !e.is_retryable() || attempt == delays.len() {
                    return Err(Trouble::Download(e.to_string()));
                }
                if !sleep_interruptible(delays[attempt], progress) {
                    return Err(Trouble::Stopped);
                }
            }
        }
    }
    Err(Trouble::Download("download failed".to_owned()))
}

#[cfg(feature = "signed-update")]
fn fetch_small(
    config: &UpdateConfig,
    net: &dyn UpdateNet,
    url: &str,
    progress: &Progress,
) -> Result<Vec<u8>, Trouble> {
    let headers = [("User-Agent", config.repo.name())];
    retry_with_backoff(&config.retry_delays, progress, || {
        let page = net.page(url, &headers, config.max_sums_bytes, progress)?;
        if page.status == 200 {
            Ok(page.body)
        } else {
            Err(NetError::Http {
                status: page.status,
                retry_after: page.retry_after,
                detail: String::new(),
            })
        }
    })
}

#[cfg(feature = "signed-update")]
fn verify_sums_and_expected(
    sums: &[u8],
    sig: &str,
    offer: &Offer,
    public_keys: &[&str],
) -> Option<String> {
    if signature::check(sums, sig, public_keys) != signature::Check::Valid {
        return None;
    }
    let expected = signature::checksum(sums, &offer.asset)?;
    if let Some(hint) = &offer.sha256
        && !sha256_matches(&expected, hint)
    {
        return None;
    }
    Some(expected)
}

#[cfg(feature = "signed-update")]
fn reuse_cached_verified(
    dir: &Path,
    offer: &Offer,
    public_keys: &[&str],
) -> Option<Verified> {
    let final_file = dir.join(&offer.asset);
    let sums_file = sidecar_path(dir, &offer.asset, "SHA256SUMS");
    let sig_file = sidecar_path(dir, &offer.asset, "SHA256SUMS.sig");
    if !final_file.is_file() || !sums_file.is_file() || !sig_file.is_file() {
        return None;
    }
    let sums = fs::read(&sums_file).ok()?;
    let signature = fs::read_to_string(&sig_file).ok()?;
    let expected = verify_sums_and_expected(&sums, &signature, offer, public_keys)?;
    let actual = sha256_file(&final_file).ok()?;
    sha256_matches(&actual, &expected).then_some(Verified {
        file: final_file,
        sums,
        signature,
    })
}

#[cfg(feature = "signed-update")]
fn sync_parent_dir(path: &Path) {
    #[cfg(unix)]
    if let Some(parent) = path.parent().filter(|d| !d.as_os_str().is_empty())
        && let Ok(dir) = fs::File::open(parent)
    {
        let _ = dir.sync_all();
    }
    #[cfg(not(unix))]
    let _ = path;
}

/// Downloads and cryptographically verifies `offer` into `dir` (Finding 6):
/// - Never wipes `dir` first.
/// - Reuses an already-verified installer (0 network requests when cached signed sidecars match).
/// - Fetches `SHA256SUMS` + `SHA256SUMS.sig` with retry and verifies Ed25519 signature before
///   touching the installer URL.
/// - Downloads into `<asset>.part` with `<asset>.part.sha256` sidecar, resuming via `Range` on
///   transient failures or after cancellation (`progress.stop()`).
/// - Deletes bad `.part` + sidecar on checksum mismatch (`Trouble::Damaged`).
/// - Atomically promotes verified `.part` to `dir.join(&offer.asset)`.
#[cfg(feature = "signed-update")]
pub fn download(
    config: &UpdateConfig,
    net: &dyn UpdateNet,
    offer: &Offer,
    dir: &Path,
    public_keys: &[&str],
    progress: &Progress,
) -> Result<Verified, Trouble> {
    if progress.is_stopped() {
        return Err(Trouble::Stopped);
    }
    if !safe_segment(&offer.tag) || !safe_segment(&offer.asset) {
        return Err(Trouble::NotVerified);
    }
    fs::create_dir_all(dir).map_err(|e| Trouble::Download(e.to_string()))?;

    // Fast path: reuse an already-verified file with valid cached signed metadata (0 network requests).
    if let Some(verified) = reuse_cached_verified(dir, offer, public_keys) {
        let _ = fs::remove_file(sidecar_path(dir, &offer.asset, "part"));
        let _ = fs::remove_file(sidecar_path(dir, &offer.asset, "part.sha256"));
        progress.set_percent(100);
        return Ok(verified);
    }

    let sums = fetch_small(config, net, &offer.sums_url(&config.repo), progress)?;
    let sig_bytes = fetch_small(config, net, &offer.sums_sig_url(&config.repo), progress)?;
    let signature = String::from_utf8(sig_bytes).map_err(|_| Trouble::NotVerified)?;
    let expected = verify_sums_and_expected(&sums, &signature, offer, public_keys)
        .ok_or(Trouble::NotVerified)?;

    let final_file = dir.join(&offer.asset);
    let part_file = sidecar_path(dir, &offer.asset, "part");
    let part_sha_file = sidecar_path(dir, &offer.asset, "part.sha256");
    let sums_file = sidecar_path(dir, &offer.asset, "SHA256SUMS");
    let sig_file = sidecar_path(dir, &offer.asset, "SHA256SUMS.sig");

    // Reuse an already-verified final file even if cached sidecars were absent.
    if final_file.is_file()
        && sha256_file(&final_file).is_ok_and(|h| sha256_matches(&h, &expected))
    {
        let _ = fs::remove_file(&part_file);
        let _ = fs::remove_file(&part_sha_file);
        let _ = write_atomic(&sums_file, &sums);
        let _ = write_atomic(&sig_file, signature.as_bytes());
        progress.set_percent(100);
        return Ok(Verified { file: final_file, sums, signature });
    }

    // Discard any stale partial download that does not belong to this signed checksum.
    let recorded_sha = fs::read_to_string(&part_sha_file).ok().map(|s| s.trim().to_owned());
    if !recorded_sha.as_deref().is_some_and(|s| sha256_matches(s, &expected)) {
        let _ = fs::remove_file(&part_file);
        write_atomic(&part_sha_file, expected.as_bytes())
            .map_err(|e| Trouble::Download(e.to_string()))?;
    } else if !part_file.is_file() {
        write_atomic(&part_sha_file, expected.as_bytes())
            .map_err(|e| Trouble::Download(e.to_string()))?;
    }

    let asset_url = offer.asset_url(&config.repo);
    retry_with_backoff(&config.retry_delays, progress, || {
        let resume_from = fs::metadata(&part_file).map(|m| m.len()).unwrap_or(0);
        net.download(&asset_url, &part_file, resume_from, config.max_installer_bytes, progress)
            .map(|_| ())
    })?;

    if progress.is_stopped() {
        return Err(Trouble::Stopped);
    }

    let matches = part_file.is_file()
        && sha256_file(&part_file).is_ok_and(|h| sha256_matches(&h, &expected));
    if !matches {
        let _ = fs::remove_file(&part_file);
        let _ = fs::remove_file(&part_sha_file);
        return Err(Trouble::Damaged);
    }

    if final_file.exists() {
        let _ = fs::remove_file(&final_file);
    }
    fs::rename(&part_file, &final_file).map_err(|e| Trouble::Download(e.to_string()))?;
    sync_parent_dir(&final_file);
    let _ = fs::remove_file(&part_sha_file);
    let _ = write_atomic(&sums_file, &sums);
    let _ = write_atomic(&sig_file, signature.as_bytes());
    progress.set_percent(100);

    Ok(Verified { file: final_file, sums, signature })
}

/// Hands a verified update to `install::install_retrying`, preserving `Why` on [`Handed`] (Finding 7).
#[cfg(feature = "signed-update")]
pub fn install(
    config: &UpdateConfig,
    verified: &Verified,
    trust: &install::Trust,
    retry_failed: bool,
) -> Result<Handed, Trouble> {
    match install::install_retrying(
        &verified.file,
        &config.app_name,
        &verified.sums,
        Some(&verified.signature),
        trust,
        retry_failed,
    ) {
        Ok(installation) => Ok(handed_from(installation)),
        Err(install::InstallError::Refused(_)) => Err(Trouble::NotVerified),
        Err(install::InstallError::Io(e)) => Err(Trouble::Open(e.to_string())),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::sync::Mutex;

    type RecordedRequest = (String, Vec<(String, String)>);

    struct MockNet {
        pages: Mutex<VecDeque<Result<Page, NetError>>>,
        requests: Mutex<Vec<RecordedRequest>>,
    }

    impl MockNet {
        fn new(pages: Vec<Result<Page, NetError>>) -> Self {
            Self { pages: Mutex::new(pages.into()), requests: Mutex::new(Vec::new()) }
        }

        fn requests(&self) -> Vec<RecordedRequest> {
            self.requests.lock().unwrap().clone()
        }
    }

    impl UpdateNet for MockNet {
        fn page(
            &self,
            url: &str,
            headers: &[(&str, &str)],
            _max: usize,
            _progress: &Progress,
        ) -> Result<Page, NetError> {
            self.requests.lock().unwrap().push((
                url.to_owned(),
                headers.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect(),
            ));
            self.pages
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| Err(NetError::Io("unexpected request".into())))
        }

        fn download(
            &self,
            _url: &str,
            _part: &Path,
            _resume_from: u64,
            _max: u64,
            _progress: &Progress,
        ) -> Result<DownloadResult, NetError> {
            Err(NetError::Io("not used".into()))
        }
    }

    fn config() -> UpdateConfig {
        UpdateConfig::new("demo", "app", "Demo App", Repo::parse("kslabs-apps/demo").unwrap())
    }

    fn sample_offer(version: &str) -> Offer {
        Offer {
            version: version.to_owned(),
            tag: format!("v{version}"),
            asset: format!("ks-demo-v{version}-macos-arm64.dmg"),
            sha256: Some("a".repeat(64)),
            summary: vec!["Fix".to_owned()],
        }
    }

    #[test]
    fn not_modified_preserves_known_newer_offer_and_dev_build_skips_network() {
        let now = SystemTime::UNIX_EPOCH + Duration::from_secs(1_000);
        let known = sample_offer("1.5.0");
        let net = MockNet::new(vec![Ok(Page::not_modified(Some("\"e1\"".into())))]);
        let res = check(
            &config(),
            &net,
            Platform::MacosArm64,
            "1.4.0",
            Some(&known),
            Some("\"e1\""),
            false,
            now,
        );
        assert_eq!(res.outcome, CheckOutcome::Available(known));
        assert_eq!(res.etag.as_deref(), Some("\"e1\""));
        let reqs = net.requests();
        assert_eq!(reqs.len(), 1);
        assert!(reqs[0].1.iter().any(|(k, v)| k == "If-None-Match" && v == "\"e1\""));

        let empty = MockNet::new(vec![]);
        let dev = check(&config(), &empty, Platform::MacosArm64, "0.0.0", None, None, true, now);
        assert_eq!(dev.outcome, CheckOutcome::UpToDate);
        assert!(empty.requests().is_empty());
    }

    #[test]
    fn not_modified_on_up_to_date_sends_if_none_match_and_preserves_etag() {
        let now = SystemTime::UNIX_EPOCH + Duration::from_secs(1_000);
        let net = MockNet::new(vec![
            Ok(Page::not_modified(None)),
            Ok(Page::not_modified(Some("\"e3\"".into()))),
        ]);
        let res = check(
            &config(),
            &net,
            Platform::MacosArm64,
            "1.4.0",
            None,
            Some(" \"e2\" "),
            false,
            now,
        );
        assert_eq!(res.outcome, CheckOutcome::UpToDate);
        assert_eq!(res.etag.as_deref(), Some("\"e2\""));
        assert!(net.requests()[0].1.iter().any(|(k, v)| k == "If-None-Match" && v == "\"e2\""));

        let refreshed = check(
            &config(),
            &net,
            Platform::MacosArm64,
            "1.4.0",
            None,
            Some("\"e2\""),
            false,
            now,
        );
        assert_eq!(refreshed.outcome, CheckOutcome::UpToDate);
        assert_eq!(refreshed.etag.as_deref(), Some("\"e3\""));
        assert!(net.requests()[1].1.iter().any(|(k, v)| k == "If-None-Match" && v == "\"e2\""));

        // Invalid known offer must not send If-None-Match so a full 200 manifest can recover it.
        let mut invalid = sample_offer("1.5.0");
        invalid.sha256 = Some("not-a-sha".to_owned());
        let manifest_body = format!(
            r#"{{"schema":1,"apps":{{"demo":{{"app":{{"macos":{{"version":"1.5.0","tag":"v1.5.0","asset":"ks-demo-v1.5.0-macos-arm64.dmg","sha256":"{}"}}}}}}}}}}"#,
            "c".repeat(64)
        );
        let recover = MockNet::new(vec![Ok(Page {
            status: 200,
            body: manifest_body.into_bytes(),
            etag: Some("\"e4\"".into()),
            retry_after: None,
            unchanged: false,
        })]);
        let recovered = check(
            &config(),
            &recover,
            Platform::MacosArm64,
            "1.4.0",
            Some(&invalid),
            Some("\"e1\""),
            false,
            now,
        );
        assert!(!recover.requests()[0].1.iter().any(|(k, _)| k == "If-None-Match"));
        assert!(matches!(recovered.outcome, CheckOutcome::Available(_)));
        assert_eq!(recovered.etag.as_deref(), Some("\"e4\""));
    }

    #[test]
    fn rate_limit_returns_busy_with_backoff() {
        let now = SystemTime::UNIX_EPOCH + Duration::from_secs(1_000);
        let net = MockNet::new(vec![Err(NetError::Http {
            status: 429,
            retry_after: Some(Duration::from_secs(300)),
            detail: String::new(),
        })]);
        let res = check(&config(), &net, Platform::MacosArm64, "1.0.0", None, None, false, now);
        assert_eq!(
            res.outcome,
            CheckOutcome::Busy { retry_after: Some(Duration::from_secs(300)) }
        );
    }

    #[test]
    fn fallback_never_overwrites_newer_known_offer() {
        let now = SystemTime::UNIX_EPOCH + Duration::from_secs(1_000);
        let known = sample_offer("1.8.0");
        let older_releases = format!(
            r#"[{{"tag_name":"v1.6.0","assets":[{{"name":"ks-demo-v1.6.0-macos-arm64.dmg","size":10,"digest":"sha256:{}","browser_download_url":"https://github.com/kslabs-apps/demo/releases/download/v1.6.0/ks-demo-v1.6.0-macos-arm64.dmg"}}]}}]"#,
            "b".repeat(64)
        );
        let net = MockNet::new(vec![
            Err(NetError::Io("offline".into())),
            Ok(Page::ok(older_releases.into_bytes())),
        ]);
        let res = check(
            &config(),
            &net,
            Platform::MacosArm64,
            "1.5.0",
            Some(&known),
            Some("\"e1\""),
            true,
            now,
        );
        assert_eq!(res.outcome, CheckOutcome::Available(known));
        assert_eq!(res.etag, None);
    }

    #[test]
    fn net_error_retryability() {
        assert!(!NetError::Stopped.is_retryable());
        assert!(NetError::Io("reset".into()).is_retryable());
        for s in [408, 429, 500, 502, 503, 504] {
            assert!(NetError::Http { status: s, retry_after: None, detail: String::new() }.is_retryable());
        }
        for s in [400, 401, 403, 404, 410] {
            assert!(!NetError::Http { status: s, retry_after: None, detail: String::new() }.is_retryable());
        }
    }

    #[test]
    fn rolled_back_reads_and_clears_stale_markers() {
        let dir = std::env::temp_dir().join(format!("ks-engine-rb-{}", confirm::new_nonce()));
        fs::create_dir_all(&dir).unwrap();
        let mac = dir.join("failed-update.json");
        let win = dir.join("failed-install.json");

        fs::write(
            &mac,
            format!(r#"{{"version":"1.5.0","sha256":"{}","at":"2026-12-27T00:00:00Z"}}"#, "a".repeat(64)),
        )
        .unwrap();
        assert_eq!(rolled_back_at(&mac, Some(&win), "1.4.0").as_deref(), Some("1.5.0"));
        assert!(mac.exists(), "newer failed update stays recorded");
        assert_eq!(rolled_back_at(&mac, Some(&win), "1.5.0"), None);
        assert!(!mac.exists(), "stale Mac marker is cleared");

        fs::write(&win, r#"{"reason":"cancelled","code":1602,"at":"2026-12-27T00:00:00Z"}"#).unwrap();
        assert_eq!(rolled_back_at(&mac, Some(&win), "1.5.0").as_deref(), Some(""));
        assert_eq!(
            rolled_back_reason_at(&mac, Some(&win), "1.5.0"),
            Some((String::new(), Some("cancelled".to_owned())))
        );

        fs::write(&win, "{torn").unwrap();
        assert_eq!(rolled_back_at(&mac, Some(&win), "1.5.0"), None);
        assert!(!win.exists(), "corrupt Windows marker is cleared");

        let _ = fs::remove_dir_all(&dir);
    }

    #[cfg(feature = "signed-update")]
    #[test]
    fn why_keys_match_common_en_json() {
        let en = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/../lang/common/en.json")).unwrap();
        let json = Json::parse(&en).unwrap();
        for why in [
            install::Why::QuarantineRemains,
            install::Why::NotWritable,
            install::Why::Translocated,
            install::Why::DiskImage,
            install::Why::NotPackaged,
            install::Why::DevBuild,
        ] {
            let key = why_key(why).unwrap();
            assert!(json.get(key).and_then(Json::as_str).is_some(), "missing {key}");
        }
        assert_eq!(why_key(install::Why::NotMac), None);
        assert_eq!(why_key(install::Why::NotSigned), None);
        let handed = handed_from(install::Installation::Handed {
            how: install::Opened::Mac,
            why: install::Why::QuarantineRemains,
        });
        assert_eq!(handed.why, Some(install::Why::QuarantineRemains));
        assert_eq!(handed.said, "common.appUpdate.openedMacCloses");
    }
}
