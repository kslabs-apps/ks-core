//! Shared bilingual (English / Hindi / Hinglish) voice & text primitives (Spec 94 §3 Layer 1).
//!
//! Zero external dependencies, `#![forbid(unsafe_code)]`, exact integer paise arithmetic
//! (no floating-point drift). Paired with `com.ks:utility-voice` (Kotlin) via shared vectors.

#![forbid(unsafe_code)]

use std::collections::HashSet;
use std::hint::black_box;

/// Currency detected beside a spoken or written amount.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Currency {
    Inr,
    Usd,
    Eur,
    Gbp,
}

impl Currency {
    pub fn code(self) -> &'static str {
        match self {
            Currency::Inr => "INR",
            Currency::Usd => "USD",
            Currency::Eur => "EUR",
            Currency::Gbp => "GBP",
        }
    }
}

/// Normalized amount in exact integer minor units (`paise` / `cents`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SpokenAmount {
    pub paise: i64,
    pub currency: Option<Currency>,
}

/// Relative date hint extracted from a spoken or typed phrase.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RelativeDateHint {
    pub day_offset: i32,
    pub ambiguous: bool,
}

/// Open domain adapter hook (Spec 94 §5) so each app plugs in its own vocabulary hints and
/// transcript post-processor without duplicating core bilingual voice primitives.
pub trait VoiceDomainAdapter {
    /// Domain-specific vocabulary hints supplied to the recognizer or prompt builder.
    fn vocabulary_hints(&self) -> &[&str] {
        &[]
    }

    /// Post-processes a raw script-filtered transcript into a domain-ready string.
    fn post_process(&self, transcript: &str) -> String {
        filter_script_safe_prompt(transcript, 1024)
    }
}

/// Zero-state facade bundling the bilingual EN/HI/Hinglish spoken number, currency, digit, and
/// relative-date normalizers (Spec 94 §5).
#[derive(Clone, Copy, Debug, Default)]
pub struct SpokenNumberNormalizer;

impl SpokenNumberNormalizer {
    pub fn normalize_digits(input: &str) -> String {
        normalize_digits(input)
    }

    pub fn parse_amount(input: &str) -> Option<SpokenAmount> {
        parse_spoken_amount(input)
    }

    pub fn parse_amount_paise(input: &str) -> Option<i64> {
        parse_spoken_amount_paise(input)
    }

    pub fn parse_relative_date_hint(input: &str) -> Option<RelativeDateHint> {
        parse_relative_date_hint(input)
    }
}

/// Configuration for the 20 ms RMS pause/VAD speech cutter.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct VadConfig {
    pub sample_rate_hz: u32,
    pub frame_ms: u32,
    pub rms_threshold: f64,
    pub min_silence_ms: u32,
    pub min_speech_ms: u32,
}

impl Default for VadConfig {
    fn default() -> Self {
        Self {
            sample_rate_hz: 16_000,
            frame_ms: 20,
            rms_threshold: 500.0,
            min_silence_ms: 240,
            min_speech_ms: 80,
        }
    }
}

/// A contiguous detected speech segment in sample indices (`[start_sample, end_sample)`).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SpeechSegment {
    pub start_sample: usize,
    pub end_sample: usize,
    pub peak_rms: f64,
}

/// Computes root-mean-square energy of an `i16` PCM frame.
pub fn frame_rms_i16(frame: &[i16]) -> f64 {
    if frame.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = frame.iter().map(|&s| {
        let v = s as f64;
        v * v
    }).sum();
    (sum_sq / frame.len() as f64).sqrt()
}

