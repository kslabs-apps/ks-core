#![cfg(all(feature = "signed-update", feature = "curl-transport"))]
//! End-to-end integration tests for `ks_utility::app_update::engine` + `CurlTransport`
//! against a pure-stdlib `127.0.0.1` HTTP/1.1 test server and static deterministic Ed25519
//! vectors generated once with `node typescript/tools/update-sign.mjs`.
//!
//! Runs identically on macOS, Linux, and Windows with zero runtime Node or openssl dependency.

use std::collections::VecDeque;
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime};

use ks_utility::app_update::confirm;
use ks_utility::app_update::engine::{
    CheckOutcome, CurlTransport, DownloadResult, NetError, Page, Progress, Trouble, UpdateConfig,
    UpdateNet, check, download, handed_from, rolled_back_at, rolled_back_reason_at, why_key,
};
use ks_utility::app_update::install::{Installation, Opened, Why};
use ks_utility::app_update::manifest::Offer;
use ks_utility::app_update::{Platform, Repo};
use ks_utility::sha256::sha256_file;

// Static test vectors generated once via `node typescript/tools/update-sign.mjs`.
const ASSET_NAME: &str = "ks-demo-v1.2.0-macos-arm64.dmg";
const ASSET_LEN: usize = 262_144;
const ASSET_SHA256: &str = "8f2144a274ead978258dbbcc0b62c5b0ee7335eb2bf729fbb5ca4026af0f0a14";
const SUMS_BYTES: &[u8] =
    b"8f2144a274ead978258dbbcc0b62c5b0ee7335eb2bf729fbb5ca4026af0f0a14  ks-demo-v1.2.0-macos-arm64.dmg\n";
const GOOD_PUB: &str = "MCowBQYDK2VwAyEAYN0nylpAWjzpVBAHVWOcPhDXVjSaYePsEVEB5+tic5U=";
const GOOD_SIG: &str =
    "d7sb6v8/dYrsU7lou1eDHr40IHA+Vu/Gj4zz9N5bp9fS5S0Q25cfZ9RB59gnMSqKxET1XotFhKVEswdavaZ2Cg==";
const WRONG_SIG: &str =
    "syTuV5oIRFJ2MkMe94E7XQAgZqTlaBH7J7m9FKKLpvt9w0YgW6GlIF0Cwx+ph0fKveRzhYB2cSZQqvVy1L6oDA==";

fn test_payload() -> Vec<u8> {
    (0..ASSET_LEN).map(|i| ((i * 31 + 17) & 0xff) as u8).collect()
}

