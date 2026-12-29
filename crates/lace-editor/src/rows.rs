use std::ops::Range;

use crate::buffer::Buffer;
use crate::cells::{self, Kind, RowStart};
use crate::document::Selection;
use crate::folds::{self, Folds};
use crate::highlight::Style;
use crate::language::{Marked, Severity};
use crate::layout::Layout;
use crate::position::{CharPos, Utf16Pos};
use crate::spans::Spans;

/// Drawn in place of a control character.
const MARK: &str = "·";

/// Rows to draw, as flat arrays so they cross into Kotlin in one call.
///
/// Each row is seven numbers: line, flags, start and end of the composed text,
/// cells that indent guides may use, the number of marks, and the number of
/// runs. The marks follow, three numbers each: start, end, and what they mark.
/// Then the runs, six numbers each: x, width, start in `text`, length in
/// `text`, style, and kind. Horizontal values are cells and a missing range is
/// `-1, -1`. Text offsets are UTF-16.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Rows {
    pub text: String,
    pub data: Vec<i32>,
}

impl Rows {
    pub const ROW: usize = 7;
    pub const MARK: usize = 3;
    pub const RUN: usize = 6;

    /// Flags of a row.
    pub const FIRST: i32 = 1;
    pub const FOLDABLE: i32 = 2;
    pub const FOLDED: i32 = 4;
    pub const LAST: i32 = 8;
    /// How the line differs from the version it is compared with.
    pub const ADDED: i32 = 16;
    pub const CHANGED: i32 = 32;
    pub const REMOVED_ABOVE: i32 = 64;
    pub const REMOVED_BELOW: i32 = 128;

    /// What a mark is for.
    pub const SELECTION: i32 = 0;
    pub const MATCH: i32 = 1;
    pub const BRACKET: i32 = 2;
    pub const CURSOR: i32 = 3;
    /// What a language server found.
    pub const ERROR: i32 = 4;
    pub const WARNING: i32 = 5;
    pub const INFORMATION: i32 = 6;
    pub const HINT: i32 = 7;
    pub const UNUSED: i32 = 8;
}

/// What is drawn behind and around the text.
pub(crate) struct Marks<'a> {
    pub selection: Selection,
    /// Sorted, like the matches.
    pub others: &'a [Selection],
    pub composition: Option<&'a Range<CharPos>>,
    pub matches: &'a [Range<CharPos>],
    /// Sorted by their start. They can overlap.
    pub problems: &'a [Marked],
    pub changes: &'a [(usize, i32)],
    pub brackets: Option<(CharPos, CharPos)>,
}

/// A place on the grid, in rows from the top and cells from the left.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Place {
    pub row: usize,
    pub x: usize,
}

/// Translates between text and grid.
#[derive(Clone, Copy)]
pub(crate) struct Grid<'a> {
    pub buffer: &'a Buffer,
    pub layout: &'a Layout,
    pub folds: &'a Folds,
}