/// Splits mono `i16` PCM audio into speech segments using a 20 ms RMS energy threshold and
/// minimum silence/speech durations (pure safe Rust, zero external deps).
pub fn cut_speech_segments_i16(samples: &[i16], config: VadConfig) -> Vec<SpeechSegment> {
    if samples.is_empty() || config.sample_rate_hz == 0 || config.frame_ms == 0 {
        return Vec::new();
    }
    let frame_len = ((config.sample_rate_hz as u64 * config.frame_ms as u64) / 1000).max(1) as usize;
    let min_silence_frames = (config.min_silence_ms as usize).div_ceil(config.frame_ms as usize).max(1);
    let min_speech_samples = ((config.sample_rate_hz as u64 * config.min_speech_ms as u64) / 1000) as usize;

    let mut segments = Vec::new();
    let mut in_speech = false;
    let mut seg_start = 0usize;
    let mut last_voice_end = 0usize;
    let mut silence_frames = 0usize;
    let mut peak_rms = 0.0f64;

    let mut offset = 0usize;
    while offset < samples.len() {
        let end = (offset + frame_len).min(samples.len());
        let rms = frame_rms_i16(&samples[offset..end]);
        let voiced = rms >= config.rms_threshold;

        if voiced {
            if !in_speech {
                in_speech = true;
                seg_start = offset;
                peak_rms = rms;
            } else if rms > peak_rms {
                peak_rms = rms;
            }
            last_voice_end = end;
            silence_frames = 0;
        } else if in_speech {
            silence_frames += 1;
            if silence_frames >= min_silence_frames {
                if last_voice_end.saturating_sub(seg_start) >= min_speech_samples {
                    segments.push(SpeechSegment {
                        start_sample: seg_start,
                        end_sample: last_voice_end,
                        peak_rms,
                    });
                }
                in_speech = false;
                silence_frames = 0;
                peak_rms = 0.0;
            }
        }
        offset = end;
    }

    if in_speech && last_voice_end.saturating_sub(seg_start) >= min_speech_samples {
        segments.push(SpeechSegment {
            start_sample: seg_start,
            end_sample: last_voice_end,
            peak_rms,
        });
    }

    segments
}

/// Script-safe EN/HI/Hinglish prompt filter: keeps printable ASCII, Devanagari (`U+0900..U+097F`),
/// and currency symbols (`₹`, `$`, `€`, `£`), strips control chars, zero-width joiners, and bidi
/// overrides, collapses whitespace, and bounds output length to `max_chars` Unicode scalar values.
pub fn filter_script_safe_prompt(input: &str, max_chars: usize) -> String {
    let mut cleaned = String::with_capacity(input.len().min(max_chars.saturating_mul(4)));
    let mut prev_space = true;
    let mut count = 0usize;

    for ch in input.chars() {
        // Strip bidi overrides/isolates and zero-width characters.
        if matches!(
            ch,
            '\u{200B}'..='\u{200F}'
                | '\u{202A}'..='\u{202E}'
                | '\u{2060}'..='\u{206F}'
                | '\u{FEFF}'
        ) {
            continue;
        }
        if ch.is_whitespace() {
            if !prev_space && count < max_chars {
                cleaned.push(' ');
                prev_space = true;
                count += 1;
            }
            continue;
        }
        let allowed = (ch.is_ascii() && !ch.is_ascii_control())
            || ('\u{0900}'..='\u{097F}').contains(&ch)
            || matches!(ch, '₹' | '$' | '€' | '£');
        if allowed {
            if count >= max_chars {
                break;
            }
            cleaned.push(ch);
            prev_space = false;
            count += 1;
        }
    }

    if cleaned.ends_with(' ') {
        cleaned.pop();
    }
    cleaned
}

/// Replaces Devanagari digits (`०`..`९`) with ASCII digits (`0`..`9`).
pub fn normalize_digits(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        if ('\u{0966}'..='\u{096F}').contains(&ch) {
            let digit = (ch as u32) - 0x0966;
            out.push(char::from(b'0' + digit as u8));
        } else {
            out.push(ch);
        }
    }
    out
}

