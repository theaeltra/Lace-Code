use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Line};
use alacritty_terminal::term::cell::{Cell, Flags};

use crate::{Shape, Terminal, color};

/// The visible rows as flat arrays, so that they cross to Kotlin in one call.
///
/// `data` has [`Screen::ROW`] numbers for each row: the first and last column of the selection (-1
/// without one), and the number of runs. Then [`Screen::RUN`] numbers for each run: column, width in
/// cells, start and length of its text in UTF-16, text color, background color (0 for the
/// background of the terminal), and style.
#[derive(Default, Debug)]
pub struct Screen {
    pub text: String,
    pub data: Vec<i32>,
    length: i32,
}

impl Screen {
    pub const ROW: usize = 3;
    pub const RUN: usize = 7;

    pub const BOLD: i32 = 1;
    pub const ITALIC: i32 = 2;
    pub const UNDERLINE: i32 = 4;
    pub const DOUBLE_UNDERLINE: i32 = 8;
    pub const CURLY_UNDERLINE: i32 = 16;
    pub const DOTTED_UNDERLINE: i32 = 32;
    pub const STRIKE: i32 = 64;
    /// One character that may not have the width of its cells in the font.
    pub const SINGLE: i32 = 256;
    /// Lines and blocks, one per cell, which have to fill their cells.
    pub const SHAPES: i32 = 512;

    const DECORATED: i32 = Self::UNDERLINE
        | Self::DOUBLE_UNDERLINE
        | Self::CURLY_UNDERLINE
        | Self::DOTTED_UNDERLINE
        | Self::STRIKE;

    fn push(&mut self, character: char) {
        self.text.push(character);
        self.length += character.len_utf16() as i32;
    }
}

struct Run {
    column: usize,
    width: usize,
    start: i32,
    colors: (i32, i32),
    style: i32,
}

impl Terminal {
    /// The rows of the view, and one more above it when `above` is set. The cell of a block cursor
    /// is drawn in the colors of the cursor when `shows_block` is set.
    pub fn screen(&self, above: bool, shows_block: bool) -> Screen {
        let mut screen = Screen::default();
        let selection = self
            .term
            .selection
            .as_ref()
            .and_then(|selection| selection.to_range(&self.term));
        let cursor = self.cursor();
        let has_block = shows_block && cursor.shape == Shape::Block;

        for row in if above { -1 } else { 0 }..self.rows() as i32 {
            let line = Line(row - self.scrolled() as i32);
            if line < self.term.topmost_line() {
                screen.data.extend([-1, -1, 0]);
                continue;
            }
            let (from, to) = match selection {
                Some(range) if range.start.line <= line && line <= range.end.line => (
                    if range.start.line == line {
                        range.start.column.0 as i32
                    } else {
                        0
                    },
                    if range.end.line == line {
                        range.end.column.0 as i32 + 1
                    } else {
                        self.columns() as i32
                    },
                ),
                _ => (-1, -1),
            };
            screen.data.extend([from, to]);
            let block = (has_block && cursor.row == row).then_some(cursor.column);
            self.runs(&mut screen, line, block);
        }
        screen
    }

