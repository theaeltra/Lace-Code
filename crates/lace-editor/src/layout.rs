use std::cell::RefCell;
use std::collections::HashMap;
use std::ops::Range;
use std::sync::Arc;

use crate::buffer::Buffer;
use crate::cells::{self, RowStart};

const BLOCK: usize = 256;
const CACHED_LINES: usize = 512;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Entry {
    rows: u32,
    width: u32,
}

struct Block {
    lines: Vec<Entry>,
    rows: usize,
    width: u32,
}

impl Block {
    fn new(lines: Vec<Entry>) -> Self {
        let rows = lines.iter().map(|line| line.rows as usize).sum();
        let width = lines.iter().map(|line| line.width).max().unwrap_or(0);
        Self { lines, rows, width }
    }
}

/// Maps lines to the rows drawn on screen.
pub(crate) struct Layout {
    tab: usize,
    /// Cells per row, or none when lines are not wrapped.
    columns: Option<usize>,
    blocks: Vec<Block>,
    /// Row starts of recently used lines. A very long line is wrapped once,
    /// not for every row that is drawn.
    starts: RefCell<HashMap<usize, Arc<Vec<RowStart>>>>,
}

impl Layout {
    pub fn new(buffer: &Buffer, tab: usize, columns: Option<usize>) -> Self {
        let mut layout = Self {
            tab: tab.max(1),
            columns: columns.map(|columns| columns.max(1)),
            blocks: Vec::new(),
            starts: RefCell::default(),
        };
        let mut lines = Vec::with_capacity(BLOCK);
        for line in 0..buffer.line_count() {
            lines.push(layout.measure(buffer, line));
            if lines.len() == BLOCK {
                layout.blocks.push(Block::new(std::mem::take(&mut lines)));
            }
        }
        if !lines.is_empty() {
            layout.blocks.push(Block::new(lines));
        }
        layout
    }

    pub fn tab(&self) -> usize {
        self.tab
    }

    pub fn columns(&self) -> Option<usize> {
        self.columns
    }

    fn measure(&self, buffer: &Buffer, line: usize) -> Entry {
        let text = buffer.line(line);
        match self.columns {
            Some(columns) => Entry {
                rows: cells::wrap(&text, columns, self.tab).len() as u32,
                width: 0,
            },
            None => Entry {
                rows: 1,
                width: cells::width(&text, self.tab) as u32,
            },
        }
    }

    /// Replaces the lines `old` with `new_count` lines, read from `buffer`.
    pub fn splice(&mut self, buffer: &Buffer, old: Range<usize>, new_count: usize) {
        self.starts.get_mut().clear();
        let new: Vec<Entry> = (old.start..old.start + new_count)
            .map(|line| self.measure(buffer, line))
            .collect();

        let (first, offset) = self.block_of(old.start);
        let mut left = old.len();
        let mut index = first;
        let mut from = offset;
        while left > 0 {
            let block = &mut self.blocks[index];
            let take = left.min(block.lines.len() - from);
            block.lines.drain(from..from + take);
            left -= take;
            from = 0;
            index += 1;
        }
        self.blocks[first].lines.splice(offset..offset, new);

        let changed = first..index.max(first + 1);
        let rebuilt: Vec<Block> = self.blocks[changed.clone()]
            .iter_mut()
            .flat_map(|block| {
                let lines = std::mem::take(&mut block.lines);
                if lines.len() <= BLOCK * 2 {
                    vec![Block::new(lines)]
                } else {
                    lines
                        .chunks(BLOCK)
                        .map(|part| Block::new(part.to_vec()))
                        .collect()
                }
            })
            .filter(|block| !block.lines.is_empty())
            .collect();
        self.blocks.splice(changed, rebuilt);
    }

