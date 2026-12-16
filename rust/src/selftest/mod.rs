//! The self-test helpers every KS-Suite Rust app shares (specs/self-test.md, D61). Behind the Cargo
//! feature `ks-selftest`, which no production build turns on: the whole module is compiled out then.
//!
//! Standard library only. The app keeps its own flows and fixtures; this module gives it the parts that
//! must be the same everywhere:
//! - [`Config`]: is the self-test on (`KS_SELFTEST=1`, or an alias during a transition) and where the
//!   result, the screenshots and the time limit go.
//! - [`Sandbox`]: one random folder under the system temp folder, symlink-safe path resolution that
//!   refuses anything outside it, cleanup on drop and an explicit [`Sandbox::close`] that reports.
//! - [`shell_form`]: a Windows path without its `\\?\` prefix, as a shell and a person see it.
//! - [`Report`] / [`ResultLine`]: the one result line, written atomically to the result file and to
//!   stdout, with `KS_SELFTEST_PROGRESS` heartbeats on stderr.
//!
//! The runner that reads the line is `typescript/tools/run-selftest.mjs`; both are tested against
//! `shared/selftest/result-lines.tsv`.

mod config;
mod path;
mod result;
mod sandbox;

pub use config::Config;
pub use path::{shell_form, shell_form_str};
pub use result::{Report, ReportError, ResultLine, platform, progress, publish};
pub use sandbox::Sandbox;
