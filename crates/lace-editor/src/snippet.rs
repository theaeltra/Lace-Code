//! Snippets in the format of VS Code: `for ${1:item} in ${2:list} {\n\t$0\n}`.
//! Transforms such as `${1/a/b/}` are read, but the text stays as it is.

use std::collections::{BTreeMap, HashMap};
use std::ops::Range;

use crate::buffer::normalize;
use crate::document::{Change, Cursors, Document, Selection};
use crate::history::EditKind;
use crate::lines::mapped;
use crate::movement;
use crate::position::CharPos;

const MAX_DEPTH: usize = 50;
/// Snippets can repeat each other's text, so a small one can grow without end.
const MAX_STEPS: usize = 10_000;
const MAX_LEN: usize = 1_000_000;

#[derive(PartialEq, Debug)]
enum Node {
    Text(String),
    Stop(u32, Vec<Node>),
    Variable(String, Option<Vec<Node>>),
}

struct Reader<'a> {
    body: &'a [char],
    pos: usize,
}

/// A placeholder that is never closed.
struct Unclosed;

impl Reader<'_> {
    fn peek(&self) -> Option<char> {
        self.body.get(self.pos).copied()
    }

    fn eat(&mut self, wanted: char) -> bool {
        let found = self.peek() == Some(wanted);
        self.pos += usize::from(found);
        found
    }

    fn take_while(&mut self, wanted: impl Fn(char) -> bool) -> String {
        let start = self.pos;
        while self.peek().is_some_and(&wanted) {
            self.pos += 1;
        }
        self.body[start..self.pos].iter().collect()
    }

    /// Up to the end, or up to and including the `}` around it.
    fn nodes(&mut self, depth: usize) -> Result<Vec<Node>, Unclosed> {
        if depth > MAX_DEPTH {
            return Err(Unclosed);
        }
        let mut nodes = Vec::new();
        let mut text = String::new();
        loop {
            let Some(c) = self.peek() else {
                if depth > 0 {
                    return Err(Unclosed);
                }
                break;
            };
            self.pos += 1;
            match c {
                '\\' => match self.peek() {
                    Some(next @ ('$' | '}' | '\\')) => {
                        self.pos += 1;
                        text.push(next);
                    }
                    _ => text.push('\\'),
                },
                '}' if depth > 0 => break,
                '$' => match self.dollar(depth)? {
                    Some(node) => {
                        if !text.is_empty() {
                            nodes.push(Node::Text(std::mem::take(&mut text)));
                        }
                        nodes.push(node);
                    }
                    None => text.push('$'),
                },
                c => text.push(c),
            }
        }
        if !text.is_empty() {
            nodes.push(Node::Text(text));
        }
        Ok(nodes)
    }

    /// What follows a `$`. None when it is only a dollar sign.
    fn dollar(&mut self, depth: usize) -> Result<Option<Node>, Unclosed> {
        let start = self.pos;
        let in_braces = self.eat('{');
        let digits = self.take_while(|c| c.is_ascii_digit());
        let name = if digits.is_empty() {
            self.take_while(|c| c.is_ascii_alphanumeric() || c == '_')
        } else {
            String::new()
        };
        let number = digits.parse::<u32>().ok();
        let node = |content: Option<Vec<Node>>| match number {
            Some(number) => Node::Stop(number, content.unwrap_or_default()),
            None => Node::Variable(name.clone(), content),
        };
        if number.is_some() || !name.is_empty() {
            if !in_braces || self.eat('}') {
                return Ok(Some(node(None)));
            }
            if self.eat(':') {
                return Ok(Some(node(Some(self.nodes(depth + 1)?))));
            }
            if self.eat('/') {
                self.skip_transform()?;
                return Ok(Some(node(None)));
            }
            if number.is_some() && self.eat('|') {
                let first = self.first_choice()?;
                return Ok(Some(node(Some(vec![Node::Text(first)]))));
            }
        }
        self.pos = start;
        Ok(None)
    }

    fn skip_transform(&mut self) -> Result<(), Unclosed> {
        // The expression, then the replacement, which can contain `${1:/upcase}`.
        for is_replacement in [false, true] {
            loop {
                let c = self.peek().ok_or(Unclosed)?;
                self.pos += 1;
                match c {
                    '/' => break,
                    '\\' => self.pos += 1,
                    '$' if is_replacement && self.eat('{') => {
                        self.take_while(|c| c != '}');
                    }
                    _ => {}
                }
            }
        }
        self.take_while(|c| c.is_ascii_alphabetic());
        if self.eat('}') { Ok(()) } else { Err(Unclosed) }
    }

    fn first_choice(&mut self) -> Result<String, Unclosed> {
        let mut first = String::new();
        let mut is_first = true;
        loop {
            let mut c = self.peek().ok_or(Unclosed)?;
            self.pos += 1;
            match c {
                ',' => {
                    is_first = false;
                    continue;
                }
                '|' if self.eat('}') => return Ok(first),
                '\\' if matches!(self.peek(), Some(',' | '|' | '\\')) => {
                    c = self.body[self.pos];
                    self.pos += 1;
                }
                _ => {}
            }
            if is_first {
                first.push(c);
            }
        }
    }
}

