use std::collections::HashSet;
use std::ops::Range;

use lace_proto::FoundMatch;

use crate::Query;

/// Letters shown before a match that is far from the start of its line.
const BEFORE: usize = 40;
/// How far to look for the start of the line. Lines can be megabytes long.
const LOOK_BACK: usize = 200;
const PREVIEW: usize = 250;
const BYTE_ORDER_MARK: char = '\u{feff}';

/// Lists the matches with the line they are in. Empty matches are left out.
/// With a `template`, each one also tells what would replace it.
pub fn search(text: &str, query: &Query, template: Option<&str>, most: usize) -> Vec<FoundMatch> {
    let text = without_mark(text);
    let mut place = Place::new(text);
    matches(text, query)
        .take(most)
        .map(|found| {
            let (line, column) = place.go_to(found.start);
            let (end_line, end_column) = place.go_to(found.end);
            let replacement = template.and_then(|template| {
                let new = query.replacement(text, &found, template)?;
                Some(new.chars().take(PREVIEW).collect())
            });
            let (text, range) = preview(text, &found);
            FoundMatch {
                line,
                column,
                end_line,
                end_column,
                start: utf16(&text[..range.start]),
                end: utf16(&text[..range.end]),
                text,
                replacement,
            }
        })
        .collect()
}

/// Replaces the matches with these numbers, or all when `only` is empty.
/// Returns the new text and how many were replaced.
pub fn replace(text: &str, query: &Query, template: &str, only: &[u32]) -> (String, u32) {
    let content = without_mark(text);
    let mut out = text[..text.len() - content.len()].to_owned();
    let only: HashSet<_> = only.iter().copied().collect();
    let has_windows_lines = content.contains("\r\n");
    let mut count = 0;
    let mut end = 0;
    for (index, found) in matches(content, query).enumerate() {
        if !only.is_empty() && !only.contains(&(index as u32)) {
            continue;
        }
        let Some(new) = query.replacement(content, &found, template) else {
            continue;
        };
        out.push_str(&content[end..found.start]);
        if has_windows_lines && new.contains('\n') {
            out.push_str(&new.replace("\r\n", "\n").replace('\n', "\r\n"));
        } else {
            out.push_str(&new);
        }
        end = found.end;
        count += 1;
    }
    out.push_str(&content[end..]);
    (out, count)
}

fn matches(text: &str, query: &Query) -> impl Iterator<Item = Range<usize>> {
    query.find(text).filter(|found| !found.is_empty())
}

/// The editor does not show the mark either, so columns agree.
fn without_mark(text: &str) -> &str {
    text.strip_prefix(BYTE_ORDER_MARK).unwrap_or(text)
}

/// Counts lines and columns while moving forward through the text.
struct Place<'a> {
    text: &'a str,
    at: usize,
    line: u32,
    column: u32,
}

impl<'a> Place<'a> {
    fn new(text: &'a str) -> Self {
        Self {
            text,
            at: 0,
            line: 1,
            column: 1,
        }
    }

    fn go_to(&mut self, to: usize) -> (u32, u32) {
        for (offset, c) in self.text[self.at..to].char_indices() {
            let next = self.at + offset + 1;
            match c {
                '\r' if self.text.as_bytes().get(next) == Some(&b'\n') => {}
                '\r' | '\n' => {
                    self.line += 1;
                    self.column = 1;
                }
                _ => self.column += 1,
            }
        }
        self.at = to;
        (self.line, self.column)
    }
}

/// The part of the first line around a match, and where the match is in it.
fn preview(text: &str, found: &Range<usize>) -> (String, Range<usize>) {
    let is_end = |c: char| c == '\n' || c == '\r';
    let mut start = found.start;
    let mut near = found.start;
    let mut has_start = true;
    for (count, (at, c)) in text[..found.start].char_indices().rev().enumerate() {
        if is_end(c) {
            break;
        }
        if count == LOOK_BACK {
            has_start = false;
            break;
        }
        start = at;
        if count < BEFORE {
            near = at;
        }
    }
    let indent = text[start..found.start].chars();
    let indent: usize = indent
        .take_while(|c| c.is_whitespace())
        .map(char::len_utf8)
        .sum();
    let first = start + indent;
    let (start, mut out) = if has_start && first >= near {
        (first, String::new())
    } else {
        (near, "…".to_owned())
    };
    let length: usize = text[start..]
        .chars()
        .take(PREVIEW)
        .take_while(|&c| !is_end(c))
        .map(char::len_utf8)
        .sum();
    let shift = |at: usize| at.min(start + length) - start + out.len();
    let range = shift(found.start)..shift(found.end);
    out.push_str(&text[start..start + length]);
    (out, range)
}

