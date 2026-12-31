//! Parser for search text: multiple words, `"exact phrase"`, wildcards (`*.apk`, `img_??.jpg`),
//! size limits (`>1GB`, `<10MB`), and place filters (`in:E:`, `in:"D:\My films"`).

use crate::name;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum Term {
    Literal(Box<[u8]>),
    Wildcard(Wildcard),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Wildcard {
    /// Folded UTF-8 chars; `*` and `?` are wildcards.
    pat: Vec<char>,
    pub ascii: bool,
}

impl Wildcard {
    pub fn compile(folded: &str) -> Self {
        let mut pat: Vec<char> = Vec::with_capacity(folded.len());
        for c in folded.chars() {
            if c == '*' && pat.last() == Some(&'*') {
                continue;
            }
            pat.push(c);
        }
        let ascii = pat.iter().all(char::is_ascii);
        Self { pat, ascii }
    }

    pub fn matches_folded_bytes(&self, text: &[u8]) -> bool {
        if self.ascii && text.is_ascii() {
            return wild_match(
                &self.pat,
                text,
                |p, t| *p as u8 == *t,
                |p| *p == '*',
                |p| *p == '?',
            );
        }
        let s = String::from_utf8_lossy(text);
        let chars: Vec<char> = s.chars().collect();
        wild_match(&self.pat, &chars, |p, t| p == t, |p| *p == '*', |p| *p == '?')
    }

    pub fn matches_ascii_fold(&self, raw: &[u8]) -> bool {
        debug_assert!(self.ascii && raw.is_ascii());
        wild_match(
            &self.pat,
            raw,
            |p, t| *p as u8 == t.to_ascii_lowercase(),
            |p| *p == '*',
            |p| *p == '?',
        )
    }
}

fn wild_match<P, T>(
    pat: &[P],
    text: &[T],
    eq: impl Fn(&P, &T) -> bool,
    is_star: impl Fn(&P) -> bool,
    is_q: impl Fn(&P) -> bool,
) -> bool {
    let (mut pi, mut ti) = (0usize, 0usize);
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;
    while ti < text.len() {
        if pi < pat.len() && (is_q(&pat[pi]) || eq(&pat[pi], &text[ti])) {
            pi += 1;
            ti += 1;
        } else if pi < pat.len() && is_star(&pat[pi]) {
            star_pi = Some(pi);
            pi += 1;
            star_ti = ti;
        } else if let Some(sp) = star_pi {
            pi = sp + 1;
            star_ti += 1;
            ti = star_ti;
        } else {
            return false;
        }
    }
    while pi < pat.len() && is_star(&pat[pi]) {
        pi += 1;
    }
    pi == pat.len()
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct Query {
    pub terms: Vec<Term>,
    pub all_ascii: bool,
    pub min_size: Option<u64>,
    pub max_size: Option<u64>,
    /// Folded path prefixes with `/` separators (no trailing slash unless root).
    pub in_paths: Vec<String>,
}

impl Query {
    pub fn parse(text: &str) -> Self {
        let mut q = Query { all_ascii: true, ..Query::default() };
        let mut chars = text.chars().peekable();
        while let Some(&c) = chars.peek() {
            if c.is_whitespace() {
                chars.next();
                continue;
            }
            if c == '"' {
                chars.next();
                let mut phrase = String::new();
                for nc in chars.by_ref() {
                    if nc == '"' {
                        break;
                    }
                    phrase.push(nc);
                }
                let folded = name::fold(&phrase);
                if !folded.is_empty() {
                    q.all_ascii &= folded.is_ascii();
                    q.terms.push(Term::Literal(folded.into_bytes().into_boxed_slice()));
                }
                continue;
            }

            let mut tok = String::new();
            while let Some(&nc) = chars.peek() {
                if nc.is_whitespace() {
                    break;
                }
                if nc == '"' && tok.ends_with("in:") {
                    chars.next();
                    for qc in chars.by_ref() {
                        if qc == '"' {
                            break;
                        }
                        tok.push(qc);
                    }
                    break;
                }
                tok.push(nc);
                chars.next();
            }

            if let Some(rest) = strip_prefix_ci(&tok, "in:") {
                let norm = normalize_in(rest);
                if !norm.is_empty() {
                    q.in_paths.push(norm);
                }
                continue;
            }
            if let Some((min, max)) = parse_size_filter(&tok) {
                if let Some(m) = min {
                    q.min_size = Some(q.min_size.map_or(m, |cur| cur.max(m)));
                }
                if let Some(m) = max {
                    q.max_size = Some(q.max_size.map_or(m, |cur| cur.min(m)));
                }
                continue;
            }

            let has_wild = tok.contains('*') || tok.contains('?');
            let folded = name::fold(&tok);
            if folded.is_empty() {
                continue;
            }
            q.all_ascii &= folded.is_ascii();
            if has_wild {
                q.terms.push(Term::Wildcard(Wildcard::compile(&folded)));
            } else {
                q.terms.push(Term::Literal(folded.into_bytes().into_boxed_slice()));
            }
        }
        q
    }
}

fn strip_prefix_ci<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    if s.len() < prefix.len() {
        return None;
    }
    let (head, tail) = s.split_at(prefix.len());
    head.eq_ignore_ascii_case(prefix).then_some(tail)
}

fn normalize_in(raw: &str) -> String {
    let trimmed = raw.trim().replace('\\', "/");
    let folded = name::fold(&trimmed);
    let stripped = folded.trim_end_matches('/');
    if stripped.is_empty() && folded.starts_with('/') {
        "/".into()
    } else {
        stripped.to_owned()
    }
}

/// Parses `>1GB`, `>=500KB`, `<10MB`, `<=1.5GiB`, `>100` (binary 1024-based units).
fn parse_size_filter(tok: &str) -> Option<(Option<u64>, Option<u64>)> {
    let (op, rest) = if let Some(r) = tok.strip_prefix(">=") {
        (">=", r)
    } else if let Some(r) = tok.strip_prefix("<=") {
        ("<=", r)
    } else if let Some(r) = tok.strip_prefix('>') {
        (">", r)
    } else {
        let r = tok.strip_prefix('<')?;
        ("<", r)
    };
    if rest.is_empty() {
        return None;
    }
    let split = rest.find(|c: char| !c.is_ascii_digit() && c != '.').unwrap_or(rest.len());
    let (num_str, unit_str) = rest.split_at(split);
    if num_str.is_empty() || num_str == "." {
        return None;
    }
    let value: f64 = num_str.parse().ok()?;
    if !value.is_finite() || value < 0.0 {
        return None;
    }
    let mult: f64 = match unit_str.to_ascii_lowercase().as_str() {
        "" | "b" => 1.0,
        "k" | "kb" | "kib" => 1024.0,
        "m" | "mb" | "mib" => 1024.0 * 1024.0,
        "g" | "gb" | "gib" => 1024.0 * 1024.0 * 1024.0,
        "t" | "tb" | "tib" => 1024.0 * 1024.0 * 1024.0 * 1024.0,
        _ => return None,
    };
    let bytes = (value * mult).round().min(u64::MAX as f64) as u64;
    match op {
        ">=" => Some((Some(bytes), None)),
        ">" => Some((Some(bytes.saturating_add(1)), None)),
        "<=" => Some((None, Some(bytes))),
        "<" => Some((None, Some(bytes.saturating_sub(1)))),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_words_phrases_wildcards_sizes_and_in() {
        let q = Query::parse(r#"wedding 2019 "exact words" *.apk img_??.jpg >1GB <10TB in:"D:\My films""#);
        assert_eq!(q.terms.len(), 5);
        assert!(matches!(&q.terms[0], Term::Literal(b) if &**b == b"wedding"));
        assert!(matches!(&q.terms[2], Term::Literal(b) if &**b == b"exact words"));
        assert!(matches!(&q.terms[3], Term::Wildcard(_)));
        assert_eq!(q.min_size, Some(1024 * 1024 * 1024 + 1));
        assert_eq!(q.max_size, Some(10 * 1024u64.pow(4) - 1));
        assert_eq!(q.in_paths, vec!["d:/my films"]);
    }

    #[test]
    fn wildcard_matching_handles_ascii_and_unicode() {
        let w = Wildcard::compile("*.apk");
        assert!(w.matches_ascii_fold(b"Game.APK"));
        assert!(!w.matches_ascii_fold(b"game.apk.bak"));

        let w2 = Wildcard::compile("img_??.jpg");
        assert!(w2.matches_ascii_fold(b"IMG_01.jpg"));
        assert!(!w2.matches_ascii_fold(b"IMG_1.jpg"));
        assert!(w2.matches_folded_bytes("img_कख.jpg".as_bytes()));
    }

    #[test]
    fn non_size_angle_bracket_stays_literal() {
        let q = Query::parse("<3");
        // `<3` actually parses as `< 3 bytes` — test `<foo` which stays literal.
        assert_eq!(q.max_size, Some(2));
        let q2 = Query::parse("<foo");
        assert!(q2.max_size.is_none());
        assert_eq!(q2.terms.len(), 1);
    }
}
