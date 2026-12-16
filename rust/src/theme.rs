//! The System, Light and Dark choice (specs/plan-theme.md): mode only, never colours. For a Tauri
//! app's settings file; the app sets its window with Tauri's own `set_theme` (`None` for
//! [`ThemeMode::System`]) so the title bar matches. The words are the catalogue's
//! `common.theme.*` keys.

/// Which of an app's two palettes is in use.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ThemeMode {
    /// Follows the OS, and changes with it while the app runs (the starting value).
    #[default]
    System,
    Light,
    Dark,
}

impl ThemeMode {
    /// What the app stores for this choice: `"system"`, `"light"` or `"dark"`.
    pub fn stored_value(self) -> &'static str {
        match self {
            ThemeMode::System => "system",
            ThemeMode::Light => "light",
            ThemeMode::Dark => "dark",
        }
    }

    /// The mode `stored` names (case and surrounding spaces ignored); [`ThemeMode::System`] for a
    /// missing or unknown value.
    pub fn parse(stored: Option<&str>) -> ThemeMode {
        match stored.map(|s| s.trim().to_ascii_lowercase()).as_deref() {
            Some("light") => ThemeMode::Light,
            Some("dark") => ThemeMode::Dark,
            _ => ThemeMode::System,
        }
    }

    /// Whether the app draws its dark palette; `system_is_dark` is what the system says now.
    pub fn is_dark(self, system_is_dark: bool) -> bool {
        match self {
            ThemeMode::System => system_is_dark,
            ThemeMode::Light => false,
            ThemeMode::Dark => true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stored_values_go_both_ways() {
        for (mode, text) in [(ThemeMode::System, "system"), (ThemeMode::Light, "light"), (ThemeMode::Dark, "dark")] {
            assert_eq!(mode.stored_value(), text);
            assert_eq!(ThemeMode::parse(Some(text)), mode);
        }
    }

    #[test]
    fn a_missing_or_unknown_value_is_the_system_default() {
        for bad in [None, Some(""), Some(" "), Some("auto"), Some("Black"), Some("dark mode"), Some("0")] {
            assert_eq!(ThemeMode::parse(bad), ThemeMode::System, "{bad:?}");
        }
        assert_eq!(ThemeMode::parse(Some(" DARK ")), ThemeMode::Dark);
        assert_eq!(ThemeMode::default(), ThemeMode::System);
    }

    #[test]
    fn is_dark_for_all_six_combinations() {
        assert!(!ThemeMode::System.is_dark(false));
        assert!(ThemeMode::System.is_dark(true));
        assert!(!ThemeMode::Light.is_dark(false));
        assert!(!ThemeMode::Light.is_dark(true));
        assert!(ThemeMode::Dark.is_dark(false));
        assert!(ThemeMode::Dark.is_dark(true));
    }
}
