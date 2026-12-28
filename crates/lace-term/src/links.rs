use std::sync::LazyLock;

use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Line, Point};
use alacritty_terminal::term::cell::Flags;
use regex::Regex;

use crate::Terminal;

/// Screen lines that are joined to find a link that is broken at the edge.
const MAX_LINES: usize = 20;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Link {
    Url(String),
    /// Something that looks like a file. Whether it exists has to be checked.
    File {
        path: String,
        /// Counted from 1.
        line: Option<u32>,
        column: Option<u32>,
    },
}

static URL: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"https?://[^\s<>"'`{}|\\^│]+"#).expect("a valid pattern"));

/// A path followed by a position as compilers write it: `a.rs:1:2`, `a.ts(1,2)`, or
/// `"a.py", line 1`.
static FILE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r#"(?x)
        ((?:~|\.{1,2})?/?[\w.@+\-\[\]]+(?:/[\w.@+\-\[\]]+)*)
        (?: :(\d+)(?::(\d+))? | \((\d+)(?:,\ ?(\d+))?\) | ",\ line\ (\d+) )?
        "#,
    )
    .expect("a valid pattern")
});

impl Terminal {
    /// The link at a place in the view.
    pub fn link(&self, row: i32, column: usize) -> Option<Link> {
        let point = self.point(row, column);
        if let Some(link) = self.term.grid()[point].hyperlink() {
            // Other kinds could start any app.
            let uri = link.uri();
            return URL
                .find(uri)
                .is_some_and(|found| found.start() == 0)
                .then(|| Link::Url(uri.to_owned()));
        }

        let (text, at) = self.logical_line(point);
        let at = at?;
        for found in URL.find_iter(&text) {
            let url = trimmed(found.as_str());
            if (found.start()..found.start() + url.len()).contains(&at) {
                return Some(Link::Url(url.to_owned()));
            }
        }

        let found = FILE
            .captures_iter(&text)
            .find(|found| found.get_match().range().contains(&at))?;
        let number = |groups: &[usize]| {
            groups
                .iter()
                .find_map(|&group| found.get(group))
                .and_then(|digits| digits.as_str().parse().ok())
        };
        let line = number(&[2, 4, 6]);
        let path = found[1].trim_end_matches('.');
        // A lone word is only a file when a position follows it.
        let is_file = path.contains('/') && path.chars().any(char::is_alphanumeric)
            || line.is_some() && path.contains('.') && path.chars().any(char::is_alphabetic);
        is_file.then(|| Link::File {
            path: path.to_owned(),
            line,
            column: number(&[3, 5]),
        })
    }

    /// The text around a place, across lines that are broken at the edge, and the byte in it where
    /// the place is.
    fn logical_line(&self, point: Point) -> (String, Option<usize>) {
        let grid = self.term.grid();
        let last = self.term.last_column();
        let is_wrapped = |line: Line| grid[line][last].flags.contains(Flags::WRAPLINE);
        let mut first = point.line;
        while first > self.term.topmost_line()
            && (point.line - first.0).0 < MAX_LINES as i32
            && is_wrapped(first - 1usize)
        {
            first -= 1usize;
        }

        let mut text = String::new();
        let mut at = None;
        let mut line = first;
        loop {
            for column in (0..=last.0).map(Column) {
                if Point::new(line, column) == point {
                    at = Some(text.len());
                }
                let cell = &grid[line][column];
                if !cell
                    .flags
                    .intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER)
                {
                    text.push(cell.c);
                }
            }
            if line >= self.term.bottommost_line()
                || (line - point.line.0).0 >= MAX_LINES as i32
                || !is_wrapped(line)
            {
                return (text, at);
            }
            line += 1usize;
        }
    }
}

/// `url` without the punctuation of the sentence around it.
fn trimmed(url: &str) -> &str {
    let mut url = url;
    loop {
        let shorter = url.trim_end_matches(['.', ',', ';', ':', '!', '?', '*']);
        let is_open = |open: char, close: char| {
            shorter.ends_with(close)
                && shorter.matches(close).count() > shorter.matches(open).count()
        };
        let shorter = if is_open('(', ')') || is_open('[', ']') {
            &shorter[..shorter.len() - 1]
        } else {
            shorter
        };
        if shorter.len() == url.len() {
            return url;
        }
        url = shorter;
    }
}
