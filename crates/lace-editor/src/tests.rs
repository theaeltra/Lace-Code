//! Tests that need to see every cursor. `|` is a cursor and `‹…›` a selection
//! with its head at the end. The last one is the main cursor.

use lace_find::Query;

use crate::document::{Cursors, Document, Selection};
use crate::highlight::Language;
use crate::movement::Motion;
use crate::position::{CharPos, Utf16Pos};
use crate::rows::Rows;
use crate::search::Step;

fn open(marked: &str, language: Option<Language>) -> Document {
    let mut text = String::new();
    let mut cursors = Vec::new();
    let mut anchor = CharPos(0);
    let mut len = 0;
    for c in marked.chars() {
        match c {
            '|' => cursors.push(Selection::caret(CharPos(len))),
            '‹' => anchor = CharPos(len),
            '›' => cursors.push(Selection {
                anchor,
                head: CharPos(len),
            }),
            _ => {
                text.push(c);
                len += 1;
            }
        }
    }
    let mut document = Document::open(text.as_bytes(), language, 4).unwrap().0;
    if let Some(main) = cursors.pop() {
        document.set_cursors(Cursors {
            main,
            others: cursors,
        });
    }
    document
}

fn text(document: &Document) -> String {
    document.buffer.text().to_string()
}

fn show(document: &Document) -> String {
    let mut marks = Vec::new();
    for cursor in document.all() {
        let range = cursor.range();
        if cursor.is_empty() {
            marks.push((range.start.0, '|'));
        } else {
            marks.push((range.start.0, '‹'));
            marks.push((range.end.0, '›'));
        }
    }
    marks.sort_by_key(|&(pos, mark)| (pos, mark != '›'));
    let mut marks = marks.into_iter().peekable();
    let mut out = String::new();
    for (index, c) in text(document).chars().chain(['\0']).enumerate() {
        while let Some((_, mark)) = marks.next_if(|mark| mark.0 == index) {
            out.push(mark);
        }
        out.push(c);
    }
    out.pop();
    out
}

/// Runs a command, and checks that undo and redo bring both texts back.
#[track_caller]
fn check_in(
    language: Option<Language>,
    before: &str,
    command: impl FnOnce(&mut Document),
    after: &str,
) {
    let mut document = open(before, language);
    let first = text(&document);
    command(&mut document);
    assert_eq!(show(&document), after);
    let last = text(&document);
    while document.undo() {}
    assert_eq!(text(&document), first);
    while document.redo() {}
    assert_eq!(text(&document), last);
}

#[track_caller]
fn check(before: &str, command: impl FnOnce(&mut Document), after: &str) {
    check_in(Some(Language::Rust), before, command, after);
}

fn keys(text: &'static str) -> impl FnOnce(&mut Document) {
    move |document| {
        for c in text.chars() {
            if c == '\n' {
                document.newline();
            } else {
                document.insert(&c.to_string());
            }
        }
    }
}

#[test]
fn brackets_and_quotes_close_themselves() {
    check("|", keys("f(a"), "f(a|)");
    check("|", keys("f(a)"), "f(a)|");
    check("|", keys("f(\"a\")"), "f(\"a\")|");
    check("|x", keys("("), "(|x");
    check("a|)", keys(")"), "a)|)");
    // A lifetime, an apostrophe, and a quote behind a word stay single.
    check("|", keys("&'a"), "&'a|");
    check_in(None, "|", keys("don't"), "don't|");
    check("a|", keys("\""), "a\"|");
    check_in(Some(Language::Python), "|", keys("'a'"), "'a'|");
    check("‹ab› ‹c›", keys("("), "(‹ab›) (‹c›)");
    check("‹ab›", keys("\""), "\"‹ab›\"");
}

#[test]
fn the_keyboard_app_gets_the_same_help() {
    check("|", |d| d.commit("(", 1), "(|)");
    check(
        "|",
        |d| {
            d.commit("(", 1);
            d.delete_surrounding(1, 0);
        },
        "|",
    );
    check(
        "|",
        |d| {
            d.commit("(", 1);
            d.commit(")", 1);
        },
        "()|",
    );
}

