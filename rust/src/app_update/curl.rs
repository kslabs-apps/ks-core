//! System `curl` transport for [`super::engine::UpdateNet`] (feature `curl-transport`).
//!
//! Invokes `/usr/bin/curl` on macOS/Unix and `%SystemRoot%\System32\curl.exe` on Windows
//! (`CREATE_NO_WINDOW`) to reuse native OS certificate stores and Happy Eyeballs multi-IP
//! fallback with zero extra crate dependencies.
//!
//! Proxy note: `curl` reads standard proxy environment variables (`HTTPS_PROXY`, `HTTP_PROXY`,
//! `ALL_PROXY`, `NO_PROXY`), NOT macOS/Windows GUI system proxy settings.

use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};

use super::engine::{DownloadResult, NetError, Page, Progress, UpdateNet};
use crate::content_range::{ContentRange, parse_content_range};
use crate::http_date::parse_retry_after;

const POLL_INTERVAL: Duration = Duration::from_millis(20);
const MAX_REDIRECTS: &str = "5";
const DEFAULT_CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const DEFAULT_SPEED_TIME: Duration = Duration::from_secs(30);
const SPEED_LIMIT: &str = "1";

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

/// HTTP transport backed by the system `curl` binary.
#[derive(Clone, Debug)]
pub struct CurlTransport {
    allow_loopback_http: bool,
    connect_timeout: Duration,
    speed_time: Duration,
}

impl Default for CurlTransport {
    fn default() -> Self {
        Self::new()
    }
}

impl CurlTransport {
    /// Production transport: strictly HTTPS only (`--proto =https --proto-redir =https`).
    pub fn new() -> Self {
        Self {
            allow_loopback_http: false,
            connect_timeout: DEFAULT_CONNECT_TIMEOUT,
            speed_time: DEFAULT_SPEED_TIME,
        }
    }

    /// Loopback test transport: permits `http://127.0.0.1` and `http://[::1]` in addition to HTTPS.
    pub fn for_loopback_http() -> Self {
        Self {
            allow_loopback_http: true,
            connect_timeout: DEFAULT_CONNECT_TIMEOUT,
            speed_time: DEFAULT_SPEED_TIME,
        }
    }

    /// Overrides the connect timeout (`--connect-timeout`) and stall timeout (`--speed-time`).
    pub fn with_timeouts(mut self, connect_timeout: Duration, speed_time: Duration) -> Self {
        self.connect_timeout = connect_timeout.max(Duration::from_secs(1));
        self.speed_time = speed_time.max(Duration::from_secs(1));
        self
    }

    fn validate_url(&self, url: &str) -> Result<bool, NetError> {
        if url.starts_with("https://") {
            return Ok(false);
        }
        if self.allow_loopback_http && is_loopback_http(url) {
            return Ok(true);
        }
        Err(NetError::Io(format!("refused URL scheme for curl transport: {url}")))
    }
}

fn is_loopback_http(url: &str) -> bool {
    let Some(rest) = url.strip_prefix("http://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or(rest);
    if authority.contains('@') {
        return false;
    }
    if authority == "127.0.0.1" || authority == "[::1]" {
        return true;
    }
    if let Some(port) = authority.strip_prefix("127.0.0.1:") {
        return !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit());
    }
    if let Some(port) = authority.strip_prefix("[::1]:") {
        return !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit());
    }
    false
}

fn curl_binary() -> PathBuf {
    #[cfg(windows)]
    {
        if let Some(root) = std::env::var_os("SystemRoot").filter(|s| !s.is_empty()) {
            let candidate = PathBuf::from(root).join("System32").join("curl.exe");
            if candidate.is_file() {
                return candidate;
            }
        }
        PathBuf::from("curl.exe")
    }
    #[cfg(not(windows))]
    {
        PathBuf::from("/usr/bin/curl")
    }
}

