//! What typing depends on in a language: comments, and pairs that close by
//! themselves. An extension can replace both.

use crate::highlight::Language;

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Comment {
    Line(String),
    Block(String, String),
}

impl Comment {
    /// The marks are compared by position in the line, so only plain ones work.
    fn is_usable(&self) -> bool {
        let is_mark = |text: &String| {
            !text.is_empty() && text.len() <= 16 && text.chars().all(|c| c.is_ascii_graphic())
        };
        match self {
            Self::Line(mark) => is_mark(mark),
            Self::Block(open, close) => is_mark(open) && is_mark(close),
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub(crate) struct Syntax {
    pub comment: Comment,
    pairs: Vec<(char, char)>,
}

impl Syntax {
    pub fn of(language: Option<Language>) -> Self {
        let quotes = quotes(language).chars().map(|quote| (quote, quote));
        Self {
            comment: comment(language),
            pairs: [('(', ')'), ('[', ']'), ('{', '}')]
                .into_iter()
                .chain(quotes)
                .collect(),
        }
    }

    /// What closes `open` when it is typed.
    pub fn closer(&self, open: char) -> Option<char> {
        self.pairs
            .iter()
            .find(|pair| pair.0 == open)
            .map(|pair| pair.1)
    }

    /// Takes over what an extension says. The rest stays as it is.
    pub fn adopt(&mut self, comment: Option<Comment>, pairs: Option<Vec<(char, char)>>) {
        if let Some(comment) = comment.filter(Comment::is_usable) {
            self.comment = comment;
        }
        if let Some(mut pairs) = pairs {
            let is_sign = |c: char| !c.is_whitespace() && !c.is_control() && !c.is_alphanumeric();
            pairs.retain(|&(open, close)| is_sign(open) && is_sign(close));
            self.pairs = pairs;
        }
    }
}

fn comment(language: Option<Language>) -> Comment {
    let line = |mark: &str| Comment::Line(mark.into());
    let block = |open: &str, close: &str| Comment::Block(open.into(), close.into());
    match language {
        Some(
            Language::Rust
            | Language::Kotlin
            | Language::JavaScript
            | Language::TypeScript
            | Language::Tsx
            | Language::Json,
        ) => line("//"),
        Some(Language::Css) => block("/*", "*/"),
        Some(Language::Html | Language::Markdown) => block("<!--", "-->"),
        Some(Language::Python | Language::Toml | Language::Bash) | None => line("#"),
    }
}

fn quotes(language: Option<Language>) -> &'static str {
    match language {
        Some(Language::Rust | Language::Json) => "\"",
        Some(Language::JavaScript | Language::TypeScript | Language::Tsx) => "\"'`",
        Some(
            Language::Kotlin
            | Language::Python
            | Language::Css
            | Language::Html
            | Language::Toml
            | Language::Bash,
        ) => "\"'",
        Some(Language::Markdown) | None => "",
    }
}

/// Whether the line after one that ends in `last` is indented deeper.
pub(crate) fn indents_after(language: Option<Language>, last: char) -> bool {
    matches!(last, '(' | '[' | '{') || (last == ':' && language == Some(Language::Python))
}
