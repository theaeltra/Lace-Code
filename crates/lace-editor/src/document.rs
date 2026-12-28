use std::ops::Range;
use std::time::Instant;

use crate::buffer::{Buffer, LineEnding, NotUtf8, normalize};
use crate::highlight::{self, Highlighter, Language, Link};
use crate::history::{Edit, EditKind, History};
use crate::layout::Layout;
use crate::movement::{self, Motion};
use crate::position::{CharPos, Utf16Pos};
use crate::rows::{Grid, Place, Rows};
use crate::spans::Spans;

/// The cursor is at `head`. Text between the two is selected.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Selection {
    pub anchor: CharPos,
    pub head: CharPos,
}

impl Selection {
    pub(crate) fn caret(pos: CharPos) -> Self {
        Self {
            anchor: pos,
            head: pos,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.anchor == self.head
    }

    pub(crate) fn range(&self) -> Range<CharPos> {
        self.anchor.min(self.head)..self.anchor.max(self.head)
    }
}

/// The text at one moment. Turning it into bytes does not hold up typing.
pub struct Snapshot {
    buffer: Buffer,
    state: u64,
}

impl Snapshot {
    pub fn to_bytes(&self) -> Vec<u8> {
        self.buffer.to_bytes()
    }

    /// For `Document::mark_saved` once these bytes are on disk.
    pub fn state(&self) -> u64 {
        self.state
    }
}

/// One open file.
pub struct Document {
    pub(crate) buffer: Buffer,
    pub(crate) selection: Selection,
    /// Text the keyboard is still working on. It is part of the buffer.
    pub(crate) composition: Option<Range<CharPos>>,
    history: History,
    layout: Layout,
    spans: Spans,
    link: Option<Link>,
    epoch: u64,
    /// Column that moving up and down tries to keep.
    goal: Option<usize>,
}

impl Document {
    /// The highlighter must be run on another thread. There is none for large
    /// files and unknown languages.
    pub fn open(
        bytes: &[u8],
        language: Option<Language>,
        tab: usize,
    ) -> Result<(Self, Option<Highlighter>), NotUtf8> {
        let buffer = Buffer::from_bytes(bytes)?;
        let (link, highlighter) = language
            .and_then(|language| highlight::start(buffer.text(), buffer.version(), language))
            .unzip();
        let document = Self {
            layout: Layout::new(&buffer, tab, None),
            spans: Spans::new(buffer.line_count()),
            buffer,
            selection: Selection::default(),
            composition: None,
            history: History::new(),
            link,
            epoch: 0,
            goal: None,
        };
        Ok((document, highlighter))
    }

    pub fn snapshot(&self) -> Snapshot {
        Snapshot {
            buffer: self.buffer.clone(),
            state: self.history.state(),
        }
    }

    pub fn version(&self) -> u64 {
        self.buffer.version()
    }

    pub fn line_ending(&self) -> LineEnding {
        self.buffer.ending()
    }

    pub fn line_count(&self) -> usize {
        self.buffer.line_count()
    }

    /// Changes when the keyboard has to forget what it knows about the text.
    pub fn epoch(&self) -> u64 {
        self.epoch
    }

    pub fn is_saved(&self) -> bool {
        self.history.is_saved()
    }

    /// `state` comes from the snapshot that was written.
    pub fn mark_saved(&mut self, state: u64) {
        self.history.mark_saved(state);
    }

    pub fn can_undo(&self) -> bool {
        self.history.can_undo()
    }

    pub fn can_redo(&self) -> bool {
        self.history.can_redo()
    }

