use std::collections::HashSet;
use std::ops::Range;

use lace_find::{FoundMatch, Query};

use crate::buffer::normalize;
use crate::document::{Change, Cursors, Document, Selection, Snapshot};
use crate::history::EditKind;
use crate::lines::mapped;
use crate::position::CharPos;

/// More matches are not shown. Replacing all is not limited.
const MAX: usize = 20_000;

/// Matches in one version of the text.
pub struct Found {
    version: u64,
    ranges: Vec<Range<CharPos>>,
}

/// The match to go to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    /// The first one from the start of the selection, for searching while the
    /// user types.
    Here,
    Next,
    Previous,
}

impl Snapshot {
    /// Takes time for a large text.
    pub fn find(&self, query: &Query) -> Found {
        let rope = self.buffer.text();
        let text = rope.to_string();
        let ranges = query
            .find(&text)
            .take(MAX)
            .map(|found| {
                let char = |byte| CharPos(rope.byte_to_char(byte));
                char(found.start)..char(found.end)
            })
            .collect();
        Found {
            version: self.buffer.version(),
            ranges,
        }
    }

    /// Lists the matches with their lines, for a search through many files.
    /// Returns the version of the text with them.
    pub fn list(&self, query: &Query, template: &str) -> (u64, Vec<FoundMatch>) {
        let text = self.buffer.text().to_string();
        let matches = lace_find::search(&text, query, Some(template), MAX);
        (self.buffer.version(), matches)
    }
}

impl Document {
    /// Marks matches in the text. Returns false when the text has changed since
    /// the search.
    pub fn show_matches(&mut self, found: Option<Found>) -> bool {
        let Some(found) = found else {
            self.matches.clear();
            return true;
        };
        let fits = found.version == self.buffer.version();
        if fits {
            self.matches = found.ranges;
        }
        fits
    }

    pub fn match_count(&self) -> usize {
        self.matches.len()
    }

    /// The match that is selected.
    pub fn match_index(&self) -> Option<usize> {
        let range = self.selection.range();
        let index = self
            .matches
            .partition_point(|found| (found.start, found.end) < (range.start, range.end));
        (self.matches.get(index) == Some(&range)).then_some(index)
    }

    /// Selects a match, and goes on at the other end of the text. Returns
    /// whether there is one.
    pub fn find(&mut self, step: Step) -> bool {
        let range = self.selection.range();
        let from = |pos: CharPos| self.matches.partition_point(|found| found.start < pos);
        let count = self.matches.len();
        if count == 0 {
            return false;
        }
        let current = self.match_index();
        let index = match (step, current) {
            (Step::Here, _) => from(range.start) % count,
            (Step::Next, Some(current)) => (current + 1) % count,
            (Step::Next, None) => from(range.end) % count,
            (Step::Previous, Some(current)) => (current + count - 1) % count,
            (Step::Previous, None) => (from(range.start) + count - 1) % count,
        };
        let found = self.matches[index].clone();
        self.set_selection(Selection {
            anchor: found.start,
            head: found.end,
        });
        true
    }

    /// Replaces the selected match and selects the next one. Without a selected
    /// match it only selects one.
    pub fn replace(&mut self, query: &Query, template: &str) {
        if self.match_index().is_some() {
            let range = self.selection.range();
            let rope = self.buffer.text();
            let text = rope.to_string();
            let start = rope.char_to_byte(range.start.0);
            let end = rope.char_to_byte(range.end.0);
            // The search text may have changed since the matches were found.
            if let Some(new) = query.replacement(&text, &(start..end), template) {
                let insert = normalize(&new).into_owned();
                self.end_composition();
                self.seal();
                let end = CharPos(range.start.0 + insert.chars().count());
                let after = Cursors::one(Selection::caret(end));
                self.apply(vec![Change { range, insert }], EditKind::Single, after);
            }
        }
        self.find(Step::Next);
    }

    /// Replaces every match in one undo step. Returns how many there were.
    pub fn replace_matches(&mut self, query: &Query, template: &str) -> usize {
        self.replace_wanted(query, template, |_| true)
    }

    /// Replaces the matches with these numbers in `Snapshot::list`.
    pub fn replace_listed(&mut self, query: &Query, template: &str, only: &[u32]) -> usize {
        let only: HashSet<_> = only.iter().copied().collect();
        let mut number = 0;
        self.replace_wanted(query, template, |found| {
            // The list has no empty matches.
            if found.is_empty() {
                return false;
            }
            number += 1;
            only.contains(&(number - 1))
        })
    }

    fn replace_wanted(
        &mut self,
        query: &Query,
        template: &str,
        mut is_wanted: impl FnMut(&Range<usize>) -> bool,
    ) -> usize {
        let rope = self.buffer.text();
        let text = rope.to_string();
        let changes: Vec<_> = query
            .find(&text)
            .filter(|found| is_wanted(found))
            .filter_map(|found| {
                let new = query.replacement(&text, &found, template)?;
                let char = |byte| CharPos(rope.byte_to_char(byte));
                Some(Change {
                    range: char(found.start)..char(found.end),
                    insert: normalize(&new).into_owned(),
                })
            })
            .collect();
        let count = changes.len();
        if count > 0 {
            self.end_composition();
            self.seal();
            let head = mapped(&changes, self.selection.head, |_| true);
            let after = Cursors::one(Selection::caret(head));
            self.apply(changes, EditKind::Single, after);
            self.matches.clear();
        }
        count
    }
}
