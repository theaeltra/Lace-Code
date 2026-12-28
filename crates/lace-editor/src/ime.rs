//! What Android keyboards may ask of an `InputConnection`. Positions and
//! lengths are UTF-16, as in the Android API.

use std::ops::Range;

use crate::buffer::normalize;
use crate::document::{Document, Selection};
use crate::history::EditKind;
use crate::movement::{self, Motion};
use crate::position::{CharPos, Utf16Pos};

impl Document {
    pub fn text_before(&self, max: usize) -> String {
        let end = self.selection.range().start;
        let from = self.buffer.to_utf16(end).0.saturating_sub(max);
        self.buffer.slice(self.round_up(from)..end)
    }

    pub fn text_after(&self, max: usize) -> String {
        let start = self.selection.range().end;
        let to = self.buffer.to_utf16(start).0.saturating_add(max);
        self.buffer.slice(start..self.buffer.at_utf16(Utf16Pos(to)))
    }

    /// Replaces the composed text, or the selection, and goes on composing.
    pub fn compose(&mut self, text: &str, new_cursor: i32) {
        self.write(text, new_cursor, true);
    }

    /// Like `compose`, but the text is final.
    pub fn commit(&mut self, text: &str, new_cursor: i32) {
        if text == "\n" && self.composition.is_none() {
            self.newline();
        } else {
            self.write(text, new_cursor, false);
        }
    }

    fn write(&mut self, text: &str, new_cursor: i32, compose: bool) {
        let text = normalize(text);
        let kind = if text.contains('\n') {
            EditKind::Single
        } else {
            EditKind::Typing
        };
        match self.composition.take() {
            Some(range) => self.edit(range, &text, kind, None),
            None if !compose && new_cursor == 1 => return self.type_text(&text),
            None => self.replace_selections(&text, kind),
        }
        // Changes at other cursors may have moved it.
        let end = self.selection.head;
        let start = CharPos(end.0.saturating_sub(text.chars().count()));
        if compose && start != end {
            self.composition = Some(start..end);
        }
        if new_cursor != 1 {
            let offset = new_cursor as isize;
            let from = |pos| self.buffer.to_utf16(pos).0;
            let head = if new_cursor > 0 {
                from(end).saturating_add_signed(offset - 1)
            } else {
                from(start).saturating_add_signed(offset)
            };
            let head = self.buffer.at_utf16(Utf16Pos(head));
            self.put_selection(Selection::caret(head));
        }
    }

    /// Marks existing text as being composed, usually to correct a word.
    pub fn compose_region(&mut self, start: Utf16Pos, end: Utf16Pos) {
        let start = self.buffer.at_utf16(start);
        let end = self.buffer.at_utf16(end);
        let range = start.min(end)..start.max(end);
        self.composition = (!range.is_empty()).then_some(range);
    }

    pub fn finish_composing(&mut self) {
        self.composition = None;
    }

    pub fn ime_select(&mut self, start: Utf16Pos, end: Utf16Pos) {
        self.put_selection(Selection {
            anchor: self.buffer.at_utf16(start),
            head: self.buffer.at_utf16(end),
        });
    }

    /// Deletes text next to the selection and the composed text, but neither
    /// of those. Never leaves half of a surrogate pair.
    pub fn delete_surrounding(&mut self, before: usize, after: usize) {
        if (before, after) == (1, 0) && self.is_plain() && self.delete_pair() {
            return;
        }
        let kept = self.kept();
        let from = self.buffer.to_utf16(kept.start).0.saturating_sub(before);
        let to = self.buffer.to_utf16(kept.end).0.saturating_add(after);
        self.delete_around(
            kept,
            self.buffer.at_utf16(Utf16Pos(from)),
            self.round_up(to),
        );
    }

    pub fn delete_surrounding_code_points(&mut self, before: usize, after: usize) {
        if (before, after) == (1, 0) && self.is_plain() && self.delete_pair() {
            return;
        }
        let kept = self.kept();
        let from = CharPos(kept.start.0.saturating_sub(before));
        let to = CharPos(kept.end.0.saturating_add(after).min(self.buffer.len().0));
        self.delete_around(kept, from, to);
    }

    /// Whether the keyboard sees only a cursor.
    fn is_plain(&self) -> bool {
        self.composition.is_none() && self.selection.is_empty()
    }

    fn kept(&self) -> Range<CharPos> {
        let selection = self.selection.range();
        match &self.composition {
            Some(range) => selection.start.min(range.start)..selection.end.max(range.end),
            None => selection,
        }
    }

    fn delete_around(&mut self, kept: Range<CharPos>, from: CharPos, to: CharPos) {
        let one_back = to == kept.end && from == movement::left(&self.buffer, kept.start);
        if !self.others.is_empty() && one_back && self.is_plain() {
            return self.delete(Motion::Left);
        }
        let head = self.selection.head.0;
        // The other cursors' changes move the main one, and with it the
        // composed text.
        let composition = self.composition.take().map(|range| {
            let offset = |pos: CharPos| pos.0 as isize - head as isize;
            offset(range.start)..offset(range.end)
        });
        if kept.end < to {
            let selection = self.selection;
            self.edit(kept.end..to, "", EditKind::Deleting, Some(selection));
        }
        if from < kept.start {
            let shift = self.selection.head.0 as isize - head as isize;
            let start = kept.start.0.saturating_add_signed(shift);
            let removed = (kept.start.0 - from.0).min(start);
            let back = |pos: CharPos| CharPos(pos.0.saturating_sub(removed));
            let selection = Selection {
                anchor: back(self.selection.anchor),
                head: back(self.selection.head),
            };
            let range = CharPos(start - removed)..CharPos(start);
            self.edit(range, "", EditKind::Deleting, Some(selection));
        }
        self.composition = composition.map(|range| {
            let pos = |offset| CharPos(self.selection.head.0.saturating_add_signed(offset));
            pos(range.start)..pos(range.end)
        });
    }

