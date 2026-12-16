//! What the runner tells the app (D61, "Invocation").

use std::ffi::OsString;
use std::path::PathBuf;
use std::time::Duration;

/// The time limit the runner gives when it says nothing else.
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(180);

/// The self-test's settings, from `KS_SELFTEST=1`, `KS_SELFTEST_OUT`, `KS_SELFTEST_SHOTS` and
/// `KS_SELFTEST_TIMEOUT`. An app that still knows an older name (`KS_FORGE_SELFTEST`) passes it as the
/// alias: `<alias>`, `<alias>_OUT`, `<alias>_SHOTS` and `<alias>_TIMEOUT` are read when the main one is
/// not set.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Config {
    /// Where the result line goes, besides stdout.
    pub out: Option<PathBuf>,
    /// Where failure screenshots go.
    pub shots: Option<PathBuf>,
    /// The app's own time limit.
    pub timeout: Duration,
}

impl Config {
    /// The settings from the process environment, or `None` when the self-test is not asked for.
    pub fn from_env(alias: Option<&str>) -> Option<Config> {
        Config::from_lookup(|name| std::env::var_os(name), alias)
    }

    /// The same, from any way of looking a variable up (so tests need no environment).
    pub fn from_lookup(get: impl Fn(&str) -> Option<OsString>, alias: Option<&str>) -> Option<Config> {
        let read = |suffix: &str| -> Option<OsString> {
            let main = get(&format!("KS_SELFTEST{suffix}")).filter(|v| !v.is_empty());
            main.or_else(|| alias.and_then(|a| get(&format!("{a}{suffix}"))).filter(|v| !v.is_empty()))
        };
        if read("").is_none_or(|v| v != "1") {
            return None;
        }
        let timeout = read("_TIMEOUT")
            .and_then(|v| v.to_str().and_then(|s| s.trim().parse::<f64>().ok()))
            .filter(|s| s.is_finite() && *s > 0.0 && *s <= 86_400.0)
            .map_or(DEFAULT_TIMEOUT, Duration::from_secs_f64);
        Some(Config { out: read("_OUT").map(PathBuf::from), shots: read("_SHOTS").map(PathBuf::from), timeout })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn lookup<'a>(vars: &'a [(&'a str, &'a str)]) -> impl Fn(&str) -> Option<OsString> + 'a {
        let map: HashMap<&str, &str> = vars.iter().copied().collect();
        move |k| map.get(k).map(OsString::from)
    }

    #[test]
    fn off_unless_asked_for() {
        assert_eq!(Config::from_lookup(lookup(&[]), None), None);
        for v in ["", "0", "true", "yes", "11"] {
            assert_eq!(Config::from_lookup(lookup(&[("KS_SELFTEST", v)]), None), None, "{v}");
        }
        assert_eq!(Config::from_lookup(lookup(&[("KS_SELFTEST_OUT", "/x")]), None), None, "settings alone do not turn it on");
    }

    #[test]
    fn reads_all_four_variables() {
        let c = Config::from_lookup(
            lookup(&[("KS_SELFTEST", "1"), ("KS_SELFTEST_OUT", "/tmp/o r.txt"), ("KS_SELFTEST_SHOTS", "/tmp/s"), ("KS_SELFTEST_TIMEOUT", "240")]),
            None,
        )
        .unwrap();
        assert_eq!(c, Config { out: Some("/tmp/o r.txt".into()), shots: Some("/tmp/s".into()), timeout: Duration::from_secs(240) });
    }

    #[test]
    fn defaults_and_bad_times() {
        let on = |t: &'static str| Config::from_lookup(lookup(&[("KS_SELFTEST", "1"), ("KS_SELFTEST_TIMEOUT", t)]), None).unwrap();
        assert_eq!(Config::from_lookup(lookup(&[("KS_SELFTEST", "1")]), None).unwrap(), Config { out: None, shots: None, timeout: DEFAULT_TIMEOUT });
        assert_eq!(on("0.5").timeout, Duration::from_millis(500));
        for bad in ["", "abc", "-5", "0", "NaN", "inf", "1e99"] {
            assert_eq!(on(bad).timeout, DEFAULT_TIMEOUT, "{bad}");
        }
    }

    #[test]
    fn the_alias_works_and_the_main_name_wins() {
        let alias_only = lookup(&[("KS_FORGE_SELFTEST", "1"), ("KS_FORGE_SELFTEST_OUT", "/a"), ("KS_FORGE_SELFTEST_TIMEOUT", "30")]);
        let c = Config::from_lookup(alias_only, Some("KS_FORGE_SELFTEST")).unwrap();
        assert_eq!((c.out, c.timeout), (Some("/a".into()), Duration::from_secs(30)));
        assert_eq!(Config::from_lookup(lookup(&[("KS_FORGE_SELFTEST", "1")]), None), None, "no alias given, no alias read");
        let both = lookup(&[("KS_SELFTEST", "1"), ("KS_SELFTEST_OUT", "/main"), ("KS_FORGE_SELFTEST_OUT", "/old")]);
        assert_eq!(Config::from_lookup(both, Some("KS_FORGE_SELFTEST")).unwrap().out, Some("/main".into()));
    }
}
