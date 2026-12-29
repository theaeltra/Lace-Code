use std::cell::Cell;
use std::ops::Range;
use std::time::Instant;

use crate::buffer::{Buffer, LineEnding, NotUtf8};
use crate::folds::Folds;
use crate::highlight::{self, Highlighter, Language, Link, Symbol};
use crate::history::{Edit, EditKind, History};
use crate::indent::Indentation;
use crate::language::{Marked, Pending};
use crate::layout::Layout;
use crate::movement::{self, Motion};
use crate::position::{CharPos, Utf16Pos};
use crate::rows::{Grid, Marks, Place, Rows};
use crate::snippet::Session;
use crate::spans::Spans;
use crate::syntax::{Comment, Syntax};

/// More changes than this at once are one change to the parser and the layout.
const MANY: usize = 200;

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

/// All cursors. The keyboard only knows the main one.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct Cursors {
    pub main: Selection,
    pub others: Vec<Selection>,
}

impl Cursors {
    pub fn one(main: Selection) -> Self {
        Self {
            main,
            others: Vec::new(),
        }
    }
}

/// One replacement. Several of them are sorted and do not overlap.
pub(crate) struct Change {
    pub range: Range<CharPos>,
    pub insert: String,
}

/// A change at a cursor. `anchor` and `head` say where the cursor goes, in
/// characters from the end of the new text.
pub(crate) struct At {
    pub range: Range<CharPos>,
    pub insert: String,
    pub anchor: isize,
    pub head: isize,
}

impl At {
    pub fn new(range: Range<CharPos>, insert: impl Into<String>) -> Self {
        Self {
            range,
            insert: insert.into(),
            anchor: 0,
            head: 0,
        }
    }
}

/// The text at one moment. Turning it into bytes does not hold up typing.
pub struct Snapshot {
    pub(crate) buffer: Buffer,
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

/// An opening bracket and its closing one.
pub(crate) type Pair = (CharPos, CharPos);

/// What the user has set for typing.
pub(crate) struct Options {
    indentation: Indentation,
    detect: bool,
    pub(crate) auto_close: bool,
}

impl Options {
    fn indentation_of(&self, buffer: &Buffer) -> Indentation {
        if self.detect {
            Indentation::detect(buffer, self.indentation)
        } else {
            self.indentation
        }
    }
}

/// One open file.
pub struct Document {
    pub(crate) buffer: Buffer,
    pub(crate) language: Option<Language>,
    pub(crate) selection: Selection,
    /// More cursors, sorted.
    pub(crate) others: Vec<Selection>,
    /// Text the keyboard is still working on. It is part of the buffer.
    pub(crate) composition: Option<Range<CharPos>>,
    history: History,
    pub(crate) layout: Layout,
    pub(crate) folds: Folds,
    pub(crate) spans: Spans,
    link: Option<Link>,
    pub(crate) epoch: u64,
    /// Columns that moving up and down tries to keep, for the main cursor and
    /// then the others.
    goals: Vec<usize>,
    pub(crate) indentation: Indentation,
    pub(crate) options: Options,
    /// Closing brackets and quotes that were inserted for the user. Typing
    /// them again only steps over them.
    pub(crate) closers: Vec<CharPos>,
    /// Whether the next occurrence to select has to be a whole word.
    pub(crate) by_word: bool,
    /// The pair at the cursor, for one version and cursor position.
    pub(crate) brackets: Cell<Option<(u64, CharPos, Option<Pair>)>>,
    pub(crate) matches: Vec<Range<CharPos>>,
    pub(crate) problems: Vec<Marked>,
    /// What a language server has to be told.
    pub(crate) pending: Pending,
    /// Lines that differ from another version, with the flags of `Rows`.
    pub(crate) changes: Vec<(usize, i32)>,
    pub(crate) symbols: Vec<Symbol>,
    pub(crate) outline_revision: u64,
    pub(crate) syntax: Syntax,
    pub(crate) snippet: Option<Session>,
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
            indentation: Indentation::detect(&buffer, Indentation::Spaces(tab)),
            options: Options {
                indentation: Indentation::Spaces(tab),
                detect: true,
                auto_close: true,
            },
            buffer,
            language,
            selection: Selection::default(),
            others: Vec::new(),
            composition: None,
            history: History::new(),
            folds: Folds::default(),
            link,
            epoch: 0,
            goals: Vec::new(),
            closers: Vec::new(),
            by_word: false,
            brackets: Cell::new(None),
            matches: Vec::new(),
            problems: Vec::new(),
            pending: Pending::default(),
            changes: Vec::new(),
            symbols: Vec::new(),
            outline_revision: 0,
            syntax: Syntax::of(language),
            snippet: None,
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