fn collect<'a>(nodes: &'a [Node], defaults: &mut HashMap<u32, &'a [Node]>) {
    for node in nodes {
        match node {
            Node::Stop(number, content) if !content.is_empty() => {
                defaults.entry(*number).or_insert(content);
                collect(content, defaults);
            }
            Node::Variable(_, Some(content)) => collect(content, defaults),
            _ => {}
        }
    }
}

struct Writer<'a> {
    text: String,
    len: usize,
    stops: BTreeMap<u32, Vec<Range<usize>>>,
    /// `$1` repeats what `${1:text}` says.
    defaults: HashMap<u32, &'a [Node]>,
    /// The stops around the current text.
    open: Vec<u32>,
    steps: usize,
    at_line_start: bool,
    indent: &'a str,
    unit: &'a str,
    variable: &'a dyn Fn(&str) -> Option<String>,
}

impl<'a> Writer<'a> {
    fn push(&mut self, text: &str) {
        self.text.push_str(text);
        self.len += text.chars().count();
    }

    /// Whether it did not get too large.
    fn write(&mut self, nodes: &'a [Node]) -> bool {
        for node in nodes {
            self.steps += 1;
            if self.steps > MAX_STEPS || self.text.len() > MAX_LEN {
                return false;
            }
            match node {
                Node::Text(text) => self.body(text),
                Node::Stop(number, content) => {
                    let start = self.len;
                    let content = if content.is_empty() {
                        self.defaults.get(number).copied().unwrap_or_default()
                    } else {
                        content
                    };
                    if !self.open.contains(number) {
                        self.open.push(*number);
                        let fits = self.write(content);
                        self.open.pop();
                        if !fits {
                            return false;
                        }
                    }
                    self.stops.entry(*number).or_default().push(start..self.len);
                }
                Node::Variable(name, content) => {
                    self.at_line_start = false;
                    match ((self.variable)(name), content) {
                        (Some(value), _) if !value.is_empty() => self.push(&normalize(&value)),
                        (_, Some(content)) => {
                            if !self.write(content) {
                                return false;
                            }
                        }
                        (Some(_), None) => {}
                        (None, None) => self.push(name),
                    }
                }
            }
        }
        true
    }

    /// Fits the indentation of the snippet to that of the document.
    fn body(&mut self, text: &str) {
        for c in text.chars() {
            match c {
                '\n' => {
                    self.push("\n");
                    self.push(self.indent);
                    self.at_line_start = true;
                }
                '\t' if self.at_line_start => self.push(self.unit),
                c => {
                    self.at_line_start &= c == ' ';
                    self.text.push(c);
                    self.len += 1;
                }
            }
        }
    }
}

