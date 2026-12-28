//! The definitions in a file, for breadcrumbs and for going to one by name.

use std::cmp::Reverse;
use std::collections::HashMap;
use std::sync::LazyLock;

use ropey::Rope;
use tree_sitter::{Node, Query, QueryCursor, StreamingIterator, Tree};

use super::languages::Language;
use crate::position::CharPos;

/// Data files can have far more than anyone would look through.
const MOST: usize = 10_000;
const MAX_NAME: usize = 100;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SymbolKind {
    Module,
    Class,
    Struct,
    Interface,
    Enum,
    EnumMember,
    Function,
    Method,
    Field,
    Constant,
    Variable,
    Property,
    Heading,
    Tag,
    Rule,
}

impl SymbolKind {
    fn from_capture(name: &str) -> Option<Self> {
        Some(match name {
            "module" => Self::Module,
            "class" => Self::Class,
            "struct" => Self::Struct,
            "interface" => Self::Interface,
            "enum" => Self::Enum,
            "enum_member" => Self::EnumMember,
            "function" => Self::Function,
            "method" => Self::Method,
            "field" => Self::Field,
            "constant" => Self::Constant,
            "variable" => Self::Variable,
            "property" => Self::Property,
            "heading" => Self::Heading,
            "tag" => Self::Tag,
            "rule" => Self::Rule,
            _ => return None,
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Symbol {
    pub name: String,
    pub kind: SymbolKind,
    /// How many other symbols it is in.
    pub depth: usize,
    /// The whole definition.
    pub start: CharPos,
    pub end: CharPos,
    /// Where its name is.
    pub at: CharPos,
}

enum Capture {
    Kind(SymbolKind),
    Name,
    /// The name goes from the start of the definition to the end of this node.
    Head,
    /// The name goes from the start of the definition to this node.
    Body,
}

struct Outline {
    query: Query,
    captures: Vec<Capture>,
}

const RUST: &str = "
(mod_item name: (_) @name) @module
(struct_item name: (_) @name) @struct
(union_item name: (_) @name) @struct
(type_item name: (_) @name) @struct
(enum_item name: (_) @name) @enum
(enum_variant name: (_) @name) @enum_member
(trait_item name: (_) @name) @interface
(impl_item type: (_) @head) @class
(impl_item body: (declaration_list (function_item name: (_) @name) @method))
(trait_item body: (declaration_list (function_item name: (_) @name) @method))
(trait_item body: (declaration_list (function_signature_item name: (_) @name) @method))
(function_item name: (_) @name) @function
(function_signature_item name: (_) @name) @function
(macro_definition name: (_) @name) @function
(const_item name: (_) @name) @constant
(static_item name: (_) @name) @constant
(field_declaration name: (_) @name) @field
";

const KOTLIN: &str = "
(class_declaration \"interface\" name: (_) @name) @interface
(class_declaration name: (_) @name) @class
(object_declaration name: (_) @name) @class
(companion_object) @class @name
(type_alias (identifier) @name) @class
(enum_entry (identifier) @name) @enum_member
(class_body (function_declaration name: (_) @name) @method)
(enum_class_body (function_declaration name: (_) @name) @method)
(function_declaration name: (_) @name) @function
(source_file (property_declaration (variable_declaration (identifier) @name)) @property)
(class_body (property_declaration (variable_declaration (identifier) @name)) @property)
(enum_class_body (property_declaration (variable_declaration (identifier) @name)) @property)
";

const JAVASCRIPT: &str = "
(function_declaration name: (_) @name) @function
(generator_function_declaration name: (_) @name) @function
(class_declaration name: (_) @name) @class
(method_definition name: (_) @name) @method
(variable_declarator name: (identifier) @name
  value: [(arrow_function) (function_expression) (generator_function)]) @function
(program (lexical_declaration (variable_declarator name: (identifier) @name) @variable))
(program (variable_declaration (variable_declarator name: (identifier) @name) @variable))
(program (export_statement
  (lexical_declaration (variable_declarator name: (identifier) @name) @variable)))
";

const JAVASCRIPT_FIELDS: &str = "(field_definition property: (_) @name) @field";

const TYPESCRIPT: &str = "
(interface_declaration name: (_) @name) @interface
(type_alias_declaration name: (_) @name) @interface
(enum_declaration name: (_) @name) @enum
(enum_body name: (_) @name @enum_member)
(enum_assignment name: (_) @name) @enum_member
(abstract_class_declaration name: (_) @name) @class
(internal_module name: (_) @name) @module
(module name: (_) @name) @module
(function_signature name: (_) @name) @function
(method_signature name: (_) @name) @method
(abstract_method_signature name: (_) @name) @method
(interface_body (property_signature name: (_) @name) @property)
(public_field_definition name: (_) @name) @field
";

const PYTHON: &str = "
(class_definition name: (_) @name) @class
(class_definition body: (block (function_definition name: (_) @name) @method))
(class_definition body: (block
  (decorated_definition (function_definition name: (_) @name) @method)))
(function_definition name: (_) @name) @function
(module (expression_statement (assignment left: (identifier) @name) @variable))
";

const JSON: &str = "(pair key: (string (string_content) @name)) @property";

const TOML: &str = "
(table [(bare_key) (quoted_key) (dotted_key)] @name) @module
(table_array_element [(bare_key) (quoted_key) (dotted_key)] @name) @module
(pair [(bare_key) (quoted_key) (dotted_key)] @name) @property
";

const MARKDOWN: &str = "
(atx_heading heading_content: (_) @name) @heading
(setext_heading heading_content: (_) @name) @heading
";

const HTML: &str = "
(element [(start_tag (tag_name) @name) (self_closing_tag (tag_name) @name)]) @tag
(script_element (start_tag (tag_name) @name)) @tag
(style_element (start_tag (tag_name) @name)) @tag
";

const CSS: &str = "
(rule_set (selectors) @name) @rule
(media_statement (block) @body) @rule
(supports_statement (block) @body) @rule
(keyframes_statement (keyframe_block_list) @body) @rule
";

const BASH: &str = "
(function_definition name: (_) @name) @function
(program (variable_assignment name: (variable_name) @name) @variable)
(program (declaration_command
  (variable_assignment name: (variable_name) @name) @variable))
";

impl Outline {
    fn new(language: Language) -> Self {
        let source = match language {
            Language::Rust => RUST.to_owned(),
            Language::Kotlin => KOTLIN.to_owned(),
            Language::JavaScript => [JAVASCRIPT, JAVASCRIPT_FIELDS].concat(),
            Language::TypeScript | Language::Tsx => [JAVASCRIPT, TYPESCRIPT].concat(),
            Language::Python => PYTHON.to_owned(),
            Language::Json => JSON.to_owned(),
            Language::Toml => TOML.to_owned(),
            Language::Markdown => MARKDOWN.to_owned(),
            Language::Html => HTML.to_owned(),
            Language::Css => CSS.to_owned(),
            Language::Bash => BASH.to_owned(),
        };
        let query = Query::new(&language.grammar().language, &source)
            .unwrap_or_else(|error| panic!("{language:?}: {error}"));
        let captures = query
            .capture_names()
            .iter()
            .map(|&name| match name {
                "name" => Capture::Name,
                "head" => Capture::Head,
                "body" => Capture::Body,
                kind => Capture::Kind(SymbolKind::from_capture(kind).expect("a known kind")),
            })
            .collect();
        Self { query, captures }
    }

    fn of(language: Language) -> &'static Self {
        static OUTLINES: [LazyLock<Outline>; Language::ALL.len()] = [
            LazyLock::new(|| Outline::new(Language::Rust)),
            LazyLock::new(|| Outline::new(Language::Kotlin)),
            LazyLock::new(|| Outline::new(Language::JavaScript)),
            LazyLock::new(|| Outline::new(Language::TypeScript)),
            LazyLock::new(|| Outline::new(Language::Tsx)),
            LazyLock::new(|| Outline::new(Language::Python)),
            LazyLock::new(|| Outline::new(Language::Json)),
            LazyLock::new(|| Outline::new(Language::Toml)),
            LazyLock::new(|| Outline::new(Language::Markdown)),
            LazyLock::new(|| Outline::new(Language::Html)),
            LazyLock::new(|| Outline::new(Language::Css)),
            LazyLock::new(|| Outline::new(Language::Bash)),
        ];
        &OUTLINES[language as usize]
    }
}

/// In the order of the text.
pub(super) fn symbols(language: Language, tree: &Tree, text: &Rope) -> Vec<Symbol> {
    let outline = Outline::of(language);
    let mut cursor = QueryCursor::new();
    let mut matches = cursor.matches(&outline.query, tree.root_node(), |node: Node| {
        text.byte_slice(node.byte_range()).chunks()
    });
    // The first pattern counts when several fit one definition.
    let mut found: HashMap<usize, (usize, usize, Symbol)> = HashMap::new();
    while let Some(found_match) = matches.next() {
        let (mut definition, mut name) = (None, None);
        for capture in found_match.captures() {
            let kind = &outline.captures[capture.index as usize];
            match kind {
                Capture::Kind(kind) => definition = Some((*kind, capture.node)),
                part => name = Some((part, capture.node)),
            }
        }
        let (Some((kind, node)), Some((part, named))) = (definition, name) else {
            continue;
        };
        let pattern = found_match.pattern_index;
        let is_better = found
            .get(&node.id())
            .is_none_or(|(known, ..)| pattern < *known);
        if !is_better {
            continue;
        }
        let (at, end) = match part {
            Capture::Head => (node.start_byte(), named.end_byte()),
            Capture::Body => (node.start_byte(), named.start_byte()),
            _ => (named.start_byte(), named.end_byte()),
        };
        let name = match node.kind() {
            // Without a name of its own it would show its whole body.
            "companion_object" => "companion object".to_owned(),
            _ => short(text, at, end) + &marks(language, named, text),
        };
        let symbol = Symbol {
            name,
            kind,
            depth: 0,
            start: CharPos(text.byte_to_char(node.start_byte())),
            end: CharPos(text.byte_to_char(node.end_byte())),
            at: CharPos(text.byte_to_char(at)),
        };
        found.insert(node.id(), (pattern, level(node), symbol));
        if found.len() == MOST {
            break;
        }
    }

    let mut found: Vec<(usize, Symbol)> = found
        .into_values()
        .map(|(_, level, symbol)| (level, symbol))
        .collect();
    found.sort_by_key(|(_, symbol)| (symbol.start, Reverse(symbol.end)));
    if language == Language::Markdown {
        extend_headings(&mut found, CharPos(text.len_chars()));
    }
    let mut symbols: Vec<Symbol> = found.into_iter().map(|(_, symbol)| symbol).collect();
    let mut around: Vec<CharPos> = Vec::new();
    for symbol in &mut symbols {
        while around.last().is_some_and(|&end| end <= symbol.start) {
            around.pop();
        }
        symbol.depth = around.len();
        around.push(symbol.end);
    }
    symbols
}

/// The level of a Markdown heading, and 0 for everything else.
fn level(node: Node) -> usize {
    let mut cursor = node.walk();
    node.children(&mut cursor)
        .find_map(|child| match child.kind() {
            "atx_h1_marker" | "setext_h1_underline" => Some(1),
            "atx_h2_marker" | "setext_h2_underline" => Some(2),
            "atx_h3_marker" => Some(3),
            "atx_h4_marker" => Some(4),
            "atx_h5_marker" => Some(5),
            "atx_h6_marker" => Some(6),
            _ => None,
        })
        .unwrap_or(0)
}

/// A heading covers the text up to the next one that is not below it.
fn extend_headings(headings: &mut [(usize, Symbol)], end: CharPos) {
    let mut open: Vec<usize> = Vec::new();
    for index in 0..headings.len() {
        let (level, start) = (headings[index].0, headings[index].1.start);
        while let Some(&last) = open.last()
            && headings[last].0 >= level
        {
            headings[last].1.end = start;
            open.pop();
        }
        open.push(index);
    }
    for index in open {
        headings[index].1.end = end;
    }
}

/// One line without needless blanks.
fn short(text: &Rope, start: usize, end: usize) -> String {
    let mut name = String::new();
    let mut length = 0;
    let mut has_gap = false;
    for c in text.byte_slice(start..end).chars() {
        if c.is_whitespace() {
            has_gap = !name.is_empty();
            continue;
        }
        if length >= MAX_NAME {
            name.push('…');
            break;
        }
        if has_gap {
            name.push(' ');
            length += 1;
            has_gap = false;
        }
        name.push(c);
        length += 1;
    }
    name
}

/// The id and the classes of an HTML element, written as in CSS.
fn marks(language: Language, name: Node, text: &Rope) -> String {
    let (Language::Html, Some(tag)) = (language, name.parent()) else {
        return String::new();
    };
    let mut marks = String::new();
    let mut cursor = tag.walk();
    for attribute in tag.named_children(&mut cursor) {
        let Some(key) = attribute.named_child(0) else {
            continue;
        };
        let mark = match short(text, key.start_byte(), key.end_byte()).as_str() {
            "id" => '#',
            "class" => '.',
            _ => continue,
        };
        let Some(value) = attribute.named_child(1) else {
            continue;
        };
        let value = short(text, value.start_byte(), value.end_byte());
        for word in value.trim_matches(['"', '\'']).split_whitespace() {
            marks.push(mark);
            marks.push_str(word);
        }
    }
    marks
}