fn temp_dir(label: &str) -> PathBuf {
    static N: AtomicUsize = AtomicUsize::new(0);
    let nanos = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let dir = std::env::temp_dir().join(format!(
        "ks-upd-eng-{label}-{}-{nanos}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::Relaxed)
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

struct DirGuard(PathBuf);

impl DirGuard {
    fn new(label: &str) -> Self {
        Self(temp_dir(label))
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for DirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[derive(Clone, Debug)]
struct Request {
    path: String,
    headers: Vec<(String, String)>,
}

impl Request {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    fn range_start(&self) -> Option<u64> {
        self.header("range")?
            .strip_prefix("bytes=")?
            .strip_suffix('-')?
            .parse()
            .ok()
    }
}

struct LoopbackServer {
    port: u16,
    shutdown: Arc<AtomicBool>,
    requests: Arc<Mutex<Vec<Request>>>,
    handle: Option<JoinHandle<()>>,
}

impl LoopbackServer {
    fn start(
        handler: impl Fn(&Request, &mut TcpStream) + Send + Sync + 'static,
    ) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind loopback");
        listener.set_nonblocking(true).expect("set_nonblocking");
        let port = listener.local_addr().unwrap().port();
        let shutdown = Arc::new(AtomicBool::new(false));
        let requests = Arc::new(Mutex::new(Vec::new()));
        let handler = Arc::new(handler);

        let sd = Arc::clone(&shutdown);
        let reqs = Arc::clone(&requests);
        let handle = thread::spawn(move || {
            while !sd.load(Ordering::Acquire) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                        let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
                        let req = read_request(&mut stream);
                        if let Some(req) = req {
                            reqs.lock().unwrap().push(req.clone());
                            let h = Arc::clone(&handler);
                            thread::spawn(move || {
                                h(&req, &mut stream);
                                let _ = stream.flush();
                            });
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(10));
                    }
                    Err(_) => break,
                }
            }
        });

        Self { port, shutdown, requests, handle: Some(handle) }
    }

    fn base_url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    fn requests(&self) -> Vec<Request> {
        self.requests.lock().unwrap().clone()
    }

    fn clear_requests(&self) {
        self.requests.lock().unwrap().clear();
    }
}

impl Drop for LoopbackServer {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Release);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

fn read_request(stream: &mut TcpStream) -> Option<Request> {
    let mut reader = BufReader::new(stream.try_clone().ok()?);
    let mut line = String::new();
    if reader.read_line(&mut line).ok()? == 0 {
        return None;
    }
    let path = line.split_whitespace().nth(1)?.to_owned();
    let mut headers = Vec::new();
    loop {
        line.clear();
        if reader.read_line(&mut line).ok()? == 0 {
            break;
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            headers.push((k.trim().to_owned(), v.trim().to_owned()));
        }
    }
    Some(Request { path, headers })
}

fn write_response(stream: &mut TcpStream, status: &str, headers: &[(&str, &str)], body: &[u8]) {
    let mut head = format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n", body.len());
    for (k, v) in headers {
        head.push_str(&format!("{k}: {v}\r\n"));
    }
    head.push_str("\r\n");
    let _ = stream.write_all(head.as_bytes());
    if !body.is_empty() {
        let _ = stream.write_all(body);
    }
    let _ = stream.flush();
}

/// Rewrites GitHub URLs to the local `127.0.0.1` loopback test server and delegates directly
/// to the real [`CurlTransport::for_loopback_http()`].
struct LoopbackCurlNet {
    base_url: String,
    repo: Repo,
    inner: CurlTransport,
}

impl LoopbackCurlNet {
    fn new(base_url: String, repo: Repo) -> Self {
        Self { base_url, repo, inner: CurlTransport::for_loopback_http() }
    }

    fn map_url(&self, url: &str) -> String {
        let dl_prefix = self.repo.download_prefix();
        if let Some(rest) = url.strip_prefix(&dl_prefix) {
            return format!("{}/download/{rest}", self.base_url);
        }
        if url == self.repo.releases_api_url() {
            return format!("{}/api/releases", self.base_url);
        }
        url.to_owned()
    }
}

impl UpdateNet for LoopbackCurlNet {
    fn page(
        &self,
        url: &str,
        headers: &[(&str, &str)],
        max: usize,
        progress: &Progress,
    ) -> Result<Page, NetError> {
        self.inner.page(&self.map_url(url), headers, max, progress)
    }

    fn download(
        &self,
        url: &str,
        part: &Path,
        resume_from: u64,
        max: u64,
        progress: &Progress,
    ) -> Result<DownloadResult, NetError> {
        self.inner.download(&self.map_url(url), part, resume_from, max, progress)
    }
}

fn demo_repo() -> Repo {
    Repo::parse("kslabs-apps/demo").unwrap()
}

fn demo_config(server: &LoopbackServer) -> UpdateConfig {
    let mut cfg = UpdateConfig::new("demo", "app", "Demo App", demo_repo());
    cfg.manifest_url = format!("{}/updates.json", server.base_url());
    cfg.retry_delays = vec![Duration::from_millis(20), Duration::from_millis(40)];
    cfg
}

fn demo_offer() -> Offer {
    Offer {
        version: "1.2.0".to_owned(),
        tag: "v1.2.0".to_owned(),
        asset: ASSET_NAME.to_owned(),
        sha256: Some(ASSET_SHA256.to_owned()),
        summary: vec!["Faster".to_owned()],
    }
}

fn manifest_json() -> String {
    format!(
        r#"{{"schema":1,"apps":{{"demo":{{"app":{{"macos":{{"version":"1.2.0","tag":"v1.2.0","asset":"{ASSET_NAME}","sha256":"{ASSET_SHA256}","summary":["Faster"]}}}}}}}}}}"#
    )
}

fn serve_sums(req: &Request, stream: &mut TcpStream, sig: &str) -> bool {
    if req.path.ends_with("/SHA256SUMS") {
        write_response(stream, "200 OK", &[("Content-Type", "text/plain")], SUMS_BYTES);
        return true;
    }
    if req.path.ends_with("/SHA256SUMS.sig") {
        write_response(stream, "200 OK", &[("Content-Type", "text/plain")], sig.as_bytes());
        return true;
    }
    false
}

// 1. Normal manifest check + 304 Not Modified preserving known offer ("Later").
#[test]
fn scenario_1_manifest_check_and_304_preserves_known_offer() {
    let body = manifest_json();
    let server = LoopbackServer::start(move |req, stream| {
        if req.path == "/updates.json" {
            if req.header("if-none-match") == Some("\"etag-v120\"") {
                write_response(stream, "304 Not Modified", &[("ETag", "\"etag-v120\"")], &[]);
            } else {
                write_response(
                    stream,
                    "200 OK",
                    &[("Content-Type", "application/json"), ("ETag", "\"etag-v120\"")],
                    body.as_bytes(),
                );
            }
        } else {
            write_response(stream, "404 Not Found", &[], &[]);
        }
    });
    let cfg = demo_config(&server);
    let net = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let now = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);

    let first = check(&cfg, &net, Platform::MacosArm64, "1.1.0", None, None, false, now);
    let CheckOutcome::Available(offer) = first.outcome else {
        panic!("expected Available, got {:?}", first.outcome);
    };
    assert_eq!(offer.version, "1.2.0");
    assert_eq!(offer.asset, ASSET_NAME);
    assert_eq!(first.etag.as_deref(), Some("\"etag-v120\""));

    let second = check(
        &cfg,
        &net,
        Platform::MacosArm64,
        "1.1.0",
        Some(&offer),
        first.etag.as_deref(),
        false,
        now,
    );
    assert_eq!(second.outcome, CheckOutcome::Available(offer));
    assert_eq!(second.etag.as_deref(), Some("\"etag-v120\""));
}

