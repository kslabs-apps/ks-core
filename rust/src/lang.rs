//! The shared texts (`common.*`, specs/ui-language.md), for an app whose window is drawn in Rust. An app
//! with a web page takes them from the TypeScript package.

/// `lang/common/en.json`: one flat JSON object.
pub const COMMON_EN: &str = include_str!("../../lang/common/en.json");
/// `lang/common/hi.json`: the same keys.
pub const COMMON_HI: &str = include_str!("../../lang/common/hi.json");

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn both_languages_have_the_same_keys() {
        let keys = |json: &str| json.lines().filter_map(|l| l.trim().strip_prefix('"')?.split_once("\":").map(|(k, _)| k.to_owned())).collect::<Vec<_>>();
        assert!(keys(COMMON_EN).contains(&"common.appUpdate.title".to_owned()));
        assert_eq!(keys(COMMON_EN), keys(COMMON_HI));
    }
}