struct Expanded {
    text: String,
    /// In the order they are visited.
    stops: Vec<Vec<Range<usize>>>,
}

fn expand(
    body: &str,
    indent: &str,
    unit: &str,
    variable: &dyn Fn(&str) -> Option<String>,
) -> Expanded {
    let body = normalize(body);
    let chars: Vec<char> = body.chars().collect();
    let mut reader = Reader {
        body: &chars,
        pos: 0,
    };
    let nodes = reader.nodes(0);
    let plain = [Node::Text(body.into_owned())];

    let mut writer = Writer {
        text: String::new(),
        len: 0,
        stops: BTreeMap::new(),
        defaults: HashMap::new(),
        open: Vec::new(),
        steps: 0,
        at_line_start: true,
        indent,
        unit,
        variable,
    };
    let is_written = nodes.as_ref().is_ok_and(|nodes| {
        collect(nodes, &mut writer.defaults);
        writer.write(nodes)
    });
    if !is_written {
        writer = Writer {
            text: String::new(),
            len: 0,
            stops: BTreeMap::new(),
            steps: 0,
            at_line_start: true,
            open: Vec::new(),
            ..writer
        };
        writer.write(&plain);
    }
    let end = writer.len;
    let last = writer
        .stops
        .remove(&0)
        .unwrap_or_else(|| std::iter::once(end..end).collect());
    let mut stops: Vec<_> = writer.stops.into_values().collect();
    stops.push(last);
    Expanded {
        text: writer.text,
        stops,
    }
}

/// The places of a snippet that Tab still visits.
pub(crate) struct Session {
    stops: Vec<Vec<Range<CharPos>>>,
    current: usize,
}

impl Session {
    fn holds(&self, head: CharPos) -> bool {
        self.stops[self.current]
            .iter()
            .any(|range| range.start <= head && head <= range.end)
    }

    /// Follows an edit that replaced `start..end` by `added` characters.
    pub fn shift(&mut self, start: CharPos, end: CharPos, added: usize) {
        let moved = |pos: CharPos| CharPos(pos.0 - (end.0 - start.0) + added);
        for (index, ranges) in self.stops.iter_mut().enumerate() {
            let is_current = index == self.current;
            ranges.retain_mut(|range| {
                let is_around = range.start <= start && end <= range.end;
                let is_inside = range.start < start && end < range.end;
                if is_around && (is_current || is_inside || start < end && range.start < range.end)
                {
                    let is_all = !is_current && *range == (start..end);
                    range.end = moved(range.end);
                    return !is_all;
                }
                if end <= range.start {
                    *range = moved(range.start)..moved(range.end);
                } else if range.end > start {
                    let is_gone = start <= range.start && range.end <= end;
                    if is_gone && range.start < range.end {
                        return false;
                    }
                    let after = CharPos(start.0 + added);
                    if range.start >= start {
                        range.start = after;
                    }
                    range.end = if range.end > end {
                        moved(range.end)
                    } else {
                        range.start.max(start)
                    };
                }
                true
            });
        }
    }
}

impl Document {
    /// Puts a snippet in place of the selection, or of the `prefix` characters
    /// before the cursor. `variable` gives None for a name it does not know.
    pub fn insert_snippet(
        &mut self,
        body: &str,
        prefix: usize,
        variable: &dyn Fn(&str) -> Option<String>,
    ) {
        let mut range = self.selection.range();
        if self.selection.is_empty() {
            range.start = CharPos(range.start.0.saturating_sub(prefix));
        }
        self.put_snippet(range, body, Vec::new(), variable);
    }