    /// Cells of one level of indent.
    pub fn indent_width(&self) -> usize {
        self.indentation.width(self.layout.tab())
    }

    /// Takes new styles and symbols from the highlighter. Returns whether there
    /// were new styles.
    pub fn refresh(&mut self) -> bool {
        let version = self.buffer.version();
        let spans = self.link.as_ref().and_then(|link| link.take(version));
        let symbols = self
            .link
            .as_ref()
            .and_then(|link| link.take_outline(version));
        if let Some(symbols) = symbols {
            self.list_symbols(symbols);
        }
        match spans {
            Some(spans) => {
                debug_assert_eq!(spans.len(), self.buffer.line_count());
                self.spans = spans;
                self.brackets.set(None);
                true
            }
            None => false,
        }
    }
}

/// Editing.
impl Document {
    /// The one path for every edit except undo and redo. `after` counts in the
    /// new text.
    pub(crate) fn apply(&mut self, changes: Vec<Change>, kind: EditKind, after: Cursors) {
        let before = self.cursors();
        self.place(after);
        self.goals.clear();

        let mut changes: Vec<_> = changes
            .into_iter()
            .filter_map(|change| self.trimmed(change))
            .collect();
        let Some(first) = changes.first() else {
            return self.settle();
        };
        let start = first.start;
        let starts_word = first.removed.is_empty()
            && first.inserted.starts_with(|c: char| !c.is_whitespace())
            && start > 0
            && self.buffer.text().char(start - 1).is_whitespace();
        if changes.len() > MANY {
            changes = vec![self.joined(&changes)];
        }
        for change in changes.iter().rev() {
            let end = change.start + change.removed.chars().count();
            self.splice(CharPos(change.start)..CharPos(end), &change.inserted);
        }
        changes.reverse();
        let after = self.cursors();
        self.history
            .record(changes, kind, starts_word, before, after, Instant::now());
        self.settle();
    }

    /// Keyboards send the whole word for each letter. Only the part that
    /// differs is an edit.
    fn trimmed(&self, change: Change) -> Option<Edit> {
        let removed = self.buffer.slice(change.range.clone());
        let (prefix, suffix) = common(&removed, &change.insert);
        let edit = Edit {
            start: change.range.start.0 + removed[..prefix].chars().count(),
            removed: removed[prefix..removed.len() - suffix].to_owned(),
            inserted: change.insert[prefix..change.insert.len() - suffix].to_owned(),
        };
        (!edit.removed.is_empty() || !edit.inserted.is_empty()).then_some(edit)
    }

    /// One edit that does the same as all of them.
    fn joined(&self, changes: &[Edit]) -> Edit {
        let start = changes[0].start;
        let mut removed = String::new();
        let mut inserted = String::new();
        let mut from = start;
        for change in changes {
            let kept = self.buffer.slice(CharPos(from)..CharPos(change.start));
            removed.push_str(&kept);
            inserted.push_str(&kept);
            removed.push_str(&change.removed);
            inserted.push_str(&change.inserted);
            from = change.start + change.removed.chars().count();
        }
        Edit {
            start,
            removed,
            inserted,
        }
    }

