mod languages;
mod painter;
mod style;

use std::ops::{ControlFlow, Range};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use ropey::Rope;
use tree_sitter::{ParseOptions, ParseState, Parser, Tree};

pub use languages::Language;
use painter::Painter;
pub use style::Style;

use crate::buffer::Splice;
use crate::spans::Spans;

const MAX_BYTES: usize = 2 * 1024 * 1024;
const MAX_LINE: usize = 10_000;
const CHUNK_LINES: usize = 256;
const PUBLISH_INTERVAL: Duration = Duration::from_millis(100);

/// The document's side of the highlighter. Dropping it stops the worker.
pub(crate) struct Link(Arc<Shared>);

struct Shared {
    state: Mutex<State>,
    wake: Condvar,
    closed: AtomicBool,
    /// First line on screen, painted before the rest.
    visible: AtomicUsize,
}

#[derive(Default)]
struct State {
    job: Option<Job>,
    done: Option<Painted>,
}

struct Job {
    text: Rope,
    version: u64,
    splices: Vec<Splice>,
}

struct Painted {
    version: u64,
    spans: Spans,
}

impl Shared {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }
}

impl Link {
    pub fn edited(&self, text: &Rope, version: u64, splice: Splice) {
        let mut state = self.0.lock();
        let job = state.job.get_or_insert_with(|| Job {
            text: text.clone(),
            version,
            splices: Vec::new(),
        });
        job.text = text.clone();
        job.version = version;
        job.splices.push(splice);
        self.0.wake.notify_one();
    }

    /// New styles, if they belong to this version of the text.
    pub fn take(&self, version: u64) -> Option<Spans> {
        let painted = self.0.lock().done.take()?;
        (painted.version == version).then_some(painted.spans)
    }

    pub fn show(&self, line: usize) {
        self.0.visible.store(line, Ordering::Relaxed);
    }
}

impl Drop for Link {
    fn drop(&mut self) {
        self.0.closed.store(true, Ordering::Relaxed);
        drop(self.0.lock());
        self.0.wake.notify_one();
    }
}

/// Parses and paints on a thread of the caller's choice. It works on copies of
/// the text, so it never holds up typing.
pub struct Highlighter {
    shared: Arc<Shared>,
    parser: Parser,
    painter: Painter,
    tree: Option<Tree>,
    text: Rope,
    version: u64,
    spans: Spans,
    /// Lines to paint, sorted and separate.
    dirty: Vec<Range<usize>>,
}

pub(crate) fn start(text: &Rope, version: u64, language: Language) -> Option<(Link, Highlighter)> {
    let too_long = |line: ropey::RopeSlice| line.len_bytes() > MAX_LINE;
    if text.len_bytes() > MAX_BYTES || text.lines().any(too_long) {
        return None;
    }
    let shared = Arc::new(Shared {
        state: Mutex::new(State {
            job: Some(Job {
                text: text.clone(),
                version,
                splices: Vec::new(),
            }),
            done: None,
        }),
        wake: Condvar::new(),
        closed: AtomicBool::new(false),
        visible: AtomicUsize::new(0),
    });
    let highlighter = Highlighter {
        shared: shared.clone(),
        parser: Parser::new(),
        painter: Painter::new(language),
        tree: None,
        text: Rope::new(),
        version,
        spans: Spans::default(),
        dirty: Vec::new(),
    };
    Some((Link(shared), highlighter))
}

impl Highlighter {
    /// Waits for work and does some of it. Returns true when there may be new
    /// styles to show, and false once the document is closed.
    pub fn step(&mut self) -> bool {
        let Some(job) = self.next_job() else {
            return false;
        };
        if let Some(job) = job
            && !self.parse(job)
        {
            return false;
        }
        self.paint();
        !self.shared.closed()
    }

    /// An empty inner value means there is no new text, only lines to paint.
    fn next_job(&self) -> Option<Option<Job>> {
        let mut state = self.shared.lock();
        loop {
            if self.shared.closed() {
                return None;
            }
            if let Some(job) = state.job.take() {
                return Some(Some(job));
            }
            if !self.dirty.is_empty() {
                return Some(None);
            }
            state = self
                .shared
                .wake
                .wait(state)
                .unwrap_or_else(PoisonError::into_inner);
        }
    }

