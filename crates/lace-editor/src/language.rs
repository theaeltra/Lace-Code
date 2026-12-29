//! What a language server needs from the text, and what it gives back.
//! Its positions are a line and a UTF-16 column, both from 0.

use std::ops::Range;

use crate::buffer::{Splice, normalize};
use crate::document::{Change, Cursors, Document, Selection};
use crate::history::EditKind;
use crate::lines::mapped;
use crate::position::{CharPos, Utf16Pos};

/// With more than this to tell, the server gets the whole text.
const MAX_CHANGES: usize = 1_000;
const MAX_TEXT: usize = 1 << 20;

/// Problems beyond this are not drawn.
const MAX_PROBLEMS: usize = 2_000;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, PartialOrd, Ord)]
pub struct Point {
    pub line: usize,
    pub character: usize,
}

/// `range` is text of before the change, and changes follow each other.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TextChange {
    pub range: Range<Point>,
    pub text: String,
}

/// What happened to the text since the last time.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TextChanges {
    All(String),
    Some(Vec<TextChange>),
}

/// Changes that a server was not told yet.
#[derive(Default)]
pub(crate) enum Pending {
    /// Nobody asked, or it is too much to list.
    #[default]
    All,
    Some(Vec<TextChange>, usize),
}

impl Pending {
    pub fn add(&mut self, splice: &Splice, insert: &str) {
        let Self::Some(changes, size) = self else {
            return;
        };
        *size += insert.len();
        if changes.len() == MAX_CHANGES || *size > MAX_TEXT {
            *self = Self::All;
            return;
        }
        let start = Point {
            line: splice.start_line,
            character: splice.start_column,
        };
        let end = Point {
            line: splice.old_end_line,
            character: splice.old_end_column,
        };
        changes.push(TextChange {
            range: start..end,
            text: insert.into(),
        });
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Severity {
    Error,
    Warning,
    Information,
    Hint,
    /// Code without a use. It is drawn faded.
    Unused,
}

/// A part of the text that a server says something about. `index` tells the
/// app what that is.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Problem {
    pub range: Range<Point>,
    pub severity: Severity,
    pub index: usize,
}

#[derive(Clone, Debug)]
pub(crate) struct Marked {
    pub range: Range<CharPos>,
    pub severity: Severity,
    pub index: usize,
}

impl Marked {
    /// Follows an edit. False when nothing is left of the text.
    pub fn shift(&mut self, start: CharPos, end: CharPos, added: usize) -> bool {
        let moved = |pos: CharPos| CharPos(pos.0 - (end.0 - start.0) + added);
        let range = &mut self.range;
        if range.end <= start {
            return true;
        }
        if range.start >= end {
            *range = moved(range.start)..moved(range.end);
            return true;
        }
        if range.start > start {
            range.start = CharPos(start.0 + added);
        }
        range.end = if range.end < end {
            start
        } else {
            moved(range.end)
        };
        range.start < range.end
    }
}

impl Document {
    /// The changes since the last call. The first call gives the whole text.
    pub fn take_changes(&mut self) -> TextChanges {
        match std::mem::replace(&mut self.pending, Pending::Some(Vec::new(), 0)) {
            Pending::All => TextChanges::All(self.buffer.text().to_string()),
            Pending::Some(changes, _) => TextChanges::Some(changes),
        }
    }

    /// Stops keeping changes. The next server starts with the whole text.
    pub fn forget_changes(&mut self) {
        self.pending = Pending::All;
    }

    /// The point of a position.
    pub fn point_of(&self, pos: Utf16Pos) -> Point {
        self.point(self.buffer.at_utf16(pos))
    }

    /// The position of a point, or the nearest one in the text.
    pub fn at_point(&self, point: Point) -> Utf16Pos {
        self.buffer.to_utf16(self.char_of(point))
    }