// 2. Rate limit (429 + Retry-After) -> Busy.
#[test]
fn scenario_2_rate_limit_returns_busy() {
    let server = LoopbackServer::start(|_req, stream| {
        write_response(stream, "429 Too Many Requests", &[("Retry-After", "240")], b"slow down");
    });
    let cfg = demo_config(&server);
    let net = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let now = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);

    let res = check(&cfg, &net, Platform::MacosArm64, "1.0.0", None, None, false, now);
    assert_eq!(res.outcome, CheckOutcome::Busy { retry_after: Some(Duration::from_secs(240)) });
}

// 3. Fallback GitHub API never overwrites newer known offer.
#[test]
fn scenario_3_fallback_api_never_overwrites_newer_known_offer() {
    let older_api = format!(
        r#"[{{"tag_name":"v1.1.5","assets":[{{"name":"ks-demo-v1.1.5-macos-arm64.dmg","size":100,"digest":"sha256:{}","browser_download_url":"https://github.com/kslabs-apps/demo/releases/download/v1.1.5/ks-demo-v1.1.5-macos-arm64.dmg"}}]}}]"#,
        "c".repeat(64)
    );
    let server = LoopbackServer::start(move |req, stream| {
        if req.path == "/updates.json" {
            write_response(stream, "503 Service Unavailable", &[], b"down");
        } else if req.path == "/api/releases" {
            write_response(stream, "200 OK", &[("Content-Type", "application/json")], older_api.as_bytes());
        } else {
            write_response(stream, "404 Not Found", &[], &[]);
        }
    });
    let cfg = demo_config(&server);
    let net = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let now = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let known = demo_offer(); // 1.2.0 > 1.1.5

    let res = check(
        &cfg,
        &net,
        Platform::MacosArm64,
        "1.0.0",
        Some(&known),
        Some("\"e1\""),
        true,
        now,
    );
    assert_eq!(res.outcome, CheckOutcome::Available(known));
    assert_eq!(res.etag, None);
    assert!(server.requests().iter().any(|r| r.path == "/api/releases"));
}

