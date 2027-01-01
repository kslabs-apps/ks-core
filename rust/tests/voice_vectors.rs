use ks_utility::voice::{
    filter_script_safe_prompt, normalize_digits, normalize_learnt_word, parse_relative_date_hint,
    parse_spoken_amount,
};

#[test]
fn shared_voice_vectors_match() {
    let raw = include_str!("../../shared/voice-test-vectors.tsv");
    let mut checked = 0usize;

    for (line_no, line) in raw.lines().enumerate() {
        let trimmed = line.trim_end_matches('\r');
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = trimmed.split('\t').collect();
        assert_eq!(cols.len(), 3, "line {}: expected 3 TSV columns: {trimmed:?}", line_no + 1);
        let (kind, input, expected) = (cols[0], cols[1], cols[2]);
        checked += 1;

        match kind {
            "digits" => {
                assert_eq!(normalize_digits(input), expected, "line {} digits({input:?})", line_no + 1);
            }
            "amount" => {
                let got = parse_spoken_amount(input).map(|a| {
                    let cur = a.currency.map(|c| c.code()).unwrap_or("NONE");
                    format!("{}:{cur}", a.paise)
                });
                let got_str = got.as_deref().unwrap_or("NONE");
                assert_eq!(got_str, expected, "line {} amount({input:?})", line_no + 1);
            }
            "date" => {
                let got = parse_relative_date_hint(input).map(|h| format!("{}:{}", h.day_offset, h.ambiguous));
                let got_str = got.as_deref().unwrap_or("NONE");
                assert_eq!(got_str, expected, "line {} date({input:?})", line_no + 1);
            }
            "learnt" => {
                let got = normalize_learnt_word(input);
                let got_str = got.as_deref().unwrap_or("DROP");
                assert_eq!(got_str, expected, "line {} learnt({input:?})", line_no + 1);
            }
            "prompt" => {
                assert_eq!(
                    filter_script_safe_prompt(input, 128),
                    expected,
                    "line {} prompt({input:?})",
                    line_no + 1
                );
            }
            other => panic!("line {}: unknown vector kind {other:?}", line_no + 1),
        }
    }

    assert!(checked >= 70, "expected >= 70 shared vectors, got {checked}");
}
