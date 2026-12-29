use crate::buffer::normalize;
use crate::cells;
use crate::document::{At, Cursors, Document, Selection};
use crate::history::EditKind;
use crate::movement::{self, Motion};
use crate::position::CharPos;
use crate::syntax;

/// Text typed, pasted, and deleted at the cursors.
impl Document {
    /// Text from a key press.
    pub fn insert(&mut self, text: &str) {
        self.end_composition();
        self.type_text(&normalize(text));
    }

    /// Final text from a key or the on-screen keyboard. Single characters may
    /// bring their closing bracket.
    pub(crate) fn type_text(&mut self, text: &str) {
        let mut chars = text.chars();
        if let (Some(c), None) = (chars.next(), chars.next())
            && self.type_pair(c)
        {
            return;
        }
        let kind = if text.contains('\n') {
            EditKind::Single
        } else {
            EditKind::Typing
        };
        self.replace_selections(text, kind);
    }

    pub(crate) fn replace_selections(&mut self, text: &str, kind: EditKind) {
        if self.all().any(|cursor| !cursor.is_empty()) {
            self.seal();
        }
        self.each(kind, |_, cursor| At::new(cursor.range(), text));
    }

    /// What typing a bracket or quote does besides inserting it. Returns false
    /// when it is an ordinary character here.
    fn type_pair(&mut self, c: char) -> bool {
        let closer = self.syntax.closer(c);
        if self.all().all(|cursor| !cursor.is_empty()) {
            let Some(closer) = closer else { return false };
            self.surround(c, closer);
            return true;
        }
        if self.all().any(|cursor| !cursor.is_empty()) {
            return false;
        }
        if self.step_over(c) {
            return true;
        }
        if matches!(c, ')' | ']' | '}') {
            return self.close_block(c);
        }
        let Some(closer) = closer else { return false };
        if !self.options.auto_close {
            return false;
        }
        if !self
            .all()
            .all(|cursor| self.may_close(cursor.head, c, closer))
        {
            return false;
        }
        self.each(EditKind::Typing, |_, cursor| At {
            anchor: -1,
            head: -1,
            ..At::new(cursor.range(), format!("{c}{closer}"))
        });
        let heads: Vec<_> = self.all().map(|cursor| cursor.head).collect();
        self.closers.extend(heads);
        true
    }

    fn surround(&mut self, open: char, close: char) {
        self.each(EditKind::Single, |document, cursor| {
            let text = document.buffer.slice(cursor.range());
            let len = text.chars().count() as isize;
            let (anchor, head) = if cursor.head < cursor.anchor {
                (-1, -1 - len)
            } else {
                (-1 - len, -1)
            };
            At {
                anchor,
                head,
                ..At::new(cursor.range(), format!("{open}{text}{close}"))
            }
        });
    }

    /// Moves past a closing character that was inserted for the user.
    fn step_over(&mut self, c: char) -> bool {
        let steps = self.all().all(|cursor| {
            self.closers.contains(&cursor.head) && self.char_at(cursor.head.0) == Some(c)
        });
        if !steps {
            return false;
        }
        let next = |cursor: Selection| Selection::caret(CharPos(cursor.head.0 + 1));
        let passed: Vec<_> = self.all().map(|cursor| cursor.head).collect();
        self.closers.retain(|pos| !passed.contains(pos));
        let after = Cursors {
            main: next(self.selection),
            others: self.others.iter().copied().map(next).collect(),
        };
        self.apply(Vec::new(), EditKind::Typing, after);
        true
    }

    fn may_close(&self, head: CharPos, open: char, closer: char) -> bool {
        let next = self.char_at(head.0);
        let has_room = next.is_none_or(|c| c.is_whitespace() || ";:.,=}])>".contains(c));
        if !has_room || open != closer {
            return has_room;
        }
        let previous = head.0.checked_sub(1).and_then(|pos| self.char_at(pos));
        let previous = previous.filter(|&c| c != '\n');
        let ends_text = previous.is_some_and(|c| c == open || lace_find::is_word(c));
        !ends_text && !self.is_quoted(head) && !self.is_quoted(CharPos(head.0.saturating_sub(1)))
    }

    /// A closing bracket that begins a line goes to the indent of the line
    /// with its opening bracket.
    fn close_block(&mut self, c: char) -> bool {
        let [] = self.others[..] else { return false };
        let head = self.selection.head;
        let line = self.buffer.line_of(head);
        let start = self.buffer.line_start(line);
        let before = self.buffer.slice(start..head);
        if before.is_empty() || !before.trim_matches([' ', '\t']).is_empty() {
            return false;
        }
        let Some(open) = self.enclosing(head, Some(c)) else {
            return false;
        };
        let indent = movement::indent(&self.buffer, self.buffer.line_of(open));
        self.each(EditKind::Typing, |_, _| {
            At::new(start..head, format!("{indent}{c}"))
        });
        true
    }