    /// Puts a snippet in place of `range`. `more` are changes elsewhere, in the
    /// order of the text, that belong to the same undo step.
    pub(crate) fn put_snippet(
        &mut self,
        range: Range<CharPos>,
        body: &str,
        mut more: Vec<Change>,
        variable: &dyn Fn(&str) -> Option<String>,
    ) {
        self.end_composition();
        self.seal();
        self.snippet = None;
        let line = self.buffer.line_of(range.start);
        let column = range.start.0 - self.buffer.line_start(line).0;
        let indent: String = movement::indent(&self.buffer, line)
            .chars()
            .take(column)
            .collect();
        let new = expand(body, &indent, &self.indentation.unit(), variable);

        let start = mapped(&more, range.start, |_| false).0;
        let end = CharPos(start + new.text.chars().count());
        let index = more.partition_point(|change| change.range.start < range.start);
        more.insert(
            index,
            Change {
                range,
                insert: new.text,
            },
        );
        self.apply(more, EditKind::Single, Cursors::one(Selection::caret(end)));
        self.seal();
        let stops = new.stops.into_iter().map(|ranges| {
            ranges
                .into_iter()
                .map(|range| CharPos(start + range.start)..CharPos(start + range.end))
                .collect()
        });
        self.visit(
            Session {
                stops: stops.collect(),
                current: 0,
            },
            0,
        );
    }

    pub fn is_in_snippet(&self) -> bool {
        self.snippet
            .as_ref()
            .is_some_and(|session| session.holds(self.selection.head))
    }

    /// Selects the text of a stop. The last one ends the snippet.
    fn visit(&mut self, mut session: Session, index: usize) {
        session.current = index;
        let mut cursors = session.stops[index].iter().map(|range| Selection {
            anchor: range.start,
            head: range.end,
        });
        let Some(main) = cursors.next() else { return };
        let cursors = Cursors {
            main,
            others: cursors.collect(),
        };
        self.snippet = (index + 1 < session.stops.len()).then_some(session);
        self.seal();
        self.set_cursors(cursors);
    }