    fn point(&self, pos: CharPos) -> Point {
        let line = self.buffer.line_of(pos);
        let start = self.buffer.to_utf16(self.buffer.line_start(line));
        Point {
            line,
            character: self.buffer.to_utf16(pos).0 - start.0,
        }
    }

    fn char_of(&self, point: Point) -> CharPos {
        if point.line >= self.buffer.line_count() {
            return self.buffer.len();
        }
        let start = self.buffer.to_utf16(self.buffer.line_start(point.line));
        let pos = Utf16Pos(start.0.saturating_add(point.character));
        self.buffer
            .at_utf16(pos)
            .min(self.buffer.line_end(point.line))
    }

    /// Marks what a server found. False when it looked at an older text.
    pub fn set_problems(&mut self, version: u64, problems: &[Problem]) -> bool {
        if version != self.version() {
            return false;
        }
        let mut marked: Vec<_> = problems
            .iter()
            .take(MAX_PROBLEMS)
            .filter_map(|problem| {
                let mut start = self.char_of(problem.range.start);
                let mut end = self.char_of(problem.range.end).max(start);
                if start == end {
                    let line = self.buffer.line_of(start);
                    if start < self.buffer.line_end(line) {
                        end.0 += 1;
                    } else if start > self.buffer.line_start(line) {
                        start.0 -= 1;
                    } else {
                        // An empty line. Its end is what can be marked.
                        end = CharPos(start.0 + 1).min(self.buffer.len());
                    }
                }
                (start < end).then_some(Marked {
                    range: start..end,
                    severity: problem.severity,
                    index: problem.index,
                })
            })
            .collect();
        marked.sort_by_key(|problem| problem.range.start);
        self.problems = marked;
        true
    }

    /// The problems with the places where they are now, from the top down.
    pub fn problems(&self) -> Vec<Problem> {
        self.problems
            .iter()
            .map(|problem| Problem {
                range: self.point(problem.range.start)..self.point(problem.range.end),
                severity: problem.severity,
                index: problem.index,
            })
            .collect()
    }

    /// Applies edits of a server as one undo step. Every cursor stays with its
    /// text. False when the edits are for an older text or overlap.
    pub fn apply_edits(&mut self, version: u64, edits: &[TextChange]) -> bool {
        if version != self.version() {
            return false;
        }
        let Some(changes) = self.changes_of(edits) else {
            return false;
        };
        self.end_composition();
        self.seal();
        self.snippet = None;
        let moved = |cursor: &Selection| Selection {
            anchor: mapped(&changes, cursor.anchor, |_| true),
            head: mapped(&changes, cursor.head, |_| true),
        };
        let cursors = self.cursors();
        let after = Cursors {
            main: moved(&cursors.main),
            others: cursors.others.iter().map(moved).collect(),
        };
        self.apply(changes, EditKind::Single, after);
        self.seal();
        true
    }

    /// Edits in the order of the text. None when they overlap.
    fn changes_of(&self, edits: &[TextChange]) -> Option<Vec<Change>> {
        let mut changes: Vec<_> = edits
            .iter()
            .map(|edit| {
                let start = self.char_of(edit.range.start);
                Change {
                    range: start..self.char_of(edit.range.end).max(start),
                    insert: normalize(&edit.text).into_owned(),
                }
            })
            .collect();
        // Stable, so several insertions at one place keep their order.
        changes.sort_by_key(|change| (change.range.start, change.range.end));
        changes
            .windows(2)
            .all(|pair| pair[0].range.end <= pair[1].range.start)
            .then_some(changes)
    }

