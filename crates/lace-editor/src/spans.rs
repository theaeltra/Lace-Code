use std::sync::Arc;

use crate::buffer::Splice;
use crate::highlight::Style;

/// Part of a line with one style. Columns are UTF-16 code units.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Span {
    pub start: u32,
    pub end: u32,
    pub style: Style,
}

type Line = Option<Arc<[Span]>>;

/// Styles by line. The highlighter fills it, and edits shift it so that colors
/// stay in place until the next parse is done.
#[derive(Clone, Debug, Default)]
pub(crate) struct Spans {
    lines: Vec<Line>,
}

impl Spans {
    pub fn new(line_count: usize) -> Self {
        Self {
            lines: vec![None; line_count],
        }
    }

    pub fn len(&self) -> usize {
        self.lines.len()
    }

    pub fn line(&self, line: usize) -> &[Span] {
        self.lines
            .get(line)
            .and_then(Option::as_deref)
            .unwrap_or_default()
    }

    pub fn set(&mut self, line: usize, spans: Vec<Span>) {
        self.lines[line] = (!spans.is_empty()).then(|| spans.into());
    }

    pub fn splice(&mut self, splice: &Splice) {
        let start = splice.start_column as u32;
        let old_end = splice.old_end_column as u32;
        let new_end = splice.new_end_column as u32;
        let one_line = splice.start_line == splice.new_end_line;

        let mut head = Vec::new();
        for span in self.line(splice.start_line) {
            if span.start < start {
                head.push(Span {
                    end: span.end.min(start),
                    ..*span
                });
            }
        }
        // Text typed at the end of a word most likely belongs to it.
        if one_line
            && let Some(last) = head.last_mut()
            && last.end == start
        {
            last.end = new_end;
        }
        let mut tail = Vec::new();
        for span in self.line(splice.old_end_line) {
            if span.end > old_end {
                tail.push(Span {
                    start: span.start.max(old_end) - old_end + new_end,
                    end: span.end - old_end + new_end,
                    style: span.style,
                });
            }
        }

        let line = |spans: Vec<Span>| (!spans.is_empty()).then(|| Arc::from(spans));
        let old = splice.start_line..splice.old_end_line + 1;
        if one_line {
            head.extend(tail);
            self.lines.splice(old, [line(head)]);
        } else {
            let between = splice.new_end_line - splice.start_line - 1;
            let new = [line(head)]
                .into_iter()
                .chain(std::iter::repeat_n(None, between))
                .chain([line(tail)]);
            self.lines.splice(old, new);
        }
    }
}
