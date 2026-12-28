//! A headless terminal: turns the output of a program into rows to draw, and keys, touches, and
//! pasted text into the bytes a program expects.

mod color;
mod input;
mod links;
mod screen;
mod select;

use std::mem;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Instant;

use alacritty_terminal::event::{Event, EventListener, WindowSize};
use alacritty_terminal::grid::{Dimensions, Scroll};
use alacritty_terminal::index::{Column, Line, Point};
use alacritty_terminal::term::{Config, Osc52, TermMode};
use alacritty_terminal::vte::ansi::{CursorShape, Handler, Processor};

pub use color::Palette;
pub use input::{Button, Key, Modifiers, Mouse};
pub use links::Link;
pub use screen::Screen;
pub use select::Unit;

/// Lines kept above the screen.
const HISTORY: usize = 5_000;

/// Smaller sizes break many programs, so the view cuts off the rest instead.
pub const MIN_ROWS: usize = 2;
pub const MIN_COLUMNS: usize = 20;

/// The longest text a program may put on the clipboard.
const MAX_COPY: usize = 1024 * 1024;

const WORD_ENDS: &str = " ()[]{}<>',\"`─│‘’“”|\t";

/// What a program did besides printing, since the last time it was asked for.
#[derive(Default, Debug, PartialEq, Eq)]
pub struct Notices {
    /// The new title. Empty when the program took its title back.
    pub title: Option<String>,
    pub bell: bool,
    /// Text the program put on the clipboard.
    pub copied: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cursor {
    pub row: i32,
    pub column: usize,
    /// Two for a wide character.
    pub width: usize,
    pub shape: Shape,
    pub blinks: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Shape {
    Hidden,
    Block,
    Underline,
    Bar,
}

struct Size {
    rows: usize,
    columns: usize,
}

impl Size {
    fn new(rows: usize, columns: usize) -> Size {
        Size {
            rows: rows.clamp(MIN_ROWS, 1_000),
            columns: columns.clamp(MIN_COLUMNS, 1_000),
        }
    }
}

impl Dimensions for Size {
    fn total_lines(&self) -> usize {
        self.rows
    }

    fn screen_lines(&self) -> usize {
        self.rows
    }

    fn columns(&self) -> usize {
        self.columns
    }
}

#[derive(Clone, Default)]
struct Events(Arc<Mutex<Vec<Event>>>);

impl EventListener for Events {
    fn send_event(&self, event: Event) {
        self.0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(event);
    }
}

type Term = alacritty_terminal::Term<Events>;

pub struct Terminal {
    term: Term,
    parser: Processor,
    events: Events,
    palette: Palette,
    /// Width and height of a cell in pixels, for programs that ask.
    cell: (u16, u16),
    /// Bytes of output taken so far, counted from the start of the program.
    offset: u64,
    /// Questions in the output before this offset were answered by an earlier app.
    seen: u64,
    /// The output starts in the middle, so its first piece may be half a sequence.
    is_cut: bool,
    replies: Vec<u8>,
    notices: Notices,
    version: u64,
}

impl Terminal {
    pub fn new(rows: usize, columns: usize, palette: Palette) -> Terminal {
        let events = Events::default();
        let config = Config {
            scrolling_history: HISTORY,
            semantic_escape_chars: WORD_ENDS.to_owned(),
            osc52: Osc52::OnlyCopy,
            ..Config::default()
        };
        Terminal {
            term: Term::new(config, &Size::new(rows, columns), events.clone()),
            parser: Processor::new(),
            events,
            palette,
            cell: (0, 0),
            offset: 0,
            seen: 0,
            is_cut: false,
            replies: Vec::new(),
            notices: Notices::default(),
            version: 0,
        }
    }

    /// Where the output has to continue when the app attaches again.
    pub fn offset(&self) -> u64 {
        self.offset
    }

    /// Changes whenever there is something new to draw.
    pub fn version(&self) -> u64 {
        self.version
    }

    /// The output now continues at `start`. Returns true when some of it is lost. The screen is then
    /// empty, and the program has to be asked to draw again.
    pub fn attached(&mut self, start: u64, seen: u64) -> bool {
        self.seen = seen;
        let is_lost = start != self.offset;
        if is_lost {
            self.parser = Processor::new();
            self.term.reset_state();
            self.offset = start;
            self.is_cut = true;
            self.version += 1;
        }
        is_lost
    }

    pub fn feed(&mut self, output: &[u8]) {
        let mut rest = output;
        if self.is_cut {
            // The first byte that cannot belong to a cut sequence or character.
            let start = rest.iter().position(|byte| matches!(byte, b'\n' | 0x1b));
            self.is_cut = start.is_none();
            let start = start.unwrap_or(rest.len());
            self.offset += start as u64;
            rest = &rest[start..];
        }

        let old = usize::try_from(self.seen.saturating_sub(self.offset)).unwrap_or(usize::MAX);
        let (old, new) = rest.split_at(old.min(rest.len()));
        if !old.is_empty() {
            self.parser.advance(&mut self.term, old);
            self.take_events(false);
        }
        if !new.is_empty() {
            self.parser.advance(&mut self.term, new);
            self.take_events(true);
        }
        self.offset += rest.len() as u64;
        self.version += 1;
    }

    fn take_events(&mut self, answers: bool) {
        let events = mem::take(&mut *self.events.0.lock().unwrap_or_else(PoisonError::into_inner));
        for event in events {
            let reply = match event {
                Event::PtyWrite(text) => text,
                Event::ColorRequest(index, format) => {
                    let color = self.palette.indexed(self.term.colors(), index);
                    format(color::rgb(color))
                }
                Event::TextAreaSizeRequest(format) => format(WindowSize {
                    num_lines: self.rows() as u16,
                    num_cols: self.columns() as u16,
                    cell_width: self.cell.0,
                    cell_height: self.cell.1,
                }),
                Event::Title(title) => {
                    self.notices.title = Some(title);
                    continue;
                }
                Event::ResetTitle => {
                    self.notices.title = Some(String::new());
                    continue;
                }
                Event::Bell if answers => {
                    self.notices.bell = true;
                    continue;
                }
                Event::ClipboardStore(_, text) if answers && text.len() <= MAX_COPY => {
                    self.notices.copied = Some(text);
                    continue;
                }
                // Reading the clipboard is not allowed, and the rest is of no use here.
                _ => continue,
            };
            if answers {
                self.replies.extend_from_slice(reply.as_bytes());
            }
        }
    }

    /// Answers to questions of the program. They have to be sent to it as if they were typed.
    pub fn take_replies(&mut self) -> Vec<u8> {
        mem::take(&mut self.replies)
    }

    pub fn take_notices(&mut self) -> Notices {
        mem::take(&mut self.notices)
    }

    /// The time when an update that the program holds back is shown anyway.
    pub fn held_until(&self) -> Option<Instant> {
        self.parser.sync_timeout().sync_timeout()
    }

    /// Shows an update that was held back for too long. Returns true when there was one.
    pub fn release(&mut self, now: Instant) -> bool {
        if self.held_until().is_none_or(|until| now < until) {
            return false;
        }
        self.parser.stop_sync(&mut self.term);
        self.take_events(true);
        self.version += 1;
        true
    }

    pub fn resize(&mut self, rows: usize, columns: usize, cell: (u16, u16)) {
        self.cell = cell;
        self.term.resize(Size::new(rows, columns));
        self.version += 1;
    }

    pub fn set_palette(&mut self, palette: Palette) {
        self.palette = palette;
        self.version += 1;
    }

    pub fn rows(&self) -> usize {
        self.term.screen_lines()
    }

    pub fn columns(&self) -> usize {
        self.term.columns()
    }

    /// Lines above the screen.
    pub fn history(&self) -> usize {
        self.term.history_size()
    }

    /// Lines between the bottom of the view and the bottom of the output.
    pub fn scrolled(&self) -> usize {
        self.term.grid().display_offset()
    }

    /// Moves the view up by `lines`, or down when negative.
    pub fn scroll(&mut self, lines: i32) {
        let lines = lines.clamp(-(self.scrolled() as i32), HISTORY as i32);
        self.term.scroll_display(Scroll::Delta(lines));
        self.version += 1;
    }

    pub fn scroll_to_end(&mut self) {
        self.term.scroll_display(Scroll::Bottom);
        self.version += 1;
    }

    /// The program uses the whole screen, and nothing goes into the history.
    pub fn is_full_screen(&self) -> bool {
        self.mode(TermMode::ALT_SCREEN)
    }

    /// The program wants to know about touches.
    pub fn takes_mouse(&self) -> bool {
        self.term.mode().intersects(TermMode::MOUSE_MODE)
    }

    pub fn has_bracketed_paste(&self) -> bool {
        self.mode(TermMode::BRACKETED_PASTE)
    }

    pub fn background(&self) -> u32 {
        self.palette.indexed(self.term.colors(), color::BACKGROUND)
    }

    pub fn cursor(&self) -> Cursor {
        let cursor = self.term.renderable_content().cursor;
        let style = self.term.cursor_style();
        let next = Point::new(cursor.point.line, cursor.point.column + 1);
        let is_wide = next.column < self.columns()
            && self.term.grid()[cursor.point]
                .flags
                .contains(alacritty_terminal::term::cell::Flags::WIDE_CHAR);
        Cursor {
            row: cursor.point.line.0 + self.scrolled() as i32,
            column: cursor.point.column.0,
            width: if is_wide { 2 } else { 1 },
            shape: match cursor.shape {
                CursorShape::Hidden => Shape::Hidden,
                CursorShape::Block | CursorShape::HollowBlock => Shape::Block,
                CursorShape::Underline => Shape::Underline,
                CursorShape::Beam => Shape::Bar,
            },
            blinks: style.blinking,
        }
    }

    fn mode(&self, mode: TermMode) -> bool {
        self.term.mode().contains(mode)
    }

    /// The place in the output below a row and column of the view, moved inside when it is outside.
    fn point(&self, row: i32, column: usize) -> Point {
        let line = (row - self.scrolled() as i32)
            .clamp(self.term.topmost_line().0, self.term.bottommost_line().0);
        Point::new(Line(line), Column(column.min(self.columns() - 1)))
    }
}

#[cfg(test)]
mod tests;
