use std::ops::Range;

use crate::buffer::Buffer;
use crate::cells::{self, Kind, RowStart};
use crate::document::Selection;
use crate::highlight::Style;
use crate::layout::Layout;
use crate::position::{CharPos, Utf16Pos};
use crate::spans::Spans;

/// Drawn in place of a control character.
const MARK: &str = "·";

/// Rows to draw, as flat arrays so they cross into Kotlin in one call.
///
/// Each row is seven numbers: line, 1 if it is the line's first row, start and
/// end of the selection, start and end of the composed text, and the number of
/// runs. The runs follow, six numbers each: x, width, start in `text`, length
/// in `text`, style, and kind. Horizontal values are cells and a missing range
/// is `-1, -1`. Text offsets are UTF-16.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Rows {
    pub text: String,
    pub data: Vec<i32>,
}

impl Rows {
    pub const ROW: usize = 7;
    pub const RUN: usize = 6;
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
}

impl Grid<'_> {
    pub fn locate(&self, pos: CharPos) -> Place {
        let line = self.buffer.line_of(pos);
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
        selection: Selection,
        composition: Option<&Range<CharPos>>,
    ) -> Rows {
        let mut out = Writer::default();
        let rows = rows.start..rows.end.min(self.layout.row_count());
        if rows.is_empty() {
            return out.rows;
        }
        let (mut line, mut index) = self.layout.line_at(rows.start);
        let mut left = rows.len();
        while left > 0 {
            let text = self.buffer.line(line);
            let starts = self.layout.starts(self.buffer, line);
            let selected = self.columns(line, &selection.range());
            let composed = composition.and_then(|range| self.columns(line, range));
            for i in index..starts.len().min(index + left) {
                let start = &starts[i];
                let end = starts.get(i + 1).map_or(usize::MAX, |next| next.column);
                let part =
                    |columns: Option<Range<usize>>| self.part(&text, start, end, columns.as_ref());
                out.row(line, i == 0, part(selected.clone()), part(composed.clone()));
                out.runs(
                    cells::cells_from(&text, start, self.layout.tab())
                        .take_while(|cell| cell.column < end),
                    start,
                    &window,
                    spans.line(line),
                );
                left -= 1;
            }
            line += 1;
            index = 0;
        }
        out.rows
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

#[derive(Default)]
struct Writer {
    rows: Rows,
    /// Length of `rows.text` in UTF-16.
    len: usize,
}

impl Writer {
    fn row(&mut self, line: usize, first: bool, selected: [i32; 2], composed: [i32; 2]) {
        let data = &mut self.rows.data;
        data.extend([line as i32, i32::from(first)]);
        data.extend(selected);
        data.extend(composed);
        data.push(0);
    }

    fn runs<'a>(
        &mut self,
        cells: impl Iterator<Item = cells::Cell<'a>>,
        start: &RowStart,
        window: &Range<usize>,
        spans: &[crate::spans::Span],
    ) {
        let count = self.rows.data.len() - 1;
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
                self.rows.data[count] += 1;
                open = joins.then_some((style, cell.kind));
            }
            self.rows.text.push_str(text);
            self.len += len;
        }
    }
}