/// Normalizes Devanagari digits, strips ZWJ/ZWNJ, folds common nukta variants, and lowercases ASCII.
fn normalize_for_match(input: &str) -> String {
    let digits = normalize_digits(input);
    let mut out = String::with_capacity(digits.len());
    for ch in digits.chars() {
        match ch {
            // Strip nukta & zero-width joiners so ज़==ज, ड़==ड, ढ़==ढ, फ़==फ match uniformly.
            '\u{093C}' | '\u{200C}' | '\u{200D}' => {}
            // Fold precomposed nukta codepoints to their base consonant.
            '\u{0958}' => out.push('\u{0915}'), // क़ -> क
            '\u{0959}' => out.push('\u{0916}'), // ख़ -> ख
            '\u{095A}' => out.push('\u{0917}'), // ग़ -> ग
            '\u{095B}' => out.push('\u{091C}'), // ज़ -> ज
            '\u{095C}' => out.push('\u{0921}'), // ड़ -> ड
            '\u{095D}' => out.push('\u{0922}'), // ढ़ -> ढ
            '\u{095E}' => out.push('\u{092B}'), // फ़ -> फ
            '\u{095F}' => out.push('\u{092F}'), // य़ -> य
            c if c.is_ascii() => out.push(c.to_ascii_lowercase()),
            c => out.push(c),
        }
    }
    out
}

fn is_word_char(ch: char) -> bool {
    ch.is_alphabetic() || ('\u{0900}'..='\u{097F}').contains(&ch)
}

fn tokenize(input: &str) -> Vec<String> {
    let norm = normalize_for_match(input);
    let chars: Vec<char> = norm.chars().collect();
    let mut tokens = Vec::new();
    let mut i = 0;

    while i < chars.len() {
        let ch = chars[i];
        if ch == '₹' || ch == '$' || ch == '€' || ch == '£' {
            tokens.push(ch.to_string());
            i += 1;
            continue;
        }
        if ch.is_ascii_digit() {
            let mut buf = String::new();
            let mut saw_dot = false;
            while i < chars.len() {
                let c = chars[i];
                if c.is_ascii_digit() {
                    buf.push(c);
                    i += 1;
                } else if c == ',' && i + 1 < chars.len() && chars[i + 1].is_ascii_digit() {
                    // Grouping comma inside a number (e.g. 1,250.50 or 1,25,000).
                    i += 1;
                } else if c == '.' && !saw_dot && i + 1 < chars.len() && chars[i + 1].is_ascii_digit() {
                    saw_dot = true;
                    buf.push(c);
                    i += 1;
                } else {
                    break;
                }
            }
            tokens.push(buf);
            continue;
        }
        if is_word_char(ch) {
            let mut buf = String::new();
            while i < chars.len() && is_word_char(chars[i]) {
                buf.push(chars[i]);
                i += 1;
            }
            tokens.push(buf);
            continue;
        }
        i += 1;
    }

    tokens
}

fn currency_of(token: &str) -> Option<Currency> {
    match token {
        "₹" | "rs" | "inr" | "rupee" | "rupees" | "rupaya" | "rupaye" | "rupay" | "रुपया" | "रुपये"
        | "रुपए" | "रुपयो" => Some(Currency::Inr),
        "$" | "usd" | "dollar" | "dollars" | "डॉलर" | "डालर" => Some(Currency::Usd),
        "€" | "eur" | "euro" | "euros" | "यूरो" => Some(Currency::Eur),
        "£" | "gbp" | "pound" | "pounds" | "पाउंड" => Some(Currency::Gbp),
        _ => None,
    }
}

/// Parses a decimal ASCII token into exact integer hundredths (`paise`), rounding half-up at the 3rd digit.
fn parse_numeric_paise(token: &str) -> Option<i64> {
    if token.is_empty() || !token.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return None;
    }
    let mut parts = token.split('.');
    let int_part = parts.next()?;
    let frac_part = parts.next();
    if parts.next().is_some() || int_part.is_empty() {
        return None;
    }
    let whole: i64 = int_part.parse().ok()?;
    let mut paise = whole.checked_mul(100)?;
    if let Some(frac) = frac_part {
        let fb = frac.as_bytes();
        let d1 = fb.first().map(|b| (b - b'0') as i64).unwrap_or(0);
        let d2 = fb.get(1).map(|b| (b - b'0') as i64).unwrap_or(0);
        let round_up = fb.get(2).is_some_and(|b| *b >= b'5');
        let mut frac_paise = d1 * 10 + d2;
        if round_up {
            frac_paise += 1;
        }
        paise = paise.checked_add(frac_paise)?;
    }
    Some(paise)
}

