//! Marks beside the lines that differ from another version of the text, such
//! as the one that Git has staged.

use std::borrow::Cow;

use crate::buffer::{Buffer, NotUtf8, Splice};
use crate::diff::changes;
use crate::document::{Document, Snapshot};
use crate::rows::Rows;

/// Found for one version of the text.
pub struct LineChanges {
    version: u64,
    /// Sorted lines, each with one of the flags of `Rows`.
    marks: Vec<(usize, i32)>,
}

fn lines(buffer: &Buffer) -> Vec<Cow<'_, str>> {
    (0..buffer.line_count())
        .map(|line| buffer.line(line))
        .collect()
}

impl Snapshot {
    /// Takes time for large texts.
    pub fn compare_lines(&self, old: &[u8]) -> Result<LineChanges, NotUtf8> {
        let old = Buffer::from_bytes(old)?;
        let (old, new) = (lines(&old), lines(&self.buffer));
        let mut marks = Vec::new();
        for (removed, added) in changes(&old, &new) {
            if !added.is_empty() {
                let flag = if removed.is_empty() {
                    Rows::ADDED
                } else {
                    Rows::CHANGED
                };
                marks.extend(added.map(|line| (line, flag)));
            } else if added.start < new.len() {
                marks.push((added.start, Rows::REMOVED_ABOVE));
            } else {
                marks.push((new.len() - 1, Rows::REMOVED_BELOW));
            }
        }
        Ok(LineChanges {
            version: self.buffer.version(),
            marks,
        })
    }
}

impl Document {
    /// Marks the lines, or removes the marks. Returns false when the text has
    /// changed since the comparison.
    pub fn show_changes(&mut self, found: Option<LineChanges>) -> bool {
        let Some(found) = found else {
            self.changes.clear();
            return true;
        };
        let fits = found.version == self.buffer.version();
        if fits {
            self.changes = found.marks;
        }
        fits
    }

    /// Keeps the marks at their lines until the next comparison.
    pub(crate) fn shift_changes(&mut self, splice: &Splice) {
        let is_whole =
            splice.start_column == 0 && splice.old_end_column == 0 && splice.new_end_column == 0;
        let moved = splice.old_end_line + usize::from(!is_whole);
        self.changes.retain_mut(|(line, _)| {
            if *line >= moved {
                *line = *line - splice.old_end_line + splice.new_end_line;
                return true;
            }
            *line < splice.start_line || !is_whole && *line == splice.start_line
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::position::Utf16Pos;

    fn open(text: &str) -> Document {
        Document::open(text.as_bytes(), None, 4).unwrap().0
    }

    fn compare(document: &mut Document, old: &str) -> Vec<(usize, i32)> {
        let found = document.snapshot().compare_lines(old.as_bytes()).unwrap();
        assert!(document.show_changes(Some(found)));
        document.changes.clone()
    }

    #[test]
    fn lines_are_marked_by_what_happened() {
        let mut document = open("a\nB\nc\nnew\nd\nf\n");
        assert_eq!(
            compare(&mut document, "a\nb\nc\nd\ne\nf\n"),
            [
                (1, Rows::CHANGED),
                (3, Rows::ADDED),
                (5, Rows::REMOVED_ABOVE)
            ]
        );
        let mut document = open("a");
        assert_eq!(compare(&mut document, "a\nb"), [(0, Rows::REMOVED_BELOW)]);
        assert_eq!(compare(&mut document, "a"), []);
    }

    #[test]
    fn line_endings_are_no_change() {
        assert_eq!(compare(&mut open("a\r\nb\r\n"), "a\nb\n"), []);
    }

    #[test]
    fn rows_carry_the_marks() {
        let mut document = open("a\nB");
        compare(&mut document, "a\nb");
        let data = document.rows(0..2, 0..80).data;
        assert_eq!(data[1] & Rows::CHANGED, 0);
        let second = Rows::ROW + data[5] as usize * Rows::MARK + data[6] as usize * Rows::RUN;
        assert_eq!(data[second], 1);
        assert_eq!(data[second + 1] & Rows::CHANGED, Rows::CHANGED);
    }

    #[test]
    fn marks_follow_their_lines_while_typing() {
        let mut document = open("a\nb\nC\nd");
        compare(&mut document, "a\nb\nc\nd");
        document.select(Utf16Pos(0), Utf16Pos(0));
        document.paste("x\n");
        assert_eq!(document.changes, [(3, Rows::CHANGED)]);
        document.insert("y");
        assert_eq!(document.changes, [(3, Rows::CHANGED)]);
        document.select(Utf16Pos(0), Utf16Pos(5));
        document.paste("");
        assert_eq!(document.changes.len(), 1);
        let line = document.changes[0].0;
        assert!(line < document.line_count());
    }

    #[test]
    fn old_results_and_other_encodings_are_refused() {
        let mut document = open("a");
        let found = document.snapshot().compare_lines(b"b").unwrap();
        document.insert("x");
        assert!(!document.show_changes(Some(found)));
        assert!(document.snapshot().compare_lines(b"\xff").is_err());
    }
}