// 4. Normal download + Ed25519 signature + SHA-256 + verified-file reuse (0 requests on 2nd download).
#[test]
fn scenario_4_download_verify_and_reuse_zero_requests() {
    let payload = Arc::new(test_payload());
    let p = Arc::clone(&payload);
    let server = LoopbackServer::start(move |req, stream| {
        if serve_sums(req, stream, GOOD_SIG) {
            return;
        }
        if req.path.ends_with(ASSET_NAME) {
            write_response(stream, "200 OK", &[("Accept-Ranges", "bytes")], &p);
            return;
        }
        write_response(stream, "404 Not Found", &[], &[]);
    });

    let dir = DirGuard::new("reuse");
    let cfg = demo_config(&server);
    let net = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let offer = demo_offer();
    let progress = Progress::new();

    let verified = download(&cfg, &net, &offer, dir.path(), &[GOOD_PUB], &progress).unwrap();
    assert_eq!(progress.percent(), 100);
    assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    assert!(!dir.path().join(format!("{ASSET_NAME}.part")).exists());
    assert!(!dir.path().join(format!("{ASSET_NAME}.part.sha256")).exists());
    assert_eq!(server.requests().len(), 3); // SUMS, SUMS.sig, asset

    server.clear_requests();
    let progress2 = Progress::new();
    let reused = download(&cfg, &net, &offer, dir.path(), &[GOOD_PUB], &progress2).unwrap();
    assert_eq!(reused.file, verified.file);
    assert_eq!(progress2.percent(), 100);
    assert!(server.requests().is_empty(), "expected 0 network requests on second download");
}

// 5. Mid-stream connection drop + automatic retry with Range 206 resume -> verified file.
#[test]
fn scenario_5_mid_stream_drop_and_range_206_resume() {
    let payload = Arc::new(test_payload());
    let attempt = Arc::new(AtomicUsize::new(0));
    let p = Arc::clone(&payload);
    let a = Arc::clone(&attempt);

    let server = LoopbackServer::start(move |req, stream| {
        if serve_sums(req, stream, GOOD_SIG) {
            return;
        }
        if req.path.ends_with(ASSET_NAME) {
            let n = a.fetch_add(1, Ordering::SeqCst);
            if n == 0 {
                // Claim full length, send first 65536 bytes, then drop TCP connection.
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
                    p.len()
                );
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(&p[..65_536]);
                let _ = stream.flush();
                return;
            }
            let start = req.range_start().expect("expected Range header on retry") as usize;
            let slice = &p[start..];
            let cr = format!("bytes {start}-{}/{}", p.len() - 1, p.len());
            write_response(stream, "206 Partial Content", &[("Content-Range", &cr)], slice);
            return;
        }
        write_response(stream, "404 Not Found", &[], &[]);
    });

    let dir = DirGuard::new("resume");
    let cfg = demo_config(&server);
    let net = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let progress = Progress::new();

    let verified = download(&cfg, &net, &demo_offer(), dir.path(), &[GOOD_PUB], &progress).unwrap();
    assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    assert_eq!(attempt.load(Ordering::SeqCst), 2);
    let range_req = server
        .requests()
        .into_iter()
        .filter(|r| r.path.ends_with(ASSET_NAME))
        .nth(1)
        .unwrap();
    assert_eq!(range_req.range_start(), Some(65_536));
}

