use std::time::{Duration, Instant};

use crate::document::Cursors;

const PAUSE: Duration = Duration::from_secs(1);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum EditKind {
    Typing,
    Deleting,
    /// Paste, newline, and anything else that is one undo step by itself.
    Single,
}

/// Replaces `removed` at `start` with `inserted`. `start` counts `char`s.
#[derive(Clone, Debug)]
pub(crate) struct Edit {
    pub start: usize,
    pub removed: String,
    pub inserted: String,
}

impl Edit {
    fn end(&self) -> usize {
        self.start + self.inserted.chars().count()
    }

    /// Joins an edit that follows this one, so a typed word is one edit
    /// however often the keyboard rewrote it.
    fn absorb(&mut self, next: &Edit) -> bool {
        let next_end = next.start + next.removed.chars().count();
        if next.start >= self.start && next_end <= self.end() {
            let from = byte_at(&self.inserted, next.start - self.start);
            let to = byte_at(&self.inserted, next_end - self.start);
            self.inserted.replace_range(from..to, &next.inserted);
            return true;
        }
        if self.inserted.is_empty() && next.inserted.is_empty() && next_end == self.start {
            self.removed.insert_str(0, &next.removed);
            self.start = next.start;
            return true;
        }
        false
    }
}

fn byte_at(text: &str, chars: usize) -> usize {
    text.char_indices()
        .nth(chars)
        .map_or(text.len(), |(byte, _)| byte)
}

pub(crate) struct Group {
    pub edits: Vec<Edit>,
    pub before: Cursors,
    pub after: Cursors,
    kind: EditKind,
    state_before: u64,
    state_after: u64,
}

pub(crate) struct History {
    undo: Vec<Group>,
    redo: Vec<Group>,
    /// Whether the next edit may join the last group.
    open: bool,
    last_edit: Instant,
    state: u64,
    next_state: u64,
    saved: u64,
}

impl History {
    pub fn new() -> Self {
        Self {
            undo: Vec::new(),
            redo: Vec::new(),
            open: false,
            last_edit: Instant::now(),
            state: 0,
            next_state: 1,
            saved: 0,
        }
    }

    /// Edits of one step are in the order they were made.
    #[allow(clippy::too_many_arguments)]
    pub fn record(
        &mut self,
        mut edits: Vec<Edit>,
        kind: EditKind,
        starts_word: bool,
        before: Cursors,
        after: Cursors,
        now: Instant,
    ) {
        self.redo.clear();
        let state = self.next_state;
        self.next_state += 1;

        let joins = self.open
            && !starts_word
            && kind != EditKind::Single
            && now.duration_since(self.last_edit) < PAUSE;
        self.last_edit = now;
        self.open = kind != EditKind::Single;
        let state_before = std::mem::replace(&mut self.state, state);

        if joins
            && let Some(group) = self.undo.last_mut()
            && group.kind == kind
        {
            let joined = match (group.edits.last_mut(), &edits[..]) {
                (Some(last), [edit]) => last.absorb(edit),
                _ => false,
            };
            if !joined {
                group.edits.append(&mut edits);
            }
            group.after = after;
            group.state_after = state;
            return;
        }
        self.undo.push(Group {
            edits,
            before,
            after,
            kind,
            state_before,
            state_after: state,
        });
    }

    /// The next edit starts a new undo step.
    pub fn seal(&mut self) {
        self.open = false;
    }

    pub fn can_undo(&self) -> bool {
        !self.undo.is_empty()
    }

    pub fn can_redo(&self) -> bool {
        !self.redo.is_empty()
    }

    pub fn take_undo(&mut self) -> Option<Group> {
        let group = self.undo.pop()?;
        self.open = false;
        self.state = group.state_before;
        Some(group)
    }

    pub fn undone(&mut self, group: Group) {
        self.redo.push(group);
    }

    pub fn take_redo(&mut self) -> Option<Group> {
        let group = self.redo.pop()?;
        self.open = false;
        self.state = group.state_after;
        Some(group)
    }

    pub fn redone(&mut self, group: Group) {
        self.undo.push(group);
    }

    /// Names the current text. Undo and redo come back to the same number.
    pub fn state(&self) -> u64 {
        self.state
    }

    /// `state` may be older than the current one, if the user typed while
    /// saving.
    pub fn mark_saved(&mut self, state: u64) {
        self.saved = state;
        self.open = false;
    }

    pub fn is_saved(&self) -> bool {
        self.saved == self.state
    }
}
