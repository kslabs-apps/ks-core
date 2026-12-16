//! The result line (D61, specs/self-test.md): one line, written atomically.
//!
//! ```text
//! KS_SELFTEST <app> <PASS|FAIL> platform=<os> version=<ver> dur=<ms>ms steps=[<id>,...] [failed=<id> reason="<text>"] [shot="<path>"]
//! ```
//!
//! `reason` and `shot` are JSON string literals, so any text (spaces, brackets, quotes, new lines,
//! non-ASCII) stays on one line and can be read back exactly. Ids, the app, the version and the platform
//! are plain words and are refused when they are not, never repaired: they are constants of the app.
//! The runner (`typescript/tools/run-selftest.mjs`) reads the same format; both are tested against
//! `shared/selftest/result-lines.tsv`.

use std::fmt;
use std::io::{self, Write};
use std::path::Path;
use std::time::Instant;

use crate::atomic::write_atomic;

/// What starts every result line and nothing else.
const PREFIX: &str = "KS_SELFTEST";
/// A reason is cut to this many characters (then `...`), so a log dump cannot make a huge line.
const REASON_LIMIT: usize = 1000;
const PLATFORMS: [&str; 4] = ["macos", "windows", "linux", "android"];

/// The platform word of this build: `macos`, `windows`, `android`, or `linux` for every other Unix.
pub fn platform() -> &'static str {
    if cfg!(target_os = "macos") {
        "macos"
    } else if cfg!(windows) {
        "windows"
    } else if cfg!(target_os = "android") {
        "android"
    } else {
        "linux"
    }
}

/// A field the line cannot carry: the name of the field and what was given.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReportError {
    pub field: &'static str,
    pub value: String,
}

impl fmt::Display for ReportError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "self-test result: bad {}: {:?}", self.field, self.value)
    }
}

impl std::error::Error for ReportError {}

fn bad<T>(field: &'static str, value: &str) -> Result<T, ReportError> {
    Err(ReportError { field, value: value.to_owned() })
}

/// A step id: a letter or digit, then letters, digits and `. _ : -`.
fn is_id(s: &str) -> bool {
    let mut c = s.chars();
    c.next().is_some_and(|f| f.is_ascii_alphanumeric()) && c.all(|x| x.is_ascii_alphanumeric() || "._:-".contains(x))
}

/// An app id: lowercase letters and digits, then those and `-`.
fn is_app(s: &str) -> bool {
    let mut c = s.chars();
    c.next().is_some_and(|f| f.is_ascii_lowercase() || f.is_ascii_digit()) && c.all(|x| x.is_ascii_lowercase() || x.is_ascii_digit() || x == '-')
}

/// A version: a letter or digit, then letters, digits and `. + -` (`1.2.3-dev+abc1234`).
fn is_version(s: &str) -> bool {
    let mut c = s.chars();
    c.next().is_some_and(|f| f.is_ascii_alphanumeric()) && c.all(|x| x.is_ascii_alphanumeric() || ".+-".contains(x))
}

/// `s` as a JSON string literal, with the characters that could split or confuse a line (controls,
/// DEL, the C1 controls, U+2028 and U+2029) written as escapes.
fn quote(s: &str) -> String {
    let mut o = String::with_capacity(s.len() + 2);
    o.push('"');
    for c in s.chars() {
        match c {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            '\t' => o.push_str("\\t"),
            '\u{0}'..='\u{1f}' | '\u{7f}'..='\u{9f}' | '\u{2028}' | '\u{2029}' => o.push_str(&format!("\\u{:04x}", c as u32)),
            c => o.push(c),
        }
    }
    o.push('"');
    o
}

/// Everything the line says. Fill it in and [`render`](ResultLine::render) it, or let [`Report`] do both.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResultLine {
    pub app: String,
    pub passed: bool,
    /// One of `macos`, `windows`, `linux`, `android` (see [`platform`]).
    pub platform: String,
    pub version: String,
    pub dur_ms: u64,
    /// The ids of the steps that ran and passed, in order, each once.
    pub steps: Vec<String>,
    /// The step that failed and why. Only on a FAIL, and then both parts or neither.
    pub failure: Option<(String, String)>,
    /// A failure screenshot. Never on a PASS.
    pub shot: Option<String>,
}