#[test]
fn backspace_removes_an_empty_pair_only_if_it_was_added() {
    let back = |d: &mut Document| d.delete(Motion::Left);
    check(
        "|",
        |d| {
            keys("[")(d);
            back(d);
        },
        "|",
    );
    check("[|]", back, "|]");
}

#[test]
fn enter_indents_and_opens_blocks() {
    check("|", keys("{\nx"), "{\n    x|\n}");
    check("    a|b", keys("\n"), "    a\n    |b");
    check("  |  a", keys("\n"), "  \n  |  a");
    check_in(
        Some(Language::Python),
        "if a:|",
        keys("\nb"),
        "if a:\n    b|",
    );
    check("a {\n  b|\n}", keys("\n}"), "a {\n  b\n}|\n}");
}

#[test]
fn every_cursor_types_and_deletes() {
    check("a|\nb|\nc|", keys("x"), "ax|\nbx|\ncx|");
    check("a|\nb|", |d| d.delete(Motion::Left), "|\n|");
    check("‹a› ‹b›", keys("z"), "z| z|");
    check("a| b|", |d| d.paste("1\n2"), "a1| b2|");
    check("a| b|", |d| d.paste("1"), "a1| b1|");
    check(
        "a|\nb|",
        |d| d.move_cursor(Motion::LineStart, true),
        "‹a›\n‹b›",
    );
}

#[test]
fn composed_text_goes_to_every_cursor() {
    check(
        "a|\nb|\nc|",
        |d| {
            d.compose("w", 1);
            d.compose("wor", 1);
            d.commit("word", 1);
            d.commit(" ", 1);
        },
        "aword |\nbword |\ncword |",
    );
    check(
        "a|\nb|",
        |d| {
            d.compose("wo", 1);
            d.compose("", 1);
            d.finish_composing();
        },
        "a|\nb|",
    );
    check("ab|\ncd|", |d| d.delete_surrounding(1, 0), "a|\nc|");
}

#[test]
fn next_occurrence_starts_with_the_word() {
    let next = |times: usize| {
        move |d: &mut Document| {
            for _ in 0..times {
                d.select_next_occurrence();
            }
        }
    };
    check("on|e tone one", next(1), "‹one› tone one");
    check("on|e tone one", next(2), "‹one› tone ‹one›");
    check("on|e tone one", next(3), "‹one› tone ‹one›");
    check("‹one› tone one", next(1), "‹one› t‹one› one");
    check("one t‹one›", next(1), "‹one› t‹one›");
    check(
        "a ‹b› b",
        |d| {
            d.select_all_occurrences();
            assert_eq!(d.cursor_count(), 2);
            assert!(d.single_cursor());
            assert!(!d.single_cursor());
        },
        "a ‹b› b",
    );
}

#[test]
fn cursors_are_added_above_and_below() {
    check(
        "abc\nd\nab|c",
        |d| {
            d.add_cursor_vertical(false);
            d.add_cursor_vertical(false);
        },
        "ab|c\nd|\nab|c",
    );
    check("ab|c", |d| d.add_cursor(Utf16Pos(0)), "|ab|c");
    check("|ab|c", |d| d.add_cursor(Utf16Pos(0)), "ab|c");
}

#[test]
fn lines_move_and_copy() {
    check("a\nb|\nc", |d| d.move_lines(true), "a\nc\nb|");
    check("a\nb|\nc", |d| d.move_lines(false), "b|\na\nc");
    check("a\nb\nc|", |d| d.move_lines(false), "a\nc|\nb");
    check("a|\nb", |d| d.move_lines(false), "a|\nb");
    check("a\nb|", |d| d.move_lines(true), "a\nb|");
    check("‹a\nb\n›c\n", |d| d.move_lines(true), "c\n‹a\nb\n›");
    check("a|\nb\nc|\nd", |d| d.move_lines(true), "b\na|\nd\nc|");
    check("a\nb|", |d| d.copy_lines(true), "a\nb\nb|");
    check("a\nb|", |d| d.copy_lines(false), "a\nb|\nb");
    check("a|\nb|", |d| d.copy_lines(true), "a\nb\na|\nb|");
}