/// Word value in exact major units (`0..=99`).
fn word_number(token: &str) -> Option<i64> {
    let val = match token {
        // Zero
        "zero" | "nil" | "shunya" | "शून्य" | "सुन्य" => 0,
        // 1..=19 English + Hinglish + Hindi
        "one" | "ek" | "एक" => 1,
        "two" | "do" | "दो" => 2,
        "three" | "teen" | "तीन" => 3,
        "four" | "char" | "chaar" | "चार" => 4,
        "five" | "panch" | "paanch" | "पांच" | "पाँच" => 5,
        "six" | "chhe" | "che" | "chhah" | "छह" | "छे" | "छः" => 6,
        "seven" | "saat" | "sat" | "सात" => 7,
        "eight" | "aath" | "ath" | "आठ" => 8,
        "nine" | "nau" | "नौ" => 9,
        "ten" | "das" | "दस" => 10,
        "eleven" | "gyarah" | "ग्यारह" => 11,
        "twelve" | "barah" | "बारह" => 12,
        "thirteen" | "terah" | "तेरह" => 13,
        "fourteen" | "chaudah" | "चौदह" => 14,
        "fifteen" | "pandrah" | "पंद्रह" | "पन्द्रह" => 15,
        "sixteen" | "solah" | "सोलह" => 16,
        "seventeen" | "satrah" | "सत्रह" => 17,
        "eighteen" | "atharah" | "अठारह" => 18,
        "nineteen" | "unnis" | "उन्नीस" => 19,
        // 20..=99 English tens
        "twenty" | "bees" | "बीस" => 20,
        "thirty" | "tees" | "तीस" => 30,
        "forty" | "chalis" | "chaalis" | "चालीस" => 40,
        "fifty" | "pachas" | "pachaas" | "पचास" => 50,
        "sixty" | "saath" | "sath" | "साठ" => 60,
        "seventy" | "sattar" | "सत्तर" => 70,
        "eighty" | "assi" | "अस्सी" => 80,
        "ninety" | "nabbe" | "नब्बे" => 90,
        // Hindi/Hinglish 21..=99 compounds
        "ikkis" | "इक्कीस" => 21,
        "bais" | "बाईस" => 22,
        "teis" | "तेईस" => 23,
        "chaubis" | "चौबीस" => 24,
        "pachchis" | "pachis" | "पच्चीस" => 25,
        "chhabbis" | "छब्बीस" => 26,
        "sattais" | "सत्ताईस" => 27,
        "atthais" | "अट्ठाईस" | "अठाईस" => 28,
        "untis" | "उनतीस" => 29,
        "ikatis" | "इकतीस" => 31,
        "battis" | "बत्तीस" => 32,
        "taintis" | "तैंतीस" => 33,
        "chauntis" | "चौंतीस" => 34,
        "paintis" | "पैंतीस" => 35,
        "chhattis" | "छत्तीस" => 36,
        "saintis" | "सैंतीस" => 37,
        "adtis" | "अडतीस" => 38,
        "untalis" | "उनतालीस" => 39,
        "iktalis" | "इकतालीस" => 41,
        "bayalis" | "बयालीस" => 42,
        "taintalis" | "तैंतालीस" => 43,
        "chawalis" | "चवालीस" => 44,
        "paintalis" | "पैंतालीस" => 45,
        "chhiyalis" | "छियालीस" => 46,
        "saintalis" | "सैंतालीस" => 47,
        "adtalis" | "अडतालीस" => 48,
        "unchas" | "उनचास" => 49,
        "ikyawan" | "इक्यावन" => 51,
        "bawan" | "बावन" => 52,
        "tirpan" | "तिरपन" => 53,
        "chauwan" | "चौवन" => 54,
        "pachpan" | "पचपन" => 55,
        "chhappan" | "छप्पन" => 56,
        "sattawan" | "सत्तावन" => 57,
        "atthawan" | "अट्ठावन" | "अठावन" => 58,
        "unsath" | "उनसठ" => 59,
        "iksath" | "इकसठ" => 61,
        "basath" | "बासठ" => 62,
        "tirsath" | "तिरसठ" => 63,
        "chaunsath" | "चौंसठ" => 64,
        "painsath" | "पैंसठ" => 65,
        "chhiyasath" | "छियासठ" => 66,
        "sadsath" | "सडसठ" => 67,
        "adsath" | "अडसठ" => 68,
        "unhattar" | "उनहत्तर" => 69,
        "ikahattar" | "इकहत्तर" => 71,
        "bahattar" | "बहत्तर" => 72,
        "tihattar" | "तिहत्तर" => 73,
        "chauhattar" | "चौहत्तर" => 74,
        "pachhattar" | "पचहत्तर" => 75,
        "chhihattar" | "छिहत्तर" => 76,
        "satahattar" | "सतहत्तर" => 77,
        "athahattar" | "अठहत्तर" => 78,
        "unasi" | "उनासी" => 79,
        "ikyasi" | "इक्यासी" => 81,
        "bayasi" | "बयासी" => 82,
        "tirasi" | "तिरासी" => 83,
        "chaurasi" | "चौरासी" => 84,
        "pachasi" | "पचासी" => 85,
        "chhiyasi" | "छियासी" => 86,
        "satasi" | "सतासी" => 87,
        "athasi" | "अठासी" => 88,
        "nawasi" | "नवासी" => 89,
        "ikyanwe" | "इक्यानवे" => 91,
        "banwe" | "बानवे" => 92,
        "tiranwe" | "तिरानवे" => 93,
        "chauranwe" | "चौरानवे" => 94,
        "pachanwe" | "पचानवे" => 95,
        "chhiyanwe" | "छियानवे" => 96,
        "sattanwe" | "सत्तानवे" => 97,
        "atthanwe" | "अट्ठानवे" | "अठानवे" => 98,
        "ninyanwe" | "निन्यानवे" => 99,
        _ => return None,
    };
    Some(val)
}

