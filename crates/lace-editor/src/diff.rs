//! Compares two texts line by line, for showing them together.

use std::borrow::Cow;
use std::collections::HashMap;
use std::ops::Range;
use std::time::{Duration, Instant};

use similar::{Algorithm, DiffTag, capture_diff_slices_deadline};
use unicode_segmentation::UnicodeSegmentation;

use crate::buffer::{Buffer, NotUtf8};
use crate::cells::{Kind, cells};
use crate::document::{Change, Cursors, Document, Selection};
use crate::highlight::{self, Language};
use crate::history::EditKind;
use crate::lines::mapped;
use crate::position::CharPos;
use crate::spans::{Span, Spans};

/// After this time the rest is reported as one large change.
const PATIENCE: Duration = Duration::from_secs(2);
/// Changed words are not looked for in longer lines or larger changes.
const MAX_WORDS_LINE: usize = 1_000;
const MAX_WORDS_CHANGE: usize = 200;
/// Longer lines are cut for display. In UTF-16 code units.
const MAX_SHOWN: usize = 2_000;

/// Two texts as one list of lines. `data` begins with the number of changes.
/// Each has `CHANGE` numbers: first and last (exclusive) line in the old text,
/// then in the new one, from 0. The lines follow, each with `LINE` numbers:
/// kind (0 same, 1 removed, 2 added), line in the old and in the new text (from
/// 1, 0 for none), change (-1 for none), length of its text, number of runs,
/// number of marks. After them come its runs (start, length, style) and marks
/// of changed words (start, length). Lengths are UTF-16 code units.
#[derive(Debug, PartialEq, Eq)]
pub struct Diff {
    /// The texts of all lines, one directly after the other. Tabs are spaces
    /// here, and hidden characters are visible marks.
    pub text: String,
    pub data: Vec<i32>,
}

struct Side<'a> {
    lines: Vec<Cow<'a, str>>,
    spans: Option<Spans>,
}

impl<'a> Side<'a> {
    fn new(buffer: &'a Buffer, language: Option<Language>) -> Self {
        Self {
            lines: (0..buffer.line_count())
                .map(|line| buffer.line(line))
                .collect(),
            spans: language.and_then(|language| highlight::paint_all(buffer.text(), language)),
        }
    }
}

impl Diff {
    pub const CHANGE: usize = 4;
    pub const LINE: usize = 7;

    /// Takes time for large texts.
    pub fn new(
        old: &[u8],
        new: &[u8],
        language: Option<Language>,
        tab: usize,
    ) -> Result<Self, NotUtf8> {
        let (old, new) = (Buffer::from_bytes(old)?, Buffer::from_bytes(new)?);
        let (old, new) = (Side::new(&old, language), Side::new(&new, language));
        let changes = changes(&old.lines, &new.lines);

        let mut diff = Self {
            text: String::new(),
            data: vec![changes.len() as i32],
        };
        for (old, new) in &changes {
            let lines = [old.start, old.end, new.start, new.end];
            diff.data.extend(lines.map(|line| line as i32));
        }
        let mut next = 0;
        let mut shown = 0;
        for (index, (removed, added)) in changes.iter().enumerate() {
            diff.same(&old, &new, next..removed.start, shown, tab);
            let (old_marks, new_marks) =
                words(&old.lines[removed.clone()], &new.lines[added.clone()]);
            for (line, marks) in removed.clone().zip(old_marks) {
                let numbers = [1, line as i32 + 1, 0, index as i32];
                diff.line(numbers, &old, line, &marks, tab);
            }
            for (line, marks) in added.clone().zip(new_marks) {
                let numbers = [2, 0, line as i32 + 1, index as i32];
                diff.line(numbers, &new, line, &marks, tab);
            }
            (next, shown) = (removed.end, added.end);
        }
        diff.same(&old, &new, next..old.lines.len(), shown, tab);
        Ok(diff)
    }

    fn same(&mut self, old: &Side, new: &Side, lines: Range<usize>, shown: usize, tab: usize) {
        debug_assert!(lines.end <= old.lines.len());
        for (line, shown) in lines.zip(shown..) {
            let numbers = [0, line as i32 + 1, shown as i32 + 1, -1];
            self.line(numbers, new, shown, &[], tab);
        }
    }