// 6. Server ignoring Range (200 OK) and 416 Range Not Satisfiable -> clean restart from byte 0.
#[test]
fn scenario_6_server_200_ignore_range_and_416_and_bad_206_restart_cleanly() {
    let payload = Arc::new(test_payload());

    // 6a: Server ignores Range and answers 200 OK.
    {
        let p = Arc::clone(&payload);
        let server = LoopbackServer::start(move |req, stream| {
            if serve_sums(req, stream, GOOD_SIG) {
                return;
            }
            if req.path.ends_with(ASSET_NAME) {
                write_response(stream, "200 OK", &[], &p);
            }
        });
        let dir = DirGuard::new("ignore200");
        fs::write(dir.path().join(format!("{ASSET_NAME}.part")), &payload[..32_768]).unwrap();
        fs::write(dir.path().join(format!("{ASSET_NAME}.part.sha256")), ASSET_SHA256).unwrap();

        let verified = download(
            &demo_config(&server),
            &LoopbackCurlNet::new(server.base_url(), demo_repo()),
            &demo_offer(),
            dir.path(),
            &[GOOD_PUB],
            &Progress::new(),
        )
        .unwrap();
        assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    }

    // 6b: Server answers 416 on Range request, then 200 OK on restart.
    {
        let p = Arc::clone(&payload);
        let server = LoopbackServer::start(move |req, stream| {
            if serve_sums(req, stream, GOOD_SIG) {
                return;
            }
            if req.path.ends_with(ASSET_NAME) {
                if req.range_start().is_some() {
                    let cr = format!("bytes */{}", p.len());
                    write_response(stream, "416 Range Not Satisfiable", &[("Content-Range", &cr)], &[]);
                } else {
                    write_response(stream, "200 OK", &[], &p);
                }
            }
        });
        let dir = DirGuard::new("range416");
        fs::write(dir.path().join(format!("{ASSET_NAME}.part")), &payload[..32_768]).unwrap();
        fs::write(dir.path().join(format!("{ASSET_NAME}.part.sha256")), ASSET_SHA256).unwrap();

        let verified = download(
            &demo_config(&server),
            &LoopbackCurlNet::new(server.base_url(), demo_repo()),
            &demo_offer(),
            dir.path(),
            &[GOOD_PUB],
            &Progress::new(),
        )
        .unwrap();
        assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
        let asset_reqs: Vec<_> = server
            .requests()
            .into_iter()
            .filter(|r| r.path.ends_with(ASSET_NAME))
            .collect();
        assert_eq!(asset_reqs.len(), 2);
        assert!(asset_reqs[0].range_start().is_some());
        assert!(asset_reqs[1].range_start().is_none());
    }

    // 6c: Server answers 206 with mismatched Content-Range, then 200 OK on restart.
    {
        let p = Arc::clone(&payload);
        let server = LoopbackServer::start(move |req, stream| {
            if serve_sums(req, stream, GOOD_SIG) {
                return;
            }
            if req.path.ends_with(ASSET_NAME) {
                if req.range_start().is_some() {
                    // Wrong start offset (0 instead of 32768).
                    let cr = format!("bytes 0-{}/{}", p.len() - 1, p.len());
                    write_response(stream, "206 Partial Content", &[("Content-Range", &cr)], &p);
                } else {
                    write_response(stream, "200 OK", &[], &p);
                }
            }
        });
        let dir = DirGuard::new("bad206");
        fs::write(dir.path().join(format!("{ASSET_NAME}.part")), &payload[..32_768]).unwrap();
        fs::write(dir.path().join(format!("{ASSET_NAME}.part.sha256")), ASSET_SHA256).unwrap();

        let verified = download(
            &demo_config(&server),
            &LoopbackCurlNet::new(server.base_url(), demo_repo()),
            &demo_offer(),
            dir.path(),
            &[GOOD_PUB],
            &Progress::new(),
        )
        .unwrap();
        assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    }
}