#[test]
fn lines_are_deleted_and_added() {
    check("ab\ncd|\nef", |d| d.delete_lines(), "ab\nef|");
    check("ab\nc|d", |d| d.delete_lines(), "a|b");
    check("a|b", |d| d.delete_lines(), "|");
    check("a|\nb\nc|\nd", |d| d.delete_lines(), "b|\nd|");
    check("  a|b\nc", |d| d.insert_line(true), "  ab\n  |\nc");
    check("  a|b\nc", |d| d.insert_line(false), "  |\n  ab\nc");
}

#[test]
fn indent_changes_by_level() {
    check("‹a\n\nb›", |d| d.tab(), "‹    a\n\n    b›");
    check("a\n    b\n      a|", |d| d.outdent(), "a\n    b\n    a|");
    check("    a|", |d| d.outdent(), "a|");
    check("a|", |d| d.outdent(), "a|");
    check("\t\ta|", |d| d.outdent(), "\ta|");
    check("    ‹a\n    b›", |d| d.outdent(), "‹a\nb›");
}

#[test]
fn comments_toggle() {
    let toggle = |d: &mut Document| d.toggle_comment();
    check("  a|\n", toggle, "  // a|\n");
    check("  // a|\n", toggle, "  a|\n");
    check("  //a|\n", toggle, "  a|\n");
    check("‹  a\n\n    b›", toggle, "‹  // a\n\n  //   b›");
    check("‹// a\nb›", toggle, "‹// // a\n// b›");
    check_in(Some(Language::Bash), "a|", toggle, "# a|");
    check_in(Some(Language::Html), "  <a>|", toggle, "  <!-- <a>| -->");
    check_in(Some(Language::Html), "  <!-- <a>| -->", toggle, "  <a>|");
    check_in(Some(Language::Css), "‹a: b›", toggle, "/* ‹a: b› */");
}

const NESTED: &str = "a {\n    b {\n        c\n    }\n\n    d\n}\ne";

/// The first letters of the rows on the screen.
fn lines(document: &Document) -> String {
    let rows = document.rows(0..document.row_count(), 0..usize::MAX);
    rows.text.split_whitespace().collect()
}

#[test]
fn folds_hide_lines() {
    let mut document = open(NESTED, None);
    document.toggle_fold(1);
    assert_eq!(lines(&document), "a{b{}d}e");
    document.toggle_fold(0);
    assert_eq!(lines(&document), "a{}e");
    assert_eq!(document.row_count(), 3);
    document.toggle_fold(0);
    assert_eq!(lines(&document), "a{b{}d}e");
    document.set_wrap(Some(3));
    document.set_wrap(None);
    assert_eq!(lines(&document), "a{b{}d}e");
    document.unfold_all();
    assert_eq!(lines(&document), "a{b{c}d}e");
    document.fold_all();
    assert_eq!(lines(&document), "a{}e");
}

#[test]
fn cursors_stay_out_of_folds() {
    let mut document = open("a {\n    b|\n}", None);
    document.fold_at_cursor();
    assert_eq!(show(&document), "a {|\n    b\n}");
    document.move_cursor(Motion::Right, false);
    assert_eq!(show(&document), "a {\n    b\n|}");
    document.move_cursor(Motion::Left, false);
    assert_eq!(show(&document), "a {|\n    b\n}");
    document.move_cursor(Motion::Down(1), false);
    assert_eq!(show(&document), "a {\n    b\n}|");
    // Something else puts the cursor there.
    document.select(Utf16Pos(8), Utf16Pos(8));
    assert_eq!(document.row_count(), 3);
}

