use std::ops::Range;

use crate::cells;
use crate::document::{At, Change, Cursors, Document, Selection};
use crate::history::EditKind;
use crate::movement;
use crate::position::CharPos;
use crate::syntax::{self, Comment};

/// Commands that work on the lines of all cursors.
impl Document {
    /// Lines with cursors or selected text, joined and sorted. A selection that
    /// ends before the first letter of a line does not include that line. A
    /// folded line brings what it hides.
    fn blocks(&self) -> Vec<Range<usize>> {
        let mut blocks: Vec<Range<usize>> = self
            .all()
            .map(|cursor| {
                let range = cursor.range();
                let first = self.buffer.line_of(range.start);
                let mut last = self.buffer.line_of(range.end);
                if last > first && range.end == self.buffer.line_start(last) {
                    last -= 1;
                }
                let end = self.folds.next_visible(last + 1);
                self.folds.header_of(first)..end.min(self.buffer.line_count())
            })
            .collect();
        blocks.sort_by_key(|block| block.start);
        blocks.dedup_by(|next, block| {
            let joins = next.start <= block.end;
            if joins {
                block.end = block.end.max(next.end);
            }
            joins
        });
        blocks
    }

    /// The text of lines without the last newline.
    fn lines(&self, lines: &Range<usize>) -> String {
        let start = self.buffer.line_start(lines.start);
        self.buffer
            .slice(start..self.buffer.line_end(lines.end - 1))
    }

    /// The cursors after each block of lines moved by a number of characters.
    fn carried(&self, blocks: &[Range<usize>], shifts: &[isize], len: usize) -> Cursors {
        self.each_cursor(|cursor| {
            let line = self.buffer.line_of(cursor.range().start);
            let block = blocks.partition_point(|block| block.end <= line);
            let shift = shifts.get(block).copied().unwrap_or(0);
            let moved = |pos: CharPos| CharPos(pos.0.saturating_add_signed(shift).min(len));
            Selection {
                anchor: moved(cursor.anchor),
                head: moved(cursor.head),
            }
        })
    }

    pub(crate) fn each_cursor(&self, new: impl Fn(Selection) -> Selection) -> Cursors {
        Cursors {
            main: new(self.selection),
            others: self.others.iter().map(|&other| new(other)).collect(),
        }
    }

    pub fn move_lines(&mut self, down: bool) {
        self.end_composition();
        let count = self.buffer.line_count();
        let blocks = self.blocks();
        let mut changes = Vec::new();
        let mut shifts = Vec::new();
        for block in &blocks {
            let start = self.buffer.line_start(block.start);
            // The lines that change places with the block.
            let (text, removed, target) = if down {
                if block.end == count {
                    shifts.push(0);
                    continue;
                }
                let end = self.folds.next_visible(block.end + 1).min(count);
                let text = self.lines(&(block.end..end));
                let removed = if end == count {
                    self.buffer.line_end(block.end - 1)..self.buffer.len()
                } else {
                    self.buffer.line_start(block.end)..self.buffer.line_start(end)
                };
                (text + "\n", removed, start)
            } else {
                if block.start == 0 {
                    shifts.push(0);
                    continue;
                }
                let first = self.folds.header_of(block.start - 1);
                let text = self.lines(&(first..block.start));
                let removed = self.buffer.line_start(first)..start;
                if block.end == count {
                    (format!("\n{text}"), removed, self.buffer.len())
                } else {
                    (text + "\n", removed, self.buffer.line_start(block.end))
                }
            };
            let len = text.chars().count() as isize;
            shifts.push(if down { len } else { -len });
            let insert = Change {
                range: target..target,
                insert: text,
            };
            let remove = Change {
                range: removed,
                insert: String::new(),
            };
            changes.extend(if down {
                [insert, remove]
            } else {
                [remove, insert]
            });
        }
        let after = self.carried(&blocks, &shifts, self.buffer.len().0);
        self.apply(changes, EditKind::Single, after);
    }

    /// The cursors go with the lower or the upper copy.
    pub fn copy_lines(&mut self, down: bool) {
        self.end_composition();
        let blocks = self.blocks();
        let mut changes = Vec::new();
        let mut shifts = Vec::new();
        let mut added = 0;
        for block in &blocks {
            let start = self.buffer.line_start(block.start);
            let insert = self.lines(block) + "\n";
            let len = insert.chars().count() as isize;
            shifts.push(if down { added + len } else { added });
            added += len;
            changes.push(Change {
                range: start..start,
                insert,
            });
        }
        let len = self.buffer.len().0.saturating_add_signed(added);
        let after = self.carried(&blocks, &shifts, len);
        self.apply(changes, EditKind::Single, after);
    }