impl Grid<'_> {
    /// Folded text is at the end of the line that stands for it.
    pub fn locate(&self, pos: CharPos) -> Place {
        let own = self.buffer.line_of(pos);
        let line = self.folds.header_of(own);
        let pos = if line == own {
            pos
        } else {
            self.buffer.line_end(line)
        };
        let column = self.column(line, pos);
        let starts = self.layout.starts(self.buffer, line);
        let index = starts.partition_point(|start| start.column <= column) - 1;
        let text = self.buffer.line(line);
        Place {
            row: self.layout.first_row(line) + index,
            x: x_of(&text, &starts[index], self.layout.tab(), column),
        }
    }

    /// The position nearest to `x` cells, without leaving the row.
    pub fn hit(&self, row: usize, x: f32) -> CharPos {
        let (line, index) = self.layout.line_at(row);
        let starts = self.layout.starts(self.buffer, line);
        let start = &starts[index];
        let end = starts.get(index + 1).map(|next| next.column);
        let text = self.buffer.line(line);
        let mut column = start.column;
        for cell in cells::cells_from(&text, start, self.layout.tab()) {
            let left = (start.indent + cell.x - start.x) as f32;
            let next = cell.column + cell.utf16_len();
            if x < left + cell.width as f32 / 2.0 || end == Some(next) {
                break;
            }
            column = next;
        }
        self.at(line, column)
    }

    pub fn row_start(&self, row: usize) -> CharPos {
        let (line, index) = self.layout.line_at(row);
        self.at(line, self.layout.starts(self.buffer, line)[index].column)
    }

    fn column(&self, line: usize, pos: CharPos) -> usize {
        let start = self.buffer.line_start(line);
        self.buffer.to_utf16(pos).0 - self.buffer.to_utf16(start).0
    }

    fn at(&self, line: usize, column: usize) -> CharPos {
        let start = self.buffer.to_utf16(self.buffer.line_start(line));
        self.buffer.at_utf16(Utf16Pos(start.0 + column))
    }

    /// `window` is the range of cells on screen.
    pub fn rows(
        &self,
        rows: Range<usize>,
        window: Range<usize>,
        spans: &Spans,
        marks: &Marks,
    ) -> Rows {
        let mut out = Writer::default();
        let rows = rows.start..rows.end.min(self.layout.row_count());
        if rows.is_empty() {
            return out.rows;
        }
        let tab = self.layout.tab();
        let (mut line, mut index) = self.layout.line_at(rows.start);
        let mut left = rows.len();
        while left > 0 {
            let text = self.buffer.line(line);
            let starts = self.layout.starts(self.buffer, line);
            let composed = marks
                .composition
                .and_then(|range| self.columns(line, range));
            let guides = folds::guides(self.buffer, line, tab);
            let folded = self.folds.is_folded(line);
            let foldable = folded || folds::can_fold(self.buffer, line, tab);
            let changed = marks
                .changes
                .binary_search_by_key(&line, |change| change.0)
                .map_or(0, |at| marks.changes[at].1);
            for i in index..starts.len().min(index + left) {
                let start = &starts[i];
                let end = starts.get(i + 1).map_or(usize::MAX, |next| next.column);
                let mut flags = 0;
                for (is_set, flag) in [
                    (i == 0, Rows::FIRST),
                    (foldable, Rows::FOLDABLE),
                    (folded, Rows::FOLDED),
                    (i + 1 == starts.len(), Rows::LAST),
                    (changed & Rows::ADDED != 0, Rows::ADDED),
                    (changed & Rows::CHANGED != 0, Rows::CHANGED),
                    (
                        i == 0 && changed & Rows::REMOVED_ABOVE != 0,
                        Rows::REMOVED_ABOVE,
                    ),
                    (
                        i + 1 == starts.len() && changed & Rows::REMOVED_BELOW != 0,
                        Rows::REMOVED_BELOW,
                    ),
                ] {
                    flags |= if is_set { flag } else { 0 };
                }
                let guides = if i == 0 {
                    guides
                } else {
                    guides.min(start.indent)
                };
                let part = self.part(&text, start, end, composed.as_ref());
                let row = out.row(line, flags, part, guides);
                let place = RowPlace {
                    line,
                    text: &text,
                    start,
                    end,
                };
                self.marks(&mut out, row, &place, &window, marks);
                out.runs(
                    row,
                    cells::cells_from(&text, start, tab).take_while(|cell| cell.column < end),
                    start,
                    &window,
                    spans.line(line),
                );
                left -= 1;
            }
            line = self.folds.next_visible(line + 1);
            index = 0;
        }
        out.rows
    }

    fn marks(
        &self,
        out: &mut Writer,
        row: usize,
        place: &RowPlace,
        window: &Range<usize>,
        marks: &Marks,
    ) {
        let &RowPlace {
            line,
            text,
            start,
            end,
        } = place;
        let tab = self.layout.tab();
        let line_end = self.buffer.line_end(line);
        let from = self.at(line, start.column);
        let to = match end {
            usize::MAX => line_end,
            end => self.at(line, end),
        };
        // Only what is on screen of a long row.
        let seen = |x| {
            cells::cells_from(text, start, tab)
                .take_while(|cell| cell.column < end)
                .find(|cell| start.indent + cell.x + cell.width - start.x > x)
                .map(|cell| self.at(line, cell.column))
        };
        let from = match window.start {
            0 => from,
            x => seen(x).unwrap_or(to),
        };
        let to = match window.end {
            usize::MAX => to,
            x => seen(x).unwrap_or(to),
        };

        let mut add = |range: &Range<CharPos>, kind: i32| {
            if range.end < from || range.start > to {
                return;
            }
            let columns = self.columns(line, range);
            let [x0, x1] = self.part(text, start, end, columns.as_ref());
            if x0 >= 0 {
                out.mark(row, [x0, x1, kind]);
            }
        };
        let last = marks
            .problems
            .partition_point(|problem| problem.range.start <= to);
        for problem in &marks.problems[..last] {
            if problem.range.end > from {
                let kind = match problem.severity {
                    Severity::Error => Rows::ERROR,
                    Severity::Warning => Rows::WARNING,
                    Severity::Information => Rows::INFORMATION,
                    Severity::Hint => Rows::HINT,
                    Severity::Unused => Rows::UNUSED,
                };
                add(&problem.range, kind);
            }
        }
        let first = marks.matches.partition_point(|found| found.end <= from);
        for found in &marks.matches[first..] {
            if found.start > to {
                break;
            }
            add(found, Rows::MATCH);
        }
        add(&marks.selection.range(), Rows::SELECTION);
        let first = marks
            .others
            .partition_point(|other| other.range().end < from);
        let others = marks.others[first..]
            .iter()
            .take_while(|other| other.range().start <= to);
        for other in others.clone() {
            add(&other.range(), Rows::SELECTION);
        }
        if let Some((open, close)) = marks.brackets {
            for pos in [open, close] {
                add(&(pos..CharPos(pos.0 + 1)), Rows::BRACKET);
            }
        }
        for other in others {
            let head = other.head;
            let is_here = head >= from && (head < to || head == to && end == usize::MAX);
            if is_here {
                let x = x_of(text, start, tab, self.column(line, head)) as i32;
                out.mark(row, [x, x, Rows::CURSOR]);
            }
        }
    }
    /// The part of a range on this line. `usize::MAX` means it goes on to the
    /// next line.
    fn columns(&self, line: usize, range: &Range<CharPos>) -> Option<Range<usize>> {
        let (start, end) = (self.buffer.line_start(line), self.buffer.line_end(line));
        if range.is_empty() || range.start > end || range.end <= start {
            return None;
        }
        let from = self.column(line, range.start.max(start));
        let to = if range.end > end {
            usize::MAX
        } else {
            self.column(line, range.end)
        };
        Some(from..to)
    }

    fn part(
        &self,
        text: &str,
        start: &RowStart,
        end: usize,
        columns: Option<&Range<usize>>,
    ) -> [i32; 2] {
        let Some(columns) = columns else {
            return [-1, -1];
        };
        let from = columns.start.max(start.column);
        let to = columns.end.min(end);
        if from >= to && columns.end != usize::MAX || from >= end {
            return [-1, -1];
        }
        let x = |column| x_of(text, start, self.layout.tab(), column) as i32;
        // A selected newline shows as one more cell.
        let newline = i32::from(columns.end == usize::MAX && end == usize::MAX);
        [x(from), x(to) + newline]
    }
}