/// Scale multiplier in major units.
fn scale_word(token: &str, after_number: bool) -> Option<i64> {
    match token {
        "hundred" | "sau" | "सौ" => Some(100),
        "thousand" | "hazaar" | "hazar" | "hajar" | "हजार" => Some(1_000),
        "k" if after_number => Some(1_000),
        "lakh" | "lakhs" | "lac" | "lacs" | "लाख" => Some(100_000),
        "million" | "millions" => Some(1_000_000),
        "crore" | "crores" | "cr" | "करोड" => Some(10_000_000),
        "billion" | "billions" => Some(1_000_000_000),
        _ => None,
    }
}

/// Standalone fractional words (value in paise).
fn standalone_fraction_paise(token: &str) -> Option<i64> {
    match token {
        "dedh" | "derh" | "डेढ" => Some(150),
        "dhai" | "adhaai" | "ढाई" | "ढाइ" | "अढाई" => Some(250),
        "adha" | "aadha" | "half" | "आधा" | "आधे" => Some(50),
        "quarter" => Some(25),
        _ => None,
    }
}

/// Relative fraction modifiers applied to the following number or scale (delta in paise).
fn modifier_delta_paise(token: &str) -> Option<i64> {
    match token {
        "sawa" | "sava" | "सवा" => Some(25),
        "sadhe" | "saadhe" | "साढे" => Some(50),
        "paune" | "pauna" | "पौने" | "पौना" => Some(-25),
        _ => None,
    }
}

fn is_connector(token: &str) -> bool {
    matches!(token, "and" | "और")
}

