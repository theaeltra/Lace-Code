use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Point, Side};
use alacritty_terminal::selection::{Selection, SelectionType};
use alacritty_terminal::term::cell::LineLength;

use crate::Terminal;

/// What a selection grows by.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Unit {
    Letter,
    Word,
    Line,
}

impl Terminal {
    /// Starts a selection at a place in the view. `x` is in cells.
    pub fn select(&mut self, row: i32, x: f32, unit: Unit) {
        let (point, side) = self.place(row, x);
        let kind = match unit {
            Unit::Letter => SelectionType::Simple,
            Unit::Word => SelectionType::Semantic,
            Unit::Line => SelectionType::Lines,
        };
        self.term.selection = Some(Selection::new(kind, point, side));
        self.version += 1;
    }

    /// Moves the free end of the selection.
    pub fn select_to(&mut self, row: i32, x: f32) {
        let (point, side) = self.place(row, x);
        if let Some(selection) = &mut self.term.selection {
            selection.update(point, side);
            self.version += 1;
        }
    }

    /// Makes one end of the selection the one that [`Terminal::select_to`] moves.
    pub fn grab(&mut self, is_start: bool) {
        let Some((start, end)) = self.range() else {
            return;
        };
        let (fixed, side, free, other) = if is_start {
            (end, Side::Right, start, Side::Left)
        } else {
            (start, Side::Left, end, Side::Right)
        };
        let mut selection = Selection::new(SelectionType::Simple, fixed, side);
        selection.update(free, other);
        self.term.selection = Some(selection);
        self.version += 1;
    }

    pub fn select_all(&mut self) {
        let start = Point::new(self.term.topmost_line(), Column(0));
        let mut end = Point::new(self.term.bottommost_line(), self.term.last_column());
        while end.line > start.line && self.term.grid()[end.line].line_length() == 0 {
            end.line -= 1;
        }
        let mut selection = Selection::new(SelectionType::Simple, start, Side::Left);
        selection.update(end, Side::Right);
        self.term.selection = Some(selection);
        self.version += 1;
    }

    pub fn clear_selection(&mut self) {
        if self.term.selection.take().is_some() {
            self.version += 1;
        }
    }

    /// Row and column of the first letter and of the end behind the last one, in the view.
    pub fn selection(&self) -> Option<[i32; 4]> {
        let (start, end) = self.range()?;
        let scrolled = self.scrolled() as i32;
        Some([
            start.line.0 + scrolled,
            start.column.0 as i32,
            end.line.0 + scrolled,
            end.column.0 as i32 + 1,
        ])
    }

    /// The selected text. Lines that were only broken at the edge of the screen are joined.
    pub fn selected_text(&self) -> String {
        self.term.selection_to_string().unwrap_or_default()
    }

    fn range(&self) -> Option<(Point, Point)> {
        let range = self.term.selection.as_ref()?.to_range(&self.term)?;
        Some((range.start, range.end))
    }

    fn place(&self, row: i32, x: f32) -> (Point, Side) {
        let x = x.clamp(0.0, self.columns() as f32);
        let point = self.point(row, x as usize);
        let side = if x - point.column.0 as f32 >= 0.5 {
            Side::Right
        } else {
            Side::Left
        };
        (point, side)
    }
}
