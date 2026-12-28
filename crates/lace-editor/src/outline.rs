//! The symbols of a document.

use crate::Document;
use crate::highlight::Symbol;
use crate::position::CharPos;

impl Document {
    /// In the order of the text. Empty until the highlighter has listed them.
    pub fn symbols(&self) -> &[Symbol] {
        &self.symbols
    }

    /// Changes with every new list of symbols.
    pub fn outline_revision(&self) -> u64 {
        self.outline_revision
    }

    /// The innermost symbol around the main cursor.
    pub fn symbol_at_cursor(&self) -> Option<usize> {
        let head = self.selection.head;
        let before = self.symbols.partition_point(|symbol| symbol.start <= head);
        self.symbols[..before]
            .iter()
            .rposition(|symbol| symbol.end >= head)
    }

    /// Line and column in characters, both from 1.
    pub fn line_and_column(&self, pos: CharPos) -> (usize, usize) {
        let line = self.buffer.line_of(pos);
        (line + 1, pos.0 - self.buffer.line_start(line).0 + 1)
    }

    pub fn cursor_place(&self) -> (usize, usize) {
        self.line_and_column(self.selection.head)
    }

    pub(crate) fn list_symbols(&mut self, symbols: Vec<Symbol>) {
        if self.symbols != symbols {
            self.symbols = symbols;
            self.outline_revision += 1;
        }
    }

    /// Keeps the symbols in place while the text changes, until there are new
    /// ones.
    pub(crate) fn shift_symbols(&mut self, start: CharPos, end: CharPos, added: usize) {
        let shift = |pos: &mut CharPos| {
            if *pos >= end {
                pos.0 = pos.0 - (end.0 - start.0) + added;
            } else if *pos > start {
                *pos = start;
            }
        };
        for symbol in &mut self.symbols {
            shift(&mut symbol.start);
            shift(&mut symbol.end);
            shift(&mut symbol.at);
        }
    }
}
