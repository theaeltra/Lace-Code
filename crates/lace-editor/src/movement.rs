use std::ops::Range;

use unicode_segmentation::UnicodeSegmentation;

use crate::buffer::Buffer;
use crate::position::CharPos;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Motion {
    Left,
    Right,
    WordLeft,
    WordRight,
    /// Start of the row, then the first letter of the line, then its start.
    LineStart,
    /// End of the row, then of the line.
    LineEnd,
    /// By a number of rows.
    Up(usize),
    Down(usize),
    DocumentStart,
    DocumentEnd,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Class {
    Space,
    Word,
    Punctuation,
}

fn class(c: char) -> Class {
    if c.is_whitespace() {
        Class::Space
    } else if c.is_alphanumeric() || c == '_' || !c.is_ascii() {
        Class::Word
    } else {
        Class::Punctuation
    }
}

pub(crate) fn is_word(c: char) -> bool {
    class(c) == Class::Word
}

/// The line's text on both sides of a position.
struct Around {
    before: String,
    after: String,
}

fn around(buffer: &Buffer, pos: CharPos) -> Around {
    let line = buffer.line_of(pos);
    Around {
        before: buffer.slice(buffer.line_start(line)..pos),
        after: buffer.slice(pos..buffer.line_end(line)),
    }
}

/// One grapheme cluster back, or to the end of the line above.
pub(crate) fn left(buffer: &Buffer, pos: CharPos) -> CharPos {
    let before = around(buffer, pos).before;
    let step = match before.graphemes(true).next_back() {
        Some(cluster) => cluster.chars().count(),
        None => 1,
    };
    CharPos(pos.0.saturating_sub(step))
}

pub(crate) fn right(buffer: &Buffer, pos: CharPos) -> CharPos {
    let after = around(buffer, pos).after;
    let step = match after.graphemes(true).next() {
        Some(cluster) => cluster.chars().count(),
        None => 1,
    };
    CharPos((pos.0 + step).min(buffer.len().0))
}

pub(crate) fn word_left(buffer: &Buffer, pos: CharPos) -> CharPos {
    let before = around(buffer, pos).before;
    if before.is_empty() {
        return left(buffer, pos);
    }
    CharPos(pos.0 - word(before.chars().rev()))
}

pub(crate) fn word_right(buffer: &Buffer, pos: CharPos) -> CharPos {
    let after = around(buffer, pos).after;
    if after.is_empty() {
        return right(buffer, pos);
    }
    CharPos(pos.0 + word(after.chars()))
}

/// Length of the spaces that come first and the word after them.
fn word(chars: impl Iterator<Item = char>) -> usize {
    let mut chars = chars.map(class).peekable();
    let mut count = 0;
    while chars.next_if_eq(&Class::Space).is_some() {
        count += 1;
    }
    if let Some(first) = chars.next() {
        count += 1;
        while chars.next_if_eq(&first).is_some() {
            count += 1;
        }
    }
    count
}

/// The word that contains the position or ends at it.
pub(crate) fn word_at(buffer: &Buffer, pos: CharPos) -> Range<CharPos> {
    let Around { before, after } = around(buffer, pos);
    let next = after.chars().next().map(class);
    let previous = before.chars().next_back().map(class);
    let wanted = match (previous, next) {
        (Some(previous), None | Some(Class::Space)) => previous,
        (Some(Class::Word), Some(Class::Punctuation)) => Class::Word,
        (_, Some(next)) => next,
        (None, None) => return pos..pos,
    };
    let run =
        |chars: &mut dyn Iterator<Item = char>| chars.take_while(|&c| class(c) == wanted).count();
    let back = run(&mut before.chars().rev());
    let forward = run(&mut after.chars());
    CharPos(pos.0 - back)..CharPos(pos.0 + forward)
}

/// The first character of the line that is not blank.
pub(crate) fn first_letter(buffer: &Buffer, line: usize) -> CharPos {
    let blanks = indent(buffer, line).chars().count();
    CharPos(buffer.line_start(line).0 + blanks)
}

pub(crate) fn indent(buffer: &Buffer, line: usize) -> String {
    let text = buffer.line(line);
    let blanks = text.len() - text.trim_start_matches([' ', '\t']).len();
    text[..blanks].to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn buffer(text: &str) -> Buffer {
        Buffer::from_bytes(text.as_bytes()).unwrap()
    }

    #[test]
    fn letters_made_of_several_characters_are_one_step() {
        for text in ["e\u{301}", "👨‍👩‍👧", "🇮🇩", "👍🏽", "नि", "\t", "ب"]
        {
            let count = text.chars().count();
            let buffer = buffer(&format!("a{text}b"));
            assert_eq!(right(&buffer, CharPos(1)), CharPos(1 + count), "{text}");
            assert_eq!(left(&buffer, CharPos(1 + count)), CharPos(1), "{text}");
        }
    }

    #[test]
    fn steps_cross_lines_and_stop_at_the_ends() {
        let buffer = buffer("a\nb");
        assert_eq!(right(&buffer, CharPos(1)), CharPos(2));
        assert_eq!(left(&buffer, CharPos(2)), CharPos(1));
        assert_eq!(left(&buffer, CharPos(0)), CharPos(0));
        assert_eq!(right(&buffer, CharPos(3)), CharPos(3));
    }

    #[test]
    fn words() {
        let buffer = buffer("let foo_1 = bar();\n  x");
        let mut stops = vec![0];
        while let Some(&last) = stops.last()
            && last < buffer.len().0
        {
            stops.push(word_right(&buffer, CharPos(last)).0);
        }
        assert_eq!(stops, [0, 3, 9, 11, 15, 18, 19, 22]);
        assert_eq!(word_left(&buffer, CharPos(9)), CharPos(4));
        assert_eq!(word_left(&buffer, CharPos(4)), CharPos(0));
        assert_eq!(word_left(&buffer, CharPos(19)), CharPos(18));
    }

    #[test]
    fn word_under_a_tap() {
        let buffer = buffer("foo.bar  baz");
        let word = |pos| {
            let range = word_at(&buffer, CharPos(pos));
            buffer.slice(range)
        };
        assert_eq!(word(1), "foo");
        assert_eq!(word(3), "foo");
        assert_eq!(word(4), "bar");
        assert_eq!(word(7), "bar");
        assert_eq!(word(8), "  ");
        assert_eq!(word(12), "baz");
    }
}