    /// The cursors keep their columns in the lines that follow.
    pub fn delete_lines(&mut self) {
        self.end_composition();
        let count = self.buffer.line_count();
        let blocks = self.blocks();
        let changes: Vec<_> = blocks
            .iter()
            .map(|block| {
                let range = if block.end < count {
                    self.buffer.line_start(block.start)..self.buffer.line_start(block.end)
                } else if block.start > 0 {
                    self.buffer.line_end(block.start - 1)..self.buffer.len()
                } else {
                    CharPos(0)..self.buffer.len()
                };
                Change {
                    range,
                    insert: String::new(),
                }
            })
            .collect();
        let after = self.each_cursor(|cursor| {
            let line = self.buffer.line_of(cursor.head.min(cursor.range().end));
            let first = self.buffer.line_of(cursor.range().start);
            let index = blocks.partition_point(|block| block.end <= first);
            let block = &blocks[index.min(blocks.len() - 1)];
            let next = if block.end < count {
                block.end
            } else if block.start > 0 {
                block.start - 1
            } else {
                return Selection::caret(CharPos(0));
            };
            let column = cursor.head.0 - self.buffer.line_start(line).0;
            let pos = self.buffer.line_start(next).0 + column;
            let pos = CharPos(pos.min(self.buffer.line_end(next).0));
            Selection::caret(mapped(&changes, pos, |_| true))
        });
        self.apply(changes, EditKind::Single, after);
    }

    /// Starts a new line without splitting this one.
    pub fn insert_line(&mut self, below: bool) {
        self.end_composition();
        self.each(EditKind::Single, |document, cursor| {
            let line = document.buffer.line_of(cursor.head);
            let indent = movement::indent(&document.buffer, line);
            if !below {
                let start = document.buffer.line_start(line);
                return At {
                    anchor: -1,
                    head: -1,
                    ..At::new(start..start, indent + "\n")
                };
            }
            let end = document.buffer.line_end(line);
            let last = document.buffer.line(line).trim_end().chars().next_back();
            let opens = last.is_some_and(|c| syntax::indents_after(document.language, c));
            let more = if opens {
                document.indentation.unit()
            } else {
                String::new()
            };
            At::new(end..end, format!("\n{indent}{more}"))
        });
    }

    pub fn indent_lines(&mut self) {
        self.end_composition();
        let unit = self.indentation.unit();
        let lines: Vec<_> = self.blocks().into_iter().flatten().collect();
        let all_empty = lines.iter().all(|&line| self.buffer.line(line).is_empty());
        let changes = lines
            .into_iter()
            .filter(|&line| all_empty || !self.buffer.line(line).is_empty())
            .map(|line| {
                let start = self.buffer.line_start(line);
                Change {
                    range: start..start,
                    insert: unit.clone(),
                }
            })
            .collect();
        self.change_lines(changes);
    }

    /// Back to the previous level.
    pub fn outdent(&mut self) {
        self.end_composition();
        if self.go_to_stop(false) {
            return;
        }
        let tab = self.layout.tab();
        let level = self.indent_width().max(1);
        let changes = self
            .blocks()
            .into_iter()
            .flatten()
            .filter_map(|line| {
                let indent = movement::indent(&self.buffer, line);
                let width = cells::width(&indent, tab);
                let extra = width - width.checked_sub(1)? / level * level;
                let removed = (1..=indent.chars().count())
                    .find(|&count| {
                        let part: String = indent.chars().take(count).collect();
                        cells::width(&part, tab) >= extra
                    })
                    .unwrap_or(0);
                let start = self.buffer.line_start(line);
                Some(Change {
                    range: start..CharPos(start.0 + removed),
                    insert: String::new(),
                })
            })
            .collect();
        self.change_lines(changes);
    }

    pub fn toggle_comment(&mut self) {
        self.end_composition();
        match self.syntax.comment.clone() {
            Comment::Line(prefix) => {
                let blocks = self.blocks();
                let changes = blocks
                    .into_iter()
                    .flat_map(|block| self.line_comments(block, &prefix))
                    .collect();
                self.change_lines(changes);
            }
            Comment::Block(open, close) => self.toggle_block_comment(&open, &close),
        }
    }

