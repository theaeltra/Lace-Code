use std::borrow::Cow;
use std::fmt;
use std::ops::Range;

use ropey::Rope;
use tree_sitter::{InputEdit, Point};

use crate::position::{CharPos, Utf16Pos};

const BOM: &[u8] = b"\xEF\xBB\xBF";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LineEnding {
    Lf,
    Crlf,
}

/// The bytes are not UTF-8. Saving a lossy conversion would destroy the file.
#[derive(Debug, PartialEq, Eq)]
pub struct NotUtf8;

impl fmt::Display for NotUtf8 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("the file is not UTF-8 text")
    }
}

impl std::error::Error for NotUtf8 {}

/// The text with `\n` line endings. The file's own ending and byte order mark
/// are kept aside and restored by `to_bytes`. Cloning is cheap.
#[derive(Clone)]
pub(crate) struct Buffer {
    text: Rope,
    version: u64,
    ending: LineEnding,
    bom: bool,
}

/// What one replacement did, in the units the layout and the parser need.
/// Columns are UTF-16 code units.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Splice {
    pub start_line: usize,
    pub old_end_line: usize,
    pub new_end_line: usize,
    pub start_column: usize,
    pub old_end_column: usize,
    pub new_end_column: usize,
    pub edit: InputEdit,
}

impl Buffer {
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, NotUtf8> {
        let (bom, bytes) = match bytes.strip_prefix(BOM) {
            Some(rest) => (true, rest),
            None => (false, bytes),
        };
        let text = std::str::from_utf8(bytes).map_err(|_| NotUtf8)?;
        let crlf = text.matches("\r\n").count();
        let lines = text.matches('\n').count();
        let (text, ending) = if crlf == 0 {
            (Cow::Borrowed(text), LineEnding::Lf)
        } else if crlf * 2 > lines {
            (Cow::Owned(text.replace("\r\n", "\n")), LineEnding::Crlf)
        } else {
            (Cow::Owned(text.replace("\r\n", "\n")), LineEnding::Lf)
        };
        Ok(Self {
            text: Rope::from_str(&text),
            version: 0,
            ending,
            bom,
        })
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(self.text.len_bytes() + BOM.len());
        if self.bom {
            bytes.extend_from_slice(BOM);
        }
        for chunk in self.text.chunks() {
            match self.ending {
                LineEnding::Lf => bytes.extend_from_slice(chunk.as_bytes()),
                LineEnding::Crlf => bytes.extend_from_slice(chunk.replace('\n', "\r\n").as_bytes()),
            }
        }
        bytes
    }

    /// Saves from now on look like the file `other` came from.
    pub fn adopt_format(&mut self, other: &Self) {
        self.ending = other.ending;
        self.bom = other.bom;
    }

    pub fn text(&self) -> &Rope {
        &self.text
    }

    pub fn version(&self) -> u64 {
        self.version
    }

    pub fn ending(&self) -> LineEnding {
        self.ending
    }

    pub fn len(&self) -> CharPos {
        CharPos(self.text.len_chars())
    }

    pub fn line_count(&self) -> usize {
        self.text.len_lines()
    }