    fn line(
        &mut self,
        numbers: [i32; 4],
        side: &Side,
        line: usize,
        marks: &[Range<usize>],
        tab: usize,
    ) {
        // The place in the shown text of every code unit of the line.
        let mut places = Vec::new();
        let mut len = 0;
        for cell in cells(&side.lines[line], tab) {
            places.extend(std::iter::repeat_n(len, cell.utf16_len()));
            if len >= MAX_SHOWN {
                self.text.push('…');
                len += 1;
                break;
            }
            match cell.kind {
                Kind::Tab => {
                    self.text.extend(std::iter::repeat_n(' ', cell.width));
                    len += cell.width;
                }
                Kind::Hidden => {
                    self.text.push('·');
                    len += 1;
                }
                Kind::Plain | Kind::Single | Kind::Shaped => {
                    self.text.push_str(cell.text);
                    len += cell.utf16_len();
                }
            }
        }
        let place = |column: usize| places.get(column).copied().unwrap_or(len);
        let part = |start: usize, end: usize| {
            let start = place(start);
            let len = place(end) - start;
            (len > 0).then_some([start as i32, len as i32])
        };

        let spans: &[Span] = side.spans.as_ref().map_or(&[], |spans| spans.line(line));
        let runs: Vec<_> = spans
            .iter()
            .filter_map(|span| {
                let [start, len] = part(span.start as usize, span.end as usize)?;
                Some([start, len, span.style as i32])
            })
            .collect();
        let marks: Vec<_> = marks
            .iter()
            .filter_map(|mark| part(mark.start, mark.end))
            .collect();
        self.data.extend(numbers);
        self.data
            .extend([len as i32, runs.len() as i32, marks.len() as i32]);
        self.data.extend(runs.iter().flatten());
        self.data.extend(marks.iter().flatten());
    }
}

/// The lines that differ, in the old and in the new text.
pub(crate) fn changes(old: &[Cow<str>], new: &[Cow<str>]) -> Vec<(Range<usize>, Range<usize>)> {
    let mut numbers = HashMap::new();
    let mut number = |line: &str| {
        let next = numbers.len();
        *numbers.entry(line.to_owned()).or_insert(next)
    };
    let old: Vec<usize> = old.iter().map(|line| number(line)).collect();
    let new: Vec<usize> = new.iter().map(|line| number(line)).collect();
    let deadline = Some(Instant::now() + PATIENCE);
    let mut changes: Vec<(Range<usize>, Range<usize>)> = Vec::new();
    for op in capture_diff_slices_deadline(Algorithm::Histogram, &old, &new, deadline) {
        let (tag, old, new) = op.as_tag_tuple();
        if tag == DiffTag::Equal {
            continue;
        }
        match changes.last_mut() {
            Some(last) if last.0.end == old.start && last.1.end == new.start => {
                last.0.end = old.end;
                last.1.end = new.end;
            }
            _ => changes.push((old, new)),
        }
    }
    changes
}

type Marks = Vec<Vec<Range<usize>>>;

/// The words that differ, by line. The first removed line is compared with the
/// first added one, and so on.
fn words(old: &[Cow<str>], new: &[Cow<str>]) -> (Marks, Marks) {
    let mut marks = (vec![Vec::new(); old.len()], vec![Vec::new(); new.len()]);
    if old.len().max(new.len()) > MAX_WORDS_CHANGE {
        return marks;
    }
    for (index, (old, new)) in old.iter().zip(new).enumerate() {
        if old.len().max(new.len()) <= MAX_WORDS_LINE {
            (marks.0[index], marks.1[index]) = line_words(old, new);
        }
    }
    marks
}

fn line_words(old: &str, new: &str) -> (Vec<Range<usize>>, Vec<Range<usize>>) {
    let old: Vec<&str> = old.split_word_bounds().collect();
    let new: Vec<&str> = new.split_word_bounds().collect();
    let mut marks = (Vec::new(), Vec::new());
    let mut columns = (0, 0);
    let mut same = 0;
    for op in capture_diff_slices_deadline(Algorithm::Myers, &old, &new, None) {
        let (tag, old_words, new_words) = op.as_tag_tuple();
        let ends = (
            columns.0 + utf16_len(&old[old_words]),
            columns.1 + utf16_len(&new[new_words.clone()]),
        );
        if tag == DiffTag::Equal {
            let blank = |word: &&&str| word.trim().is_empty();
            same += new[new_words].iter().filter(|word| !blank(word)).count();
        } else {
            mark(&mut marks.0, columns.0..ends.0);
            mark(&mut marks.1, columns.1..ends.1);
        }
        columns = ends;
    }
    // Lines with little in common are easier to read without marks.
    let count = |words: &[&str]| words.iter().filter(|word| !word.trim().is_empty()).count();
    if same * 2 < count(&old).max(count(&new)) {
        return Default::default();
    }
    marks
}