/// Where a column of the line is drawn. Columns past the row give its end.
fn x_of(text: &str, start: &RowStart, tab: usize, column: usize) -> usize {
    let mut x = start.x;
    for cell in cells::cells_from(text, start, tab) {
        if cell.column + cell.utf16_len() > column {
            break;
        }
        x = cell.x + cell.width;
    }
    start.indent + x - start.x
}

struct RowPlace<'a> {
    line: usize,
    text: &'a str,
    start: &'a RowStart,
    /// Column where the next row starts, or `usize::MAX` in the last one.
    end: usize,
}

#[derive(Default)]
struct Writer {
    rows: Rows,
    /// Length of `rows.text` in UTF-16.
    len: usize,
}

impl Writer {
    /// Returns where the row begins in the data.
    fn row(&mut self, line: usize, flags: i32, composed: [i32; 2], guides: usize) -> usize {
        let data = &mut self.rows.data;
        let row = data.len();
        data.extend([line as i32, flags]);
        data.extend(composed);
        data.extend([guides as i32, 0, 0]);
        row
    }

    /// All marks of a row come before its runs.
    fn mark(&mut self, row: usize, mark: [i32; Rows::MARK]) {
        self.rows.data.extend(mark);
        self.rows.data[row + 5] += 1;
    }

    fn runs<'a>(
        &mut self,
        row: usize,
        cells: impl Iterator<Item = cells::Cell<'a>>,
        start: &RowStart,
        window: &Range<usize>,
        spans: &[crate::spans::Span],
    ) {
        let mut next_span = spans.partition_point(|span| span.end as usize <= start.column);
        let mut open: Option<(Style, Kind)> = None;
        for cell in cells {
            let x = start.indent + cell.x - start.x;
            if x >= window.end {
                break;
            }
            while spans
                .get(next_span)
                .is_some_and(|span| span.end as usize <= cell.column)
            {
                next_span += 1;
            }
            if x + cell.width <= window.start || cell.kind == Kind::Tab {
                open = None;
                continue;
            }
            let style = match spans.get(next_span) {
                _ if cell.kind == Kind::Hidden => Style::Hidden,
                Some(span) if span.start as usize <= cell.column => span.style,
                _ => Style::Plain,
            };
            let (text, len) = match cell.kind {
                Kind::Hidden => (MARK, 1),
                _ => (cell.text, cell.utf16_len()),
            };
            let joins = matches!(cell.kind, Kind::Plain | Kind::Shaped);
            if joins && open == Some((style, cell.kind)) {
                let run = self.rows.data.len() - Rows::RUN;
                self.rows.data[run + 1] += cell.width as i32;
                self.rows.data[run + 3] += len as i32;
            } else {
                self.rows.data.extend([
                    x as i32,
                    cell.width as i32,
                    self.len as i32,
                    len as i32,
                    style as i32,
                    cell.kind as i32,
                ]);
                self.rows.data[row + 6] += 1;
                open = joins.then_some((style, cell.kind));
            }
            self.rows.text.push_str(text);
            self.len += len;
        }
    }
}
