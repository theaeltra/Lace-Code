use std::ops::Range;

use crate::buffer::{Buffer, Splice};
use crate::document::{Document, Selection};
use crate::indent::depth;

/// Folded parts of the text. The header line stays visible.
#[derive(Default)]
pub(crate) struct Folds {
    /// Header and last hidden line, sorted.
    ranges: Vec<(usize, usize)>,
    /// Hidden lines, joined and sorted.
    hidden: Vec<Range<usize>>,
}

impl Folds {
    pub fn is_empty(&self) -> bool {
        self.ranges.is_empty()
    }

    pub fn is_folded(&self, header: usize) -> bool {
        self.last(header).is_some()
    }

    /// The last hidden line below a header.
    pub fn last(&self, header: usize) -> Option<usize> {
        let index = self.ranges.binary_search_by_key(&header, |fold| fold.0);
        index.ok().map(|index| self.ranges[index].1)
    }

    pub fn hides(&self, line: usize) -> bool {
        self.around(line).is_some()
    }

    fn around(&self, line: usize) -> Option<&Range<usize>> {
        let index = self.hidden.partition_point(|range| range.end <= line);
        self.hidden.get(index).filter(|range| range.start <= line)
    }

    /// The line itself, or the header that stands for it.
    pub fn header_of(&self, line: usize) -> usize {
        self.around(line).map_or(line, |range| range.start - 1)
    }

    /// The line itself, or the first visible one below it. It may be outside
    /// the text.
    pub fn next_visible(&self, line: usize) -> usize {
        self.around(line).map_or(line, |range| range.end)
    }

    pub fn hidden(&self) -> &[Range<usize>] {
        &self.hidden
    }

    pub fn add(&mut self, folds: impl IntoIterator<Item = (usize, usize)>) {
        self.ranges.extend(folds);
        self.ranges.sort_unstable();
        self.ranges.dedup_by_key(|fold| fold.0);
        self.join();
    }

    /// Opens a fold and returns the lines whose rows may have changed.
    pub fn unfold(&mut self, header: usize) -> Option<Range<usize>> {
        self.open(|fold| fold.0 == header)
    }

    /// Opens every fold that hides the line.
    pub fn reveal(&mut self, line: usize) -> Option<Range<usize>> {
        self.open(|fold| fold.0 < line && line <= fold.1)
    }

    pub fn clear(&mut self) -> Option<Range<usize>> {
        self.open(|_| true)
    }

    fn open(&mut self, wanted: impl Fn(&(usize, usize)) -> bool) -> Option<Range<usize>> {
        let mut lines: Option<Range<usize>> = None;
        self.ranges.retain(|fold| {
            let opens = wanted(fold);
            if opens {
                let old = lines.take().unwrap_or(fold.0..fold.1 + 1);
                lines = Some(old.start.min(fold.0)..old.end.max(fold.1 + 1));
            }
            !opens
        });
        if lines.is_some() {
            self.join();
        }
        lines
    }

    fn join(&mut self) {
        self.hidden.clear();
        for &(header, last) in &self.ranges {
            match self.hidden.last_mut() {
                // A fold right below hidden lines keeps its own header.
                Some(range) if header < range.end => range.end = range.end.max(last + 1),
                _ => self.hidden.push(header + 1..last + 1),
            }
        }
    }

    /// Follows an edit. Folds it reaches into are opened. Returns the lines,
    /// after the edit, whose rows may have changed.
    pub fn splice(&mut self, splice: &Splice) -> Option<Range<usize>> {
        if self.ranges.is_empty() {
            return None;
        }
        let (start, old_end, new_end) =
            (splice.start_line, splice.old_end_line, splice.new_end_line);
        let whole_lines =
            splice.start_column == 0 && splice.old_end_column == 0 && splice.new_end_column == 0;
        let in_line = start == old_end && start == new_end;
        let moved = |line: usize| line - old_end + new_end;

        let mut opened: Option<Range<usize>> = None;
        self.ranges.retain_mut(|(header, last)| {
            if *last < start || *header == start && in_line {
                return true;
            }
            if *header > old_end || *header == old_end && whole_lines {
                (*header, *last) = (moved(*header), moved(*last));
                return true;
            }
            let end = if *last >= old_end {
                moved(*last)
            } else {
                new_end
            };
            let from = start.min(*header);
            let old = opened.take().unwrap_or(from..end + 1);
            opened = Some(old.start.min(from)..old.end.max(end + 1));
            false
        });
        self.join();
        opened
    }
}

/// Folding by indent.
impl Document {
    pub fn toggle_fold(&mut self, line: usize) {
        if self.folds.is_folded(line) {
            let opened = self.folds.unfold(line);
            self.show_lines(opened);
        } else if let Some(last) = end(&self.buffer, line, self.layout.tab()) {
            self.fold(vec![(line, last)]);
        }
    }

