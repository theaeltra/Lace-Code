use std::ops::Range;

use regex::{Captures, Regex, RegexBuilder};

/// What to look for.
pub struct Query {
    pattern: Regex,
    is_word: bool,
    is_regex: bool,
}

/// Whether a letter belongs to a word. Letters outside ASCII always do.
pub fn is_word(c: char) -> bool {
    !c.is_whitespace() && (c.is_alphanumeric() || c == '_' || !c.is_ascii())
}

impl Query {
    /// The error says what is wrong with a regular expression.
    pub fn new(
        text: &str,
        match_case: bool,
        is_word: bool,
        is_regex: bool,
    ) -> Result<Self, String> {
        let pattern = if is_regex {
            text.to_owned()
        } else {
            regex::escape(text)
        };
        let pattern = RegexBuilder::new(&pattern)
            .case_insensitive(!match_case)
            .multi_line(true)
            .crlf(true)
            .build()
            .map_err(|error| match error {
                // The other lines repeat the pattern.
                regex::Error::Syntax(message) => {
                    let last = message.lines().last().unwrap_or_default();
                    last.trim_start_matches("error: ").to_owned()
                }
                error => error.to_string(),
            })?;
        Ok(Self {
            pattern,
            is_word,
            is_regex,
        })
    }

    /// The matches as byte positions, in their order.
    pub fn find(&self, text: &str) -> impl Iterator<Item = Range<usize>> {
        self.pattern
            .find_iter(text)
            .map(|found| found.range())
            .filter(|found| self.fits(text, found))
    }

    /// What replaces a match. Nothing when there is none at exactly this place.
    pub fn replacement(&self, text: &str, found: &Range<usize>, template: &str) -> Option<String> {
        let captures = self.pattern.captures_at(text, found.start)?;
        if captures.get_match().range() != *found {
            return None;
        }
        Some(if self.is_regex {
            expand(template, &captures)
        } else {
            template.to_owned()
        })
    }

    /// Whether a match may stand there, given the option for whole words.
    fn fits(&self, text: &str, found: &Range<usize>) -> bool {
        let is_word = |c: Option<char>| c.is_some_and(is_word);
        let before = text[..found.start].chars().next_back();
        let after = text[found.end..].chars().next();
        !self.is_word || !is_word(before) && !is_word(after)
    }
}

/// `$1` and `$&` stand for what was found, `$$` for a dollar sign, and `\n`,
/// `\t`, and `\\` for their characters, as in VS Code.
fn expand(template: &str, captures: &Captures) -> String {
    let group = |index: usize| captures.get(index).map_or("", |found| found.as_str());
    let mut out = String::new();
    let mut rest = template;
    while let Some(at) = rest.find(['$', '\\']) {
        out.push_str(&rest[..at]);
        let sign = &rest[at..at + 1];
        rest = &rest[at + 1..];
        let next = rest.chars().next();
        let mut used = 1;
        match (sign, next) {
            ("$", Some('$')) => out.push('$'),
            ("$", Some('&')) => out.push_str(group(0)),
            ("$", Some(digit)) if digit.is_ascii_digit() => {
                // Two digits only count when there are that many groups.
                let two = rest.get(..2).and_then(|two| two.parse::<usize>().ok());
                match two.filter(|&two| two < captures.len()) {
                    Some(two) => {
                        used = 2;
                        out.push_str(group(two));
                    }
                    None => out.push_str(group(digit as usize - '0' as usize)),
                }
            }
            ("\\", Some('n')) => out.push('\n'),
            ("\\", Some('t')) => out.push('\t'),
            ("\\", Some('\\')) => out.push('\\'),
            _ => {
                out.push_str(sign);
                used = 0;
            }
        }
        rest = &rest[used..];
    }
    out + rest
}