/// Attempts to parse a number phrase starting at `tokens[start]`.
/// Returns `(paise, next_index)` on success.
fn parse_number_at(tokens: &[String], start: usize) -> Option<(i64, usize)> {
    let mut i = start;
    let mut total: i64 = 0;
    let mut current: i64 = 0;
    let mut matched_any = false;

    while i < tokens.len() {
        let tok = tokens[i].as_str();

        if matched_any && is_connector(tok) {
            if i + 1 < tokens.len()
                && (parse_numeric_paise(&tokens[i + 1]).is_some()
                    || word_number(&tokens[i + 1]).is_some()
                    || standalone_fraction_paise(&tokens[i + 1]).is_some()
                    || modifier_delta_paise(&tokens[i + 1]).is_some())
            {
                i += 1;
                continue;
            }
            break;
        }

        if let Some(delta) = modifier_delta_paise(tok) {
            let next = tokens.get(i + 1).map(String::as_str)?;
            if let Some(scale) = scale_word(next, false) {
                let base = 100_i64.checked_add(delta)?;
                let scaled = base.checked_mul(scale)?;
                if scale == 100 {
                    current = current.checked_add(scaled)?;
                } else {
                    total = total.checked_add(scaled)?;
                }
                i += 2;
                matched_any = true;
                continue;
            }
            let base_paise = if let Some(n) = parse_numeric_paise(next) {
                n
            } else if let Some(w) = word_number(next) {
                w.checked_mul(100)?
            } else {
                break;
            };
            let adjusted = base_paise.checked_add(delta)?;
            if adjusted < 0 {
                break;
            }
            current = current.checked_add(adjusted)?;
            i += 2;
            matched_any = true;
            continue;
        }

        if let Some(frac) = standalone_fraction_paise(tok) {
            current = current.checked_add(frac)?;
            i += 1;
            matched_any = true;
            continue;
        }

        if let Some(num) = parse_numeric_paise(tok) {
            current = current.checked_add(num)?;
            i += 1;
            matched_any = true;
            continue;
        }

        if let Some(w) = word_number(tok) {
            current = current.checked_add(w.checked_mul(100)?)?;
            i += 1;
            matched_any = true;
            continue;
        }

        if let Some(scale) = scale_word(tok, matched_any) {
            let base = if current == 0 {
                if matched_any {
                    break;
                }
                100
            } else {
                current
            };
            let scaled = base.checked_mul(scale)?;
            if scale == 100 {
                current = scaled;
            } else {
                total = total.checked_add(scaled)?;
                current = 0;
            }
            i += 1;
            matched_any = true;
            continue;
        }

        break;
    }

    if !matched_any {
        return None;
    }
    let final_paise = total.checked_add(current)?;
    Some((final_paise, i))
}

/// Parses the first spoken or written amount (and optional currency) from EN/HI/Hinglish text.
/// Returns exact integer minor units (`paise` / `cents`).
pub fn parse_spoken_amount(input: &str) -> Option<SpokenAmount> {
    let tokens = tokenize(input);
    let mut i = 0;
    while i < tokens.len() {
        if let Some((paise, end)) = parse_number_at(&tokens, i) {
            let before = if i > 0 { currency_of(&tokens[i - 1]) } else { None };
            let after = tokens.get(end).and_then(|t| currency_of(t));
            let currency = before.or(after);
            return Some(SpokenAmount { paise, currency });
        }
        i += 1;
    }
    None
}

/// Convenience helper returning just the exact integer paise value, or `None`.
pub fn parse_spoken_amount_paise(input: &str) -> Option<i64> {
    parse_spoken_amount(input).map(|a| a.paise)
}