#[test]
fn edits_keep_other_folds() {
    let mut document = open("|x\na {\n    b\n}", None);
    document.toggle_fold(1);
    keys("1\n2")(&mut document);
    assert_eq!(document.row_count(), 4);
    while document.undo() {}
    assert_eq!(text(&document), "x\na {\n    b\n}");
    // Typing at the end of the folded line shows what it hides.
    document.select(Utf16Pos(5), Utf16Pos(5));
    document.newline();
    assert_eq!(document.row_count(), 5);
}

#[test]
fn a_folded_block_moves_as_one() {
    let mut document = open("a {|\n    b\n}\nc", None);
    document.toggle_fold(0);
    document.move_lines(true);
    assert_eq!(show(&document), "}\na {|\n    b\nc");
    document.move_lines(true);
    assert_eq!(show(&document), "}\nc\na {|\n    b");
    document.undo();
    document.undo();
    assert_eq!(text(&document), "a {\n    b\n}\nc");
}

#[test]
fn brackets_find_their_partner() {
    check("f(a[1])|", |d| d.go_to_bracket(), "f|(a[1])");
    check("f|(a[1])", |d| d.go_to_bracket(), "f(a[1]|)");
    check("a|", |d| d.go_to_bracket(), "a|");
}

/// Replacing all selections must match the same change on a plain string, and
/// the layout must be the same as for freshly opened text.
#[test]
fn many_cursors_match_a_plain_string() {
    const LINES: &str = "fn a() {\n    if b {\n        c(\"é😀\");\n    }\n\n\td\n}\n";
    for seed in 0..150 {
        let mut random = fastrand::Rng::with_seed(seed);
        let first = LINES.repeat(random.usize(1..4));
        let mut document = open(&first, Some(Language::Rust));
        let mut wrap = None;
        for _ in 0..40 {
            let len = document.buffer.len().0;
            let mut stops: Vec<_> = (0..random.usize(1..9))
                .map(|_| random.usize(..=len))
                .collect();
            stops.sort_unstable();
            stops.dedup();
            let mut cursors: Vec<_> = stops
                .chunks(2)
                .map(|pair| Selection {
                    anchor: CharPos(pair[0]),
                    head: CharPos(*pair.last().unwrap()),
                })
                .collect();
            let main = cursors.swap_remove(random.usize(..cursors.len()));
            document.set_cursors(Cursors {
                main,
                others: cursors,
            });

            let before = text(&document);
            let down = random.bool();
            match random.u8(..18) {
                0..4 => {
                    let piece = *random.choice(&["xy", "a\nb", "é ", "😀"]).unwrap();
                    let mut ranges: Vec<_> = document.all().map(|c| c.range()).collect();
                    ranges.sort_by_key(|range| range.start);
                    let mut model: Vec<char> = before.chars().collect();
                    for range in ranges.iter().rev() {
                        model.splice(range.start.0..range.end.0, piece.chars());
                    }
                    if down {
                        document.insert(piece);
                    } else {
                        document.compose(&piece[..piece.chars().next().unwrap().len_utf8()], 1);
                        document.compose(piece, 1);
                        document.finish_composing();
                    }
                    assert_eq!(text(&document), model.iter().collect::<String>());
                }
                4 => document.delete(Motion::Left),
                5 => document.delete_surrounding(random.usize(..3), random.usize(..3)),
                6 => document.move_lines(down),
                7 => document.copy_lines(down),
                8 => document.delete_lines(),
                9 => document.toggle_comment(),
                10 => document.tab(),
                11 => document.outdent(),
                12 => document.newline(),
                13 => document.fold_at_cursor(),
                14 => {
                    let line = random.usize(..document.line_count());
                    document.toggle_fold(line);
                }
                15 => {
                    wrap = down.then_some(random.usize(4..20));
                    document.set_wrap(wrap);
                }
                16 => document.insert(random.choice(["(", ")", "}", "\""]).unwrap()),
                _ => {
                    if document.undo() {
                        document.redo();
                    }
                    assert_eq!(text(&document), before);
                }
            }

            let len = document.buffer.len();
            let mut ranges: Vec<_> = document.all().map(|c| c.range()).collect();
            ranges.sort_by_key(|range| range.start);
            assert!(ranges.iter().all(|range| range.end <= len));
            assert!(ranges.windows(2).all(|pair| pair[0].end <= pair[1].start));
            let rows = document.rows(0..document.row_count(), 0..usize::MAX);
            assert_eq!(count(&rows), document.row_count());
            for row in 0..document.row_count() {
                assert_eq!(document.locate(document.hit(row, 0.0)).row, row);
            }
        }

        document.unfold_all();
        let last = text(&document);
        let mut fresh = open("", None);
        fresh.replace_all(last.as_bytes()).unwrap();
        fresh.set_wrap(wrap);
        assert_eq!(document.row_count(), fresh.row_count());
        assert_eq!(document.width(), fresh.width());

        while document.undo() {}
        assert_eq!(text(&document), first);
        while document.redo() {}
        assert_eq!(text(&document), last);
    }
}

