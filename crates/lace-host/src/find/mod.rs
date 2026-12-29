//! Finding files by name, and finding and replacing text in them.

mod names;
mod replace;
mod text;
pub mod walk;

use lace_find::Query;
use lace_proto::{ErrorCode, RpcError, TextQuery};

pub use names::Names;
pub use replace::{replace, undo};
pub use text::search as text;

/// Larger files are left out. The app does not open them either.
const MAX_SIZE: u64 = 20 * 1024 * 1024;

fn compile(query: &TextQuery) -> Result<Query, RpcError> {
    Query::new(&query.text, query.match_case, query.whole_word, query.regex)
        .map_err(|problem| RpcError::new(ErrorCode::BadPattern, problem))
}
