//! A text editor without a screen: text, undo, selection, wrapping, and
//! highlighting. The Android view only draws what it returns.

mod buffer;
mod cells;
mod document;
mod highlight;
mod history;
mod ime;
mod layout;
mod movement;
mod position;
mod rows;
mod spans;

pub use buffer::{LineEnding, NotUtf8};
pub use document::{Document, Selection, Snapshot};
pub use highlight::{Highlighter, Language, Style};
pub use movement::Motion;
pub use position::{CharPos, Utf16Pos};
pub use rows::{Place, Rows};