    fn parse(&mut self, job: Job) -> bool {
        self.text = job.text;
        self.version = job.version;
        for splice in &job.splices {
            if let Some(tree) = &mut self.tree {
                tree.edit(&splice.edit);
                self.spans.splice(splice);
            }
            shift(&mut self.dirty, splice);
        }

        let grammar = self.painter.grammar();
        self.parser
            .set_language(&grammar.language)
            .expect("bundled grammars are tested");
        let shared = &self.shared;
        let mut stop = |_: &ParseState| {
            if shared.closed() {
                ControlFlow::Break(())
            } else {
                ControlFlow::Continue(())
            }
        };
        let options = ParseOptions::new().progress_callback(&mut stop);
        let text = &self.text;
        let tree = self.parser.parse_with_options(
            &mut |byte, _| painter::chunk(text, byte),
            self.tree.as_ref(),
            Some(options),
        );
        let Some(tree) = tree else {
            return false;
        };

        match &self.tree {
            Some(old) => {
                for range in old.changed_ranges(&tree) {
                    let last = range.end_point.row.min(self.text.len_lines() - 1);
                    self.dirty.push(range.start_point.row..last + 1);
                }
            }
            None => {
                self.spans = Spans::new(self.text.len_lines());
                self.dirty.clear();
                self.dirty.push(0..self.text.len_lines());
            }
        }
        for lines in &mut self.dirty {
            *lines = self.painter.expand(&tree, &self.text, lines.clone());
        }
        merge(&mut self.dirty);
        self.tree = Some(tree);
        self.painter.forget();
        true
    }

    fn paint(&mut self) {
        let Some(tree) = self.tree.clone() else {
            return;
        };
        let started = Instant::now();
        while let Some(lines) = self.next_chunk() {
            self.painter
                .paint(&tree, &self.text, lines, &mut self.spans);
            if started.elapsed() > PUBLISH_INTERVAL || self.shared.closed() {
                break;
            }
            // Styles for old text would be dropped, so take the new text first.
            if self.shared.lock().job.is_some() {
                return;
            }
        }
        let painted = Painted {
            version: self.version,
            spans: self.spans.clone(),
        };
        let old = self.shared.lock().done.replace(painted);
        drop(old);
    }

    /// The lines on screen come first.
    fn next_chunk(&mut self) -> Option<Range<usize>> {
        let visible = self.shared.visible.load(Ordering::Relaxed);
        let index = self
            .dirty
            .iter()
            .position(|lines| lines.end > visible)
            .unwrap_or(0);
        let lines = self.dirty.get(index)?.clone();
        let start = visible.clamp(lines.start, lines.end - 1);
        let start = if visible < lines.end {
            start
        } else {
            lines.start
        };
        let end = lines.end.min(start + CHUNK_LINES);
        let rest = [lines.start..start, end..lines.end];
        self.dirty.splice(
            index..index + 1,
            rest.into_iter().filter(|lines| !lines.is_empty()),
        );
        Some(start..end)
    }
}

/// Moves dirty lines along with an edit and adds the edited lines.
fn shift(dirty: &mut Vec<Range<usize>>, splice: &Splice) {
    let old_end = splice.old_end_line + 1;
    let new_end = splice.new_end_line + 1;
    let mut added = splice.start_line..new_end;
    dirty.retain_mut(|lines| {
        if lines.start >= old_end {
            *lines = lines.start - old_end + new_end..lines.end - old_end + new_end;
            return true;
        }
        if lines.end <= splice.start_line {
            return true;
        }
        added.start = added.start.min(lines.start);
        if lines.end > old_end {
            added.end = added.end.max(lines.end - old_end + new_end);
        }
        false
    });
    dirty.push(added);
}

fn merge(dirty: &mut Vec<Range<usize>>) {
    dirty.sort_by_key(|lines| lines.start);
    dirty.dedup_by(|next, last| {
        let touches = next.start <= last.end;
        if touches {
            last.end = last.end.max(next.end);
        }
        touches
    });
}

#[cfg(test)]
mod tests {
    use super::painter::Painter;
    use crate::spans::Spans;
    use crate::{Document, Highlighter, Language, Style, Utf16Pos};

    fn open(text: &str, language: Language) -> (Document, Highlighter) {
        let (document, highlighter) = Document::open(text.as_bytes(), Some(language), 4).unwrap();
        let mut opened = (document, highlighter.unwrap());
        settle(&mut opened);
        opened
    }

