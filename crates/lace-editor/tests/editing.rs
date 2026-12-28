use lace_editor::{Document, Motion, Rows, Utf16Pos};

fn open(text: &str) -> Document {
    Document::open(text.as_bytes(), None, 4).unwrap().0
}

fn text(document: &Document) -> String {
    String::from_utf8(document.snapshot().to_bytes()).unwrap()
}

fn at(document: &mut Document, pos: usize) {
    document.select(Utf16Pos(pos), Utf16Pos(pos));
}

fn head(document: &Document) -> usize {
    document.selection().1.0
}

/// Each row as text, with its selection and composed range.
fn rows(document: &Document) -> Vec<(String, [i32; 4])> {
    let rows = document.rows(0..document.row_count(), 0..usize::MAX);
    let units: Vec<u16> = rows.text.encode_utf16().collect();
    let mut out = Vec::new();
    let mut data = &rows.data[..];
    while !data.is_empty() {
        let (row, rest) = data.split_at(Rows::ROW);
        let (marks, rest) = rest.split_at(row[5] as usize * Rows::MARK);
        let (runs, rest) = rest.split_at(row[6] as usize * Rows::RUN);
        let selected = marks
            .chunks(Rows::MARK)
            .find(|mark| mark[2] == Rows::SELECTION)
            .map_or([-1, -1], |mark| [mark[0], mark[1]]);
        let mut line = String::new();
        for run in runs.chunks(Rows::RUN) {
            let from = run[2] as usize;
            line.push_str(&format!("{}:", run[0]));
            line.push_str(&String::from_utf16(&units[from..from + run[3] as usize]).unwrap());
            line.push('|');
        }
        out.push((line, [selected[0], selected[1], row[2], row[3]]));
        data = rest;
    }
    out
}

/// Random edits must match the same edits on a plain string, and undoing all
/// of them must bring back the first text.
#[test]
fn random_edits_match_a_plain_string() {
    const PIECES: [&str; 10] = [
        "a",
        "word ",
        "\n",
        "\r\n",
        "😀",
        "e\u{301}",
        "\t",
        "one\ntwo\n",
        " ",
        "العربية",
    ];
    for seed in 0..60 {
        let mut random = fastrand::Rng::with_seed(seed);
        let first = "fn main() {\n    call();\n}\n";
        let mut document = open(first);
        let mut model: Vec<u16> = first.encode_utf16().collect();
        document.set_wrap(random.bool().then_some(6));

        for _ in 0..120 {
            // Real positions never split a pair, so go through the document.
            let place = |random: &mut fastrand::Rng, document: &mut Document| {
                let pos = random.usize(..=model.len());
                at(document, pos);
                head(document)
            };
            match random.u8(..10) {
                0..5 => {
                    let a = place(&mut random, &mut document);
                    let b = if random.bool() {
                        a
                    } else {
                        place(&mut random, &mut document)
                    };
                    document.select(Utf16Pos(a), Utf16Pos(b));
                    let piece = random.choice(PIECES).unwrap();
                    match random.u8(..4) {
                        0 => document.insert(piece),
                        1 => document.paste(piece),
                        2 => document.compose(piece, 1),
                        _ => {
                            document.finish_composing();
                            document.compose(piece, 1);
                            document.compose(piece, 1);
                            document.finish_composing();
                        }
                    }
                    let piece = piece.replace("\r\n", "\n");
                    model.splice(a.min(b)..a.max(b), piece.encode_utf16());
                    assert_eq!(head(&document), a.min(b) + piece.encode_utf16().count());
                }
                5 => {
                    let a = place(&mut random, &mut document);
                    document.move_cursor(Motion::Left, false);
                    let b = head(&document);
                    at(&mut document, a);
                    document.delete(Motion::Left);
                    model.drain(b..a);
                }
                6 => {
                    let a = place(&mut random, &mut document);
                    document.move_cursor(Motion::WordRight, true);
                    let b = head(&document);
                    if a != b {
                        document.delete(Motion::Left);
                    }
                    model.drain(a..b);
                }
                7 => {
                    let before = text(&document);
                    if document.undo() {
                        assert!(document.redo());
                    }
                    assert_eq!(text(&document), before);
                }
                8 => document.set_wrap(random.bool().then_some(random.usize(1..20))),
                _ => {
                    // Every row maps back to itself.
                    let row = random.usize(..document.row_count());
                    let pos = document.hit(row, random.u8(..12).into());
                    assert_eq!(document.locate(pos).row, row);
                }
            }
            assert_eq!(text(&document), String::from_utf16(&model).unwrap());
            assert_eq!(rows(&document).len(), document.row_count());
        }

        let last = text(&document);
        while document.undo() {}
        assert_eq!(text(&document), first);
        assert!(document.is_saved());
        while document.redo() {}
        assert_eq!(text(&document), last);
    }
}

#[test]
fn undo_goes_by_word() {
    let mut document = open("");
    for c in "one two".chars() {
        document.insert(&c.to_string());
    }
    document.undo();
    assert_eq!(text(&document), "one ");
    document.undo();
    assert_eq!(text(&document), "");
    document.redo();
    document.redo();
    assert_eq!(text(&document), "one two");
}

