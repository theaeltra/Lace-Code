use crate::document::{Document, Pair};
use crate::highlight::Style;
use crate::position::CharPos;

/// Farther pairs are not shown, so that moving the cursor stays fast.
const LIMIT: usize = 100_000;

const PAIRS: [(char, char); 3] = [('(', ')'), ('[', ']'), ('{', '}')];

impl Document {
    pub(crate) fn char_at(&self, pos: usize) -> Option<char> {
        self.buffer.text().get_char(pos)
    }

    /// The style of the character at a position.
    fn style_at(&self, pos: CharPos) -> Option<Style> {
        let line = self.buffer.line_of(pos);
        let start = self.buffer.to_utf16(self.buffer.line_start(line)).0;
        let column = (self.buffer.to_utf16(pos).0 - start) as u32;
        let spans = self.spans.line(line);
        let index = spans.partition_point(|span| span.end <= column);
        let span = spans.get(index).filter(|span| span.start <= column)?;
        Some(span.style)
    }

    /// Whether the text right before the cursor is in a string or a comment.
    pub fn is_in_quotes(&self) -> bool {
        let head = self.selection.head;
        let line = self.buffer.line_start(self.buffer.line_of(head));
        head > line && self.is_quoted(CharPos(head.0 - 1))
    }

    pub(crate) fn is_quoted(&self, pos: CharPos) -> bool {
        matches!(
            self.style_at(pos),
            Some(Style::String | Style::Escape | Style::Comment)
        )
    }

    /// Looks for the bracket that belongs to the one at `pos`.
    fn partner(&self, pos: CharPos) -> Option<CharPos> {
        let own = self.char_at(pos.0)?;
        let (open, close) = PAIRS
            .into_iter()
            .find(|&(open, close)| own == open || own == close)?;
        let quoted = self.is_quoted(pos);
        let mut depth = 0;
        let mut visit = |at: usize, c: char| {
            if (c == open || c == close) && self.is_quoted(CharPos(at)) == quoted {
                depth += if c == own { 1 } else { -1 };
            }
            depth == 0
        };
        if own == open {
            let chars = self.buffer.text().chars_at(pos.0).take(LIMIT);
            let mut numbered = (pos.0..).zip(chars);
            numbered
                .find(|&(at, c)| visit(at, c))
                .map(|(at, _)| CharPos(at))
        } else {
            self.back(pos.0 + 1)
                .find(|&(at, c)| visit(at, c))
                .map(|(at, _)| CharPos(at))
        }
    }

    /// The characters before a position, the nearest first.
    fn back(&self, end: usize) -> impl Iterator<Item = (usize, char)> + '_ {
        let mut chars = self.buffer.text().chars_at(end);
        let previous = std::iter::from_fn(move || chars.prev());
        (0..end).rev().zip(previous).take(LIMIT)
    }

    /// The innermost bracket before `pos` that is still open there. With
    /// `wanted`, only brackets of that kind count.
    pub(crate) fn enclosing(&self, pos: CharPos, wanted: Option<char>) -> Option<CharPos> {
        let mut depth = [0i32; PAIRS.len()];
        for (at, c) in self.back(pos.0) {
            let kind = PAIRS
                .iter()
                .position(|&(open, close)| c == open || c == close);
            let Some(kind) = kind else { continue };
            let (open, close) = PAIRS[kind];
            if wanted.is_some_and(|wanted| wanted != close) || self.is_quoted(CharPos(at)) {
                continue;
            }
            if c == close {
                depth[kind] += 1;
            } else if depth[kind] == 0 {
                debug_assert_eq!(c, open);
                return Some(CharPos(at));
            } else {
                depth[kind] -= 1;
            }
        }
        None
    }

    /// The bracket next to the cursor and its partner, in text order.
    pub(crate) fn brackets(&self) -> Option<Pair> {
        let head = self.selection.head;
        let version = self.buffer.version();
        if let Some((at_version, at_head, pair)) = self.brackets.get()
            && (at_version, at_head) == (version, head)
        {
            return pair;
        }
        let near = |pos: CharPos| {
            let other = self.partner(pos)?;
            Some((pos.min(other), pos.max(other)))
        };
        let before = head.0.checked_sub(1).map(CharPos);
        let pair = before.and_then(near).or_else(|| near(head));
        self.brackets.set(Some((version, head, pair)));
        pair
    }

    /// Goes to the other bracket of the pair at the cursor, or to the start of
    /// the pair around it.
    pub fn go_to_bracket(&mut self) {
        let head = self.selection.head;
        let to = match self.brackets() {
            Some((open, close)) if head.0 > open.0 + 1 => {
                debug_assert!(close.0 <= head.0);
                Some(open)
            }
            Some((_, close)) => Some(close),
            None => self.enclosing(head, None),
        };
        if let Some(to) = to {
            self.go_to(to);
        }
    }
}