    /// Goes to the next or the previous stop of the snippet around the cursor.
    pub(crate) fn go_to_stop(&mut self, forward: bool) -> bool {
        if !self.is_in_snippet() {
            self.snippet = None;
            return false;
        }
        let Some(session) = self.snippet.take() else {
            return false;
        };
        let has_place = |index: &usize| !session.stops[*index].is_empty();
        let next = if forward {
            (session.current + 1..session.stops.len()).find(has_place)
        } else {
            (0..session.current).rev().find(has_place)
        };
        match next {
            Some(index) => self.visit(session, index),
            None if forward => return false,
            None => self.snippet = Some(session),
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::position::Utf16Pos;

    fn text(body: &str) -> String {
        expand(body, "", "    ", &|name| match name {
            "TM_FILENAME" => Some("a.rs".into()),
            "TM_SELECTED_TEXT" => Some(String::new()),
            _ => None,
        })
        .text
    }

    #[test]
    fn bodies_are_read_as_in_vs_code() {
        assert_eq!(text("for ${1:a} of ${2:b} {$0}"), "for a of b {}");
        assert_eq!(text("${1:name} = $1"), "name = name");
        assert_eq!(text("$1 ${1:late}"), "late late");
        assert_eq!(text("${1:a ${2:b} c}"), "a b c");
        assert_eq!(text("${1|one,two\\, three|}"), "one");
        assert_eq!(text("${1|a\\,b,c|}"), "a,b");
        assert_eq!(text("$TM_FILENAME ${TM_FILENAME:x}"), "a.rs a.rs");
        assert_eq!(
            text("[${TM_SELECTED_TEXT:none}$TM_SELECTED_TEXT]"),
            "[none]"
        );
        assert_eq!(text("$UNKNOWN ${OTHER:x}"), "UNKNOWN x");
        assert_eq!(text("${TM_FILENAME/(.*)\\/x/${1:/upcase}/g}!"), "a.rs!");
        assert_eq!(
            text("\\$1 \\} \\\\ \\n } $ ${} $."),
            "$1 } \\ \\n } $ ${} $."
        );
    }

    #[test]
    fn the_snippets_that_come_with_the_app_can_be_read() {
        let folder = concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../app/src/main/assets/snippets"
        );
        for file in std::fs::read_dir(folder).unwrap() {
            let path = file.unwrap().path();
            let content = std::fs::read_to_string(&path).unwrap();
            let snippets: serde_json::Value = serde_json::from_str(&content).unwrap();
            for (name, snippet) in snippets.as_object().unwrap() {
                let body = match &snippet["body"] {
                    serde_json::Value::String(line) => line.clone(),
                    lines => {
                        let lines = lines.as_array().unwrap().iter();
                        let lines: Vec<_> = lines.map(|line| line.as_str().unwrap()).collect();
                        lines.join("\n")
                    }
                };
                let chars: Vec<char> = body.chars().collect();
                let mut reader = Reader {
                    body: &chars,
                    pos: 0,
                };
                assert!(reader.nodes(0).is_ok(), "{name} in {}", path.display());
            }
        }
    }

    #[test]
    fn broken_and_endless_bodies_stay_plain() {
        for body in ["${1:open", "${1|a,b", "${1/a/b", "a ${1:${2:x}"] {
            assert_eq!(text(body), body);
        }
        let deep = "${1:".repeat(5_000) + &"}".repeat(5_000);
        assert_eq!(text(&deep), deep);
        let growing: String = (1..60)
            .map(|n| format!("${{{n}:${0}${0}}}", n + 1))
            .collect();
        assert_eq!(text(&growing), growing);
        assert_eq!(text("${1:$1}"), "");
    }

    fn open(content: &str, at: usize) -> Document {
        let mut document = Document::open(content.as_bytes(), None, 4).unwrap().0;
        document.select(Utf16Pos(at), Utf16Pos(at));
        document
    }

    fn content(document: &Document) -> String {
        document.buffer.text().to_string()
    }

    #[test]
    fn tab_visits_the_stops_and_repeated_ones_change_together() {
        let mut document = open("  let", 5);
        document.insert_snippet("let ${1:name} = ${2:x};\n\tuse($1);$0", 3, &|_| None);
        assert_eq!(content(&document), "  let name = x;\n    use(name);");
        assert_eq!(document.selected_text(), "name\nname");
        document.insert("a");
        document.insert("b");
        assert_eq!(content(&document), "  let ab = x;\n    use(ab);");
        document.tab();
        assert_eq!(document.selected_text(), "x");
        document.outdent();
        assert_eq!(document.selected_text(), "ab\nab");
        document.tab();
        document.insert("12");
        document.tab();
        assert!(!document.is_in_snippet());
        document.insert("!");
        assert_eq!(content(&document), "  let ab = 12;\n    use(ab);!");
        while document.undo() {}
        assert_eq!(content(&document), "  let");
    }

    #[test]
    fn leaving_or_escape_ends_the_snippet() {
        let mut document = open("\nend", 0);
        document.insert_snippet("(${1:a}, ${2:b})", 0, &|_| None);
        assert!(document.is_in_snippet());
        document.select(Utf16Pos(8), Utf16Pos(8));
        assert!(!document.is_in_snippet());
        document.tab();
        assert_ne!(content(&document), "(a, b)\nend");

        let mut document = open("", 0);
        document.insert_snippet("(${1:a}, ${2:b})", 0, &|_| None);
        assert!(document.single_cursor());
        assert!(!document.single_cursor());
        assert!(!document.is_in_snippet());
    }

    #[test]
    fn replaced_text_takes_its_inner_stops_along() {
        let mut document = open("", 0);
        document.insert_snippet("${1:a ${2:b} c}|$0", 0, &|_| None);
        assert_eq!(document.selected_text(), "a b c");
        document.insert("x");
        document.tab();
        document.insert("y");
        assert_eq!(content(&document), "x|y");
    }
}