    /// Makes one change at each cursor.
    pub(crate) fn each(&mut self, kind: EditKind, change: impl Fn(&Self, Selection) -> At) {
        let others = self
            .others
            .iter()
            .map(|&other| (false, change(self, other)));
        let mut all: Vec<_> = std::iter::once((true, change(self, self.selection)))
            .chain(others)
            .collect();
        all.sort_by_key(|(_, at)| at.range.start);

        let mut after = Cursors::default();
        let mut changes = Vec::with_capacity(all.len());
        let mut done = 0;
        let mut delta = 0;
        for (is_main, at) in all {
            // Two cursors may want to delete the same text.
            let start = at.range.start.0.max(done);
            let end = at.range.end.0.max(start);
            done = end;
            let len = at.insert.chars().count();
            let point = (start + len).saturating_add_signed(delta);
            let cursor = Selection {
                anchor: CharPos(point.saturating_add_signed(at.anchor)),
                head: CharPos(point.saturating_add_signed(at.head)),
            };
            delta += len as isize - (end - start) as isize;
            if is_main {
                after.main = cursor;
            } else {
                after.others.push(cursor);
            }
            changes.push(Change {
                range: CharPos(start)..CharPos(end),
                insert: at.insert,
            });
        }
        self.apply(changes, kind, after);
    }

    /// An edit the keyboard makes near the main cursor. The other cursors get
    /// the same change at the same distance. `after` is the main cursor, by
    /// default at the end of the new text, before the other cursors' changes
    /// shift it.
    pub(crate) fn edit(
        &mut self,
        range: Range<CharPos>,
        insert: &str,
        kind: EditKind,
        after: Option<Selection>,
    ) {
        let end = CharPos(range.start.0 + insert.chars().count());
        let main = after.unwrap_or(Selection::caret(end));
        let change = Change {
            range,
            insert: insert.to_owned(),
        };
        if self.others.is_empty() {
            return self.apply(vec![change], kind, Cursors::one(main));
        }
        let Some(edit) = self.trimmed(change) else {
            let others = self.others.clone();
            return self.apply(Vec::new(), kind, Cursors { main, others });
        };

        let own_end = edit.start + edit.removed.chars().count();
        let head = self.selection.head.0 as isize;
        let (back, forward) = (edit.start as isize - head, own_end as isize - head);
        let len = edit.inserted.chars().count();
        let mut all = vec![(None, edit.start, own_end)];
        for other in &self.others {
            let line = self.buffer.line_of(other.head);
            let within = |offset: isize| {
                let pos = other.head.0.saturating_add_signed(offset);
                pos.clamp(self.buffer.line_start(line).0, self.buffer.line_end(line).0)
            };
            all.push((Some(other.head.0), within(back), within(forward)));
        }
        all.sort_by_key(|&(_, start, _)| start);

        let mut after = Cursors::one(main);
        let mut changes = Vec::with_capacity(all.len());
        let mut done = 0;
        let mut delta = 0;
        for (cursor, start, end) in all {
            let start = start.max(done);
            let end = end.max(start);
            done = end;
            let shift = |pos: usize| CharPos(pos.saturating_add_signed(delta));
            match cursor {
                None => {
                    // An earlier cursor may have changed a part of this range.
                    let moved = |pos: CharPos| match pos.0.checked_sub(edit.start) {
                        None => shift(pos.0),
                        Some(offset) if offset <= len => shift(start + offset),
                        Some(offset) => {
                            let rest = (own_end + offset - len).saturating_sub(end);
                            shift(start + len + rest)
                        }
                    };
                    after.main = Selection {
                        anchor: moved(main.anchor),
                        head: moved(main.head),
                    }
                }
                Some(head) => {
                    let rest = head.saturating_sub(end);
                    after
                        .others
                        .push(Selection::caret(shift(start + len + rest)));
                }
            }
            delta += len as isize - (end - start) as isize;
            changes.push(Change {
                range: CharPos(start)..CharPos(end),
                insert: edit.inserted.clone(),
            });
        }
        self.apply(changes, kind, after);
    }