impl ResultLine {
    /// The line, without a line end, or the first field that cannot be written.
    pub fn render(&self) -> Result<String, ReportError> {
        if !is_app(&self.app) {
            return bad("app", &self.app);
        }
        if !PLATFORMS.contains(&self.platform.as_str()) {
            return bad("platform", &self.platform);
        }
        if !is_version(&self.version) {
            return bad("version", &self.version);
        }
        for (i, id) in self.steps.iter().enumerate() {
            if !is_id(id) {
                return bad("step", id);
            }
            if self.steps[..i].contains(id) {
                return bad("duplicate step", id);
            }
        }
        if self.passed && (self.failure.is_some() || self.shot.is_some()) {
            return bad("PASS with failed or shot", &self.app);
        }
        let mut line = format!(
            "{PREFIX} {} {} platform={} version={} dur={}ms steps=[{}]",
            self.app,
            if self.passed { "PASS" } else { "FAIL" },
            self.platform,
            self.version,
            self.dur_ms,
            self.steps.join(",")
        );
        if let Some((id, reason)) = &self.failure {
            if !is_id(id) {
                return bad("failed", id);
            }
            if reason.is_empty() {
                return bad("reason", reason);
            }
            let reason = match reason.char_indices().nth(REASON_LIMIT) {
                Some((cut, _)) => format!("{}...", &reason[..cut]),
                None => reason.clone(),
            };
            line.push_str(&format!(" failed={id} reason={}", quote(&reason)));
        }
        if let Some(shot) = &self.shot {
            if shot.is_empty() {
                return bad("shot", shot);
            }
            line.push_str(&format!(" shot={}", quote(shot)));
        }
        Ok(line)
    }
}

/// A heartbeat on stderr: `KS_SELFTEST_PROGRESS <id>`. The runner shows the last one when the app hangs.
/// A name that is not a plain id is shown with `_` in place of the odd characters.
pub fn progress(id: &str) {
    let id: String = id.chars().map(|c| if c.is_ascii_graphic() { c } else { '_' }).collect();
    let _ = writeln!(io::stderr(), "KS_SELFTEST_PROGRESS {id}");
}

/// Writes the line, with a line end, to `out` when there is one (a temporary file next to it, then a
/// rename, so the runner never reads half a line) and then to stdout. Refuses text that is more than
/// one line.
pub fn publish(line: &str, out: Option<&Path>) -> io::Result<()> {
    if line.contains(['\n', '\r']) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "a result line must be one line"));
    }
    let text = format!("{line}\n");
    if let Some(path) = out {
        write_atomic(path, text.as_bytes())?;
    }
    // A GUI app on Windows may have no stdout: the file is what counts then.
    let mut stdout = io::stdout();
    let _ = stdout.write_all(text.as_bytes()).and_then(|()| stdout.flush());
    Ok(())
}

/// Collects the steps and the failure while the self-test runs, times it, and writes the line.
#[derive(Debug)]
pub struct Report {
    line: ResultLine,
    started: Instant,
}

impl Report {
    /// Starts the clock. `app` and `version` are checked now, not at the end.
    pub fn new(app: &str, version: &str) -> Result<Report, ReportError> {
        if !is_app(app) {
            return bad("app", app);
        }
        if !is_version(version) {
            return bad("version", version);
        }
        let line = ResultLine { app: app.to_owned(), passed: true, platform: platform().to_owned(), version: version.to_owned(), dur_ms: 0, steps: Vec::new(), failure: None, shot: None };
        Ok(Report { line, started: Instant::now() })
    }

    /// A step passed. Sends the heartbeat too.
    pub fn step(&mut self, id: &str) -> Result<(), ReportError> {
        if !is_id(id) {
            return bad("step", id);
        }
        if self.line.steps.iter().any(|s| s == id) {
            return bad("duplicate step", id);
        }
        self.line.steps.push(id.to_owned());
        progress(id);
        Ok(())
    }

