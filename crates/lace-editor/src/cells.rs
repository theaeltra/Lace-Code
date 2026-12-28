//! Text on a grid. Every grapheme cluster takes a whole number of cells, so
//! wrapping, tapping, and cursor movement need no font and can be tested here.

use unicode_segmentation::UnicodeSegmentation;
use unicode_width::UnicodeWidthStr;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Kind {
    /// In the code font, one cell wide. Neighbors are drawn together.
    Plain,
    Tab,
    /// Drawn alone, centered in its cells: emoji, CJK, symbols.
    Single,
    /// Letters that join or stack, such as Arabic. Neighbors are drawn
    /// together so the font can shape them.
    Shaped,
    /// Control and direction characters. Drawn as a visible mark, because
    /// hidden ones can make code look different from what it does.
    Hidden,
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct Cell<'a> {
    pub text: &'a str,
    /// UTF-16 offset in the line.
    pub column: usize,
    /// Cells before this one in the unwrapped line.
    pub x: usize,
    pub width: usize,
    pub kind: Kind,
}

impl Cell<'_> {
    pub fn utf16_len(&self) -> usize {
        self.text.chars().map(char::len_utf16).sum()
    }
}

pub(crate) struct Cells<'a> {
    rest: &'a str,
    column: usize,
    x: usize,
    tab: usize,
}

pub(crate) fn cells(line: &str, tab: usize) -> Cells<'_> {
    Cells {
        rest: line,
        column: 0,
        x: 0,
        tab,
    }
}

/// The same cells as in the whole line, beginning at a row.
pub(crate) fn cells_from<'a>(line: &'a str, start: &RowStart, tab: usize) -> Cells<'a> {
    Cells {
        rest: &line[start.byte..],
        column: start.column,
        x: start.x,
        tab,
    }
}

impl<'a> Iterator for Cells<'a> {
    type Item = Cell<'a>;

    fn next(&mut self) -> Option<Cell<'a>> {
        let bytes = self.rest.as_bytes();
        let first = *bytes.first()?;
        let ascii_next = bytes.get(1).is_none_or(u8::is_ascii);
        let len = if first.is_ascii() && ascii_next {
            1
        } else {
            self.rest.graphemes(true).next()?.len()
        };
        let (text, rest) = self.rest.split_at(len);
        let (kind, width) = classify(text, self.x, self.tab);
        let cell = Cell {
            text,
            column: self.column,
            x: self.x,
            width,
            kind,
        };
        self.rest = rest;
        self.column += cell.utf16_len();
        self.x += width;
        Some(cell)
    }
}

fn classify(text: &str, x: usize, tab: usize) -> (Kind, usize) {
    let mut chars = text.chars();
    let first = chars.next().unwrap_or(' ');
    let alone = chars.next().is_none();
    if first == '\t' {
        return (Kind::Tab, tab - x % tab);
    }
    if first.is_control() || is_hidden(first) {
        return (Kind::Hidden, 1);
    }
    if alone && first < '\u{530}' && !('\u{300}'..='\u{36F}').contains(&first) {
        return (Kind::Plain, 1);
    }
    let width = text.width().clamp(1, 2);
    if is_shaped(first) {
        return (Kind::Shaped, width);
    }
    (Kind::Single, width)
}

fn is_hidden(c: char) -> bool {
    matches!(c,
        '\u{AD}'
        | '\u{61C}'
        | '\u{200B}'..='\u{200F}'
        | '\u{2028}'..='\u{202E}'
        | '\u{2060}'..='\u{206F}'
        | '\u{FEFF}'
        | '\u{FFF9}'..='\u{FFFB}'
        | '\u{E0000}'..='\u{E0FFF}')
}

/// Hebrew to Khmer, without the symbols and CJK that follow.
fn is_shaped(c: char) -> bool {
    matches!(c, '\u{590}'..='\u{10FF}' | '\u{1780}'..='\u{18AF}' | '\u{FB1D}'..='\u{FDFF}' | '\u{FE70}'..='\u{FEFE}')
}