    /// The line without its newline.
    pub fn line(&self, line: usize) -> Cow<'_, str> {
        let slice = self.text.line(line);
        let end = slice.len_bytes() - usize::from(line + 1 < self.line_count());
        Cow::from(slice.byte_slice(..end))
    }

    pub fn line_of(&self, pos: CharPos) -> usize {
        self.text.char_to_line(pos.0)
    }

    pub fn line_start(&self, line: usize) -> CharPos {
        CharPos(self.text.line_to_char(line))
    }

    /// The end of the line, before its newline.
    pub fn line_end(&self, line: usize) -> CharPos {
        if line + 1 < self.line_count() {
            CharPos(self.text.line_to_char(line + 1) - 1)
        } else {
            self.len()
        }
    }

    pub fn slice(&self, range: Range<CharPos>) -> String {
        self.text.slice(range.start.0..range.end.0).to_string()
    }

    pub fn to_utf16(&self, pos: CharPos) -> Utf16Pos {
        Utf16Pos(self.text.char_to_utf16_cu(pos.0))
    }

    /// Positions past the end are moved to the end, and a position inside a
    /// surrogate pair to its start.
    pub fn at_utf16(&self, pos: Utf16Pos) -> CharPos {
        let end = self.text.len_utf16_cu();
        CharPos(self.text.utf16_cu_to_char(pos.0.min(end)))
    }

    /// The only way the text changes.
    pub fn splice(&mut self, range: Range<CharPos>, insert: &str) -> Splice {
        let (start, start_line, start_column, start_byte) = self.locate(range.start);
        let (old_end, old_end_line, old_end_column, old_end_byte) = self.locate(range.end);
        if range.start < range.end {
            self.text.remove(range.start.0..range.end.0);
        }
        if !insert.is_empty() {
            self.text.insert(range.start.0, insert);
        }
        self.version += 1;
        let end = CharPos(range.start.0 + insert.chars().count());
        let (new_end, new_end_line, new_end_column, new_end_byte) = self.locate(end);
        Splice {
            start_line,
            old_end_line,
            new_end_line,
            start_column,
            old_end_column,
            new_end_column,
            edit: InputEdit {
                start_byte,
                old_end_byte,
                new_end_byte,
                start_position: start,
                old_end_position: old_end,
                new_end_position: new_end,
            },
        }
    }

    fn locate(&self, pos: CharPos) -> (Point, usize, usize, usize) {
        let line = self.line_of(pos);
        let start = self.text.line_to_char(line);
        let byte = self.text.char_to_byte(pos.0);
        let column = self.text.char_to_utf16_cu(pos.0) - self.text.char_to_utf16_cu(start);
        let point = Point::new(line, byte - self.text.line_to_byte(line));
        (point, line, column, byte)
    }
}

/// Pasted and typed text gets the buffer's `\n` endings.
pub(crate) fn normalize(text: &str) -> Cow<'_, str> {
    if text.contains('\r') {
        Cow::Owned(text.replace("\r\n", "\n").replace('\r', "\n"))
    } else {
        Cow::Borrowed(text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[track_caller]
    fn round_trip(bytes: &[u8]) {
        assert_eq!(Buffer::from_bytes(bytes).unwrap().to_bytes(), bytes);
    }

    #[test]
    fn keeps_line_endings_mark_and_final_newline() {
        round_trip(b"");
        round_trip(b"a\nb");
        round_trip(b"a\r\nb\r\n");
        round_trip(b"\xEF\xBB\xBFa\r\n");
        round_trip(b"progress 1%\rprogress 2%\n");
        round_trip("a\u{2028}b\u{85}c\n".as_bytes());
    }

    #[test]
    fn only_newlines_end_a_line() {
        let buffer = Buffer::from_bytes("a\rb\u{2028}c\r\nd".as_bytes()).unwrap();
        assert_eq!(buffer.line_count(), 2);
        assert_eq!(buffer.line(0), "a\rb\u{2028}c");
        assert_eq!(buffer.line(1), "d");
    }

    #[test]
    fn refuses_other_encodings() {
        assert_eq!(Buffer::from_bytes(b"caf\xE9").err(), Some(NotUtf8));
    }

    #[test]
    fn utf16_positions_never_split_a_pair() {
        let buffer = Buffer::from_bytes("a😀b".as_bytes()).unwrap();
        assert_eq!(buffer.to_utf16(CharPos(2)), Utf16Pos(3));
        assert_eq!(buffer.at_utf16(Utf16Pos(2)), CharPos(1));
        assert_eq!(buffer.at_utf16(Utf16Pos(3)), CharPos(2));
        assert_eq!(buffer.at_utf16(Utf16Pos(99)), CharPos(3));
    }
}