    /// A step failed: the result becomes FAIL. Only the first failure is kept.
    pub fn fail(&mut self, id: &str, reason: &str) -> Result<(), ReportError> {
        if !is_id(id) {
            return bad("failed", id);
        }
        if reason.is_empty() {
            return bad("reason", reason);
        }
        self.line.passed = false;
        self.line.failure.get_or_insert_with(|| (id.to_owned(), reason.to_owned()));
        Ok(())
    }

    /// Names the failure screenshot; it only counts when the result is FAIL.
    pub fn set_shot(&mut self, path: &Path) {
        self.line.shot = Some(path.to_string_lossy().into_owned());
    }

    /// Whether no step has failed so far.
    pub fn passed(&self) -> bool {
        self.line.passed
    }

    /// The line, with the time so far.
    pub fn render(&self) -> Result<String, ReportError> {
        let mut line = self.line.clone();
        line.dur_ms = u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        if line.passed {
            line.shot = None;
        }
        line.render()
    }

    /// Writes the line to `out` and stdout ([`publish`]). A field the line cannot carry is an
    /// `InvalidData` error: nothing is written then, and the runner reports "no result".
    pub fn publish(&self, out: Option<&Path>) -> io::Result<()> {
        let line = self.render().map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        publish(&line, out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::PathBuf;

    /// The shared cases (see the file's own header for the columns and escapes).
    struct Row {
        kind: String,
        name: String,
        line: ResultLine,
        expected: String,
    }

    fn unescape(cell: &str) -> String {
        let mut out = String::new();
        let mut chars = cell.chars();
        while let Some(c) = chars.next() {
            if c != '\\' {
                out.push(c);
                continue;
            }
            match chars.next() {
                Some('\\') => out.push('\\'),
                Some('n') => out.push('\n'),
                Some('t') => out.push('\t'),
                Some('r') => out.push('\r'),
                Some('u') => {
                    assert_eq!(chars.next(), Some('{'));
                    let hex: String = chars.by_ref().take_while(|&x| x != '}').collect();
                    out.push(char::from_u32(u32::from_str_radix(&hex, 16).unwrap()).unwrap());
                }
                other => panic!("bad escape {other:?} in {cell}"),
            }
        }
        out
    }

    fn fixture() -> Vec<Row> {
        let file = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../shared/selftest/result-lines.tsv");
        fs::read_to_string(file)
            .unwrap()
            .lines()
            .filter(|l| !l.is_empty() && !l.starts_with('#'))
            .map(|l| {
                let c: Vec<String> = l.split('\t').map(unescape).collect();
                assert_eq!(c.len(), 12, "row {}", c[1]);
                let opt = |s: &String| (!s.is_empty()).then(|| s.clone());
                let failure = (!c[8].is_empty() || !c[9].is_empty()).then(|| (c[8].clone(), c[9].clone()));
                let line = ResultLine {
                    app: c[2].clone(),
                    passed: c[3] == "PASS",
                    platform: c[4].clone(),
                    version: c[5].clone(),
                    dur_ms: c[6].parse().unwrap_or(0),
                    steps: if c[7].is_empty() { vec![] } else { c[7].split(',').map(str::to_owned).collect() },
                    failure,
                    shot: opt(&c[10]),
                };
                Row { kind: c[0].clone(), name: c[1].clone(), line, expected: c[11].clone() }
            })
            .collect()
    }

    #[test]
    fn the_writer_writes_exactly_the_shared_lines() {
        let rows = fixture();
        let builds: Vec<_> = rows.iter().filter(|r| r.kind == "build").collect();
        assert!(builds.len() >= 10);
        for r in builds {
            assert_eq!(r.line.render().unwrap(), r.expected, "{}", r.name);
            assert!(!r.expected.contains(['\n', '\r', '\u{2028}']));
        }
    }

    #[test]
    fn the_writer_refuses_the_shared_refusals() {
        let rows = fixture();
        let refusals: Vec<_> = rows.iter().filter(|r| r.kind == "refuse").collect();
        assert!(refusals.len() >= 10);
        for r in refusals {
            assert!(r.line.render().is_err(), "{} must be refused", r.name);
        }
        let kinds: std::collections::BTreeSet<_> = rows.iter().map(|r| r.kind.as_str()).collect();
        assert_eq!(kinds.into_iter().collect::<Vec<_>>(), ["build", "invalid", "refuse"]);
    }

    fn sample() -> ResultLine {
        ResultLine { app: "ks-a".into(), passed: false, platform: "linux".into(), version: "1.0.0".into(), dur_ms: 5, steps: vec!["a".into()], failure: Some(("b".into(), "r".into())), shot: None }
    }

    #[test]
    fn a_long_reason_is_cut_on_a_character_boundary() {
        let mut l = sample();
        l.failure = Some(("b".into(), "é".repeat(REASON_LIMIT + 50)));
        let line = l.render().unwrap();
        assert!(line.ends_with(&format!("reason=\"{}...\"", "é".repeat(REASON_LIMIT))), "{}", &line[line.len() - 20..]);
        l.failure = Some(("b".into(), "x".repeat(REASON_LIMIT)));
        assert!(!l.render().unwrap().contains("..."), "exactly at the limit is not cut");
    }

    #[test]
    fn report_collects_steps_and_the_first_failure() {
        let mut r = Report::new("ks-a", "1.0.0").unwrap();
        r.step("open").unwrap();
        r.step("save").unwrap();
        assert!(r.step("open").is_err(), "a step twice");
        assert!(r.step("not ok").is_err());
        assert!(r.passed());
        let pass = r.render().unwrap();
        assert!(pass.starts_with(&format!("KS_SELFTEST ks-a PASS platform={} version=1.0.0 dur=", platform())), "{pass}");
        assert!(pass.ends_with("ms steps=[open,save]"), "{pass}");
        r.set_shot(Path::new("/tmp/a b.png"));
        assert!(r.render().unwrap().ends_with("steps=[open,save]"), "a shot is dropped on a PASS");
        r.fail("export", "first [reason]").unwrap();
        r.fail("later", "second").unwrap();
        assert!(!r.passed());
        let fail = r.render().unwrap();
        assert!(fail.contains(" FAIL "), "{fail}");
        assert!(fail.ends_with(r#"failed=export reason="first [reason]" shot="/tmp/a b.png""#), "{fail}");
        assert!(r.fail("x", "").is_err());
        assert!(r.fail("no good", "r").is_err());
        assert!(Report::new("Bad App", "1").is_err());
        assert!(Report::new("ks-a", "1 0").is_err());
    }

    fn temp(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("ks-selftest-result-{tag}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    #[test]
    fn publish_writes_the_file_atomically_and_refuses_two_lines() {
        let d = temp("publish");
        let out = d.join("result.txt");
        publish("KS_SELFTEST x", Some(&out)).unwrap();
        assert_eq!(fs::read_to_string(&out).unwrap(), "KS_SELFTEST x\n");
        assert!(!crate::atomic::temp_path(&out).exists(), "the temporary file is renamed away");
        publish("KS_SELFTEST y", Some(&out)).unwrap();
        assert_eq!(fs::read_to_string(&out).unwrap(), "KS_SELFTEST y\n", "replaced");
        assert!(publish("a\nb", Some(&out)).is_err());
        assert!(publish("a\rb", None).is_err());
        assert_eq!(fs::read_to_string(&out).unwrap(), "KS_SELFTEST y\n", "a refused line leaves the file alone");
        assert!(publish("z", Some(&d.join("missing").join("r.txt"))).is_err(), "a missing folder is an error");
        let mut r = Report::new("ks-a", "1.0.0").unwrap();
        r.fail("a", "bad").unwrap();
        r.publish(Some(&out)).unwrap();
        assert!(fs::read_to_string(&out).unwrap().contains(" FAIL "));
        fs::remove_dir_all(&d).unwrap();
    }
}