    fn splice(&mut self, range: Range<CharPos>, insert: &str) {
        let splice = self.buffer.splice(range.clone(), insert);
        self.layout.splice(
            &self.buffer,
            splice.start_line..splice.old_end_line + 1,
            splice.new_end_line - splice.start_line + 1,
        );
        let opened = self.folds.splice(&splice);
        self.show_lines(opened);
        self.spans.splice(&splice);
        self.shift_changes(&splice);

        let (start, end) = (range.start, range.end);
        let added = insert.chars().count();
        let moved = |pos: CharPos| CharPos(pos.0 - (end.0 - start.0) + added);
        self.closers.retain_mut(|pos| {
            if *pos >= end {
                *pos = moved(*pos);
                return true;
            }
            *pos < start
        });
        self.matches.retain_mut(|found| {
            if found.start >= end {
                *found = moved(found.start)..moved(found.end);
                return true;
            }
            found.end <= start
        });
        self.problems
            .retain_mut(|problem| problem.shift(start, end, added));
        self.pending.add(&splice, insert);
        self.shift_symbols(start, end, added);
        if let Some(session) = &mut self.snippet {
            session.shift(start, end, added);
        }
        if let Some(link) = &self.link {
            link.edited(self.buffer.text(), self.buffer.version(), splice);
        }
    }

    /// Takes over the comments and pairs that an extension gives for the language.
    /// None keeps those of Lace.
    pub fn set_syntax(&mut self, comment: Option<Comment>, pairs: Option<Vec<(char, char)>>) {
        self.syntax = Syntax::of(self.language);
        self.syntax.adopt(comment, pairs);
    }

    /// Edits that do not come from the keyboard's own connection end its word.
    pub(crate) fn end_composition(&mut self) {
        if self.composition.take().is_some() {
            self.epoch += 1;
        }
    }

    pub(crate) fn seal(&mut self) {
        self.history.seal();
    }

