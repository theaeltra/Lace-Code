//! What typing helpers have to know about a language.

use crate::highlight::Language;

pub(crate) enum Comment {
    Line(&'static str),
    Block(&'static str, &'static str),
}

pub(crate) fn comment(language: Option<Language>) -> Comment {
    match language {
        Some(
            Language::Rust
            | Language::Kotlin
            | Language::JavaScript
            | Language::TypeScript
            | Language::Tsx
            | Language::Json,
        ) => Comment::Line("//"),
        Some(Language::Css) => Comment::Block("/*", "*/"),
        Some(Language::Html | Language::Markdown) => Comment::Block("<!--", "-->"),
        Some(Language::Python | Language::Toml | Language::Bash) | None => Comment::Line("#"),
    }
}

/// Quotes that are closed automatically.
fn quotes(language: Option<Language>) -> &'static str {
    match language {
        // A single quote in Rust is a lifetime as often as a character.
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

/// The character that closes `open`, if it is one that comes in pairs.
pub(crate) fn closer(language: Option<Language>, open: char) -> Option<char> {
    match open {
        '(' => Some(')'),
        '[' => Some(']'),
        '{' => Some('}'),
        quote => quotes(language).contains(quote).then_some(quote),
    }
}

/// Whether the next line is one level deeper when a line ends with `last`.
pub(crate) fn indents_after(language: Option<Language>, last: char) -> bool {
    matches!(last, '(' | '[' | '{') || last == ':' && language == Some(Language::Python)
}