    /// Folds the innermost open part around each cursor.
    pub fn fold_at_cursor(&mut self) {
        let mut folds: Vec<_> = self
            .all()
            .filter_map(|cursor| self.part_around(self.buffer.line_of(cursor.head)))
            .collect();
        folds.sort_unstable();
        folds.dedup();
        self.fold(folds);
    }

    fn part_around(&self, line: usize) -> Option<(usize, usize)> {
        let tab = self.layout.tab();
        if !self.folds.is_folded(line)
            && let Some(last) = end(&self.buffer, line, tab)
        {
            return Some((line, last));
        }
        let own = (0..=line)
            .rev()
            .find_map(|line| depth(&self.buffer, line, tab))?;
        let header = (0..line)
            .rev()
            .find(|&line| depth(&self.buffer, line, tab).is_some_and(|depth| depth < own))?;
        Some((header, end(&self.buffer, header, tab)?))
    }

    pub fn unfold_at_cursor(&mut self) {
        let lines: Vec<_> = self
            .all()
            .map(|cursor| self.buffer.line_of(cursor.head))
            .collect();
        for line in lines {
            let opened = self.folds.unfold(line);
            self.show_lines(opened);
        }
    }

    pub fn fold_all(&mut self) {
        self.fold(all(&self.buffer, self.layout.tab()));
    }

    pub fn unfold_all(&mut self) {
        let opened = self.folds.clear();
        self.show_lines(opened);
    }

    /// Cursors in the hidden part go to the end of the line that stays.
    fn fold(&mut self, folds: Vec<(usize, usize)>) {
        let first = folds.iter().map(|fold| fold.0).min();
        let last = folds.iter().map(|fold| fold.1).max();
        let (Some(first), Some(last)) = (first, last) else {
            return;
        };
        self.folds.add(folds);
        self.show_lines(Some(first..last + 1));
        let visible = |pos| {
            let line = self.buffer.line_of(pos);
            match self.folds.header_of(line) {
                header if header == line => pos,
                header => self.buffer.line_end(header),
            }
        };
        let cursors = self.each_cursor(|cursor| Selection {
            anchor: visible(cursor.anchor),
            head: visible(cursor.head),
        });
        if cursors != self.cursors() {
            self.set_cursors(cursors);
        }
    }
}

/// The last line that folding `line` would hide. A line can be folded when the
/// text below it is indented more.
pub(crate) fn end(buffer: &Buffer, line: usize, tab: usize) -> Option<usize> {
    let own = depth(buffer, line, tab)?;
    let mut last = None;
    for below in line + 1..buffer.line_count() {
        match depth(buffer, below, tab) {
            Some(depth) if depth > own => last = Some(below),
            Some(_) => break,
            None => {}
        }
    }
    last
}

/// Whether there is something to fold, without looking for its end.
pub(crate) fn can_fold(buffer: &Buffer, line: usize, tab: usize) -> bool {
    let Some(own) = depth(buffer, line, tab) else {
        return false;
    };
    (line + 1..buffer.line_count())
        .take(NEAR)
        .find_map(|below| depth(buffer, below, tab))
        .is_some_and(|depth| depth > own)
}

/// Every line that can be folded, with its last hidden line.
pub(crate) fn all(buffer: &Buffer, tab: usize) -> Vec<(usize, usize)> {
    let mut found = Vec::new();
    let mut open: Vec<(usize, usize)> = Vec::new();
    let mut last = 0;
    let mut close = |open: &mut Vec<(usize, usize)>, depth: usize, last: usize| {
        while let Some(&(header, own)) = open.last()
            && own >= depth
        {
            if last > header {
                found.push((header, last));
            }
            open.pop();
        }
    };
    for line in 0..buffer.line_count() {
        if let Some(depth) = depth(buffer, line, tab) {
            close(&mut open, depth, last);
            open.push((line, depth));
            last = line;
        }
    }
    close(&mut open, 0, last);
    found
}

/// How far to look for the next line with text.
const NEAR: usize = 200;

/// Cells that indent guides may use on a line. Blank lines follow the text
/// around them.
pub(crate) fn guides(buffer: &Buffer, line: usize, tab: usize) -> usize {
    if let Some(own) = depth(buffer, line, tab) {
        return own;
    }
    let near = |line| depth(buffer, line, tab);
    let above = (0..line).rev().take(NEAR).find_map(near);
    let below = (line + 1..buffer.line_count()).take(NEAR).find_map(near);
    match (above, below) {
        (Some(above), Some(below)) if above == below => above,
        (Some(above), Some(below)) => above.min(below) + 1,
        _ => 0,
    }
}