    /// Takes new styles from the highlighter. Returns whether there were any.
    pub fn refresh(&mut self) -> bool {
        let version = self.buffer.version();
        let spans = self.link.as_ref().and_then(|link| link.take(version));
        match spans {
            Some(spans) => {
                debug_assert_eq!(spans.len(), self.buffer.line_count());
                self.spans = spans;
                true
            }
            None => false,
        }
    }
}

/// Editing.
impl Document {
    /// The one path for every edit except undo and redo. The cursor goes to
    /// the end of the new text unless `after` says otherwise.
    pub(crate) fn edit(
        &mut self,
        range: Range<CharPos>,
        insert: &str,
        kind: EditKind,
        after: Option<Selection>,
    ) {
        let before = self.selection;
        let end = CharPos(range.start.0 + insert.chars().count());
        self.selection = after.unwrap_or(Selection::caret(end));
        self.goal = None;

        // Keyboards send the whole word for each letter. Only the part that
        // differs is an edit.
        let removed = self.buffer.slice(range.clone());
        let (prefix, suffix) = common(&removed, insert);
        let start = range.start.0 + removed[..prefix].chars().count();
        let removed = &removed[prefix..removed.len() - suffix];
        let inserted = &insert[prefix..insert.len() - suffix];
        if removed.is_empty() && inserted.is_empty() {
            return;
        }
        let starts_word = removed.is_empty()
            && inserted.starts_with(|c: char| !c.is_whitespace())
            && start > 0
            && self.buffer.text().char(start - 1).is_whitespace();
        let end = start + removed.chars().count();
        self.splice(CharPos(start)..CharPos(end), inserted);
        let edit = Edit {
            start,
            removed: removed.to_owned(),
            inserted: inserted.to_owned(),
        };
        self.history.record(
            edit,
            kind,
            starts_word,
            before,
            self.selection,
            Instant::now(),
        );
    }

    fn splice(&mut self, range: Range<CharPos>, insert: &str) {
        let splice = self.buffer.splice(range, insert);
        self.layout.splice(
            &self.buffer,
            splice.start_line..splice.old_end_line + 1,
            splice.new_end_line - splice.start_line + 1,
        );
        self.spans.splice(&splice);
        if let Some(link) = &self.link {
            link.edited(self.buffer.text(), self.buffer.version(), splice);
        }
    }

    /// Edits that do not come from the keyboard's own connection end its word.
    fn end_composition(&mut self) {
        if self.composition.take().is_some() {
            self.epoch += 1;
        }
    }

    /// Text from a key press.
    pub fn insert(&mut self, text: &str) {
        self.end_composition();
        self.replace_selection(&normalize(text), EditKind::Typing);
    }

    pub fn paste(&mut self, text: &str) {
        self.end_composition();
        self.replace_selection(&normalize(text), EditKind::Single);
    }

    pub(crate) fn replace_selection(&mut self, text: &str, kind: EditKind) {
        if !self.selection.is_empty() {
            self.history.seal();
        }
        self.edit(self.selection.range(), text, kind, None);
    }

    /// Takes over the content of the file after another program changed it, or
    /// unsaved text from a backup. It is one undo step, and the cursor stays
    /// with its text.
    pub fn replace_all(&mut self, bytes: &[u8]) -> Result<(), NotUtf8> {
        let new = Buffer::from_bytes(bytes)?;
        self.end_composition();
        self.buffer.adopt_format(&new);
        let old = self.buffer.text().to_string();
        let new = new.text().to_string();
        let (prefix, suffix) = common(&old, &new);
        let changed = &old[prefix..old.len() - suffix];
        let inserted = &new[prefix..new.len() - suffix];
        if changed.is_empty() && inserted.is_empty() {
            return Ok(());
        }
        let start = old[..prefix].chars().count();
        let end = start + changed.chars().count();
        let new_end = start + inserted.chars().count();
        let moved = |pos: CharPos| match pos.0 {
            pos if pos >= end => CharPos(pos - end + new_end),
            pos => CharPos(pos.min(new_end)),
        };
        let after = Selection {
            anchor: moved(self.selection.anchor),
            head: moved(self.selection.head),
        };
        self.edit(
            CharPos(start)..CharPos(end),
            inserted,
            EditKind::Single,
            Some(after),
        );
        self.epoch += 1;
        Ok(())
    }

    /// A new line with the indent of the current one.
    pub fn newline(&mut self) {
        self.end_composition();
        let start = self.selection.range().start;
        let line = self.buffer.line_of(start);
        let column = start.0 - self.buffer.line_start(line).0;
        let indent = movement::indent(&self.buffer, line);
        let text: String = "\n".chars().chain(indent.chars().take(column)).collect();
        self.replace_selection(&text, EditKind::Single);
    }