    /// Takes over the content of the file after another program changed it, or
    /// unsaved text from a backup. It is one undo step, and the cursor stays
    /// with its text.
    pub fn replace_all(&mut self, bytes: &[u8]) -> Result<(), NotUtf8> {
        let new = Buffer::from_bytes(bytes)?;
        self.end_composition();
        self.others.clear();
        self.snippet = None;
        self.buffer.adopt_format(&new);
        self.indentation = self.options.indentation_of(&new);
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

    pub fn undo(&mut self) -> bool {
        let Some(group) = self.history.take_undo() else {
            return false;
        };
        for edit in group.edits.iter().rev() {
            let end = edit.start + edit.inserted.chars().count();
            self.splice(CharPos(edit.start)..CharPos(end), &edit.removed);
        }
        self.restored(group.before.clone());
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
        self.restored(group.after.clone());
        self.history.redone(group);
        true
    }

    fn restored(&mut self, cursors: Cursors) {
        self.place(cursors);
        self.composition = None;
        self.goals.clear();
        self.closers.clear();
        self.snippet = None;
        self.epoch += 1;
        self.settle();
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

    /// The selected text of all cursors, one per line.
    pub fn selected_text(&self) -> String {
        let mut ranges: Vec<_> = self.all().map(|cursor| cursor.range()).collect();
        ranges.retain(|range| !range.is_empty());
        ranges.sort_by_key(|range| range.start);
        let texts: Vec<_> = ranges
            .into_iter()
            .map(|range| self.buffer.slice(range))
            .collect();
        texts.join("\n")
    }

    pub(crate) fn all(&self) -> impl Iterator<Item = Selection> + '_ {
        std::iter::once(self.selection).chain(self.others.iter().copied())
    }

    pub(crate) fn cursors(&self) -> Cursors {
        Cursors {
            main: self.selection,
            others: self.others.clone(),
        }
    }

    /// Sets the cursors. Those that meet become one.
    fn place(&mut self, cursors: Cursors) {
        self.selection = cursors.main;
        self.others = cursors.others;
        if self.others.is_empty() {
            return;
        }
        let mut all: Vec<_> = self.others.drain(..).map(|other| (other, false)).collect();
        all.push((self.selection, true));
        all.sort_by_key(|(cursor, _)| (cursor.range().start, cursor.range().end));
        let mut kept: Vec<(Selection, bool)> = Vec::with_capacity(all.len());
        for (next, is_main) in all {
            let Some((last, last_is_main)) = kept.last_mut() else {
                kept.push((next, is_main));
                continue;
            };
            let (a, b) = (last.range(), next.range());
            let touches = b.start == a.end && (a.is_empty() || b.is_empty());
            if b.start >= a.end && !touches {
                kept.push((next, is_main));
                continue;
            }
            let (start, end) = (a.start, a.end.max(b.end));
            let leader = if is_main || last.is_empty() {
                next
            } else {
                *last
            };
            *last = if leader.head < leader.anchor {
                Selection {
                    anchor: end,
                    head: start,
                }
            } else {
                Selection {
                    anchor: start,
                    head: end,
                }
            };
            *last_is_main |= is_main;
        }
        for (cursor, is_main) in kept {
            if is_main {
                self.selection = cursor;
            } else {
                self.others.push(cursor);
            }
        }
    }

    /// What has to be true after the cursors or the text changed: they are
    /// visible, and closing brackets are only stepped over on their line.
    fn settle(&mut self) {
        if !self.is_in_snippet() {
            self.snippet = None;
        }
        if !self.folds.is_empty() {
            let heads: Vec<_> = self.all().map(|cursor| cursor.head).collect();
            for head in heads {
                let opened = self.folds.reveal(self.buffer.line_of(head));
                self.show_lines(opened);
            }
        }
        if !self.closers.is_empty() {
            let mut lines: Vec<_> = self
                .all()
                .map(|cursor| self.buffer.line_of(cursor.head))
                .collect();
            lines.sort_unstable();
            let buffer = &self.buffer;
            self.closers
                .retain(|&pos| lines.binary_search(&buffer.line_of(pos)).is_ok());
        }
    }

    pub fn select(&mut self, anchor: Utf16Pos, head: Utf16Pos) {
        self.set_selection(Selection {
            anchor: self.buffer.at_utf16(anchor),
            head: self.buffer.at_utf16(head),
        });
    }

    pub(crate) fn set_selection(&mut self, selection: Selection) {
        self.set_cursors(Cursors::one(selection));
    }

    pub(crate) fn set_cursors(&mut self, cursors: Cursors) {
        self.end_composition();
        self.put_cursors(cursors);
        self.settle();
    }

    pub(crate) fn go_to(&mut self, pos: CharPos) {
        self.set_selection(Selection::caret(pos));
    }

    /// Leaves the composed text alone, as the keyboard expects of its own calls.
    pub(crate) fn put_selection(&mut self, selection: Selection) {
        if selection != self.selection {
            self.put_cursors(Cursors::one(selection));
            self.settle();
        }
        self.goals.clear();
    }

    fn put_cursors(&mut self, cursors: Cursors) {
        if cursors != self.cursors() {
            self.history.seal();
            self.place(cursors);
        }
        self.goals.clear();
        self.by_word = false;
    }

    /// Folded text stays folded.
    pub fn select_all(&mut self) {
        self.end_composition();
        self.put_cursors(Cursors::one(Selection {
            anchor: CharPos(0),
            head: self.buffer.len(),
        }));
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
        let vertical = matches!(motion, Motion::Up(_) | Motion::Down(_));
        let goals: Vec<usize> = match vertical {
            false => Vec::new(),
            true if self.goals.len() == self.others.len() + 1 => std::mem::take(&mut self.goals),
            true => self
                .all()
                .map(|cursor| self.grid().locate(cursor.head).x)
                .collect(),
        };
        let mut moved = self.all().enumerate().map(|(index, cursor)| {
            let range = cursor.range();
            let head = match motion {
                Motion::Left if !extend && !range.is_empty() => range.start,
                Motion::Right if !extend && !range.is_empty() => range.end,
                _ => {
                    let to = self.target(cursor.head, motion, goals.get(index).copied());
                    self.past_folds(cursor.head, to, motion)
                }
            };
            let anchor = if extend { cursor.anchor } else { head };
            Selection { anchor, head }
        });
        let cursors = Cursors {
            main: moved.next().unwrap_or_default(),
            others: moved.collect(),
        };
        self.set_cursors(cursors);
        if vertical && goals.len() == self.others.len() + 1 {
            self.goals = goals;
        }
    }

    /// Steps to the side skip what is folded.
    fn past_folds(&self, from: CharPos, to: CharPos, motion: Motion) -> CharPos {
        let line = self.buffer.line_of(to);
        if !self.folds.hides(line) {
            return to;
        }
        let header = self.folds.header_of(line);
        let end = self.buffer.line_end(header);
        match motion {
            Motion::Left | Motion::WordLeft => end,
            Motion::Right | Motion::WordRight => {
                let next = self.folds.next_visible(line);
                if next < self.buffer.line_count() {
                    self.buffer.line_start(next)
                } else {
                    from
                }
            }
            _ => to,
        }
    }

    /// `goal` is the column to keep when moving up or down.
    pub(crate) fn target(&self, head: CharPos, motion: Motion, goal: Option<usize>) -> CharPos {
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
                    row => self.on_row(row.saturating_sub(count), goal.unwrap_or(place.x)),
                }
            }
            Motion::Down(count) => {
                let place = self.grid().locate(head);
                let last = self.layout.row_count() - 1;
                if place.row == last {
                    // The end of the file may be folded.
                    buffer.line_end(self.folds.header_of(buffer.line_count() - 1))
                } else {
                    self.on_row((place.row + count).min(last), goal.unwrap_or(place.x))
                }
            }
        }
    }

    fn on_row(&self, row: usize, x: usize) -> CharPos {
        self.grid().hit(row, x as f32)
    }
}

