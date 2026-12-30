//! Flags of one entry.
pub(crate) const DIR: u16 = 1 << 0;
pub(crate) const HIDDEN: u16 = 1 << 1;
pub(crate) const SYSTEM: u16 = 1 << 2;
pub(crate) const READ_ONLY: u16 = 1 << 3;
pub(crate) const LINK: u16 = 1 << 4;
pub(crate) const CLOUD: u16 = 1 << 5;
pub(crate) const HARD_LINK: u16 = 1 << 6;
pub(crate) const DENIED: u16 = 1 << 8;