/// Detects a relative date hint (`आज`/`today`, `कल`/`kal`, `yesterday`, `tomorrow`, `परसों`, etc.).
/// Bare `कल`/`kal`/`परसों`/`parso` default to the past (expense logging) and set `ambiguous = true`.
pub fn parse_relative_date_hint(input: &str) -> Option<RelativeDateHint> {
    let tokens = tokenize(input);
    if tokens.is_empty() {
        return None;
    }

    // Check multi-word phrases first so qualifiers override bare ambiguous words.
    for w in tokens.windows(3) {
        let (a, b, c) = (w[0].as_str(), w[1].as_str(), w[2].as_str());
        if a == "day" && b == "before" && c == "yesterday" {
            return Some(RelativeDateHint { day_offset: -2, ambiguous: false });
        }
        if a == "day" && b == "after" && c == "tomorrow" {
            return Some(RelativeDateHint { day_offset: 2, ambiguous: false });
        }
        if (a == "आने" || a == "aane") && (b == "वाला" || b == "वाले" || b == "wala" || b == "wale") {
            if c == "कल" || c == "kal" {
                return Some(RelativeDateHint { day_offset: 1, ambiguous: false });
            }
            if c == "परसों" || c == "परसो" || c == "parso" || c == "parson" {
                return Some(RelativeDateHint { day_offset: 2, ambiguous: false });
            }
        }
    }
    for w in tokens.windows(2) {
        let (a, b) = (w[0].as_str(), w[1].as_str());
        if matches!(a, "बीता" | "बीते" | "beeta" | "beete" | "pichla" | "pichle") {
            if b == "कल" || b == "kal" {
                return Some(RelativeDateHint { day_offset: -1, ambiguous: false });
            }
            if b == "परसों" || b == "परसो" || b == "parso" || b == "parson" {
                return Some(RelativeDateHint { day_offset: -2, ambiguous: false });
            }
        }
    }

    for tok in &tokens {
        match tok.as_str() {
            "today" | "aaj" | "आज" => return Some(RelativeDateHint { day_offset: 0, ambiguous: false }),
            "yesterday" => return Some(RelativeDateHint { day_offset: -1, ambiguous: false }),
            "tomorrow" => return Some(RelativeDateHint { day_offset: 1, ambiguous: false }),
            "कल" | "kal" => return Some(RelativeDateHint { day_offset: -1, ambiguous: true }),
            "परसों" | "परसो" | "parso" | "parson" => {
                return Some(RelativeDateHint { day_offset: -2, ambiguous: true });
            }
            _ => {}
        }
    }
    None
}

/// Zeroizes an `i16` PCM audio sample buffer in place using only safe Rust.
pub fn zeroize_pcm_i16(buf: &mut [i16]) {
    for sample in buf.iter_mut() {
        *sample = 0;
    }
    black_box(buf.as_ptr());
}

/// Zeroizes a raw byte PCM audio buffer in place using only safe Rust.
pub fn zeroize_pcm_bytes(buf: &mut [u8]) {
    for byte in buf.iter_mut() {
        *byte = 0;
    }
    black_box(buf.as_ptr());
}

/// Zeroizes an `f32` PCM audio sample buffer in place using only safe Rust.
pub fn zeroize_pcm_f32(buf: &mut [f32]) {
    for sample in buf.iter_mut() {
        *sample = 0.0;
    }
    black_box(buf.as_ptr());
}

fn looks_like_secret(raw: &str, trimmed: &str) -> bool {
    let lower = trimmed.to_ascii_lowercase();

    // Known API key / token / PEM prefixes.
    const SECRET_PREFIXES: &[&str] = &[
        "sk-", "pk-", "ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pat_", "akia", "asia", "aiza", "xoxb-", "xoxp-",
        "xoxa-", "bearer ", "eyj", "-----begin ",
    ];
    if SECRET_PREFIXES.iter().any(|p| lower.starts_with(p)) {
        return true;
    }

    // Secret assignment / credential labels.
    const SECRET_LABELS: &[&str] = &["password=", "password:", "secret=", "secret:", "token=", "token:", "apikey=", "api_key=", "otp ", "pin "];
    if SECRET_LABELS.iter().any(|l| lower.starts_with(l)) {
        return true;
    }

    // Email addresses or URLs containing schemes / query strings.
    if raw.contains('@') || lower.contains("://") || lower.contains("?token=") {
        return true;
    }

    // Long digit sequences (phone numbers, bank accounts, card numbers, PAN/Aadhaar-like digits).
    let norm_digits = normalize_digits(trimmed);
    let digit_count = norm_digits.bytes().filter(|b| b.is_ascii_digit()).count();
    let only_digit_sep = !norm_digits.is_empty()
        && norm_digits
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'-' | b' ' | b'+' | b'(' | b')'));
    digit_count >= 9 && (only_digit_sep || digit_count >= 12)
}

