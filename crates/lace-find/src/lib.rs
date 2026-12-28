//! Finding and replacing text. The editor uses it for open files and the host
//! for the rest of a project, so both understand a query in the same way.

mod lines;
mod query;

pub use lines::{replace, search};
pub use query::{Query, is_word};

pub use lace_proto::FoundMatch;
