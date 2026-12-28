use std::cmp::Reverse;
use std::collections::HashMap;
use std::ops::Range;

use ropey::Rope;
use tree_sitter::{Node, Parser, QueryCursor, StreamingIterator, Tree};

use super::languages::{self, Grammar, Language};
use super::style::Style;
use crate::spans::{Span, Spans};

/// HTML in Markdown with a script in it needs three.
const MAX_DEPTH: usize = 3;
const MAX_INJECTION: usize = 128 * 1024;
/// Smaller injections are parsed again instead of kept.
const KEEP_INJECTION: usize = 4 * 1024;

pub(super) struct Painter {
    grammar: &'static Grammar,
    parser: Parser,
    injected: HashMap<Range<usize>, Tree>,
}

struct Injection<'tree> {
    grammar: &'static Grammar,
    content: Node<'tree>,
}

pub(super) fn chunk(text: &Rope, byte: usize) -> &[u8] {
    if byte >= text.len_bytes() {
        return &[];
    }
    let (chunk, start, ..) = text.chunk_at_byte(byte);
    &chunk.as_bytes()[byte - start..]
}

impl Painter {
    pub fn new(language: Language) -> Self {
        Self {
            grammar: language.grammar(),
            parser: Parser::new(),
            injected: HashMap::new(),
        }
    }

    pub fn grammar(&self) -> &'static Grammar {
        self.grammar
    }

    /// The text changed, so kept trees no longer fit.
    pub fn forget(&mut self) {
        self.injected.clear();
    }

    /// Adds the rest of embedded code that these lines touch. An edit there can
    /// change the meaning of everything after it.
    pub fn expand(&self, tree: &Tree, text: &Rope, lines: Range<usize>) -> Range<usize> {
        let mut expanded = lines.clone();
        let bytes = text.line_to_byte(lines.start)..text.line_to_byte(lines.end);
        each_injection(self.grammar, tree.root_node(), text, &bytes, |found| {
            // The name of the language counts too, even if it is now unknown.
            for node in [Some(found.content), found.language].into_iter().flatten() {
                if node.start_position().row < lines.end && node.end_position().row >= lines.start {
                    let last = found.content.end_position().row;
                    expanded.start = expanded.start.min(found.content.start_position().row);
                    expanded.end = expanded.end.max(last + 1).min(text.len_lines());
                }
            }
        });
        expanded
    }

    pub fn paint(&mut self, tree: &Tree, text: &Rope, lines: Range<usize>, spans: &mut Spans) {
        let start = text.line_to_byte(lines.start);
        let end = text.line_to_byte(lines.end);
        let mut styles = vec![Style::Plain; end - start];
        self.paint_layer(self.grammar, tree.root_node(), text, start, &mut styles, 0);
        for line in lines {
            let from = text.line_to_byte(line);
            let to = text.line_to_byte(line + 1);
            spans.set(
                line,
                line_spans(text.line(line), &styles[from - start..to - start]),
            );
        }
    }

    fn paint_layer(
        &mut self,
        grammar: &'static Grammar,
        root: Node,
        text: &Rope,
        base: usize,
        styles: &mut [Style],
        depth: usize,
    ) {
        let bytes = base..base + styles.len();
        let mut found = Vec::new();
        let mut cursor = QueryCursor::new();
        cursor.set_byte_range(bytes.clone());
        let mut matches = cursor.matches(&grammar.highlights, root, |node: Node| {
            text.byte_slice(node.byte_range()).chunks()
        });
        while let Some(found_match) = matches.next() {
            for capture in found_match.captures() {
                let Some(style) = grammar.styles[capture.index as usize] else {
                    continue;
                };
                let range = capture.node.byte_range();
                let style = if style == Style::Keyword {
                    Style::for_keyword(&String::from(text.byte_slice(range.clone())))
                } else {
                    style
                };
                found.push((
                    range.start,
                    Reverse(range.end),
                    found_match.pattern_index,
                    style,
                ));
            }
        }
        // Outer nodes first, then the later pattern for the same node.
        found.sort_by_key(|&(start, end, pattern, _)| (start, end, pattern));
        for (start, Reverse(end), _, style) in found {
            let start = start.max(bytes.start);
            let end = end.min(bytes.end);
            if start < end {
                styles[start - base..end - base].fill(style);
            }
        }

        if depth == MAX_DEPTH {
            return;
        }
        for injection in injections(grammar, root, text, &bytes) {
            if let Some(tree) = self.parse_injection(&injection, text) {
                let root = tree.root_node();
                self.paint_layer(injection.grammar, root, text, base, styles, depth + 1);
            }
        }
    }

    fn parse_injection(&mut self, injection: &Injection, text: &Rope) -> Option<Tree> {
        let content = injection.content;
        if let Some(tree) = self.injected.get(&content.byte_range()) {
            return Some(tree.clone());
        }
        // Children are markers of the outer language, such as `>` in a quote.
        let mut ranges = Vec::new();
        let mut rest = content.range();
        for child in content.children(&mut content.walk()) {
            let mut before = rest;
            before.end_byte = child.start_byte();
            before.end_point = child.start_position();
            if before.start_byte < before.end_byte {
                ranges.push(before);
            }
            rest.start_byte = child.end_byte();
            rest.start_point = child.end_position();
        }
        if rest.start_byte < rest.end_byte {
            ranges.push(rest);
        }
        if ranges.is_empty() {
            return None;
        }
        self.parser.set_language(&injection.grammar.language).ok()?;
        self.parser.set_included_ranges(&ranges).ok()?;
        let tree = self
            .parser
            .parse_with_options(&mut |byte, _| chunk(text, byte), None, None)?;
        if content.byte_range().len() > KEEP_INJECTION {
            self.injected.insert(content.byte_range(), tree.clone());
        }
        Some(tree)
    }
}