// 7. Stop/Cancel mid-download kills real curl, preserves .part, and subsequent download resumes via Range.
#[test]
fn scenario_7_stop_mid_download_preserves_part_and_resumes() {
    let payload = Arc::new(test_payload());
    let first_stream_started = Arc::new(AtomicBool::new(false));
    let p = Arc::clone(&payload);
    let started = Arc::clone(&first_stream_started);

    let server = LoopbackServer::start(move |req, stream| {
        if serve_sums(req, stream, GOOD_SIG) {
            return;
        }
        if req.path.ends_with(ASSET_NAME) {
            if let Some(start) = req.range_start() {
                let start = start as usize;
                let cr = format!("bytes {start}-{}/{}", p.len() - 1, p.len());
                write_response(stream, "206 Partial Content", &[("Content-Range", &cr)], &p[start..]);
                return;
            }
            let head = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
                p.len()
            );
            if stream.write_all(head.as_bytes()).is_err() {
                return;
            }
            // Send first 32 KB quickly so curl flushes bytes to disk, then trickle slowly.
            if stream.write_all(&p[..32_768]).is_err() || stream.flush().is_err() {
                return;
            }
            started.store(true, Ordering::Release);
            for chunk in p[32_768..].chunks(4_096) {
                thread::sleep(Duration::from_millis(60));
                if stream.write_all(chunk).is_err() || stream.flush().is_err() {
                    return;
                }
            }
        }
    });

    let dir = DirGuard::new("cancel");
    let cfg = demo_config(&server);
    let progress = Arc::new(Progress::new());
    let prog_worker = Arc::clone(&progress);
    let base_url = server.base_url();
    let dir_path = dir.path().to_path_buf();

    let worker = thread::spawn(move || {
        let net = LoopbackCurlNet::new(base_url, demo_repo());
        download(&cfg, &net, &demo_offer(), &dir_path, &[GOOD_PUB], &prog_worker)
    });

    // Wait until real curl has received bytes (progress > 0).
    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    while std::time::Instant::now() < deadline {
        if first_stream_started.load(Ordering::Acquire) && progress.percent() > 0 {
            break;
        }
        thread::sleep(Duration::from_millis(15));
    }
    assert!(progress.percent() > 0, "download should have made progress before stopping");
    progress.stop();

    let err = worker.join().unwrap().unwrap_err();
    assert_eq!(err, Trouble::Stopped);

    let part_path = dir.path().join(format!("{ASSET_NAME}.part"));
    let part_len = fs::metadata(&part_path).expect(".part preserved on stop").len();
    assert!(part_len > 0 && part_len < ASSET_LEN as u64, "partial len={part_len}");
    assert!(dir.path().join(format!("{ASSET_NAME}.part.sha256")).exists());

    server.clear_requests();
    let net2 = LoopbackCurlNet::new(server.base_url(), demo_repo());
    let verified =
        download(&demo_config(&server), &net2, &demo_offer(), dir.path(), &[GOOD_PUB], &Progress::new())
            .unwrap();
    assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    let resumed_req = server
        .requests()
        .into_iter()
        .find(|r| r.path.ends_with(ASSET_NAME))
        .unwrap();
    assert_eq!(resumed_req.range_start(), Some(part_len));
}

// 8. Damaged file (bad SHA-256) deleted & Trouble::Damaged; wrong signature -> Trouble::NotVerified without fetching installer.
#[test]
fn scenario_8_damaged_and_wrong_signature() {
    // 8a: Bad SHA-256 deletes .part and .part.sha256.
    {
        let mut bad = test_payload();
        bad[100] ^= 0xff;
        let bad = Arc::new(bad);
        let server = LoopbackServer::start(move |req, stream| {
            if serve_sums(req, stream, GOOD_SIG) {
                return;
            }
            if req.path.ends_with(ASSET_NAME) {
                write_response(stream, "200 OK", &[], &bad);
            }
        });
        let dir = DirGuard::new("damaged");
        let err = download(
            &demo_config(&server),
            &LoopbackCurlNet::new(server.base_url(), demo_repo()),
            &demo_offer(),
            dir.path(),
            &[GOOD_PUB],
            &Progress::new(),
        )
        .unwrap_err();
        assert_eq!(err, Trouble::Damaged);
        assert!(!dir.path().join(format!("{ASSET_NAME}.part")).exists());
        assert!(!dir.path().join(format!("{ASSET_NAME}.part.sha256")).exists());
        assert!(!dir.path().join(ASSET_NAME).exists());
    }

    // 8b: Wrong signature stops before fetching the installer.
    {
        let server = LoopbackServer::start(|req, stream| {
            if serve_sums(req, stream, WRONG_SIG) {
                return;
            }
            write_response(stream, "500 Internal Server Error", &[], b"must not be called");
        });
        let dir = DirGuard::new("badsig");
        let err = download(
            &demo_config(&server),
            &LoopbackCurlNet::new(server.base_url(), demo_repo()),
            &demo_offer(),
            dir.path(),
            &[GOOD_PUB],
            &Progress::new(),
        )
        .unwrap_err();
        assert_eq!(err, Trouble::NotVerified);
        assert!(
            server.requests().iter().all(|r| !r.path.ends_with(ASSET_NAME)),
            "installer must never be fetched when signature fails"
        );
    }
}