    /// Puts a suggestion in place of `range`, together with edits elsewhere,
    /// such as an import. It is one undo step.
    pub fn complete(
        &mut self,
        range: Range<Utf16Pos>,
        text: &str,
        is_snippet: bool,
        more: &[TextChange],
        variable: &dyn Fn(&str) -> Option<String>,
    ) {
        let start = self.buffer.at_utf16(range.start);
        let range = start..self.buffer.at_utf16(range.end).max(start);
        let mut more = self.changes_of(more).unwrap_or_default();
        more.retain(|change| {
            change.range.end <= range.start && change.range.start < range.start
                || change.range.start >= range.end && change.range.end > range.start
        });
        let body = if is_snippet {
            text.to_owned()
        } else {
            literal(text)
        };
        self.put_snippet(range, &body, more, variable);
    }
}

/// A snippet that stands for just this text.
fn literal(text: &str) -> String {
    let mut body = String::with_capacity(text.len());
    for character in text.chars() {
        if matches!(character, '\\' | '$' | '}') {
            body.push('\\');
        }
        body.push(character);
    }
    body
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Motion;

    fn open(text: &str) -> Document {
        Document::open(text.as_bytes(), None, 4).unwrap().0
    }

    fn text(document: &Document) -> String {
        String::from_utf8(document.snapshot().to_bytes()).unwrap()
    }

    fn point(line: usize, character: usize) -> Point {
        Point { line, character }
    }

    fn edit(start: (usize, usize), end: (usize, usize), text: &str) -> TextChange {
        TextChange {
            range: point(start.0, start.1)..point(end.0, end.1),
            text: text.into(),
        }
    }

    fn problem(start: (usize, usize), end: (usize, usize)) -> Problem {
        Problem {
            range: point(start.0, start.1)..point(end.0, end.1),
            severity: Severity::Error,
            index: 7,
        }
    }

    /// Applies a change the way a server does.
    fn follow(text: &mut String, change: &TextChange) {
        let byte = |point: Point| {
            let line: usize = text
                .split_inclusive('\n')
                .take(point.line)
                .map(str::len)
                .sum();
            let mut units = 0;
            let inside = text[line..]
                .char_indices()
                .find(|(_, character)| {
                    let found = units >= point.character;
                    units += character.len_utf16();
                    found
                })
                .map_or(text.len() - line, |(index, _)| index);
            line + inside
        };
        let range = byte(change.range.start)..byte(change.range.end);
        text.replace_range(range, &change.text);
    }

    #[test]
    fn a_server_that_follows_the_changes_has_the_same_text() {
        let mut random = fastrand::Rng::with_seed(7);
        let mut document = open("fn a() {\n    😀 b\n}\n");
        let TextChanges::All(mut server) = document.take_changes() else {
            panic!("the first time is the whole text");
        };
        for _ in 0..400 {
            let len = text(&document).encode_utf16().count();
            let pos = Utf16Pos(random.usize(0..=len));
            match random.u8(0..8) {
                0 => document.select(pos, Utf16Pos(random.usize(0..=len))),
                1 => document.add_cursor(pos),
                2 => document.newline(),
                3 => document.delete(Motion::Left),
                4 => document.paste("x\n😀y"),
                5 => {
                    document.undo();
                }
                6 => document.move_lines(true),
                _ => document.insert("é"),
            }
            if random.bool() {
                let TextChanges::Some(changes) = document.take_changes() else {
                    panic!("few changes are listed");
                };
                for change in &changes {
                    follow(&mut server, change);
                }
                assert_eq!(server, text(&document));
            }
        }
    }

    #[test]
    fn many_changes_become_the_whole_text() {
        let mut document = open("");
        document.take_changes();
        for _ in 0..=MAX_CHANGES {
            document.insert("a");
        }
        assert!(matches!(document.take_changes(), TextChanges::All(_)));
        assert_eq!(document.take_changes(), TextChanges::Some(Vec::new()));
        document.forget_changes();
        assert!(matches!(document.take_changes(), TextChanges::All(_)));
    }

    #[test]
    fn problems_move_with_their_text() {
        let mut document = open("let ab = 1;\n\nend");
        let version = document.version();
        let found = [
            problem((0, 4), (0, 6)),
            problem((2, 3), (2, 3)),
            problem((1, 0), (1, 0)),
        ];
        assert!(!document.set_problems(version + 1, &found));
        assert!(document.set_problems(version, &found));

        let places = |document: &Document| -> Vec<_> {
            let problems = document.problems();
            let tuple = |point: Point| (point.line, point.character);
            problems
                .iter()
                .map(|problem| (tuple(problem.range.start), tuple(problem.range.end)))
                .collect()
        };
        assert_eq!(
            places(&document),
            [((0, 4), (0, 6)), ((1, 0), (2, 0)), ((2, 2), (2, 3))]
        );
        document.select(Utf16Pos(0), Utf16Pos(0));
        document.insert("😀");
        assert_eq!(places(&document)[0], ((0, 6), (0, 8)));
        document.select(Utf16Pos(7), Utf16Pos(7));
        document.insert("xy");
        assert_eq!(places(&document)[0], ((0, 6), (0, 10)));
        document.select(Utf16Pos(5), Utf16Pos(11));
        document.insert("z");
        assert_eq!(places(&document).len(), 2);
    }

    #[test]
    fn problems_are_drawn() {
        let mut document = open("let ab = 1;");
        document.set_problems(document.version(), &[problem((0, 4), (0, 6))]);
        let rows = document.rows(0..1, 0..usize::MAX);
        assert_eq!(rows.data[5], 1);
        assert_eq!(rows.data[7..10], [4, 6, crate::Rows::ERROR]);
    }

    #[test]
    fn edits_are_one_step_and_keep_the_cursors() {
        let mut document = open("a\nb\nc\n");
        document.select(Utf16Pos(2), Utf16Pos(3));
        document.add_cursor(Utf16Pos(5));
        let version = document.version();
        let edits = [
            edit((2, 0), (2, 1), "ccc"),
            edit((0, 0), (0, 0), "1"),
            edit((0, 0), (0, 0), "2\r\n"),
        ];
        assert!(!document.apply_edits(version + 1, &edits));
        assert!(document.apply_edits(version, &edits));
        assert_eq!(text(&document), "12\na\nb\nccc\n");
        assert_eq!(document.cursor_count(), 2);
        assert_eq!(document.selected_text(), "b");
        assert!(document.undo());
        assert_eq!(text(&document), "a\nb\nc\n");

        let overlapping = [edit((0, 0), (1, 1), ""), edit((1, 0), (1, 1), "")];
        assert!(!document.apply_edits(document.version(), &overlapping));
        assert_eq!(text(&document), "a\nb\nc\n");
    }

    #[test]
    fn a_suggestion_brings_its_import() {
        let mut document = open("\nfn a() {\n    pri\n}\n");
        document.select(Utf16Pos(17), Utf16Pos(17));
        let import = [edit((0, 0), (0, 0), "use b;\n")];
        document.complete(
            Utf16Pos(14)..Utf16Pos(17),
            "print($1)$0",
            true,
            &import,
            &|_| None,
        );
        assert_eq!(text(&document), "use b;\n\nfn a() {\n    print()\n}\n");
        assert_eq!(document.selection().1, Utf16Pos(27));
        assert!(document.is_in_snippet());
        document.undo();
        assert_eq!(text(&document), "\nfn a() {\n    pri\n}\n");

        document.complete(Utf16Pos(14)..Utf16Pos(17), "a${1}\\", false, &[], &|_| None);
        assert_eq!(text(&document), "\nfn a() {\n    a${1}\\\n}\n");
        assert_eq!(document.selection().1, Utf16Pos(20));
        assert!(!document.is_in_snippet());
    }

    #[test]
    fn points_outside_the_text_are_moved_into_it() {
        let document = open("a😀\nb");
        assert_eq!(document.at_point(point(0, 99)), Utf16Pos(3));
        assert_eq!(document.at_point(point(9, 0)), Utf16Pos(5));
        assert_eq!(document.point_of(Utf16Pos(5)), point(1, 1));
        assert_eq!(document.at_point(point(1, usize::MAX)), Utf16Pos(5));
    }
}