struct Found<'tree> {
    content: Node<'tree>,
    language: Option<Node<'tree>>,
    grammar: Option<&'static Grammar>,
}

fn injections<'tree>(
    grammar: &'static Grammar,
    root: Node<'tree>,
    text: &Rope,
    bytes: &Range<usize>,
) -> Vec<Injection<'tree>> {
    let mut injections = Vec::new();
    each_injection(grammar, root, text, bytes, |found| {
        let content = found.content;
        let range = content.byte_range();
        let visible = range.start < bytes.end && range.end > bytes.start;
        if visible
            && range.len() <= MAX_INJECTION
            && let Some(grammar) = found.grammar
        {
            injections.push(Injection { grammar, content });
        }
    });
    injections
}

fn each_injection<'tree>(
    grammar: &'static Grammar,
    root: Node<'tree>,
    text: &Rope,
    bytes: &Range<usize>,
    mut each: impl FnMut(Found<'tree>),
) {
    let Some(injections) = &grammar.injections else {
        return;
    };
    let mut cursor = QueryCursor::new();
    cursor.set_byte_range(bytes.clone());
    let mut matches = cursor.matches(&injections.query, root, |node: Node| {
        text.byte_slice(node.byte_range()).chunks()
    });
    while let Some(found_match) = matches.next() {
        let node_of = |index: u32| {
            let mut captures = found_match.captures().iter();
            captures
                .find(|capture| capture.index == index)
                .map(|capture| capture.node)
        };
        let Some(content) = node_of(injections.content) else {
            continue;
        };
        let language = injections.language.and_then(node_of);
        let grammar = match (&injections.fixed[found_match.pattern_index], language) {
            (Some(name), _) => languages::injected(name),
            (None, Some(node)) => {
                languages::injected(&String::from(text.byte_slice(node.byte_range())))
            }
            (None, None) => None,
        };
        each(Found {
            content,
            language,
            grammar,
        });
    }
}

fn line_spans(line: ropey::RopeSlice, styles: &[Style]) -> Vec<Span> {
    let mut spans: Vec<Span> = Vec::new();
    let mut byte = 0;
    let mut column = 0;
    let mut add = |column: u32, len: u32, style: Style| {
        if style == Style::Plain {
            return;
        }
        match spans.last_mut() {
            Some(last) if last.end == column && last.style == style => last.end += len,
            _ => spans.push(Span {
                start: column,
                end: column + len,
                style,
            }),
        }
    };
    for part in line.chunks() {
        for c in part.chars() {
            if c != '\n' {
                add(column, c.len_utf16() as u32, styles[byte]);
            }
            column += c.len_utf16() as u32;
            byte += c.len_utf8();
        }
    }
    spans
}