    /// The position itself, or the end of the pair it would split.
    fn round_up(&self, pos: usize) -> CharPos {
        let down = self.buffer.at_utf16(Utf16Pos(pos));
        let split = self.buffer.to_utf16(down).0 < pos;
        CharPos((down.0 + usize::from(split)).min(self.buffer.len().0))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn document(text: &str) -> Document {
        Document::open(text.as_bytes(), None, 4).unwrap().0
    }

    fn text(document: &Document) -> String {
        String::from_utf8(document.snapshot().to_bytes()).unwrap()
    }

    fn caret(document: &Document) -> usize {
        let (anchor, head) = document.selection();
        assert_eq!(anchor, head);
        head.0
    }

    #[test]
    fn a_word_is_composed_corrected_and_committed() {
        let mut document = document("");
        for word in ["t", "te", "teh"] {
            document.compose(word, 1);
        }
        assert_eq!(document.composition(), Some((Utf16Pos(0), Utf16Pos(3))));
        document.commit("the", 1);
        document.commit(" ", 1);
        assert_eq!(text(&document), "the ");
        assert_eq!(caret(&document), 4);
        assert_eq!(document.composition(), None);
        assert_eq!(document.epoch(), 0);
        document.undo();
        assert_eq!(text(&document), "");
    }

    #[test]
    fn a_suggestion_replaces_a_finished_word() {
        let mut document = document("helo world");
        document.ime_select(Utf16Pos(4), Utf16Pos(4));
        document.compose_region(Utf16Pos(0), Utf16Pos(4));
        document.commit("hello", 1);
        assert_eq!(text(&document), "hello world");
        assert_eq!(caret(&document), 5);
        document.undo();
        assert_eq!(text(&document), "helo world");
    }

    #[test]
    fn deletes_around_the_composed_text() {
        let mut document = document("one two three");
        document.ime_select(Utf16Pos(5), Utf16Pos(5));
        document.compose_region(Utf16Pos(4), Utf16Pos(7));
        document.delete_surrounding(1, 1);
        assert_eq!(text(&document), "onetwothree");
        assert_eq!(caret(&document), 4);
        assert_eq!(document.composition(), Some((Utf16Pos(3), Utf16Pos(6))));
        document.compose("2", 1);
        assert_eq!(text(&document), "one2three");
    }

    #[test]
    fn never_leaves_half_an_emoji() {
        let mut document = document("a😀b😀c");
        document.ime_select(Utf16Pos(4), Utf16Pos(4));
        assert_eq!(document.text_before(2), "b");
        assert_eq!(document.text_after(1), "");
        document.delete_surrounding(2, 1);
        assert_eq!(text(&document), "ac");
        document.delete_surrounding_code_points(9, 9);
        assert_eq!(text(&document), "");
    }

    #[test]
    fn places_the_cursor_where_the_keyboard_asks() {
        let mut document = document("()");
        document.ime_select(Utf16Pos(1), Utf16Pos(1));
        document.commit("ab", 2);
        assert_eq!(caret(&document), 4);
        document.commit("[]", 0);
        assert_eq!(caret(&document), 4);
        document.commit("x", -100);
        assert_eq!(caret(&document), 0);
        document.commit("y", i32::MAX);
        assert_eq!(text(&document), "y(ab)x[]");
        assert_eq!(caret(&document), 8);
    }

    #[test]
    fn an_empty_composition_deletes_the_word() {
        let mut document = document("");
        document.compose("ab", 1);
        document.compose("", 1);
        assert_eq!(text(&document), "");
        assert_eq!(document.composition(), None);
    }

    #[test]
    fn a_key_press_ends_the_word_and_resets_the_keyboard() {
        let mut document = document("");
        document.compose("ab", 1);
        document.delete(crate::Motion::Left);
        assert_eq!(text(&document), "a");
        assert_eq!(document.composition(), None);
        assert_eq!(document.epoch(), 1);
    }

    #[test]
    fn enter_keeps_the_indent() {
        let mut document = document("    foo");
        document.ime_select(Utf16Pos(7), Utf16Pos(7));
        document.commit("\n", 1);
        document.commit("bar", 1);
        assert_eq!(text(&document), "    foo\n    bar");
        document.ime_select(Utf16Pos(2), Utf16Pos(2));
        document.commit("\n", 1);
        assert_eq!(text(&document), "  \n    foo\n    bar");
    }

    #[test]
    fn composing_over_a_selection_replaces_it() {
        let mut document = document("one two");
        document.ime_select(Utf16Pos(4), Utf16Pos(7));
        document.compose("x", 1);
        document.compose("xy", 1);
        assert_eq!(text(&document), "one xy");
        document.undo();
        assert_eq!(text(&document), "one two");
        assert_eq!(document.selection(), (Utf16Pos(4), Utf16Pos(7)));
    }
}