    fn settle((document, highlighter): &mut (Document, Highlighter)) {
        while highlighter.shared.lock().job.is_some() || !highlighter.dirty.is_empty() {
            assert!(highlighter.step());
        }
        document.refresh();
    }

    fn styles(document: &Document) -> Vec<(String, u8)> {
        let rows = document.rows(0..document.row_count(), 0..usize::MAX);
        let units: Vec<u16> = rows.text.encode_utf16().collect();
        let mut found = Vec::new();
        let mut data = &rows.data[..];
        while !data.is_empty() {
            let (row, rest) = data.split_at(crate::Rows::ROW);
            let rest = &rest[row[5] as usize * crate::Rows::MARK..];
            let (runs, rest) = rest.split_at(row[6] as usize * crate::Rows::RUN);
            for run in runs.chunks(crate::Rows::RUN) {
                let text = &units[run[2] as usize..][..run[3] as usize];
                found.push((String::from_utf16(text).unwrap(), run[4] as u8));
            }
            data = rest;
        }
        found
    }

    #[track_caller]
    fn check(language: Language, text: &str, expected: &[(&str, Style)]) {
        let styles = styles(&open(text, language).0);
        for (part, style) in expected {
            let found: Vec<_> = styles
                .iter()
                .filter(|(text, _)| text.trim() == *part)
                .map(|(_, style)| Style::ALL[*style as usize])
                .collect();
            assert!(found.contains(style), "{part}: {found:?} in {styles:?}");
        }
    }

    #[test]
    fn styles_have_the_numbers_of_their_place() {
        for (index, style) in Style::ALL.into_iter().enumerate() {
            assert_eq!(style as usize, index);
        }
    }

    #[test]
    fn rust() {
        check(
            Language::Rust,
            "// note\npub fn run(x: u8) -> Foo { return MAX + \"a\\n\".len() + 12; }",
            &[
                ("// note", Style::Comment),
                ("fn", Style::Keyword),
                ("run", Style::Function),
                ("Foo", Style::Type),
                ("return", Style::Control),
                ("MAX", Style::Constant),
                ("\\n", Style::Escape),
                ("len", Style::Function),
                ("12", Style::Number),
            ],
        );
    }

    #[test]
    fn kotlin() {
        check(
            Language::Kotlin,
            "package a.b\n// c\nclass Foo(val x: Int) {\n  fun bar(): String { if (x > 1) return \"a$x\"; call(2); return \"\" }\n}\n",
            &[
                ("// c", Style::Comment),
                ("class", Style::Keyword),
                ("fun", Style::Keyword),
                ("Foo", Style::Type),
                ("Int", Style::Type),
                ("bar", Style::Function),
                ("call", Style::Function),
                ("if", Style::Control),
                ("return", Style::Control),
                ("2", Style::Number),
            ],
        );
    }

    #[test]
    fn javascript_and_typescript() {
        let code = "const a = 'x';\nfunction go(b) { if (b) return go(1); }\n// n\n";
        let expected = [
            ("const", Style::Keyword),
            ("'x'", Style::String),
            ("go", Style::Function),
            ("if", Style::Control),
            ("// n", Style::Comment),
        ];
        check(Language::JavaScript, code, &expected);
        check(Language::TypeScript, code, &expected);
        check(Language::Tsx, code, &expected);
        check(
            Language::TypeScript,
            "interface Foo { a: string }",
            &[("interface", Style::Keyword), ("Foo", Style::Type)],
        );
        check(
            Language::Tsx,
            "const x = <div id=\"a\">b</div>;",
            &[("div", Style::Tag), ("id", Style::Attribute)],
        );
    }

    #[test]
    fn python() {
        check(
            Language::Python,
            "# c\ndef run(a):\n    return len(a) + 1\nclass Foo: pass\n",
            &[
                ("# c", Style::Comment),
                ("def", Style::Keyword),
                ("run", Style::Function),
                ("return", Style::Control),
                ("1", Style::Number),
                ("class", Style::Keyword),
            ],
        );
    }