/// Width of the whole line in cells.
pub(crate) fn width(line: &str, tab: usize) -> usize {
    if line.bytes().all(|b| (b' '..0x7F).contains(&b)) {
        return line.len();
    }
    cells(line, tab)
        .last()
        .map_or(0, |cell| cell.x + cell.width)
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct RowStart {
    /// UTF-16 offset in the line.
    pub column: usize,
    pub byte: usize,
    /// Cells before the row in the unwrapped line.
    pub x: usize,
    /// Empty cells drawn before the row, so wrapped code keeps its indent.
    pub indent: usize,
}

/// Where each row of a wrapped line starts. The first is always zero.
pub(crate) fn wrap(line: &str, columns: usize, tab: usize) -> Vec<RowStart> {
    let mut rows = vec![RowStart::default()];
    if line.len() <= columns && !line.contains('\t') {
        return rows;
    }
    let mut indent = 0;
    let mut leading = true;
    let mut row_x = 0;
    let mut row_indent = 0;
    let mut candidate: Option<RowStart> = None;
    let mut byte = 0;

    for cell in cells(line, tab) {
        let blank = matches!(cell.text, " " | "\t");
        if leading && !blank {
            leading = false;
            indent = if cell.x * 2 <= columns { cell.x } else { 0 };
        }
        let here = RowStart {
            column: cell.column,
            byte,
            x: cell.x,
            indent,
        };
        while row_indent + cell.x + cell.width - row_x > columns && cell.x > row_x {
            let start = candidate.take().filter(|c| c.x > row_x).unwrap_or(here);
            rows.push(start);
            row_x = start.x;
            row_indent = start.indent;
        }
        byte += cell.text.len();
        if !leading && breaks_after(cell.text) {
            candidate = Some(RowStart {
                column: cell.column + cell.utf16_len(),
                byte,
                x: cell.x + cell.width,
                indent,
            });
        }
    }
    rows
}

fn breaks_after(text: &str) -> bool {
    matches!(
        text,
        " " | "\t"
            | "("
            | "["
            | "{"
            | "}"
            | ")"
            | "]"
            | "?"
            | "|"
            | "/"
            | "&"
            | "."
            | ","
            | ";"
            | "-"
            | ":"
    ) || text.width() == 2
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rows(line: &str, columns: usize) -> Vec<String> {
        let starts = wrap(line, columns, 4);
        (0..starts.len())
            .map(|i| {
                let end = starts.get(i + 1).map_or(line.len(), |next| next.byte);
                " ".repeat(starts[i].indent) + &line[starts[i].byte..end]
            })
            .collect()
    }

    #[test]
    fn widths() {
        assert_eq!(width("abc", 4), 3);
        assert_eq!(width("\ta", 4), 5);
        assert_eq!(width("ab\ta", 4), 5);
        assert_eq!(width("漢字", 4), 4);
        assert_eq!(width("e\u{301}", 4), 1);
        assert_eq!(width("👨‍👩‍👧🇮🇩", 4), 4);
        assert_eq!(width("a\u{202E}b", 4), 3);
    }

    #[test]
    fn wraps_at_words_and_keeps_the_indent() {
        assert_eq!(rows("let a = b;", 20), ["let a = b;"]);
        assert_eq!(rows("one two three", 8), ["one two ", "three"]);
        assert_eq!(
            rows("  call(one, two)", 10),
            ["  call(", "  one, ", "  two)"]
        );
        assert_eq!(rows("abcdefghij", 4), ["abcd", "efgh", "ij"]);
        assert_eq!(rows("漢字漢字", 5), ["漢字", "漢字"]);
    }

    #[test]
    fn a_deep_indent_does_not_eat_the_row() {
        assert_eq!(rows("        abcdef", 10), ["        ab", "cdef"]);
    }

    #[test]
    fn wide_text_in_one_column_still_ends() {
        assert_eq!(rows("漢字", 1), ["漢", "字"]);
        assert_eq!(rows("\t\t", 1), ["\t", "\t"]);
    }
}
