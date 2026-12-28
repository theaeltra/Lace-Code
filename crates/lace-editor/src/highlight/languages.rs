use std::sync::LazyLock;

use tree_sitter::Query;
use tree_sitter_language::LanguageFn;

use super::style::Style;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Language {
    Rust,
    Kotlin,
    JavaScript,
    TypeScript,
    Tsx,
    Python,
    Json,
    Toml,
    Markdown,
    Html,
    Css,
    Bash,
}

impl Language {
    pub const ALL: [Self; 12] = [
        Self::Rust,
        Self::Kotlin,
        Self::JavaScript,
        Self::TypeScript,
        Self::Tsx,
        Self::Python,
        Self::Json,
        Self::Toml,
        Self::Markdown,
        Self::Html,
        Self::Css,
        Self::Bash,
    ];

    pub fn from_file_name(name: &str) -> Option<Self> {
        match name {
            "Cargo.lock" => return Some(Self::Toml),
            ".bashrc" | ".zshrc" | ".profile" | ".bash_profile" | "PKGBUILD" => {
                return Some(Self::Bash);
            }
            _ => {}
        }
        let (_, extension) = name.rsplit_once('.')?;
        match extension.to_ascii_lowercase().as_str() {
            "markdown" => Some(Self::Markdown),
            extension => Self::from_name(extension),
        }
    }

    /// Accepts the names used after a Markdown code fence.
    pub fn from_name(name: &str) -> Option<Self> {
        Some(match name.to_ascii_lowercase().as_str() {
            "rust" | "rs" => Self::Rust,
            "kotlin" | "kt" | "kts" => Self::Kotlin,
            "javascript" | "js" | "jsx" | "mjs" | "cjs" => Self::JavaScript,
            "typescript" | "ts" | "mts" | "cts" => Self::TypeScript,
            "tsx" => Self::Tsx,
            "python" | "py" | "pyi" => Self::Python,
            "json" | "jsonc" | "webmanifest" => Self::Json,
            "toml" => Self::Toml,
            "markdown" | "md" => Self::Markdown,
            "html" | "htm" => Self::Html,
            "css" => Self::Css,
            "bash" | "sh" | "shell" | "zsh" => Self::Bash,
            _ => return None,
        })
    }

    /// The name shown to the user.
    pub fn name(self) -> &'static str {
        match self {
            Self::Rust => "Rust",
            Self::Kotlin => "Kotlin",
            Self::JavaScript => "JavaScript",
            Self::TypeScript => "TypeScript",
            Self::Tsx => "TypeScript JSX",
            Self::Python => "Python",
            Self::Json => "JSON",
            Self::Toml => "TOML",
            Self::Markdown => "Markdown",
            Self::Html => "HTML",
            Self::Css => "CSS",
            Self::Bash => "Shell Script",
        }
    }

    pub(super) fn grammar(self) -> &'static Grammar {
        static GRAMMARS: [LazyLock<Grammar>; 12] = [
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_rust::LANGUAGE,
                    &[tree_sitter_rust::HIGHLIGHTS_QUERY, RUST_EXTRA],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_kotlin_ng::LANGUAGE,
                    &[include_str!("kotlin.scm")],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_javascript::LANGUAGE,
                    &[
                        tree_sitter_javascript::HIGHLIGHT_QUERY,
                        tree_sitter_javascript::JSX_HIGHLIGHT_QUERY,
                        JAVASCRIPT_EXTRA,
                    ],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_typescript::LANGUAGE_TYPESCRIPT,
                    &[
                        tree_sitter_javascript::HIGHLIGHT_QUERY,
                        tree_sitter_typescript::HIGHLIGHTS_QUERY,
                        JAVASCRIPT_EXTRA,
                    ],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_typescript::LANGUAGE_TSX,
                    &[
                        tree_sitter_javascript::HIGHLIGHT_QUERY,
                        tree_sitter_javascript::JSX_HIGHLIGHT_QUERY,
                        tree_sitter_typescript::HIGHLIGHTS_QUERY,
                        JAVASCRIPT_EXTRA,
                    ],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_python::LANGUAGE,
                    &[tree_sitter_python::HIGHLIGHTS_QUERY, PYTHON_EXTRA],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_json::LANGUAGE,
                    &[tree_sitter_json::HIGHLIGHTS_QUERY, JSON_EXTRA],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_toml_ng::LANGUAGE,
                    &[tree_sitter_toml_ng::HIGHLIGHTS_QUERY, TOML_EXTRA],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_md::LANGUAGE,
                    &[tree_sitter_md::HIGHLIGHT_QUERY_BLOCK],
                    tree_sitter_md::INJECTION_QUERY_BLOCK,
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_html::LANGUAGE,
                    &[tree_sitter_html::HIGHLIGHTS_QUERY],
                    tree_sitter_html::INJECTIONS_QUERY,
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_css::LANGUAGE,
                    &[tree_sitter_css::HIGHLIGHTS_QUERY],
                    "",
                )
            }),
            LazyLock::new(|| {
                Grammar::new(
                    tree_sitter_bash::LANGUAGE,
                    &[tree_sitter_bash::HIGHLIGHT_QUERY],
                    "",
                )
            }),
        ];
        &GRAMMARS[self as usize]
    }
}