    /// Hidden lines take no rows. Lines that are not hidden are measured.
    pub fn rehide(&mut self, buffer: &Buffer, lines: Range<usize>, hidden: impl Fn(usize) -> bool) {
        if lines.is_empty() {
            return;
        }
        let (mut index, offset) = self.block_of(lines.start);
        let mut line = lines.start - offset;
        while line < lines.end {
            let mut entries = std::mem::take(&mut self.blocks[index].lines);
            for entry in &mut entries {
                if lines.contains(&line) {
                    *entry = if hidden(line) {
                        Entry { rows: 0, width: 0 }
                    } else {
                        self.measure(buffer, line)
                    };
                }
                line += 1;
            }
            self.blocks[index] = Block::new(entries);
            index += 1;
        }
    }

    fn block_of(&self, line: usize) -> (usize, usize) {
        let mut left = line;
        for (index, block) in self.blocks.iter().enumerate() {
            if left < block.lines.len() {
                return (index, left);
            }
            left -= block.lines.len();
        }
        unreachable!("line {line} is outside the text")
    }

    pub fn row_count(&self) -> usize {
        self.blocks.iter().map(|block| block.rows).sum()
    }

    /// Width of the longest line in cells, or of a row when wrapping.
    pub fn width(&self) -> usize {
        self.columns.unwrap_or_else(|| {
            let widest = self.blocks.iter().map(|block| block.width).max();
            widest.unwrap_or(0) as usize
        })
    }

    pub fn first_row(&self, line: usize) -> usize {
        let (index, offset) = self.block_of(line);
        let before: usize = self.blocks[..index].iter().map(|block| block.rows).sum();
        let lines = &self.blocks[index].lines[..offset];
        before + lines.iter().map(|line| line.rows as usize).sum::<usize>()
    }

    /// The line of a row, and the row's place within that line.
    pub fn line_at(&self, row: usize) -> (usize, usize) {
        let mut left = row.min(self.row_count() - 1);
        let mut line = 0;
        for block in &self.blocks {
            if left >= block.rows {
                left -= block.rows;
                line += block.lines.len();
                continue;
            }
            for entry in &block.lines {
                if left < entry.rows as usize {
                    return (line, left);
                }
                left -= entry.rows as usize;
                line += 1;
            }
        }
        unreachable!("the row is below the row count")
    }

    pub fn starts(&self, buffer: &Buffer, line: usize) -> Arc<Vec<RowStart>> {
        let Some(columns) = self.columns else {
            return Arc::new(vec![RowStart::default()]);
        };
        let mut cache = self.starts.borrow_mut();
        if let Some(starts) = cache.get(&line) {
            return starts.clone();
        }
        if cache.len() >= CACHED_LINES {
            cache.clear();
        }
        let starts = Arc::new(cells::wrap(&buffer.line(line), columns, self.tab));
        cache.insert(line, starts.clone());
        starts
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::position::CharPos;

    fn assert_same(layout: &Layout, buffer: &Buffer) {
        let fresh = Layout::new(buffer, layout.tab, layout.columns);
        assert_eq!(layout.row_count(), fresh.row_count());
        assert_eq!(layout.width(), fresh.width());
        for line in 0..buffer.line_count() {
            assert_eq!(layout.first_row(line), fresh.first_row(line));
            assert_eq!(layout.line_at(layout.first_row(line)), (line, 0));
        }
    }

    #[test]
    fn edits_give_the_same_rows_as_a_new_layout() {
        for seed in 0..20 {
            let mut random = fastrand::Rng::with_seed(seed);
            let mut buffer =
                Buffer::from_bytes("some words here\n".repeat(700).as_bytes()).unwrap();
            let columns = random.bool().then_some(10);
            let mut layout = Layout::new(&buffer, 4, columns);
            for _ in 0..30 {
                let start = random.usize(..=buffer.len().0);
                let removed = random.choice([0, 3, 40, 6000]).unwrap();
                let end = (start + removed).min(buffer.len().0);
                let text = "x yy\n".repeat(random.choice([0, 1, 5, 900]).unwrap());
                let splice = buffer.splice(CharPos(start)..CharPos(end), &text);
                layout.splice(
                    &buffer,
                    splice.start_line..splice.old_end_line + 1,
                    splice.new_end_line - splice.start_line + 1,
                );
                assert_same(&layout, &buffer);
            }
        }
    }
}
