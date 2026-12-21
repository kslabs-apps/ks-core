//! The update manifest (D67, specs/app-update.md): one small file, [`MANIFEST_URL`], that lists
//! the newest version of every app per part and platform. [`read_manifest`] reads it, validates
//! it and answers "is there a newer version of this app here, and which file". No request is
//! made here, as everywhere in this crate: the app does the one `GET` (with `If-None-Match`),
//! caps the body at [`MANIFEST_MAX_BYTES`] and hands the body over.
//!
//! The ETag rule (read it before wiring a check): the app saves the manifest **entry** together
//! with its ETag. On `304 Not Modified` it reads the saved entry again with [`read_manifest`],
//! so an update the person put off with "Not now" is still offered. A `304` is never taken as
//! "up to date" on its own: only the comparison of the entry with the running version says so.
//!
//! The manifest is not signed and is only a hint. The tag and the asset name are validated as
//! single safe path segments ([`safe_segment`]), the tag must give the version for this platform
//! ([`super::tag_version`]), and the client builds every URL itself ([`Offer::asset_url`] and
//! its siblings). The real check is the signed `SHA256SUMS.sig` at install time.

use super::json::Json;
use super::{Platform, Repo, is_dev_build, is_newer, parse_version, tag_version};

pub use super::MANIFEST_MAX_BYTES;

/// Where the manifest is.
pub const MANIFEST_URL: &str = "https://kslabs-apps.github.io/updates.json";
/// The same manifest through GitHub's CDN (D73): asked once, only after a press of the button, when
/// [`MANIFEST_URL`] fails. It replaces GitHub's Releases API (60 requests an hour for each address).
/// Never send it the primary's ETag, and keep none from it.
pub const MANIFEST_FALLBACK_URL: &str = "https://raw.githubusercontent.com/kslabs-apps/kslabs-apps.github.io/main/site/updates.json";
/// The most items of a summary.
pub const SUMMARY_MAX_ITEMS: usize = 5;
/// The most characters of a summary, all items together.
pub const SUMMARY_MAX_CHARS: usize = 400;
/// The longest tag or asset name.
pub const SEGMENT_MAX_CHARS: usize = 200;

/// A newer version found in the manifest, validated.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Offer {
    /// Without a `v` or platform prefix.
    pub version: String,
    /// As in the manifest (`v1.18.0`, `mac-v1.18.0`); one safe path segment.
    pub tag: String,
    /// The installer's file name; one safe path segment that fits the platform.
    pub asset: String,
    /// 64 lowercase hex digits: only a hint for an early mismatch, `SHA256SUMS` decides.
    pub sha256: Option<String>,
    /// "What's new": at most [`SUMMARY_MAX_ITEMS`] plain-text items, [`SUMMARY_MAX_CHARS`]
    /// characters in all, no control characters. Show as text, never as HTML.
    pub summary: Vec<String>,
}

impl Offer {
    fn download(&self, repo: &Repo, file: &str) -> String {
        format!("{}{}/{file}", repo.download_prefix(), self.tag)
    }

    /// The installer: `https://github.com/<owner>/<repo>/releases/download/<tag>/<asset>`.
    pub fn asset_url(&self, repo: &Repo) -> String {
        self.download(repo, &self.asset)
    }

    /// The signed list of SHA-256 sums of the release.
    pub fn sums_url(&self, repo: &Repo) -> String {
        self.download(repo, "SHA256SUMS")
    }

    /// The Ed25519 signature of [`Offer::sums_url`].
    pub fn sums_sig_url(&self, repo: &Repo) -> String {
        self.download(repo, "SHA256SUMS.sig")
    }

    /// The release notes page, for "Release notes" (opened in the browser, never in the app).
    pub fn release_page_url(&self, repo: &Repo) -> String {
        repo.release_page_url(&self.tag)
    }
}

/// What reading the manifest found.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ManifestOutcome {
    /// A strictly newer version with a file for this platform.
    Available(Offer),
    /// Nothing newer: the same or an older version, a DEV build or a build from source, or an
    /// Intel Mac whose newest release has an Apple silicon file only.
    UpToDate,
    /// The body is too big, not the manifest, has another schema, lacks the app, part or
    /// platform, or the entry fails validation. After a manual check the app may fall back to
    /// the releases API; after an automatic check it only saves the attempt.
    CouldNotCheck,
}