    /// Deletes a bracket together with the closing one that came with it.
    pub(crate) fn delete_pair(&mut self) -> bool {
        let is_pair = |cursor: Selection| {
            let open = cursor
                .head
                .0
                .checked_sub(1)
                .and_then(|pos| self.char_at(pos));
            let closer = open.and_then(|c| self.syntax.closer(c));
            cursor.is_empty()
                && closer.is_some()
                && self.char_at(cursor.head.0) == closer
                && self.closers.contains(&cursor.head)
        };
        if self.closers.is_empty() || !self.all().all(is_pair) {
            return false;
        }
        self.each(EditKind::Deleting, |_, cursor| {
            let head = cursor.head.0;
            At::new(CharPos(head - 1)..CharPos(head + 1), "")
        });
        true
    }

    /// With several cursors and as many lines, each cursor gets one line.
    pub fn paste(&mut self, text: &str) {
        self.end_composition();
        let text = normalize(text);
        let lines: Vec<_> = text
            .strip_suffix('\n')
            .unwrap_or(&text)
            .split('\n')
            .collect();
        if self.others.is_empty() || lines.len() != self.others.len() + 1 {
            return self.replace_selections(&text, EditKind::Single);
        }
        let mut starts: Vec<_> = self.all().map(|cursor| cursor.range().start).collect();
        starts.sort_unstable();
        self.each(EditKind::Single, |_, cursor| {
            let range = cursor.range();
            let index = starts.partition_point(|&start| start < range.start);
            At::new(range, lines[index])
        });
    }

    /// Starts a new line with the indent of this one, or one level more after
    /// an opening bracket.
    pub fn newline(&mut self) {
        self.end_composition();
        self.each(EditKind::Single, |document, cursor| {
            let range = cursor.range();
            let buffer = &document.buffer;
            let line = buffer.line_of(range.start);
            let before = buffer.slice(buffer.line_start(line)..range.start);
            let column = before.chars().count();
            let indent: String = movement::indent(buffer, line)
                .chars()
                .take(column)
                .collect();
            let last = before.trim_end().chars().next_back();
            let opens = last.is_some_and(|c| {
                syntax::indents_after(document.language, c)
                    && !document.is_quoted_before(range.start)
            });
            if !opens {
                return At::new(range, format!("\n{indent}"));
            }
            let unit = document.indentation.unit();
            let next = document.char_at(range.end.0);
            let closes = last.and_then(|c| document.syntax.closer(c));
            if next.is_none() || next != closes {
                return At::new(range, format!("\n{indent}{unit}"));
            }
            let back = -(1 + indent.chars().count() as isize);
            At {
                anchor: back,
                head: back,
                ..At::new(range, format!("\n{indent}{unit}\n{indent}"))
            }
        });
    }

    fn is_quoted_before(&self, pos: CharPos) -> bool {
        pos.0 > 0 && self.is_quoted(CharPos(pos.0 - 1))
    }

    /// Fills to the next level, or indents the selected lines.
    pub fn tab(&mut self) {
        self.end_composition();
        if self.go_to_stop(true) {
            return;
        }
        let spans_lines = self.all().any(|cursor| {
            let range = cursor.range();
            self.buffer.line_of(range.start) != self.buffer.line_of(range.end)
        });
        if spans_lines {
            return self.indent_lines();
        }
        if self.all().any(|cursor| !cursor.is_empty()) {
            self.seal();
        }
        self.each(EditKind::Typing, |document, cursor| {
            let range = cursor.range();
            let line = document.buffer.line_of(range.start);
            let before = document
                .buffer
                .slice(document.buffer.line_start(line)..range.start);
            let x = cells::width(&before, document.layout.tab());
            At::new(range, document.indentation.fill(x))
        });
    }

    /// Deletes the selections, or as far as the motion goes.
    pub fn delete(&mut self, motion: Motion) {
        self.end_composition();
        if motion == Motion::Left && self.delete_pair() {
            return;
        }
        self.each(EditKind::Deleting, |document, cursor| {
            if !cursor.is_empty() {
                return At::new(cursor.range(), "");
            }
            let to = document.target(cursor.head, motion, None);
            At::new(to.min(cursor.head)..to.max(cursor.head), "")
        });
    }
}