fn mark(marks: &mut Vec<Range<usize>>, range: Range<usize>) {
    if range.is_empty() {
        return;
    }
    match marks.last_mut() {
        Some(last) if last.end == range.start => last.end = range.end,
        _ => marks.push(range),
    }
}

fn utf16_len(words: &[&str]) -> usize {
    words.iter().map(|word| word.encode_utf16().count()).sum()
}

impl Document {
    /// Replaces whole lines by lines of another text, in one undo step. Lines
    /// are counted from 0, as in `Diff`.
    pub fn take_lines(
        &mut self,
        lines: Range<usize>,
        source: &[u8],
        from: Range<usize>,
    ) -> Result<(), NotUtf8> {
        let source = Buffer::from_bytes(source)?;
        let count = self.buffer.line_count();
        let end = lines.end.min(count);
        let start = lines.start.min(end);
        let from = from.start..from.end.min(source.line_count());
        let taken: Vec<_> = from.clone().map(|line| source.line(line)).collect();
        let mut insert = taken.join("\n");
        let buffer = &self.buffer;
        let range = if from.is_empty() {
            if start == end {
                return Ok(());
            }
            if end < count {
                buffer.line_start(start)..buffer.line_start(end)
            } else if start > 0 {
                buffer.line_end(start - 1)..buffer.len()
            } else {
                CharPos(0)..buffer.len()
            }
        } else if start < end {
            buffer.line_start(start)..buffer.line_end(end - 1)
        } else if start < count {
            insert.push('\n');
            buffer.line_start(start)..buffer.line_start(start)
        } else {
            insert.insert(0, '\n');
            buffer.len()..buffer.len()
        };
        let changes = vec![Change { range, insert }];
        self.end_composition();
        self.seal();
        let head = mapped(&changes, self.selection.head, |_| true);
        self.apply(
            changes,
            EditKind::Single,
            Cursors::one(Selection::caret(head)),
        );
        self.matches.clear();
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::highlight::Style;

    struct Line {
        numbers: [i32; 4],
        text: String,
        runs: Vec<(String, i32)>,
        marks: Vec<String>,
    }

    fn part(text: &[u16], start: i32, len: i32) -> String {
        String::from_utf16(&text[start as usize..(start + len) as usize]).unwrap()
    }

    fn lines(diff: &Diff) -> Vec<Line> {
        let text: Vec<u16> = diff.text.encode_utf16().collect();
        let mut text = text.as_slice();
        let mut data = &diff.data[1 + diff.data[0] as usize * Diff::CHANGE..];
        let mut lines = Vec::new();
        while !data.is_empty() {
            let (head, rest) = data.split_at(Diff::LINE);
            let (line, rest_text) = text.split_at(head[4] as usize);
            let (runs, rest) = rest.split_at(head[5] as usize * 3);
            let (marks, rest) = rest.split_at(head[6] as usize * 2);
            lines.push(Line {
                numbers: head[..4].try_into().unwrap(),
                text: String::from_utf16(line).unwrap(),
                runs: runs
                    .chunks(3)
                    .map(|run| (part(line, run[0], run[1]), run[2]))
                    .collect(),
                marks: marks
                    .chunks(2)
                    .map(|mark| part(line, mark[0], mark[1]))
                    .collect(),
            });
            (data, text) = (rest, rest_text);
        }
        assert!(text.is_empty());
        lines
    }

    fn diff(old: &str, new: &str) -> Diff {
        Diff::new(old.as_bytes(), new.as_bytes(), None, 4).unwrap()
    }

    /// `-1  a` and so on, with the changed words of each line behind it.
    fn shown(old: &str, new: &str) -> Vec<String> {
        lines(&diff(old, new))
            .iter()
            .map(|line| {
                let [kind, old, new, change] = line.numbers;
                let sign = [" ", "-", "+"][kind as usize];
                assert_eq!(change >= 0, kind != 0);
                let marks: String = line.marks.iter().map(|mark| format!(" [{mark}]")).collect();
                format!("{sign}{old},{new} {}{marks}", line.text)
            })
            .collect()
    }

    #[test]
    fn lines_have_numbers_in_both_texts() {
        assert_eq!(
            shown("a\nb\nc\nd", "a\nx\ny\nc\nd\ne"),
            [
                " 1,1 a", "-2,0 b", "+0,2 x", "+0,3 y", " 3,4 c", " 4,5 d", "+0,6 e"
            ]
        );
        let diff = diff("a\nb\nc\nd", "a\nx\ny\nc\nd\ne");
        assert_eq!(diff.data[..9], [2, 1, 2, 1, 3, 4, 4, 5, 6]);
    }

    #[test]
    fn equal_texts_have_no_changes() {
        assert_eq!(diff("a\nb\n", "a\nb\n").data[0], 0);
        assert_eq!(diff("", "").data[0], 0);
        // Line endings are not part of the lines.
        assert_eq!(diff("a\r\nb\r\n", "a\nb\n").data[0], 0);
    }

    #[test]
    fn a_final_newline_is_a_change() {
        assert_eq!(shown("a", "a\n"), [" 1,1 a", "+0,2 "]);
    }

    #[test]
    fn changed_words_are_marked() {
        assert_eq!(
            shown("let a = call(1, b);", "let abc = call(1, b, 😀);"),
            [
                "-1,0 let a = call(1, b); [a]",
                "+0,1 let abc = call(1, b, 😀); [abc] [, 😀]"
            ]
        );
        // Nothing in common.
        assert_eq!(shown("one two", "x + y"), ["-1,0 one two", "+0,1 x + y"]);
    }

    #[test]
    fn tabs_and_hidden_characters_are_shown() {
        assert_eq!(
            shown("\tlet a\tb c d", "\tlet a\tb c\u{200B} e"),
            [
                "-1,0     let a   b c d [d]",
                "+0,1     let a   b c· e [·] [e]"
            ]
        );
    }

    #[test]
    fn long_lines_are_cut() {
        let old = "a".repeat(5_000);
        let lines = lines(&diff(&old, "b"));
        assert_eq!(lines[0].text.chars().count(), MAX_SHOWN + 1);
    }

    #[test]
    fn lines_have_the_colors_of_their_text() {
        let old = b"/*\nold\n*/\nfn a() {}";
        let new = b"/*\nnew\n*/\n\tfn a() {}";
        let diff = Diff::new(old, new, Some(Language::Rust), 4).unwrap();
        let lines = lines(&diff);
        assert_eq!(lines[1].runs, [("old".into(), Style::Comment as i32)]);
        assert_eq!(lines[2].runs, [("new".into(), Style::Comment as i32)]);
        let last = lines.last().unwrap();
        assert_eq!(last.text, "    fn a() {}");
        assert_eq!(last.runs[0], ("fn".into(), Style::Keyword as i32));
    }

    #[test]
    fn other_encodings_are_refused() {
        assert_eq!(Diff::new(b"\xFF", b"a", None, 4), Err(NotUtf8));
        let (mut document, _) = Document::open(b"a", None, 4).unwrap();
        assert_eq!(document.take_lines(0..1, b"\xFF", 0..1), Err(NotUtf8));
    }

    #[test]
    fn taking_every_change_gives_the_other_text() {
        let mut random = fastrand::Rng::with_seed(7);
        for _ in 0..400 {
            let mut text = || {
                let count = random.usize(0..8);
                let lines: Vec<_> = (0..count)
                    .map(|_| ["", "a", "b", "c"][random.usize(0..4)])
                    .collect();
                lines.join("\n")
            };
            let (old, new) = (text(), text());
            let (mut document, _) = Document::open(old.as_bytes(), None, 4).unwrap();
            let changes = diff(&old, &new);
            let count = changes.data[0] as usize;
            let changes = changes.data[1..=count * Diff::CHANGE].chunks(Diff::CHANGE);
            for change in changes.rev() {
                let line = |index: usize| change[index] as usize;
                document
                    .take_lines(line(0)..line(1), new.as_bytes(), line(2)..line(3))
                    .unwrap();
            }
            let taken = String::from_utf8(document.snapshot().to_bytes()).unwrap();
            assert_eq!(taken, new, "from {old:?}");
            for _ in 0..count {
                assert!(document.undo());
            }
            assert_eq!(document.snapshot().to_bytes(), old.as_bytes());
        }
    }
}