fn count(rows: &Rows) -> usize {
    let mut data = &rows.data[..];
    let mut count = 0;
    while !data.is_empty() {
        let size = Rows::ROW + data[5] as usize * Rows::MARK + data[6] as usize * Rows::RUN;
        data = &data[size..];
        count += 1;
    }
    count
}

fn query(text: &str, options: &str) -> Query {
    let has = |option| options.contains(option);
    Query::new(text, has('c'), has('w'), has('r')).unwrap()
}

fn search(document: &mut Document, query: &Query) -> usize {
    let found = document.snapshot().find(query);
    assert!(document.show_matches(Some(found)));
    document.match_count()
}

#[test]
fn finding_goes_around() {
    let mut document = open("one | ONE\nonce one", None);
    let one = query("one", "");
    assert_eq!(search(&mut document, &one), 3);
    assert_eq!(document.match_index(), None);
    assert!(document.find(Step::Here));
    assert_eq!(show(&document), "one  ‹ONE›\nonce one");
    assert!(document.find(Step::Here));
    assert_eq!(document.match_index(), Some(1));
    document.find(Step::Next);
    assert_eq!(show(&document), "one  ONE\nonce ‹one›");
    document.find(Step::Next);
    assert_eq!(document.match_index(), Some(0));
    document.find(Step::Previous);
    assert_eq!(document.match_index(), Some(2));

    assert_eq!(search(&mut document, &query("one", "c")), 2);
    assert_eq!(search(&mut document, &query("on", "w")), 0);
    assert!(!document.find(Step::Next));
    assert_eq!(search(&mut document, &query("^on", "r")), 2);
    assert_eq!(search(&mut document, &query("e\non", "r")), 1);
    assert_eq!(search(&mut document, &query("o.e", "")), 0);
    let error = Query::new("a(", true, false, true).err().unwrap();
    assert_eq!(error, "unclosed group");
}

#[test]
fn matches_follow_edits() {
    let mut document = open("|cat 猫 cat cat", None);
    let cat = query("cat", "");
    assert_eq!(search(&mut document, &cat), 3);
    let old = document.snapshot().find(&cat);
    document.insert("é");
    assert!(!document.show_matches(Some(old)));
    document.find(Step::Next);
    assert_eq!(show(&document), "é‹cat› 猫 cat cat");
    document.insert("dog");
    assert_eq!(document.match_count(), 2);
    document.find(Step::Previous);
    assert_eq!(show(&document), "édog 猫 cat ‹cat›");
    document.show_matches(None);
    assert_eq!(document.match_count(), 0);
}

#[test]
fn replacing_goes_to_the_next_match() {
    let mut document = open("|a1 a2 a1", None);
    let a = query("a1", "");
    search(&mut document, &a);
    document.replace(&a, "a1a1");
    assert_eq!(show(&document), "‹a1› a2 a1");
    document.replace(&a, "a1a1");
    assert_eq!(show(&document), "a1a1 a2 ‹a1›");
    // Another search text must not replace what the first one found.
    document.replace(&query("2", ""), "x");
    assert_eq!(text(&document), "a1a1 a2 a1");
    document.undo();
    assert_eq!(text(&document), "a1 a2 a1");
}