// 9. Permanent 404 fails immediately without retry.
#[test]
fn scenario_9_permanent_404_does_not_retry() {
    let calls = Arc::new(AtomicUsize::new(0));
    let c = Arc::clone(&calls);
    let server = LoopbackServer::start(move |req, stream| {
        if serve_sums(req, stream, GOOD_SIG) {
            return;
        }
        if req.path.ends_with(ASSET_NAME) {
            c.fetch_add(1, Ordering::SeqCst);
            write_response(stream, "404 Not Found", &[], b"missing");
        }
    });
    let dir = DirGuard::new("http404");
    let err = download(
        &demo_config(&server),
        &LoopbackCurlNet::new(server.base_url(), demo_repo()),
        &demo_offer(),
        dir.path(),
        &[GOOD_PUB],
        &Progress::new(),
    )
    .unwrap_err();
    assert!(matches!(err, Trouble::Download(_)), "got {err:?}");
    assert_eq!(calls.load(Ordering::SeqCst), 1, "404 must not be retried");
}

// 10. Handed preserves Why::QuarantineRemains and why_key matches lang/common/en.json.
#[test]
fn scenario_10_handed_preserves_why_and_matches_en_json() {
    let handed = handed_from(Installation::Handed {
        how: Opened::Mac,
        why: Why::QuarantineRemains,
    });
    assert_eq!(handed.why, Some(Why::QuarantineRemains));
    assert_eq!(handed.said, "common.appUpdate.openedMacCloses");
    let key = why_key(Why::QuarantineRemains).expect("QuarantineRemains key");
    assert_eq!(key, "common.appUpdate.whyQuarantineRemains");

    let en = fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/../lang/common/en.json")).unwrap();
    let needle = format!("\"{key}\":");
    assert!(en.contains(&needle), "en.json missing {key}");
}

// 11. rolled_back() reads and clears stale markers.
#[test]
fn scenario_11_rolled_back_reads_and_clears_stale_markers() {
    let dir = DirGuard::new("rollback");
    let mac = dir.path().join("failed-update.json");
    let win = dir.path().join("failed-install.json");

    fs::write(
        &mac,
        format!(r#"{{"version":"1.3.0","sha256":"{}","at":"2026-12-27T00:00:00Z"}}"#, "d".repeat(64)),
    )
    .unwrap();
    assert_eq!(rolled_back_at(&mac, Some(&win), "1.2.0").as_deref(), Some("1.3.0"));
    assert!(mac.exists());
    assert_eq!(rolled_back_at(&mac, Some(&win), "1.3.0"), None);
    assert!(!mac.exists());

    fs::write(&win, "\u{feff}{\"reason\":\"failed\",\"code\":1603,\"at\":\"2026-12-27T00:00:00Z\"}").unwrap();
    assert_eq!(rolled_back_at(&mac, Some(&win), "1.3.0").as_deref(), Some("failed"));
    assert_eq!(
        rolled_back_reason_at(&mac, Some(&win), "1.3.0"),
        Some(("failed".to_owned(), Some("failed".to_owned())))
    );
    assert_eq!(
        confirm::failed_install_file("com.kslabs.demo", dir.path()),
        dir.path().join("KS-Suite").join("updates").join("com.kslabs.demo").join("failed-install.json")
    );
}

// Claude Rust test note: unresponsive/silent server fails cleanly within configured curl timeout.
#[test]
fn silent_server_times_out_cleanly_within_short_timeout() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind silent listener");
    let port = listener.local_addr().unwrap().port();
    let stop = Arc::new(AtomicBool::new(false));
    let stop_srv = Arc::clone(&stop);
    let handle = thread::spawn(move || {
        listener.set_nonblocking(true).unwrap();
        let mut held = Vec::new();
        while !stop_srv.load(Ordering::Acquire) {
            match listener.accept() {
                Ok((stream, _)) => held.push(stream), // accept and stay completely silent
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(20));
                }
                Err(_) => break,
            }
        }
        drop(held);
    });

    let net = CurlTransport::for_loopback_http()
        .with_timeouts(Duration::from_secs(1), Duration::from_secs(1));
    let url = format!("http://127.0.0.1:{port}/silent");
    let start = std::time::Instant::now();
    let err = net.page(&url, &[], 4096, &Progress::new()).unwrap_err();
    let elapsed = start.elapsed();

    stop.store(true, Ordering::Release);
    let _ = handle.join();

    assert!(matches!(err, NetError::Io(_)), "expected timeout Io error, got {err:?}");
    assert!(elapsed < Duration::from_secs(6), "silent server should fail quickly, took {elapsed:?}");
}

