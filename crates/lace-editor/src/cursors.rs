use std::ops::Range;

use crate::document::{Cursors, Document, Selection};
use crate::movement;
use crate::position::{CharPos, Utf16Pos};

/// Each key press edits at every cursor.
const MAX: usize = 10_000;

/// More than one cursor.
impl Document {
    /// The position of a line and a column in characters, as programs print
    /// them: both start at 1. Numbers beyond the text give its nearest place.
    pub fn position_of(&self, line: usize, column: usize) -> Utf16Pos {
        let line = line.max(1).min(self.buffer.line_count()) - 1;
        let start = self.buffer.line_start(line).0;
        let end = self.buffer.line_end(line).0;
        let pos = start.saturating_add(column.max(1) - 1).min(end);
        self.buffer.to_utf16(CharPos(pos))
    }

    pub fn cursor_count(&self) -> usize {
        self.others.len() + 1
    }

    /// Adds a cursor, or removes the one that is already there.
    pub fn add_cursor(&mut self, pos: Utf16Pos) {
        let new = Selection::caret(self.buffer.at_utf16(pos));
        let mut all: Vec<_> = self.all().collect();
        if all.contains(&new) {
            if all.len() == 1 {
                return;
            }
            all.retain(|&cursor| cursor != new);
            let main = all.remove(0);
            self.set_cursors(Cursors { main, others: all });
        } else {
            self.add([new]);
        }
    }

    /// Adds cursors. The last one becomes the main one.
    fn add(&mut self, new: impl IntoIterator<Item = Selection>) {
        let mut others: Vec<_> = self.all().chain(new).collect();
        others.truncate(MAX);
        if let Some(main) = others.pop() {
            self.set_cursors(Cursors { main, others });
        }
    }

    /// Adds a cursor on the row below or above each cursor.
    pub fn add_cursor_vertical(&mut self, down: bool) {
        let last = self.row_count() - 1;
        // A short line in between must not pull the next cursor to the left.
        let far = self.all().map(|cursor| self.grid().locate(cursor.head).x);
        let far = far.max().unwrap_or(0);
        let mut new: Vec<_> = self
            .all()
            .filter_map(|cursor| {
                let mut place = self.grid().locate(cursor.head);
                let line = self.buffer.line_of(cursor.head);
                if cursor.head == self.buffer.line_end(line) {
                    place.x = far;
                }
                let row = if down {
                    Some(place.row + 1).filter(|&row| row <= last)
                } else {
                    place.row.checked_sub(1)
                }?;
                Some(Selection::caret(self.grid().hit(row, place.x as f32)))
            })
            .collect();
        new.sort_by_key(|cursor| cursor.head);
        if !down {
            new.reverse();
        }
        if !new.is_empty() {
            self.add(new);
        }
    }

    /// Keeps only the main cursor, and leaves a snippet. Returns whether there
    /// was something to give up.
    pub fn single_cursor(&mut self) -> bool {
        let was_in_snippet = self.is_in_snippet();
        self.snippet = None;
        let had_more = !self.others.is_empty();
        if had_more {
            self.set_selection(self.selection);
        }
        had_more || was_in_snippet
    }

    /// Selects the word at each empty cursor. Returns whether there was one.
    fn select_words(&mut self) -> bool {
        if self.all().all(|cursor| !cursor.is_empty()) {
            return false;
        }
        let grown = |cursor: Selection| {
            if !cursor.is_empty() {
                return cursor;
            }
            let word = movement::word_at(&self.buffer, cursor.head);
            Selection {
                anchor: word.start,
                head: word.end,
            }
        };
        let cursors = Cursors {
            main: grown(self.selection),
            others: self.others.iter().copied().map(grown).collect(),
        };
        self.set_cursors(cursors);
        self.by_word = true;
        true
    }

    /// Selects the word at the cursor, then adds the next place with the same
    /// text each time.
    pub fn select_next_occurrence(&mut self) {
        if self.select_words() || self.selection.is_empty() {
            return;
        }
        let by_word = self.by_word;
        let found = self.occurrences(self.selection.range(), by_word);
        let taken: Vec<_> = self.all().map(|cursor| cursor.range()).collect();
        let from = self.selection.range().end;
        let split = found.partition_point(|range| range.start < from);
        let next = found[split..]
            .iter()
            .chain(&found[..split])
            .find(|range| !taken.contains(range));
        if let Some(next) = next {
            self.add([self.directed(next)]);
            self.by_word = by_word;
        }
    }

    pub fn select_all_occurrences(&mut self) {
        self.select_words();
        if self.selection.is_empty() {
            return;
        }
        let by_word = self.by_word;
        let own = self.selection.range();
        let found = self.occurrences(own.clone(), by_word);
        let others = found.iter().filter(|range| **range != own);
        let others = others.take(MAX - 1).map(|range| self.directed(range));
        let cursors = Cursors {
            main: self.selection,
            others: others.collect(),
        };
        self.set_cursors(cursors);
        self.by_word = by_word;
    }

    /// The range, selected in the same direction as the main selection.
    fn directed(&self, range: &Range<CharPos>) -> Selection {
        if self.selection.head < self.selection.anchor {
            Selection {
                anchor: range.end,
                head: range.start,
            }
        } else {
            Selection {
                anchor: range.start,
                head: range.end,
            }
        }
    }

    /// Where the text of a range occurs, without overlaps.
    fn occurrences(&self, range: Range<CharPos>, by_word: bool) -> Vec<Range<CharPos>> {
        let wanted = self.buffer.slice(range);
        let len = wanted.chars().count();
        let rope = self.buffer.text();
        let text = rope.to_string();
        let is_word = |c: Option<char>| c.is_some_and(lace_find::is_word);
        text.match_indices(&wanted)
            .filter(|(at, _)| {
                let before = text[..*at].chars().next_back();
                let after = text[at + wanted.len()..].chars().next();
                !by_word || !is_word(before) && !is_word(after)
            })
            .map(|(at, _)| {
                let start = rope.byte_to_char(at);
                CharPos(start)..CharPos(start + len)
            })
            .collect()
    }
}