#[test]
fn replacing_all_is_one_step() {
    let swap = |document: &mut Document| {
        assert_eq!(
            document.replace_matches(&query(r"(\w+)=(\w+)", "r"), r"$2=$1$$\t$&$x"),
            2
        );
        assert!(document.undo());
        assert_eq!(text(document), "a=1\nbé=2");
        document.redo();
    };
    let mut document = open("a=1\nb|é=2", None);
    swap(&mut document);
    assert_eq!(text(&document), "1=a$\ta=1$x\n2=bé$\tbé=2$x");

    let literal = |document: &mut Document| {
        document.replace_matches(&query("a.", "w"), "$1\\n");
    };
    check("xa. a.| ba", literal, "xa. $1\\n| ba");
    let quoted = |document: &mut Document| {
        document.replace_matches(&query("^", "r"), "> ");
    };
    check("a\n\nb|", quoted, "> a\n> \n> b|");

    let many = "ab ".repeat(30_000);
    let mut document = open(&many, None);
    assert_eq!(document.replace_matches(&query("a", ""), ""), 30_000);
    assert_eq!(text(&document), "b ".repeat(30_000));
    document.undo();
    assert_eq!(text(&document), many);
}

#[test]
fn a_match_in_folded_text_is_shown() {
    let mut document = open("|a\n    b\nc", None);
    document.toggle_fold(0);
    assert_eq!(document.row_count(), 2);
    search(&mut document, &query("b", ""));
    document.find(Step::Next);
    assert_eq!(document.row_count(), 3);
}

#[test]
fn printed_places_are_found() {
    let document = open("one\n👍 two\nend", None);
    let at = |line, column| document.position_of(line, column).0;
    assert_eq!(at(1, 1), 0);
    assert_eq!(at(1, 3), 2);
    // The emoji is one character for a compiler and two units for Android.
    assert_eq!(at(2, 3), 7);
    // Missing and wrong numbers stay inside the text.
    assert_eq!(at(0, 0), 0);
    assert_eq!(at(1, 99), 3);
    assert_eq!(at(99, usize::MAX), 14);
}

#[test]
fn listed_matches_can_be_replaced_one_by_one() {
    let mut document = open("|one two\none x one\n", None);
    let query = Query::new("one|$", false, false, true).unwrap();
    let (version, matches) = document.snapshot().list(&query, "1");
    assert_eq!(version, document.version());
    let places: Vec<_> = matches.iter().map(|m| (m.line, m.column)).collect();
    assert_eq!(places, [(1, 1), (2, 1), (2, 7)]);
    assert_eq!(document.replace_listed(&query, "1", &[0, 2]), 2);
    assert_eq!(document.snapshot().to_bytes(), b"1 two\none x 1\n");
    assert!(document.undo());
    assert_eq!(document.snapshot().to_bytes(), b"one two\none x one\n");
}

#[test]
fn settings_decide_about_indentation_and_pairs() {
    let mut document = open("|", Some(Language::Rust));
    document.set_options(2, true, true, false);
    document.tab();
    document.insert("(");
    assert_eq!(document.snapshot().to_bytes(), b"  (");

    // The file has its own indentation, which counts only with `detect`.
    let mut document = open("a\n    b\n|", Some(Language::Rust));
    document.set_options(8, false, true, true);
    document.tab();
    assert_eq!(document.snapshot().to_bytes(), b"a\n    b\n    ");
    document.set_options(8, false, false, true);
    document.insert("\n");
    document.tab();
    assert!(document.snapshot().to_bytes().ends_with(b"\t"));
    document.replace_all(b"a\n  b\n").unwrap();
    assert_eq!(document.indent_width(), 8);
}

#[test]
fn a_new_tab_width_keeps_folded_lines_hidden() {
    let mut document = open("a\n\tb\n\tc\nd|", None);
    document.toggle_fold(0);
    let rows = document.row_count();
    document.set_options(2, true, true, true);
    assert_eq!(document.row_count(), rows);
    assert_eq!(rows, 2);
}