    fn line_comments(&self, block: Range<usize>, prefix: &str) -> Vec<Change> {
        let is_blank = |line: usize| self.buffer.line(line).trim().is_empty();
        let all_blank = block.clone().all(is_blank);
        let lines: Vec<_> = block
            .filter(|&line| all_blank || !is_blank(line))
            .map(|line| {
                let text = self.buffer.line(line).into_owned();
                let indent = text.chars().take_while(|c| c.is_whitespace()).count();
                (self.buffer.line_start(line).0, text, indent)
            })
            .collect();
        let has_comment = |text: &String, indent: usize| {
            text.chars()
                .skip(indent)
                .take(prefix.len())
                .eq(prefix.chars())
        };

        if lines
            .iter()
            .all(|(_, text, indent)| has_comment(text, *indent))
        {
            return lines
                .iter()
                .map(|(start, text, indent)| {
                    let end = indent + prefix.len();
                    let space = text.chars().nth(end) == Some(' ');
                    Change {
                        range: CharPos(start + indent)..CharPos(start + end + usize::from(space)),
                        insert: String::new(),
                    }
                })
                .collect();
        }
        let column = lines.iter().map(|line| line.2).min().unwrap_or(0);
        lines
            .iter()
            .map(|(start, ..)| Change {
                range: CharPos(start + column)..CharPos(start + column),
                insert: format!("{prefix} "),
            })
            .collect()
    }

    /// Around the selection, or the text of the line.
    fn toggle_block_comment(&mut self, open: &str, close: &str) {
        let mut ranges: Vec<_> = self
            .all()
            .map(|cursor| {
                let mut range = cursor.range();
                if cursor.is_empty() {
                    let line = self.buffer.line_of(cursor.head);
                    range = self.buffer.line_start(line)..self.buffer.line_end(line);
                }
                let text = self.buffer.slice(range.clone());
                let blank = |text: &str| text.chars().take_while(|c| c.is_whitespace()).count();
                let start = range.start.0 + blank(&text);
                let end = start + text.trim().chars().count();
                CharPos(start)..CharPos(end)
            })
            .collect();
        ranges.sort_by_key(|range| range.start);
        ranges.dedup_by(|next, range| next.start < range.end || next == range);

        let mut changes = Vec::new();
        for range in ranges {
            let text = self.buffer.slice(range.clone());
            let inner = text
                .strip_prefix(open)
                .and_then(|text| text.strip_suffix(close));
            let (before, after, removed) = match inner {
                Some(inner) => {
                    let has_room = inner.len() >= 2;
                    let before = open.len() + usize::from(has_room && inner.starts_with(' '));
                    let after = close.len() + usize::from(has_room && inner.ends_with(' '));
                    (before, after, true)
                }
                None => (0, 0, false),
            };
            let (first, last) = if removed {
                (String::new(), String::new())
            } else {
                (format!("{open} "), format!(" {close}"))
            };
            changes.push(Change {
                range: range.start..CharPos(range.start.0 + before),
                insert: first,
            });
            changes.push(Change {
                range: CharPos(range.end.0 - after)..range.end,
                insert: last,
            });
        }
        // Without a selection the cursor stays with its text, before the end
        // of the comment.
        let caret = |change: &Change| change.insert.starts_with(open);
        let after = self.each_cursor(|cursor| {
            if cursor.is_empty() {
                return Selection::caret(mapped(&changes, cursor.head, caret));
            }
            let start = mapped(&changes, cursor.range().start, caret);
            let end = mapped(&changes, cursor.range().end, caret);
            if cursor.head < cursor.anchor {
                return Selection {
                    anchor: end,
                    head: start,
                };
            }
            Selection {
                anchor: start,
                head: end,
            }
        });
        self.apply(changes, EditKind::Single, after);
    }

    fn change_lines(&mut self, changes: Vec<Change>) {
        let after = self.each_cursor(|cursor| around(&changes, cursor));
        self.apply(changes, EditKind::Single, after);
    }
}

/// The selection with what is inserted at its ends. A caret goes behind.
fn around(changes: &[Change], cursor: Selection) -> Selection {
    let is_empty = cursor.is_empty();
    let start = mapped(changes, cursor.range().start, |_| is_empty);
    let end = mapped(changes, cursor.range().end, |_| true);
    if cursor.head < cursor.anchor {
        Selection {
            anchor: end,
            head: start,
        }
    } else {
        Selection {
            anchor: start,
            head: end,
        }
    }
}

/// Where a position is after the changes. `behind` decides about text that is
/// inserted exactly there.
pub(crate) fn mapped(
    changes: &[Change],
    pos: CharPos,
    behind: impl Fn(&Change) -> bool,
) -> CharPos {
    let mut delta = 0;
    for change in changes {
        let (start, end) = (change.range.start.0, change.range.end.0);
        if start > pos.0 || start == pos.0 && !(start == end && behind(change)) {
            break;
        }
        let len = change.insert.chars().count();
        if pos.0 < end {
            let kept = len.min(pos.0 - start);
            return CharPos((start + kept).saturating_add_signed(delta));
        }
        delta += len as isize - (end - start) as isize;
    }
    CharPos(pos.0.saturating_add_signed(delta))
}