/// What the view draws.
impl Document {
    pub(crate) fn grid(&self) -> Grid<'_> {
        Grid {
            buffer: &self.buffer,
            layout: &self.layout,
            folds: &self.folds,
        }
    }

    /// Wraps at a number of cells, or not at all.
    pub fn set_wrap(&mut self, columns: Option<usize>) {
        let columns = columns.map(|columns| columns.max(1));
        self.lay_out(self.layout.tab(), columns);
    }

    /// `detect` follows the indentation of the file. The other values count
    /// for files that have none, or always without it.
    pub fn set_options(&mut self, tab: usize, spaces: bool, detect: bool, auto_close: bool) {
        let tab = tab.clamp(1, 16);
        self.options = Options {
            indentation: if spaces {
                Indentation::Spaces(tab)
            } else {
                Indentation::Tabs
            },
            detect,
            auto_close,
        };
        self.indentation = self.options.indentation_of(&self.buffer);
        self.lay_out(tab, self.layout.columns());
    }

    fn lay_out(&mut self, tab: usize, columns: Option<usize>) {
        if (tab, columns) == (self.layout.tab(), self.layout.columns()) {
            return;
        }
        self.layout = Layout::new(&self.buffer, tab, columns);
        for lines in self.folds.hidden() {
            self.layout.rehide(&self.buffer, lines.clone(), |_| true);
        }
        self.goals.clear();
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
        let pair = self.selection.is_empty().then(|| self.brackets()).flatten();
        let marks = Marks {
            selection: self.selection,
            others: &self.others,
            composition: self.composition.as_ref(),
            matches: &self.matches,
            problems: &self.problems,
            changes: &self.changes,
            brackets: pair,
        };
        self.grid().rows(rows, window, &self.spans, &marks)
    }

    /// Measures lines again after folds opened or closed.
    pub(crate) fn show_lines(&mut self, lines: Option<Range<usize>>) {
        if let Some(lines) = lines {
            let lines = lines.start..lines.end.min(self.buffer.line_count());
            let folds = &self.folds;
            self.layout
                .rehide(&self.buffer, lines, |line| folds.hides(line));
        }
    }

    pub fn locate(&self, pos: Utf16Pos) -> Place {
        self.grid().locate(self.buffer.at_utf16(pos))
    }

    pub fn hit(&self, row: usize, x: f32) -> Utf16Pos {
        self.buffer.to_utf16(self.grid().hit(row, x))
    }
}