/// The key of `platform` in the manifest; `None` for a Chrome extension (no installer).
pub fn platform_key(platform: Platform) -> Option<&'static str> {
    match platform {
        Platform::MacosArm64 | Platform::MacosX64 => Some("macos"),
        Platform::WindowsX64 => Some("windows"),
        Platform::Android => Some("android"),
        Platform::GoogleTv => Some("google-tv"),
        Platform::Chrome => None,
    }
}

/// One safe URL path segment: 1 to [`SEGMENT_MAX_CHARS`] characters, none of `/`, `\`, `..`,
/// `?`, `#`, `%` or a control character, no space at either end.
pub fn safe_segment(s: &str) -> bool {
    !s.is_empty()
        && s.chars().count() <= SEGMENT_MAX_CHARS
        && s != "."
        && s == s.trim()
        && !s.contains("..")
        && !s.chars().any(|c| c.is_control() || matches!(c, '/' | '\\' | '?' | '#' | '%'))
}

/// `Some(true)`: the file is for this platform; `Some(false)`: made for the other Mac
/// architecture; `None`: not an installer for this platform.
fn fits(asset: &str, platform: Platform) -> Option<bool> {
    let n = asset.to_ascii_lowercase();
    let has = |words: &[&str]| words.iter().any(|w| n.contains(w));
    let (arm, x64) = (has(&["aarch64", "arm64", "apple-silicon"]), has(&["x64", "x86_64", "amd64", "intel"]));
    match platform {
        Platform::MacosArm64 | Platform::MacosX64 if n.ends_with(".dmg") => {
            // A file that names no architecture is universal.
            let own = if platform == Platform::MacosArm64 { arm || !x64 } else { x64 || !arm };
            Some(own)
        }
        Platform::WindowsX64 if (n.ends_with(".msi") || n.ends_with(".exe")) && !arm => Some(true),
        Platform::Android | Platform::GoogleTv if n.ends_with(".apk") => Some(true),
        _ => None,
    }
}

/// A summary list: strings only, control characters removed, blanks dropped, at most
/// [`SUMMARY_MAX_ITEMS`] items and [`SUMMARY_MAX_CHARS`] characters in all (an item that would
/// pass the limit is dropped with the rest, never cut in the middle). `None` when it is no list.
fn summary_of(v: Option<&Json>) -> Option<Vec<String>> {
    let list = v?.as_array()?;
    let mut out = Vec::new();
    let mut total = 0;
    for item in list {
        let Some(text) = item.as_str() else { continue };
        let clean: String = text.chars().filter(|c| !c.is_control()).collect();
        let clean = clean.trim();
        if clean.is_empty() {
            continue;
        }
        total += clean.chars().count();
        if out.len() == SUMMARY_MAX_ITEMS || total > SUMMARY_MAX_CHARS {
            break;
        }
        out.push(clean.to_owned());
    }
    Some(out)
}

/// Reads the manifest `body` for `app` (the id in `apps`), its `part` (`app`, or `client` and
/// `server` for an app with two programs) and `platform`, running version `current`.
pub fn read_manifest(body: &str, app: &str, part: &str, platform: Platform, current: &str) -> ManifestOutcome {
    read(body, app, part, platform, current).unwrap_or(ManifestOutcome::CouldNotCheck)
}