fn utf16(text: &str) -> u32 {
    text.encode_utf16().count() as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    fn query(text: &str) -> Query {
        Query::new(text, false, false, false).unwrap()
    }

    fn regex(text: &str) -> Query {
        Query::new(text, true, false, true).unwrap()
    }

    /// `line:column-line:column before[match]after`
    fn show(text: &str, query: &Query) -> Vec<String> {
        let found = search(text, query, None, 100);
        found
            .iter()
            .map(|found| {
                let units: Vec<_> = found.text.encode_utf16().collect();
                let part = |range: Range<u32>| {
                    String::from_utf16(&units[range.start as usize..range.end as usize]).unwrap()
                };
                format!(
                    "{}:{}-{}:{} {}[{}]{}",
                    found.line,
                    found.column,
                    found.end_line,
                    found.end_column,
                    part(0..found.start),
                    part(found.start..found.end),
                    part(found.end..units.len() as u32),
                )
            })
            .collect()
    }

    #[test]
    fn matches_have_their_place_and_line() {
        assert_eq!(
            show("one\n  é😀 two TWO\ntwo", &query("two")),
            [
                "2:6-2:9 é😀 [two] TWO",
                "2:10-2:13 é😀 two [TWO]",
                "3:1-3:4 [two]"
            ]
        );
        assert_eq!(
            show("\u{feff}a\r\n\tb\rb", &query("b")),
            ["2:2-2:3 [b]", "3:1-3:2 [b]"]
        );
    }

    #[test]
    fn a_match_over_several_lines_shows_the_first() {
        assert_eq!(
            show("let a = {\n}\nx", &regex(r"\{\s*\}")),
            ["1:9-2:2 let a = [{]"]
        );
        assert_eq!(show("    x", &query("  ")).len(), 2);
        assert_eq!(show("    x", &query("  "))[0], "1:1-1:3 [  ]  x");
    }

    #[test]
    fn long_lines_are_cut() {
        let text = format!("{}needle{}", "é".repeat(5000), "b".repeat(5000));
        let found = &search(&text, &query("needle"), None, 10)[0];
        assert_eq!(found.column, 5001);
        assert_eq!(
            found.text,
            format!("…{}needle{}", "é".repeat(40), "b".repeat(204))
        );
        assert_eq!((found.start, found.end), (41, 47));
        // Far from the start of the line, which is still near enough to see.
        let text = format!("{}needle", "a".repeat(100));
        let found = &search(&text, &query("needle"), None, 10)[0];
        assert_eq!(found.text, format!("…{}needle", "a".repeat(40)));
        let long = "x".repeat(1000);
        let found = &search(&long, &query(&long), None, 10)[0];
        assert_eq!((found.start, found.end), (0, 250));
    }

    #[test]
    fn empty_matches_are_left_out() {
        assert_eq!(show("a\n\nxa", &regex("x*")), ["3:1-3:2 [x]a"]);
        assert_eq!(replace("a", &regex("x*"), "b", &[]), ("a".into(), 0));
    }

    #[test]
    fn replacing_all_or_some() {
        let text = "a1 a2 a3";
        let query = regex(r"a(\d)");
        let found = search(text, &query, Some("$1!"), 2);
        assert_eq!(found.len(), 2);
        assert_eq!(found[1].replacement.as_deref(), Some("2!"));
        assert_eq!(replace(text, &query, "$1!", &[]), ("1! 2! 3!".into(), 3));
        assert_eq!(
            replace(text, &query, "$1!", &[0, 2]),
            ("1! a2 3!".into(), 2)
        );
        // Not a regular expression, so the dollar sign is meant.
        let plain = Query::new("a2", true, false, false).unwrap();
        assert_eq!(replace(text, &plain, "$1", &[]), ("a1 $1 a3".into(), 1));
    }

    #[test]
    fn replacing_keeps_the_mark_and_the_line_endings() {
        let (new, _) = replace("\u{feff}a, b\r\nc", &regex(", "), r"\n", &[]);
        assert_eq!(new, "\u{feff}a\r\nb\r\nc");
        assert_eq!(show("ab\r\nb\r\n", &regex("b$")).len(), 2);
    }

    #[test]
    fn whole_words() {
        let query = Query::new("one", false, true, false).unwrap();
        assert_eq!(
            show("one once oneé one", &query),
            [
                "1:1-1:4 [one] once oneé one",
                "1:15-1:18 one once oneé [one]"
            ]
        );
    }
}
