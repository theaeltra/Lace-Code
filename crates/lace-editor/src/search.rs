use std::ops::Range;

use regex::{Captures, Regex, RegexBuilder};

use crate::buffer::normalize;
use crate::document::{Change, Cursors, Document, Selection, Snapshot};
use crate::history::EditKind;
use crate::lines::mapped;
use crate::movement;
use crate::position::CharPos;

/// More matches are not shown. Replacing all is not limited.
const MAX: usize = 20_000;

/// What to look for.
pub struct Query {
    pattern: Regex,
    is_word: bool,
    is_regex: bool,
}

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

impl Query {
    /// The error says what is wrong with a regular expression.
    pub fn new(
        text: &str,
        match_case: bool,
        is_word: bool,
        is_regex: bool,
    ) -> Result<Self, String> {
        let pattern = if is_regex {
            text.to_owned()
        } else {
            regex::escape(text)
        };
        let pattern = RegexBuilder::new(&pattern)
            .case_insensitive(!match_case)
            .multi_line(true)
            .build()
            .map_err(|error| match error {
                // The other lines repeat the pattern.
                regex::Error::Syntax(message) => {
                    let last = message.lines().last().unwrap_or_default();
                    last.trim_start_matches("error: ").to_owned()
                }
                error => error.to_string(),
            })?;
        Ok(Self {
            pattern,
            is_word,
            is_regex,
        })
    }

    /// Whether a match may stand there, given the option for whole words.
    fn fits(&self, text: &str, found: &Range<usize>) -> bool {
        let is_word = |c: Option<char>| c.is_some_and(movement::is_word);
        let before = text[..found.start].chars().next_back();
        let after = text[found.end..].chars().next();
        !self.is_word || !is_word(before) && !is_word(after)
    }

    fn replacement(&self, template: &str, captures: &Captures) -> String {
        if self.is_regex {
            normalize(&expand(template, captures)).into_owned()
        } else {
            normalize(template).into_owned()
        }
    }
}

/// `$1` and `$&` stand for what was found, `$$` for a dollar sign, and `\n`,
/// `\t`, and `\\` for their characters, as in VS Code.
fn expand(template: &str, captures: &Captures) -> String {
    let group = |index: usize| captures.get(index).map_or("", |found| found.as_str());
    let mut out = String::new();
    let mut rest = template;
    while let Some(at) = rest.find(['$', '\\']) {
        out.push_str(&rest[..at]);
        let sign = &rest[at..at + 1];
        rest = &rest[at + 1..];
        let next = rest.chars().next();
        let mut used = 1;
        match (sign, next) {
            ("$", Some('$')) => out.push('$'),
            ("$", Some('&')) => out.push_str(group(0)),
            ("$", Some(digit)) if digit.is_ascii_digit() => {
                // Two digits only count when there are that many groups.
                let two = rest.get(..2).and_then(|two| two.parse::<usize>().ok());
                match two.filter(|&two| two < captures.len()) {
                    Some(two) => {
                        used = 2;
                        out.push_str(group(two));
                    }
                    None => out.push_str(group(digit as usize - '0' as usize)),
                }
            }
            ("\\", Some('n')) => out.push('\n'),
            ("\\", Some('t')) => out.push('\t'),
            ("\\", Some('\\')) => out.push('\\'),
            _ => {
                out.push_str(sign);
                used = 0;
            }
        }
        rest = &rest[used..];
    }
    out + rest
}

impl Snapshot {
    /// Takes time for a large text.
    pub fn find(&self, query: &Query) -> Found {
        let rope = self.buffer.text();
        let text = rope.to_string();
        let ranges = query
            .pattern
            .find_iter(&text)
            .filter(|found| query.fits(&text, &found.range()))
            .take(MAX)
            .map(|found| {
                let char = |byte| CharPos(rope.byte_to_char(byte));
                char(found.start())..char(found.end())
            })
            .collect();
        Found {
            version: self.buffer.version(),
            ranges,
        }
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
            let captures = query.pattern.captures_at(&text, start);
            // The search text may have changed since the matches were found.
            let captures = captures.filter(|captures| captures.get_match().range() == (start..end));
            if let Some(captures) = captures {
                let insert = query.replacement(template, &captures);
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
        let rope = self.buffer.text();
        let text = rope.to_string();
        let changes: Vec<_> = query
            .pattern
            .captures_iter(&text)
            .filter(|captures| query.fits(&text, &captures.get_match().range()))
            .map(|captures| {
                let found = captures.get_match();
                let char = |byte| CharPos(rope.byte_to_char(byte));
                Change {
                    range: char(found.start())..char(found.end()),
                    insert: query.replacement(template, &captures),
                }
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