fn read(body: &str, app: &str, part: &str, platform: Platform, current: &str) -> Option<ManifestOutcome> {
    if body.len() > MANIFEST_MAX_BYTES {
        return None;
    }
    let root = Json::parse(body)?;
    if root.get("schema")?.as_u64()? != 1 {
        return None;
    }
    let app_entry = root.get("apps")?.get(app)?;
    let entry = app_entry.get(part)?.get(platform_key(platform)?)?;

    let version = entry.get("version")?.as_str()?.trim();
    let tag = entry.get("tag")?.as_str()?;
    let asset = entry.get("asset")?.as_str()?;
    parse_version(version)?;
    let version = version.strip_prefix('v').unwrap_or(version);
    if !safe_segment(tag) || !safe_segment(asset) || tag_version(tag, platform).as_deref() != Some(version) {
        return None;
    }
    let sha256 = match entry.get("sha256") {
        None | Some(Json::Null) => None,
        Some(h) => {
            let h = h.as_str()?.to_ascii_lowercase();
            if h.len() != 64 || !h.bytes().all(|b| b.is_ascii_hexdigit()) {
                return None;
            }
            Some(h)
        }
    };
    let own_file = fits(asset, platform)?;
    if !is_dev_build(current) {
        parse_version(current)?;
    }
    if is_dev_build(current) || !is_newer(version, current) {
        return Some(ManifestOutcome::UpToDate);
    }
    if !own_file {
        // The newest Mac release is for the other architecture. An Intel Mac has nothing to
        // install (macOS releases are Apple silicon only), so it is up to date; the reverse
        // is a broken entry.
        return Some(if platform == Platform::MacosX64 { ManifestOutcome::UpToDate } else { return None });
    }
    let summary = summary_of(entry.get("summary")).or_else(|| summary_of(app_entry.get("summary"))).unwrap_or_default();
    Some(ManifestOutcome::Available(Offer { version: version.to_owned(), tag: tag.to_owned(), asset: asset.to_owned(), sha256, summary }))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A JSON value written back as text (the crate's reader has no writer).
    fn write(v: &Json, out: &mut String) {
        match v {
            Json::Null => out.push_str("null"),
            Json::Bool(b) => out.push_str(&b.to_string()),
            Json::Number(n) => out.push_str(n),
            Json::String(s) => {
                out.push('"');
                for c in s.chars() {
                    match c {
                        '"' => out.push_str("\\\""),
                        '\\' => out.push_str("\\\\"),
                        c if c.is_control() => out.push_str(&format!("\\u{:04x}", c as u32)),
                        c => out.push(c),
                    }
                }
                out.push('"');
            }
            Json::Array(a) => {
                out.push('[');
                for (i, x) in a.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write(x, out);
                }
                out.push(']');
            }
            Json::Object(m) => {
                out.push('{');
                for (i, (k, x)) in m.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write(&Json::String(k.clone()), out);
                    out.push(':');
                    write(x, out);
                }
                out.push('}');
            }
        }
    }

    fn text(v: &Json) -> String {
        let mut s = String::new();
        write(v, &mut s);
        s
    }

    fn platform_of(key: &str) -> Platform {
        match key {
            "macos" => Platform::MacosArm64,
            "windows" => Platform::WindowsX64,
            "android" => Platform::Android,
            "google-tv" => Platform::GoogleTv,
            other => panic!("{other}"),
        }
    }

    #[test]
    fn every_case_of_the_shared_fixture() {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../shared/app-update/manifest-cases.json");
        let f = Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap();
        let cases = f.get("cases").and_then(Json::as_array).unwrap();
        assert!(cases.len() >= 30, "{}", cases.len());
        let repo = Repo::parse("kslabs-apps/demo").unwrap();
        for c in cases {
            let s = |k: &str| c.get(k).and_then(Json::as_str).unwrap().to_owned();
            let name = s("name");
            let got = read_manifest(&text(c.get("manifest").unwrap()), &s("app"), &s("part"), platform_of(&s("platform")), &s("current"));
            let want = c.get("expect").unwrap();
            let e = |k: &str| want.get(k).and_then(Json::as_str).unwrap().to_owned();
            match want.get("result").and_then(Json::as_str).unwrap() {
                "upToDate" => assert_eq!(got, ManifestOutcome::UpToDate, "{name}"),
                "couldNotCheck" => assert_eq!(got, ManifestOutcome::CouldNotCheck, "{name}"),
                "available" => {
                    let ManifestOutcome::Available(o) = got else { panic!("{name}: {got:?}") };
                    assert_eq!((o.version.as_str(), o.tag.as_str(), o.asset.as_str()), (e("version").as_str(), e("tag").as_str(), e("asset").as_str()), "{name}");
                    let summary: Vec<String> = want.get("summary").and_then(Json::as_array).unwrap().iter().map(|x| x.as_str().unwrap().to_owned()).collect();
                    assert_eq!(o.summary, summary, "{name}");
                    assert_eq!(o.asset_url(&repo), format!("https://github.com/kslabs-apps/demo/releases/download/{}/{}", o.tag, o.asset), "{name}");
                }
                other => panic!("{name}: {other}"),
            }
        }
    }

    fn body(asset: &str, extra: &str) -> String {
        format!(r#"{{"schema":1,"apps":{{"demo":{{"app":{{"macos":{{"version":"1.2.0","tag":"v1.2.0","asset":"{asset}"{extra}}}}}}}}}}}"#)
    }

    #[test]
    fn an_intel_mac_is_not_offered_an_arm_only_file() {
        let arm = body("ks-demo-v1.2.0-macos-arm64.dmg", "");
        assert_eq!(read_manifest(&arm, "demo", "app", Platform::MacosX64, "1.1.0"), ManifestOutcome::UpToDate);
        assert!(matches!(read_manifest(&arm, "demo", "app", Platform::MacosArm64, "1.1.0"), ManifestOutcome::Available(_)));
        let x64 = body("ks-demo-v1.2.0-macos-x64.dmg", "");
        assert!(matches!(read_manifest(&x64, "demo", "app", Platform::MacosX64, "1.1.0"), ManifestOutcome::Available(_)));
        assert_eq!(read_manifest(&x64, "demo", "app", Platform::MacosArm64, "1.1.0"), ManifestOutcome::CouldNotCheck);
        let universal = body("ks-demo-v1.2.0.dmg", "");
        for p in [Platform::MacosArm64, Platform::MacosX64] {
            assert!(matches!(read_manifest(&universal, "demo", "app", p, "1.1.0"), ManifestOutcome::Available(_)), "{p:?}");
        }
    }

    #[test]
    fn files_fit_their_platform() {
        let key = |p| read_manifest(&body("ks-demo-v1.2.0.msi", ""), "demo", "app", p, "1.1.0");
        assert_eq!(key(Platform::MacosArm64), ManifestOutcome::CouldNotCheck, "an .msi is no Mac file");
        assert_eq!(key(Platform::Chrome), ManifestOutcome::CouldNotCheck, "an extension has no installer");
        assert!(fits("a.exe", Platform::WindowsX64).is_some() && fits("a.msi", Platform::WindowsX64).is_some());
        assert!(fits("a-arm64.exe", Platform::WindowsX64).is_none());
        assert!(fits("a.apk", Platform::Android).is_some() && fits("a.apk", Platform::GoogleTv).is_some());
        assert!(fits("a.dmg", Platform::Android).is_none());
    }

    #[test]
    fn size_cap_checksum_and_summary_limits() {
        let big = format!("{}{}", body("a.dmg", ""), " ".repeat(MANIFEST_MAX_BYTES));
        assert_eq!(read_manifest(&big, "demo", "app", Platform::MacosArm64, "1.1.0"), ManifestOutcome::CouldNotCheck);
        let sha = "AB".repeat(32);
        let ManifestOutcome::Available(o) = read_manifest(&body("a.dmg", &format!(r#","sha256":"{sha}""#)), "demo", "app", Platform::MacosArm64, "1.1.0") else { panic!() };
        assert_eq!(o.sha256.as_deref(), Some("ab".repeat(32).as_str()), "lowercased");
        assert_eq!(read_manifest(&body("a.dmg", r#","sha256":5"#), "demo", "app", Platform::MacosArm64, "1.1.0"), ManifestOutcome::CouldNotCheck);
        let long = "x".repeat(150);
        let items = Json::Array((0..4).map(|_| Json::String(long.clone())).collect());
        assert_eq!(summary_of(Some(&items)).unwrap().len(), 2, "400 characters in all");
        assert_eq!(summary_of(Some(&Json::Null)), None);
    }

    #[test]
    fn segments_and_urls() {
        for ok in ["v1.2.0", "ks-demo-v1.2.0-macos-arm64.dmg", "a b"] {
            assert!(safe_segment(ok), "{ok}");
        }
        for bad in ["", ".", "a/b", "a\\b", "a..b", "a?b", "a#b", "a%2f", " a", "a ", "a\tb", &"a".repeat(201)] {
            assert!(!safe_segment(bad), "{bad:?}");
        }
        assert!(safe_segment(&"a".repeat(200)));
        let ManifestOutcome::Available(o) = read_manifest(&body("ks-demo.dmg", ""), "demo", "app", Platform::MacosArm64, "1.1.0") else { panic!() };
        let r = Repo::parse("kslabs-apps/demo").unwrap();
        let base = "https://github.com/kslabs-apps/demo/releases/download/v1.2.0/";
        assert_eq!(o.asset_url(&r), format!("{base}ks-demo.dmg"));
        assert_eq!(o.sums_url(&r), format!("{base}SHA256SUMS"));
        assert_eq!(o.sums_sig_url(&r), format!("{base}SHA256SUMS.sig"));
        assert_eq!(o.release_page_url(&r), "https://github.com/kslabs-apps/demo/releases/tag/v1.2.0");
        assert_eq!(MANIFEST_URL, "https://kslabs-apps.github.io/updates.json");
    }
}