    #[test]
    fn data_files() {
        check(
            Language::Json,
            "{\"key\": [\"value\", 1, true]}",
            &[
                ("\"key\"", Style::Property),
                ("\"value\"", Style::String),
                ("1", Style::Number),
                ("true", Style::Keyword),
            ],
        );
        check(
            Language::Toml,
            "# c\n[a]\nkey = \"value\"\n",
            &[
                ("# c", Style::Comment),
                ("key", Style::Property),
                ("\"value\"", Style::String),
            ],
        );
    }

    #[test]
    fn web_files() {
        check(
            Language::Html,
            "<p class=\"a\">x</p>\n<script>const y = 1;</script>\n<style>p { color: red; }</style>\n",
            &[
                ("p", Style::Tag),
                ("class", Style::Attribute),
                ("const", Style::Keyword),
                ("color", Style::Property),
            ],
        );
        check(
            Language::Css,
            "/* c */\n.a { width: 10px; }",
            &[("/* c */", Style::Comment), ("width", Style::Property)],
        );
    }

    #[test]
    fn bash() {
        check(
            Language::Bash,
            "# c\nif true; then echo \"$HOME\"; fi\n",
            &[
                ("# c", Style::Comment),
                ("if", Style::Control),
                ("fi", Style::Control),
                ("echo", Style::Function),
            ],
        );
    }

    #[test]
    fn markdown_with_code_inside() {
        check(
            Language::Markdown,
            "# Title\n\nsome **bold** and `code`\n\n```rust\nfn a() {}\n```\n\n> ```js\n> const x = 1;\n> ```\n",
            &[
                ("Title", Style::Heading),
                ("fn", Style::Keyword),
                ("const", Style::Keyword),
            ],
        );
    }

    #[test]
    fn edits_give_the_same_styles_as_painting_everything() {
        let samples = [
            (
                Language::Rust,
                "/// a\nfn main() {\n    let x = \"a\";\n    /* b */\n    call(x);\n}\n",
            ),
            (
                Language::Html,
                "<p>a</p>\n<script>\nlet a = `x`;\n</script>\n<b>c</b>\n",
            ),
            (
                Language::Markdown,
                "# A\n\ntext *b*\n\n```rust\nfn a() {}\nstruct B;\n```\n\nend\n",
            ),
            (
                Language::Kotlin,
                "fun a() {\n  val b = \"$c\"\n}\n\nclass D\n",
            ),
        ];
        let pieces = [
            "\"", "/*", "*/", "\n", "`", "```\n", "a", " ", "<", ">", "{", "}", "x\ny\n",
        ];
        for (language, sample) in samples {
            for seed in 0..15 {
                let mut random = fastrand::Rng::with_seed(seed);
                let mut opened = open(&sample.repeat(3), language);
                for _ in 0..12 {
                    let document = &mut opened.0;
                    for _ in 0..random.usize(1..4) {
                        let len = document.snapshot().to_bytes().len();
                        let start = random.usize(..=len);
                        let end = (start + random.choice([0, 0, 1, 9]).unwrap()).min(len);
                        document.select(Utf16Pos(start), Utf16Pos(end));
                        document.insert(random.choice(pieces).unwrap());
                    }
                    settle(&mut opened);
                    // Broken code may parse differently the second time, so
                    // only the painting is compared.
                    let Highlighter {
                        tree, text, spans, ..
                    } = &opened.1;
                    let mut fresh = Spans::new(text.len_lines());
                    Painter::new(language).paint(
                        tree.as_ref().unwrap(),
                        text,
                        0..text.len_lines(),
                        &mut fresh,
                    );
                    for line in 0..text.len_lines() {
                        assert_eq!(spans.line(line), fresh.line(line), "{language:?} {text}");
                    }
                }
            }
        }
    }

    #[test]
    fn styles_of_old_text_are_dropped_and_closing_stops_the_worker() {
        let (mut document, mut highlighter) = open("fn a() {}", Language::Rust);
        document.insert("x");
        highlighter.step();
        document.insert("y");
        assert!(!document.refresh());
        highlighter.step();
        assert!(document.refresh());
        drop(document);
        assert!(!highlighter.step());
    }

    #[test]
    fn large_files_have_no_highlighter() {
        let open = |text: String| Document::open(text.as_bytes(), Some(Language::Json), 4);
        assert!(open("1\n".repeat(2 << 20)).unwrap().1.is_none());
        assert!(open("1".repeat(20_000)).unwrap().1.is_none());
    }
}