#[test]
fn moving_the_cursor_starts_a_new_undo_step() {
    let mut document = open("");
    document.insert("a");
    document.insert("b");
    document.move_cursor(Motion::Left, false);
    document.insert("c");
    document.undo();
    assert_eq!(text(&document), "ab");
}

#[test]
fn a_saved_file_is_clean_again_after_undo() {
    let mut document = open("a");
    document.insert("b");
    let state = document.snapshot().state();
    document.mark_saved(state);
    document.insert("c");
    assert!(!document.is_saved());
    document.undo();
    assert!(document.is_saved());
    document.undo();
    assert!(!document.is_saved());
    // A different edit is not the saved text, though the count is the same.
    document.insert("x");
    assert!(!document.is_saved());
}

#[test]
fn typing_while_a_save_runs_stays_unsaved() {
    let mut document = open("a");
    document.insert("b");
    let snapshot = document.snapshot();
    document.insert("c");
    assert_eq!(snapshot.to_bytes(), b"ba");
    document.mark_saved(snapshot.state());
    assert!(!document.is_saved());
    assert_eq!(text(&document), "bca");
}

#[test]
fn new_content_keeps_the_cursor_with_its_text() {
    let mut document = open("one\ntwo\nthree\n");
    at(&mut document, 10);
    let epoch = document.epoch();
    document.replace_all(b"zero\none\ntwo\nthree\n").unwrap();
    assert_eq!(text(&document), "zero\none\ntwo\nthree\n");
    assert_eq!(head(&document), 15);
    assert_ne!(document.epoch(), epoch);
    document.undo();
    assert_eq!(text(&document), "one\ntwo\nthree\n");
}

#[test]
fn new_content_brings_its_own_format() {
    let mut document = open("a\nb\n");
    let content = "\u{feff}a\r\nc\r\n".as_bytes();
    document.replace_all(content).unwrap();
    assert_eq!(document.snapshot().to_bytes(), content);
}

#[test]
fn new_content_that_is_not_text_changes_nothing() {
    let mut document = open("a\n");
    let version = document.version();
    assert!(document.replace_all(b"b\xff").is_err());
    assert_eq!(document.version(), version);
    assert_eq!(text(&document), "a\n");
}

#[test]
fn up_and_down_keep_the_column() {
    let mut document = open("long line\nab\nlong line");
    at(&mut document, 7);
    document.move_cursor(Motion::Down(1), false);
    assert_eq!(head(&document), 12);
    document.move_cursor(Motion::Down(1), false);
    assert_eq!(head(&document), 20);
    document.move_cursor(Motion::Down(1), false);
    assert_eq!(head(&document), 22);
    document.move_cursor(Motion::Up(9), false);
    assert_eq!(head(&document), 7);
    document.move_cursor(Motion::Up(1), false);
    assert_eq!(head(&document), 0);
}

#[test]
fn home_and_end_stop_at_the_row_first() {
    let mut document = open("  one two three");
    document.set_wrap(Some(10));
    at(&mut document, 12);
    let mut stops = |motion| {
        [(); 3].map(|()| {
            document.move_cursor(motion, false);
            head(&document)
        })
    };
    assert_eq!(stops(Motion::LineStart), [10, 2, 0]);
    assert_eq!(stops(Motion::LineEnd), [9, 15, 15]);
}

#[test]
fn rows_carry_text_and_selection() {
    let mut document = open("a\tb漢c\nمرحبا x\nlast\u{202E}");
    document.select(Utf16Pos(2), Utf16Pos(8));
    document.compose_region(Utf16Pos(0), Utf16Pos(1));
    assert_eq!(
        rows(&document),
        [
            ("0:a|4:b|5:漢|7:c|".to_owned(), [4, 9, 0, 1]),
            ("0:مرحبا|5: x|".to_owned(), [0, 2, -1, -1]),
            ("0:last|4:·|".to_owned(), [-1, -1, -1, -1]),
        ]
    );
}

#[test]
fn a_wrapped_selection_covers_each_row() {
    let mut document = open("one two three\n\nx");
    document.set_wrap(Some(8));
    document.select(Utf16Pos(4), Utf16Pos(15));
    let selected: Vec<_> = rows(&document).iter().map(|(_, r)| [r[0], r[1]]).collect();
    assert_eq!(selected, [[4, 8], [0, 6], [0, 1], [-1, -1]]);
}

#[test]
fn only_the_visible_part_of_a_long_line_is_returned() {
    let document = open(&"abcdefghij".repeat(1000));
    let rows = document.rows(0..1, 5000..5004);
    assert_eq!(rows.text, "abcd");
    assert_eq!(rows.data[Rows::ROW], 5000);
}

#[test]
fn taps_go_to_the_nearest_edge() {
    let document = open("a漢b\n");
    let hit = |x| document.hit(0, x).0;
    assert_eq!(
        [hit(0.4), hit(0.6), hit(1.9), hit(2.1), hit(9.0)],
        [0, 1, 1, 2, 3]
    );
    assert_eq!(document.hit(9, 0.0).0, 4);
}

#[test]
fn tab_fills_to_the_next_stop_or_follows_the_file() {
    let mut document = open("ab");
    at(&mut document, 1);
    document.tab();
    assert_eq!(text(&document), "a   b");
    let mut document = open("\tx");
    document.tab();
    assert_eq!(text(&document), "\t\tx");
}