    /// One level of indent at the cursor.
    pub fn tab(&mut self) {
        let uses_tabs = (0..self.buffer.line_count().min(1000))
            .any(|line| self.buffer.line(line).starts_with('\t'));
        if uses_tabs {
            return self.insert("\t");
        }
        let start = self.selection.range().start;
        let line = self.buffer.line_of(start);
        let before = self.buffer.slice(self.buffer.line_start(line)..start);
        let tab = self.layout.tab();
        let x = crate::cells::width(&before, tab);
        self.insert(&" ".repeat(tab - x % tab));
    }

    /// Deletes the selection, or what the motion passes over.
    pub fn delete(&mut self, motion: Motion) {
        self.end_composition();
        let range = if self.selection.is_empty() {
            let head = self.selection.head;
            let to = self.target(motion);
            head.min(to)..head.max(to)
        } else {
            self.selection.range()
        };
        if !range.is_empty() {
            self.edit(range, "", EditKind::Deleting, None);
        }
    }

    pub fn undo(&mut self) -> bool {
        let Some(group) = self.history.take_undo() else {
            return false;
        };
        for edit in group.edits.iter().rev() {
            let end = edit.start + edit.inserted.chars().count();
            self.splice(CharPos(edit.start)..CharPos(end), &edit.removed);
        }
        self.restored(group.before);
        self.history.undone(group);
        true
    }

    pub fn redo(&mut self) -> bool {
        let Some(group) = self.history.take_redo() else {
            return false;
        };
        for edit in &group.edits {
            let end = edit.start + edit.removed.chars().count();
            self.splice(CharPos(edit.start)..CharPos(end), &edit.inserted);
        }
        self.restored(group.after);
        self.history.redone(group);
        true
    }

    fn restored(&mut self, selection: Selection) {
        self.selection = selection;
        self.composition = None;
        self.goal = None;
        self.epoch += 1;
    }
}

/// Length in bytes of what two texts share at the start and at the end.
fn common(a: &str, b: &str) -> (usize, usize) {
    let same = |(x, y): &(char, char)| x == y;
    let len = |(c, _): (char, char)| c.len_utf8();
    let prefix = a.chars().zip(b.chars()).take_while(same).map(len).sum();
    let (a, b) = (&a[prefix..], &b[prefix..]);
    let back = a.chars().rev().zip(b.chars().rev());
    (prefix, back.take_while(same).map(len).sum())
}

/// Moving and selecting.
impl Document {
    pub fn selection(&self) -> (Utf16Pos, Utf16Pos) {
        (
            self.buffer.to_utf16(self.selection.anchor),
            self.buffer.to_utf16(self.selection.head),
        )
    }

    pub fn composition(&self) -> Option<(Utf16Pos, Utf16Pos)> {
        let range = self.composition.as_ref()?;
        Some((
            self.buffer.to_utf16(range.start),
            self.buffer.to_utf16(range.end),
        ))
    }

    pub fn selected_text(&self) -> String {
        self.buffer.slice(self.selection.range())
    }

    pub fn select(&mut self, anchor: Utf16Pos, head: Utf16Pos) {
        self.set_selection(Selection {
            anchor: self.buffer.at_utf16(anchor),
            head: self.buffer.at_utf16(head),
        });
    }

    fn set_selection(&mut self, selection: Selection) {
        self.end_composition();
        self.put_selection(selection);
    }

    /// Leaves the composed text alone, as the keyboard expects of its own calls.
    pub(crate) fn put_selection(&mut self, selection: Selection) {
        if selection != self.selection {
            self.history.seal();
            self.selection = selection;
        }
        self.goal = None;
    }

    pub fn select_all(&mut self) {
        self.set_selection(Selection {
            anchor: CharPos(0),
            head: self.buffer.len(),
        });
    }

    pub fn select_word(&mut self, pos: Utf16Pos) {
        let range = movement::word_at(&self.buffer, self.buffer.at_utf16(pos));
        self.set_selection(Selection {
            anchor: range.start,
            head: range.end,
        });
    }