// Later patterns win, so these correct the queries above them.
const RUST_EXTRA: &str = r#"
(integer_literal) @number
(float_literal) @number
((identifier) @constant (#match? @constant "^[A-Z][A-Z0-9_]+$"))
(let_declaration pattern: (identifier) @variable)
"#;
const JAVASCRIPT_EXTRA: &str = r#"
((identifier) @constant (#match? @constant "^[A-Z][A-Z0-9_]+$"))
"#;
const PYTHON_EXTRA: &str = r#"
((identifier) @constant (#match? @constant "^[A-Z][A-Z0-9_]+$"))
"#;
const TOML_EXTRA: &str = r#"
(pair (bare_key) @property)
(pair (dotted_key (bare_key) @property))
"#;
const JSON_EXTRA: &str = "(pair key: (string) @string.special.key)";

/// The grammar for the text inside Markdown paragraphs.
static MARKDOWN_INLINE: LazyLock<Grammar> = LazyLock::new(|| {
    Grammar::new(
        tree_sitter_md::INLINE_LANGUAGE,
        &[tree_sitter_md::HIGHLIGHT_QUERY_INLINE],
        tree_sitter_md::INJECTION_QUERY_INLINE,
    )
});

pub(super) fn injected(name: &str) -> Option<&'static Grammar> {
    if name == "markdown_inline" {
        return Some(&MARKDOWN_INLINE);
    }
    Language::from_name(name).map(Language::grammar)
}

pub(super) struct Grammar {
    pub language: tree_sitter::Language,
    pub highlights: Query,
    /// Style of each capture, by capture index.
    pub styles: Vec<Option<Style>>,
    pub injections: Option<Injections>,
}

pub(super) struct Injections {
    pub query: Query,
    pub content: u32,
    pub language: Option<u32>,
    /// Language set by the pattern itself, by pattern index.
    pub fixed: Vec<Option<Box<str>>>,
}

impl Grammar {
    fn new(language: LanguageFn, highlights: &[&str], injections: &str) -> Self {
        let language = tree_sitter::Language::new(language);
        let highlights = Query::new(&language, &highlights.join("\n"))
            .expect("bundled highlight queries are tested");
        let styles = highlights
            .capture_names()
            .iter()
            .map(|name| Style::from_capture(name))
            .collect();
        let injections = (!injections.is_empty()).then(|| Injections::new(&language, injections));
        Self {
            language,
            highlights,
            styles,
            injections,
        }
    }
}

impl Injections {
    fn new(language: &tree_sitter::Language, source: &str) -> Self {
        let query = Query::new(language, source).expect("bundled injection queries are tested");
        let fixed = (0..query.pattern_count())
            .map(|pattern| {
                query
                    .property_settings(pattern)
                    .iter()
                    .find(|property| &*property.key == "injection.language")
                    .and_then(|property| property.value.clone())
            })
            .collect();
        Self {
            content: query
                .capture_index_for_name("injection.content")
                .expect("bundled injection queries are tested"),
            language: query.capture_index_for_name("injection.language"),
            fixed,
            query,
        }
    }
}
