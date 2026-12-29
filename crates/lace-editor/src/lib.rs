//! A text editor without a screen: text, undo, selection, wrapping, and
//! highlighting. The Android view only draws what it returns.

mod brackets;
mod buffer;
mod cells;
mod cursors;
mod diff;
mod document;
mod folds;
mod gutter;
mod highlight;
mod history;
mod ime;
mod indent;
mod language;
mod layout;
mod lines;
mod movement;
mod outline;
mod position;
mod rows;
mod search;
mod snippet;
mod spans;
mod syntax;
#[cfg(test)]
mod tests;
mod typing;

pub use buffer::{LineEnding, NotUtf8};
pub use diff::Diff;
pub use document::{Document, Selection, Snapshot};
pub use gutter::LineChanges;
pub use highlight::{Highlighter, Language, Style, Symbol, SymbolKind};
pub use language::{Point, Problem, Severity, TextChange, TextChanges};
pub use movement::Motion;
pub use position::{CharPos, Utf16Pos};
pub use rows::{Place, Rows};
pub use search::{Found, Step};
pub use syntax::Comment;