/// Normalizes a single learnt-dictionary entry, returning `None` if empty or secret-like.
pub fn normalize_learnt_word(raw: &str) -> Option<String> {
    let raw_trimmed = raw.trim();
    if raw_trimmed.is_empty() {
        return None;
    }
    if looks_like_secret(raw_trimmed, raw_trimmed) {
        return None;
    }
    let stripped = raw_trimmed.trim_matches(|c: char| !c.is_alphanumeric() && !('\u{0900}'..='\u{097F}').contains(&c));
    if stripped.is_empty() {
        return None;
    }
    let normalized = stripped
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .map(|c| if c.is_ascii() { c.to_ascii_lowercase() } else { c })
        .collect::<String>();
    if looks_like_secret(raw_trimmed, &normalized) {
        return None;
    }
    Some(normalized)
}

/// Normalizes, secret-redacts, and deduplicates learnt dictionary words (preserving first-seen order).
pub fn normalize_learnt_words<'a, I>(words: I, max_words: usize) -> Vec<String>
where
    I: IntoIterator<Item = &'a str>,
{
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for raw in words {
        if out.len() >= max_words {
            break;
        }
        if let Some(clean) = normalize_learnt_word(raw)
            && seen.insert(clean.clone())
        {
            out.push(clean);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zeroize_clears_all_pcm_buffers() {
        let mut s = [1i16, -32768, 32767, 42];
        zeroize_pcm_i16(&mut s);
        assert_eq!(s, [0, 0, 0, 0]);

        let mut b = [1u8, 255, 128, 7];
        zeroize_pcm_bytes(&mut b);
        assert_eq!(b, [0, 0, 0, 0]);

        let mut f = [0.5f32, -1.0, 0.25];
        zeroize_pcm_f32(&mut f);
        assert_eq!(f, [0.0, 0.0, 0.0]);
    }

    #[test]
    fn learnt_words_deduplicates_caps_and_redacts() {
        let input = [
            "  Chai! ",
            "chai",
            "sk-1234567890",
            "किराना",
            "user@example.com",
            "4111-2222-3333-4444",
            "ऑटो",
        ];
        assert_eq!(normalize_learnt_words(input, 2), vec!["chai", "किराना"]);
        assert_eq!(normalize_learnt_words(input, 10), vec!["chai", "किराना", "ऑटो"]);
    }

    #[test]
    fn vad_cuts_two_segments_across_silence() {
        let cfg = VadConfig {
            sample_rate_hz: 16_000,
            frame_ms: 20,
            rms_threshold: 500.0,
            min_silence_ms: 100,
            min_speech_ms: 60,
        };
        let mut pcm = Vec::new();
        pcm.extend(std::iter::repeat_n(0i16, 1600)); // 100 ms silence
        pcm.extend(std::iter::repeat_n(1200i16, 3200)); // 200 ms speech
        pcm.extend(std::iter::repeat_n(0i16, 3200)); // 200 ms silence
        pcm.extend(std::iter::repeat_n(900i16, 1600)); // 100 ms speech
        pcm.extend(std::iter::repeat_n(0i16, 3200)); // 200 ms trailing silence

        let segs = cut_speech_segments_i16(&pcm, cfg);
        assert_eq!(segs.len(), 2);
        assert_eq!(segs[0].start_sample, 1600);
        assert_eq!(segs[0].end_sample, 4800);
        assert_eq!(segs[1].start_sample, 8000);
        assert_eq!(segs[1].end_sample, 9600);
    }

    #[test]
    fn domain_adapter_default_post_processes_prompt() {
        struct EchoAdapter;
        impl VoiceDomainAdapter for EchoAdapter {
            fn vocabulary_hints(&self) -> &[&str] {
                &["chai", "किराना"]
            }
        }
        let adapter = EchoAdapter;
        assert_eq!(adapter.vocabulary_hints(), &["chai", "किराना"]);
        assert_eq!(
            adapter.post_process("  चाय\u{202E}  ₹40\t\nआज  "),
            "चाय ₹40 आज"
        );
        assert_eq!(SpokenNumberNormalizer::parse_amount_paise("डेढ़ सौ"), Some(15_000));
    }
}