    fn runs(&self, screen: &mut Screen, line: Line, block: Option<usize>) {
        let count = screen.data.len();
        screen.data.push(0);
        let cells = &self.term.grid()[line];
        let mut current: Option<Run> = None;

        for column in 0..self.columns() {
            let cell = &cells[Column(column)];
            if cell.flags.contains(Flags::WIDE_CHAR_SPACER) {
                continue;
            }
            let mut colors = self.colors(cell);
            if block == Some(column) {
                let cursor = self.palette.indexed(self.term.colors(), color::CURSOR);
                colors = (opaque(self.background()), opaque(cursor));
            }
            let is_blank = matches!(cell.c, ' ' | '\t' | '\0' | '\u{a0}')
                || cell.flags.contains(Flags::HIDDEN);
            let style = style(cell, is_blank);
            let width = if cell.flags.contains(Flags::WIDE_CHAR) {
                2
            } else {
                1
            };

            if let Some(run) = &mut current {
                let has_look = run.colors == colors && run.style == style;
                // The text color of a space does not matter.
                let fits_blank = is_blank
                    && run.colors.1 == colors.1
                    && (run.style | style) & (Screen::DECORATED | Screen::SHAPES | Screen::SINGLE)
                        == 0;
                if (has_look || fits_blank) && style & Screen::SINGLE == 0 {
                    run.width += width;
                    screen.push(if is_blank { ' ' } else { cell.c });
                    continue;
                }
                finish(screen, count, current.take());
            }
            if is_blank && colors.1 == 0 && style & Screen::DECORATED == 0 {
                continue;
            }
            current = Some(Run {
                column,
                width,
                start: screen.length,
                colors,
                style,
            });
            screen.push(if is_blank { ' ' } else { cell.c });
            if !is_blank {
                for &mark in cell.zerowidth().unwrap_or_default() {
                    screen.push(mark);
                }
            }
        }
        finish(screen, count, current);
    }

    fn colors(&self, cell: &Cell) -> (i32, i32) {
        let changed = self.term.colors();
        let is_bold = cell.flags.contains(Flags::BOLD);
        let default = self.background();
        let mut text = self.palette.resolve(changed, cell.fg, is_bold);
        let mut background = self.palette.resolve(changed, cell.bg, false);
        if cell.flags.contains(Flags::DIM) {
            text = color::mix(text, background);
        }
        if cell.flags.contains(Flags::INVERSE) {
            (text, background) = (background, text);
        }
        let background = if background == default {
            0
        } else {
            opaque(background)
        };
        (opaque(text), background)
    }
}

fn finish(screen: &mut Screen, count: usize, run: Option<Run>) {
    let Some(mut run) = run else { return };
    if run.colors.1 == 0 && run.style & Screen::DECORATED == 0 {
        // Blanks at the end show nothing. Each is one cell and one letter.
        let blanks = screen.text.len() - screen.text.trim_end_matches(' ').len();
        screen.text.truncate(screen.text.len() - blanks);
        screen.length -= blanks as i32;
        run.width -= blanks;
    }
    let length = screen.length - run.start;
    screen.data[count] += 1;
    screen.data.extend([
        run.column as i32,
        run.width as i32,
        run.start,
        length,
        run.colors.0,
        run.colors.1,
        run.style,
    ]);
}

fn style(cell: &Cell, is_blank: bool) -> i32 {
    let mut style = 0;
    for (flag, bit) in [
        (Flags::BOLD, Screen::BOLD),
        (Flags::ITALIC, Screen::ITALIC),
        (Flags::UNDERLINE, Screen::UNDERLINE),
        (Flags::DOUBLE_UNDERLINE, Screen::DOUBLE_UNDERLINE),
        (Flags::UNDERCURL, Screen::CURLY_UNDERLINE),
        (Flags::DOTTED_UNDERLINE, Screen::DOTTED_UNDERLINE),
        (Flags::DASHED_UNDERLINE, Screen::DOTTED_UNDERLINE),
        (Flags::STRIKEOUT, Screen::STRIKE),
    ] {
        if cell.flags.contains(flag) {
            style |= bit;
        }
    }
    if cell.hyperlink().is_some() {
        style |= Screen::UNDERLINE;
    }
    if is_blank {
        return style;
    }
    if cell.flags.contains(Flags::WIDE_CHAR) || cell.zerowidth().is_some() {
        return style | Screen::SINGLE;
    }
    style
        | match cell.c {
            '\u{2500}'..='\u{259f}' | '\u{e0b0}'..='\u{e0b3}' => Screen::SHAPES,
            // The bundled font has these, all with the width of one cell.
            '\u{20}'..='\u{52f}' => 0,
            _ => Screen::SINGLE,
        }
}

fn opaque(color: u32) -> i32 {
    (color | 0xff00_0000) as i32
}