fn base_command(loopback_http: bool, connect_timeout: Duration, speed_time: Duration) -> Command {
    let connect_secs = connect_timeout.as_secs().max(1).to_string();
    let speed_secs = speed_time.as_secs().max(1).to_string();
    let mut cmd = Command::new(curl_binary());
    cmd.args([
        "--disable",
        "--silent",
        "--show-error",
        "--location",
        "--max-redirs",
        MAX_REDIRECTS,
        "--connect-timeout",
        &connect_secs,
        "--speed-limit",
        SPEED_LIMIT,
        "--speed-time",
        &speed_secs,
    ]);
    if loopback_http {
        cmd.args(["--proto", "=http,https", "--proto-redir", "=http,https"]);
    } else {
        cmd.args(["--proto", "=https", "--proto-redir", "=https"]);
    }
    cmd.stdin(Stdio::null());
    cmd.stdout(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    cmd
}

struct TempFile(PathBuf);

impl TempFile {
    fn in_dir(dir: &Path, stem: &str, ext: &str) -> Self {
        let id = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let nanos = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        Self(dir.join(format!("{stem}.{}-{nanos}-{id}.{ext}", std::process::id())))
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempFile {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

struct ChildGuard {
    child: Option<Child>,
}

impl ChildGuard {
    fn new(child: Child) -> Self {
        Self { child: Some(child) }
    }

    fn try_wait(&mut self) -> io::Result<Option<std::process::ExitStatus>> {
        self.child.as_mut().expect("child active").try_wait()
    }

    fn kill_and_wait(&mut self) {
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }

    fn take_finished(&mut self) {
        self.child = None;
    }
}

impl Drop for ChildGuard {
    fn drop(&mut self) {
        self.kill_and_wait();
    }
}

#[derive(Clone, Debug, Default)]
struct ParsedHeaders {
    status: Option<u16>,
    etag: Option<String>,
    retry_after: Option<Duration>,
    content_range: Option<String>,
    content_length: Option<u64>,
}

fn parse_final_headers(raw: &[u8]) -> ParsedHeaders {
    let text = String::from_utf8_lossy(raw);
    let normalized = text.replace("\r\n", "\n");
    let mut final_block: Option<&str> = None;

    for block in normalized.split("\n\n") {
        let trimmed = block.trim();
        let Some(first_line) = trimmed.lines().next() else {
            continue;
        };
        if let Some(status) = parse_status_line(first_line) {
            // Skip informational (1xx) and intermediate redirect responses when polling mid-transfer.
            if (100..=199).contains(&status) || matches!(status, 301 | 302 | 303 | 307 | 308) {
                if final_block.is_none() {
                    final_block = Some(trimmed);
                }
            } else {
                final_block = Some(trimmed);
            }
        }
    }

    let Some(block) = final_block else {
        return ParsedHeaders::default();
    };

    let mut out = ParsedHeaders::default();
    let mut lines = block.lines();
    if let Some(status_line) = lines.next() {
        out.status = parse_status_line(status_line);
    }
    let now = SystemTime::now();
    for line in lines {
        let Some((name, value)) = line.split_once(':') else {
            continue;
        };
        let value = value.trim();
        if name.eq_ignore_ascii_case("etag") && !value.is_empty() {
            out.etag = Some(value.to_owned());
        } else if name.eq_ignore_ascii_case("retry-after") {
            out.retry_after = parse_retry_after(value, now);
        } else if name.eq_ignore_ascii_case("content-range") {
            out.content_range = Some(value.to_owned());
        } else if name.eq_ignore_ascii_case("content-length") {
            out.content_length = value.parse().ok();
        }
    }
    out
}

fn parse_status_line(line: &str) -> Option<u16> {
    let mut parts = line.split_whitespace();
    let proto = parts.next()?;
    if !proto.starts_with("HTTP/") {
        return None;
    }
    parts.next()?.parse().ok()
}

fn read_headers(path: &Path) -> ParsedHeaders {
    fs::read(path).map(|b| parse_final_headers(&b)).unwrap_or_default()
}

fn read_stderr_short(path: &Path) -> String {
    let text = fs::read_to_string(path).unwrap_or_default();
    let trimmed = text.trim();
    if trimmed.len() > 300 {
        trimmed.chars().take(300).collect()
    } else {
        trimmed.to_owned()
    }
}

fn file_len(path: &Path) -> u64 {
    fs::metadata(path).map(|m| m.len()).unwrap_or(0)
}

fn validate_206_range(headers: &ParsedHeaders, resume_from: u64) -> Option<u64> {
    let cr_value = headers.content_range.as_deref()?;
    let ContentRange::Bytes { first, last, complete: Some(total) } = parse_content_range(cr_value)?
    else {
        return None;
    };
    if first != resume_from || last.saturating_add(1) != total {
        return None;
    }
    if let Some(cl) = headers.content_length
        && resume_from.checked_add(cl) != Some(total)
    {
        return None;
    }
    Some(total)
}

fn append_file(src: &Path, dst: &Path) -> io::Result<u64> {
    let mut reader = File::open(src)?;
    let mut writer = OpenOptions::new().create(true).append(true).open(dst)?;
    let copied = io::copy(&mut reader, &mut writer)?;
    writer.sync_all()?;
    Ok(copied)
}

fn replace_file(src: &Path, dst: &Path) -> io::Result<()> {
    if dst.exists() {
        let _ = fs::remove_file(dst);
    }
    if fs::rename(src, dst).is_err() {
        fs::copy(src, dst)?;
        let _ = fs::remove_file(src);
    }
    Ok(())
}

fn is_valid_header_pair(name: &str, value: &str) -> bool {
    !name.is_empty()
        && !name.bytes().any(|b| b == b'\r' || b == b'\n' || b == b':')
        && !value.bytes().any(|b| b == b'\r' || b == b'\n')
}

enum PartialSaveOutcome {
    Preserved,
    InvalidRange,
}

fn persist_partial(
    chunk: &Path,
    part: &Path,
    headers: &ParsedHeaders,
    resume_from: u64,
) -> PartialSaveOutcome {
    if file_len(chunk) == 0 {
        return PartialSaveOutcome::Preserved;
    }
    match headers.status {
        Some(206) if resume_from > 0 => {
            if validate_206_range(headers, resume_from).is_some() {
                let _ = append_file(chunk, part);
                PartialSaveOutcome::Preserved
            } else {
                PartialSaveOutcome::InvalidRange
            }
        }
        Some(200) => {
            let _ = replace_file(chunk, part);
            PartialSaveOutcome::Preserved
        }
        _ => PartialSaveOutcome::Preserved,
    }
}

struct DownloadArgs<'a> {
    url: &'a str,
    loopback_http: bool,
    part: &'a Path,
    resume_from: u64,
    max: u64,
    progress: &'a Progress,
    already_restarted: bool,
}

impl CurlTransport {
    fn download_once(&self, args: DownloadArgs<'_>) -> Result<DownloadResult, NetError> {
        let DownloadArgs { url, loopback_http, part, resume_from, max, progress, already_restarted } =
            args;
        if progress.is_stopped() {
            return Err(NetError::Stopped);
        }

        let dir = part.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
        fs::create_dir_all(dir).map_err(|e| NetError::Io(e.to_string()))?;

        let stem = part
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "download".to_owned());
        let headers_tmp = TempFile::in_dir(dir, &stem, "headers");
        let chunk_tmp = TempFile::in_dir(dir, &stem, "chunk");
        let stderr_tmp = TempFile::in_dir(dir, &stem, "stderr");

        let stderr_file = File::create(stderr_tmp.path()).map_err(|e| NetError::Io(e.to_string()))?;
        let mut cmd = base_command(loopback_http, self.connect_timeout, self.speed_time);
        cmd.arg("--no-buffer")
            .arg("--dump-header")
            .arg(headers_tmp.path())
            .arg("--output")
            .arg(chunk_tmp.path())
            .stderr(Stdio::from(stderr_file));

        if resume_from > 0 {
            cmd.arg("--header").arg(format!("Range: bytes={resume_from}-"));
        }
        cmd.arg("--").arg(url);

        let child = cmd.spawn().map_err(|e| NetError::Io(format!("failed to start curl: {e}")))?;
        let mut guard = ChildGuard::new(child);

        let exit_status = loop {
            if progress.is_stopped() {
                guard.kill_and_wait();
                let headers = read_headers(headers_tmp.path());
                let _ = persist_partial(chunk_tmp.path(), part, &headers, resume_from);
                return Err(NetError::Stopped);
            }

            let headers = read_headers(headers_tmp.path());
            let chunk_bytes = file_len(chunk_tmp.path());

            match headers.status {
                Some(206) if resume_from > 0 => {
                    let Some(total) = validate_206_range(&headers, resume_from) else {
                        guard.kill_and_wait();
                        let _ = fs::remove_file(part);
                        if !already_restarted {
                            return self.download_once(DownloadArgs {
                                resume_from: 0,
                                already_restarted: true,
                                ..args
                            });
                        }
                        return Err(NetError::Io("server returned invalid Content-Range".to_owned()));
                    };
                    let done = resume_from.saturating_add(chunk_bytes);
                    if total > max || done > max {
                        guard.kill_and_wait();
                        return Err(NetError::Io("download exceeded maximum allowed size".to_owned()));
                    }
                    if let Some(pct) = done.saturating_mul(100).checked_div(total) {
                        progress.set_percent(pct.min(99) as u8);
                    }
                }
                Some(200) => {
                    if chunk_bytes > max || headers.content_length.is_some_and(|cl| cl > max) {
                        guard.kill_and_wait();
                        return Err(NetError::Io("download exceeded maximum allowed size".to_owned()));
                    }
                    if let Some(total) = headers.content_length.filter(|t| *t > 0) {
                        progress.set_percent(((chunk_bytes.saturating_mul(100)) / total).min(99) as u8);
                    }
                }
                _ => {
                    if chunk_bytes > max {
                        guard.kill_and_wait();
                        return Err(NetError::Io("download exceeded maximum allowed size".to_owned()));
                    }
                }
            }

            match guard.try_wait().map_err(|e| NetError::Io(e.to_string()))? {
                Some(status) => {
                    guard.take_finished();
                    break status;
                }
                None => std::thread::sleep(POLL_INTERVAL),
            }
        };

        let headers = read_headers(headers_tmp.path());

        if progress.is_stopped() {
            let _ = persist_partial(chunk_tmp.path(), part, &headers, resume_from);
            return Err(NetError::Stopped);
        }

        if !exit_status.success() {
            let detail = read_stderr_short(stderr_tmp.path());
            if let PartialSaveOutcome::InvalidRange =
                persist_partial(chunk_tmp.path(), part, &headers, resume_from)
            {
                let _ = fs::remove_file(part);
                if !already_restarted {
                    return self.download_once(DownloadArgs {
                        resume_from: 0,
                        already_restarted: true,
                        ..args
                    });
                }
                return Err(NetError::Io("server returned invalid Content-Range".to_owned()));
            }
            let msg = if detail.is_empty() {
                format!("curl exited with {exit_status}")
            } else {
                detail
            };
            return Err(NetError::Io(msg));
        }

        let status = headers.status.unwrap_or(0);
        if resume_from > 0 && status == 416 {
            let _ = fs::remove_file(part);
            if !already_restarted {
                return self.download_once(DownloadArgs {
                    resume_from: 0,
                    already_restarted: true,
                    ..args
                });
            }
            return Err(NetError::Http {
                status: 416,
                retry_after: headers.retry_after,
                detail: "range not satisfiable".to_owned(),
            });
        }

        if resume_from > 0 && status == 206 {
            let Some(total) = validate_206_range(&headers, resume_from) else {
                let _ = fs::remove_file(part);
                if !already_restarted {
                    return self.download_once(DownloadArgs {
                        resume_from: 0,
                        already_restarted: true,
                        ..args
                    });
                }
                return Err(NetError::Io("server returned invalid Content-Range".to_owned()));
            };
            if total > max {
                return Err(NetError::Io("download exceeded maximum allowed size".to_owned()));
            }
            append_file(chunk_tmp.path(), part).map_err(|e| NetError::Io(e.to_string()))?;
            let final_len = file_len(part);
            if final_len != total {
                return Err(NetError::Io(format!(
                    "resumed download length mismatch: got {final_len}, expected {total}"
                )));
            }
            return Ok(DownloadResult { bytes: final_len, resumed: true, restarted: already_restarted });
        }

        if status == 200 {
            let chunk_bytes = file_len(chunk_tmp.path());
            if chunk_bytes > max {
                return Err(NetError::Io("download exceeded maximum allowed size".to_owned()));
            }
            if let Some(expected_len) = headers.content_length
                && chunk_bytes != expected_len
            {
                let _ = replace_file(chunk_tmp.path(), part);
                return Err(NetError::Io(format!(
                    "download ended early: got {chunk_bytes}, expected {expected_len}"
                )));
            }
            replace_file(chunk_tmp.path(), part).map_err(|e| NetError::Io(e.to_string()))?;
            return Ok(DownloadResult {
                bytes: chunk_bytes,
                resumed: false,
                restarted: resume_from > 0 || already_restarted,
            });
        }

        if status >= 400 {
            return Err(NetError::Http {
                status,
                retry_after: headers.retry_after,
                detail: String::new(),
            });
        }

        Err(NetError::Io(format!("unexpected HTTP status {status}")))
    }
}

impl UpdateNet for CurlTransport {
    fn page(
        &self,
        url: &str,
        headers: &[(&str, &str)],
        max: usize,
        progress: &Progress,
    ) -> Result<Page, NetError> {
        if progress.is_stopped() {
            return Err(NetError::Stopped);
        }
        let loopback_http = self.validate_url(url)?;

        let tmp_dir = std::env::temp_dir();
        let headers_tmp = TempFile::in_dir(&tmp_dir, "ks-page", "headers");
        let body_tmp = TempFile::in_dir(&tmp_dir, "ks-page", "body");
        let stderr_tmp = TempFile::in_dir(&tmp_dir, "ks-page", "stderr");

        let stderr_file = File::create(stderr_tmp.path()).map_err(|e| NetError::Io(e.to_string()))?;
        let mut cmd = base_command(loopback_http, self.connect_timeout, self.speed_time);
        cmd.arg("--dump-header")
            .arg(headers_tmp.path())
            .arg("--output")
            .arg(body_tmp.path())
            .stderr(Stdio::from(stderr_file));

        for (name, value) in headers {
            if !is_valid_header_pair(name, value) {
                return Err(NetError::Io("invalid HTTP header".to_owned()));
            }
            cmd.arg("--header").arg(format!("{name}: {value}"));
        }
        cmd.arg("--").arg(url);

        let child = cmd.spawn().map_err(|e| NetError::Io(format!("failed to start curl: {e}")))?;
        let mut guard = ChildGuard::new(child);

        let exit_status = loop {
            if progress.is_stopped() {
                guard.kill_and_wait();
                return Err(NetError::Stopped);
            }
            if file_len(body_tmp.path()) > max as u64 {
                guard.kill_and_wait();
                return Err(NetError::Io("response exceeded maximum allowed size".to_owned()));
            }
            match guard.try_wait().map_err(|e| NetError::Io(e.to_string()))? {
                Some(status) => {
                    guard.take_finished();
                    break status;
                }
                None => std::thread::sleep(POLL_INTERVAL),
            }
        };

        if !exit_status.success() {
            let detail = read_stderr_short(stderr_tmp.path());
            let msg = if detail.is_empty() {
                format!("curl exited with {exit_status}")
            } else {
                detail
            };
            return Err(NetError::Io(msg));
        }

        let parsed = read_headers(headers_tmp.path());
        let status = parsed.status.unwrap_or(0);

        if status == 304 {
            return Ok(Page {
                status: 304,
                body: Vec::new(),
                etag: parsed.etag,
                retry_after: parsed.retry_after,
                unchanged: true,
            });
        }

        if status >= 400 {
            return Err(NetError::Http {
                status,
                retry_after: parsed.retry_after,
                detail: String::new(),
            });
        }

        if file_len(body_tmp.path()) > max as u64 {
            return Err(NetError::Io("response exceeded maximum allowed size".to_owned()));
        }
        let body = fs::read(body_tmp.path()).map_err(|e| NetError::Io(e.to_string()))?;
        if body.len() > max {
            return Err(NetError::Io("response exceeded maximum allowed size".to_owned()));
        }

        Ok(Page {
            status,
            body,
            etag: parsed.etag,
            retry_after: parsed.retry_after,
            unchanged: false,
        })
    }

    fn download(
        &self,
        url: &str,
        part: &Path,
        resume_from: u64,
        max: u64,
        progress: &Progress,
    ) -> Result<DownloadResult, NetError> {
        let loopback_http = self.validate_url(url)?;
        self.download_once(DownloadArgs {
            url,
            loopback_http,
            part,
            resume_from,
            max,
            progress,
            already_restarted: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loopback_url_validation_blocks_external_http_and_tricks() {
        assert!(is_loopback_http("http://127.0.0.1:8080/updates.json"));
        assert!(is_loopback_http("http://127.0.0.1/a"));
        assert!(is_loopback_http("http://[::1]:9000/file.dmg"));
        assert!(is_loopback_http("http://[::1]/a"));
        assert!(!is_loopback_http("http://example.com/a"));
        assert!(!is_loopback_http("http://127.0.0.1.evil.com/a"));
        assert!(!is_loopback_http("http://127.0.0.1@evil.com/a"));
        assert!(!is_loopback_http("file:///etc/passwd"));

        let prod = CurlTransport::new();
        assert_eq!(prod.validate_url("https://example.com/a"), Ok(false));
        assert!(prod.validate_url("http://127.0.0.1:8080/a").is_err());

        let loopb = CurlTransport::for_loopback_http();
        assert_eq!(loopb.validate_url("https://example.com/a"), Ok(false));
        assert_eq!(loopb.validate_url("http://127.0.0.1:8080/a"), Ok(true));
        assert!(loopb.validate_url("http://example.com/a").is_err());
    }

    #[test]
    fn parses_final_header_block_across_redirects() {
        let raw = b"HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/final\r\n\r\n\
                    HTTP/1.1 206 Partial Content\r\nETag: \"abc\"\r\nRetry-After: 45\r\n\
                    Content-Range: bytes 100-199/200\r\nContent-Length: 100\r\n\r\n";
        let h = parse_final_headers(raw);
        assert_eq!(h.status, Some(206));
        assert_eq!(h.etag.as_deref(), Some("\"abc\""));
        assert_eq!(h.retry_after, Some(Duration::from_secs(45)));
        assert_eq!(validate_206_range(&h, 100), Some(200));
        assert_eq!(validate_206_range(&h, 99), None);
    }

    #[test]
    fn rejects_invalid_206_content_ranges() {
        let open_end = ParsedHeaders {
            status: Some(206),
            content_range: Some("bytes 10-99/*".into()),
            content_length: Some(90),
            ..Default::default()
        };
        assert_eq!(validate_206_range(&open_end, 10), None);

        let short_end = ParsedHeaders {
            status: Some(206),
            content_range: Some("bytes 10-50/100".into()),
            content_length: Some(41),
            ..Default::default()
        };
        assert_eq!(validate_206_range(&short_end, 10), None);

        let bad_cl = ParsedHeaders {
            status: Some(206),
            content_range: Some("bytes 10-99/100".into()),
            content_length: Some(89),
            ..Default::default()
        };
        assert_eq!(validate_206_range(&bad_cl, 10), None);
    }
}
