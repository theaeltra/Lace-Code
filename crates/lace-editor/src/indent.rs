use crate::buffer::Buffer;
use crate::cells;
use crate::movement;

const SAMPLE: usize = 1000;

/// What one level of indent is made of.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Indentation {
    Tabs,
    Spaces(usize),
}

impl Indentation {
    /// Follows the file, or is `otherwise` when it has no indented lines.
    pub fn detect(buffer: &Buffer, otherwise: Self) -> Self {
        let mut tabs = 0;
        let mut spaces = 0;
        let mut steps = [0; 9];
        let mut previous = 0;
        for line in 0..buffer.line_count().min(SAMPLE) {
            let text = buffer.line(line);
            if text.trim().is_empty() {
                continue;
            }
            let indent = movement::indent(buffer, line);
            if indent.starts_with('\t') {
                tabs += 1;
                continue;
            }
            spaces += usize::from(!indent.is_empty());
            let step = indent.len().abs_diff(previous);
            if (2..steps.len()).contains(&step) {
                steps[step] += 1;
            }
            previous = indent.len();
        }
        if tabs > spaces {
            return Self::Tabs;
        }
        let best = (2..steps.len()).rev().max_by_key(|&step| steps[step]);
        match best {
            Some(step) if steps[step] > 0 => Self::Spaces(step),
            _ => otherwise,
        }
    }

    pub fn unit(self) -> String {
        match self {
            Self::Tabs => "\t".to_owned(),
            Self::Spaces(count) => " ".repeat(count),
        }
    }

    /// Cells of one level.
    pub fn width(self, tab: usize) -> usize {
        match self {
            Self::Tabs => tab,
            Self::Spaces(count) => count,
        }
    }

    /// What to insert at cell `x` to get to the next level.
    pub fn fill(self, x: usize) -> String {
        match self {
            Self::Tabs => "\t".to_owned(),
            Self::Spaces(count) => " ".repeat(count - x % count),
        }
    }
}

/// Cells before the first letter, or none for a blank line.
pub(crate) fn depth(buffer: &Buffer, line: usize, tab: usize) -> Option<usize> {
    let text = buffer.line(line);
    let letters = text.trim_start_matches([' ', '\t']);
    if letters.trim_start().is_empty() {
        return None;
    }
    Some(cells::width(&text[..text.len() - letters.len()], tab))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn detect(text: &str) -> Indentation {
        let buffer = Buffer::from_bytes(text.as_bytes()).unwrap();
        Indentation::detect(&buffer, Indentation::Spaces(4))
    }

    #[test]
    fn follows_the_file() {
        assert_eq!(detect(""), Indentation::Spaces(4));
        assert_eq!(detect("a\n  b\n    c\n  d\n"), Indentation::Spaces(2));
        assert_eq!(detect("a:\n    b\n\n    c\nd\n"), Indentation::Spaces(4));
        assert_eq!(detect("a\n\tb\n\t\tc\n  d\n"), Indentation::Tabs);
        // One odd line does not decide.
        assert_eq!(
            detect("a\n    b\n        c\n    d\na\n  b\n"),
            Indentation::Spaces(4)
        );
    }
}