// Bonus safety check: production CurlTransport rejects plain HTTP even on loopback,
// and page() kills curl if response exceeds max bytes.
#[test]
fn curl_transport_enforces_https_and_page_size_limit() {
    let prod = CurlTransport::new();
    assert!(prod.page("http://127.0.0.1:80/updates.json", &[], 1024, &Progress::new()).is_err());

    let big = vec![b'x'; 8 * 1024];
    let server = LoopbackServer::start(move |_req, stream| {
        write_response(stream, "200 OK", &[], &big);
    });
    let net = CurlTransport::for_loopback_http();
    let url = format!("{}/big", server.base_url());
    assert!(net.page(&url, &[], 512, &Progress::new()).is_err());
}

// Bonus safety check: mock UpdateNet with retry on transient 503 for SHA256SUMS.
#[test]
fn mock_net_retries_transient_sums_errors() {
    struct MockSumsNet {
        pages: Mutex<VecDeque<Result<Page, NetError>>>,
        asset_calls: AtomicUsize,
    }

    impl UpdateNet for MockSumsNet {
        fn page(
            &self,
            _url: &str,
            _headers: &[(&str, &str)],
            _max: usize,
            _progress: &Progress,
        ) -> Result<Page, NetError> {
            self.pages.lock().unwrap().pop_front().unwrap()
        }

        fn download(
            &self,
            _url: &str,
            part: &Path,
            _resume_from: u64,
            _max: u64,
            _progress: &Progress,
        ) -> Result<DownloadResult, NetError> {
            self.asset_calls.fetch_add(1, Ordering::SeqCst);
            let data = test_payload();
            fs::write(part, &data).unwrap();
            Ok(DownloadResult { bytes: data.len() as u64, resumed: false, restarted: false })
        }
    }

    let net = MockSumsNet {
        pages: Mutex::new(VecDeque::from([
            Err(NetError::Http { status: 503, retry_after: None, detail: "busy".into() }),
            Ok(Page::ok(SUMS_BYTES.to_vec())),
            Ok(Page::ok(GOOD_SIG.as_bytes().to_vec())),
        ])),
        asset_calls: AtomicUsize::new(0),
    };
    let mut cfg = UpdateConfig::new("demo", "app", "Demo App", demo_repo());
    cfg.retry_delays = vec![Duration::from_millis(5)];
    let dir = DirGuard::new("mock-retry");
    let verified =
        download(&cfg, &net, &demo_offer(), dir.path(), &[GOOD_PUB], &Progress::new()).unwrap();
    assert_eq!(sha256_file(&verified.file).unwrap(), ASSET_SHA256);
    assert_eq!(net.asset_calls.load(Ordering::SeqCst), 1);
}