    /// The whole line with its newline.
    pub fn select_line(&mut self, pos: Utf16Pos) {
        let line = self.buffer.line_of(self.buffer.at_utf16(pos));
        let end = self.buffer.line_end(line).0 + 1;
        self.set_selection(Selection {
            anchor: self.buffer.line_start(line),
            head: CharPos(end.min(self.buffer.len().0)),
        });
    }

    pub fn move_cursor(&mut self, motion: Motion, extend: bool) {
        let range = self.selection.range();
        let head = match motion {
            Motion::Left if !extend && !range.is_empty() => range.start,
            Motion::Right if !extend && !range.is_empty() => range.end,
            _ => self.target(motion),
        };
        let goal = match motion {
            Motion::Up(_) | Motion::Down(_) => {
                let x = || self.grid().locate(self.selection.head).x;
                Some(self.goal.unwrap_or_else(x))
            }
            _ => None,
        };
        let anchor = if extend { self.selection.anchor } else { head };
        self.set_selection(Selection { anchor, head });
        self.goal = goal;
    }

    fn target(&self, motion: Motion) -> CharPos {
        let head = self.selection.head;
        let buffer = &self.buffer;
        match motion {
            Motion::Left => movement::left(buffer, head),
            Motion::Right => movement::right(buffer, head),
            Motion::WordLeft => movement::word_left(buffer, head),
            Motion::WordRight => movement::word_right(buffer, head),
            Motion::DocumentStart => CharPos(0),
            Motion::DocumentEnd => buffer.len(),
            Motion::LineStart => {
                let row = self.grid().row_start(self.grid().locate(head).row);
                let line = buffer.line_of(head);
                let letter = movement::first_letter(buffer, line);
                if row != head && row > letter {
                    row
                } else if head == letter {
                    buffer.line_start(line)
                } else {
                    letter
                }
            }
            Motion::LineEnd => {
                let end = self.grid().hit(self.grid().locate(head).row, f32::MAX);
                if end == head {
                    buffer.line_end(buffer.line_of(head))
                } else {
                    end
                }
            }
            Motion::Up(count) => {
                let place = self.grid().locate(head);
                match place.row {
                    0 => CharPos(0),
                    row => self.vertical(row.saturating_sub(count), place.x),
                }
            }
            Motion::Down(count) => {
                let place = self.grid().locate(head);
                let last = self.layout.row_count() - 1;
                if place.row == last {
                    buffer.len()
                } else {
                    self.vertical((place.row + count).min(last), place.x)
                }
            }
        }
    }

    fn vertical(&self, row: usize, x: usize) -> CharPos {
        self.grid().hit(row, self.goal.unwrap_or(x) as f32)
    }
}

/// What the view draws.
impl Document {
    pub(crate) fn grid(&self) -> Grid<'_> {
        Grid {
            buffer: &self.buffer,
            layout: &self.layout,
        }
    }

    /// Wraps at a number of cells, or not at all.
    pub fn set_wrap(&mut self, columns: Option<usize>) {
        let columns = columns.map(|columns| columns.max(1));
        if columns != self.layout.columns() {
            self.layout = Layout::new(&self.buffer, self.layout.tab(), columns);
            self.goal = None;
        }
    }

    pub fn row_count(&self) -> usize {
        self.layout.row_count()
    }

    /// Width of the text in cells.
    pub fn width(&self) -> usize {
        self.layout.width()
    }

    pub fn rows(&self, rows: Range<usize>, window: Range<usize>) -> Rows {
        if let Some(link) = &self.link {
            link.show(self.layout.line_at(rows.start).0);
        }
        self.grid().rows(
            rows,
            window,
            &self.spans,
            self.selection,
            self.composition.as_ref(),
        )
    }

    pub fn locate(&self, pos: Utf16Pos) -> Place {
        self.grid().locate(self.buffer.at_utf16(pos))
    }

    pub fn hit(&self, row: usize, x: f32) -> Utf16Pos {
        self.buffer.to_utf16(self.grid().hit(row, x))
    }
}
