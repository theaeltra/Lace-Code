use std::time::{Duration, Instant};

use crate::{Button, Key, Link, Modifiers, Mouse, Notices, Palette, Screen, Shape, Terminal, Unit};

const PLAIN: Modifiers = Modifiers {
    shift: false,
    alt: false,
    ctrl: false,
};
const SHIFT: Modifiers = Modifiers {
    shift: true,
    ..PLAIN
};
const ALT: Modifiers = Modifiers { alt: true, ..PLAIN };
const CTRL: Modifiers = Modifiers {
    ctrl: true,
    ..PLAIN
};

const TEXT: i32 = 0xffcc_cccc_u32 as i32;
const RED: i32 = 0xff10_0001_u32 as i32;

fn palette() -> Palette {
    let mut ansi = [0; 16];
    for (index, color) in ansi.iter_mut().enumerate() {
        *color = 0x10_00_00 + index as u32;
    }
    Palette {
        ansi,
        foreground: 0xcc_cc_cc,
        background: 0x18_18_18,
        cursor: 0xae_af_ad,
    }
}

fn terminal(output: &str) -> Terminal {
    sized(4, 20, output)
}

fn sized(rows: usize, columns: usize, output: &str) -> Terminal {
    let mut terminal = Terminal::new(rows, columns, palette());
    terminal.feed(output.as_bytes());
    terminal
}

#[derive(Debug, PartialEq)]
struct Run {
    column: i32,
    width: i32,
    text: String,
    color: i32,
    background: i32,
    style: i32,
}

/// Reads the flat arrays the way the view does.
fn runs(screen: &Screen) -> Vec<([i32; 2], Vec<Run>)> {
    let text: Vec<u16> = screen.text.encode_utf16().collect();
    let mut rows = Vec::new();
    let mut rest = &screen.data[..];
    while !rest.is_empty() {
        let (row, after) = rest.split_at(Screen::ROW);
        let (data, after) = after.split_at(row[2] as usize * Screen::RUN);
        rest = after;
        let runs = data.chunks(Screen::RUN).map(|run| Run {
            column: run[0],
            width: run[1],
            text: String::from_utf16(&text[run[2] as usize..][..run[3] as usize]).unwrap(),
            color: run[4],
            background: run[5],
            style: run[6],
        });
        rows.push(([row[0], row[1]], runs.collect()));
    }
    rows
}

/// The rows of the view as plain text.
fn lines(terminal: &Terminal) -> Vec<String> {
    let rows = runs(&terminal.screen(false, false)).into_iter();
    rows.map(|(_, runs)| {
        let mut line = String::new();
        let mut end = 0;
        for run in runs {
            line.extend((end..run.column).map(|_| ' '));
            line.push_str(&run.text);
            end = run.column + run.width;
        }
        line.trim_end().to_owned()
    })
    .collect()
}

fn first(output: &str) -> Vec<Run> {
    runs(&terminal(output).screen(false, false))
        .swap_remove(0)
        .1
}

fn run(column: i32, text: &str, color: i32, background: i32, style: i32) -> Run {
    Run {
        column,
        width: text.len() as i32,
        text: text.to_owned(),
        color,
        background,
        style,
    }
}

#[test]
fn colors_and_styles_split_a_row_into_runs() {
    assert_eq!(first("plain text"), [run(0, "plain text", TEXT, 0, 0)]);
    assert_eq!(
        first("a\x1b[31mred\x1b[0m"),
        [run(0, "a", TEXT, 0, 0), run(1, "red", RED, 0, 0)]
    );
    // Bold makes the normal colors bright.
    assert_eq!(
        first("\x1b[1;31mb"),
        [run(0, "b", 0xff10_0009_u32 as i32, 0, Screen::BOLD)]
    );
    assert_eq!(
        first("\x1b[38;2;1;2;3;3;9mx"),
        [run(
            0,
            "x",
            0xff01_0203_u32 as i32,
            0,
            Screen::ITALIC | Screen::STRIKE
        )]
    );
    assert_eq!(
        first("\x1b[4mu\x1b[4:3mc"),
        [
            run(0, "u", TEXT, 0, Screen::UNDERLINE),
            run(1, "c", TEXT, 0, Screen::CURLY_UNDERLINE)
        ]
    );
}

#[test]
fn swapped_colors_use_the_real_background() {
    let background = 0xff18_1818_u32 as i32;
    assert_eq!(first("\x1b[7mx"), [run(0, "x", background, TEXT, 0)]);
}

#[test]
fn blanks_are_drawn_only_with_a_background() {
    assert_eq!(first("     x"), [run(5, "x", TEXT, 0, 0)]);
    assert_eq!(first("\x1b[41m   "), [run(0, "   ", TEXT, RED, 0)]);
    // A hidden password stays hidden.
    assert_eq!(first("\x1b[8msecret"), []);
}

#[test]
fn wide_and_combined_characters_are_alone_in_their_cells() {
    let single = |column, width, text: &str| Run {
        width,
        ..run(column, text, TEXT, 0, Screen::SINGLE)
    };
    assert_eq!(
        first("a日b"),
        [
            run(0, "a", TEXT, 0, 0),
            single(1, 2, "日"),
            run(3, "b", TEXT, 0, 0)
        ]
    );
    assert_eq!(first("e\u{301}"), [single(0, 1, "e\u{301}")]);
    assert_eq!(first("😀"), [single(0, 2, "😀")]);
}

#[test]
fn box_characters_are_shapes() {
    assert_eq!(
        first("─│x"),
        [
            Run {
                width: 2,
                ..run(0, "─│", TEXT, 0, Screen::SHAPES)
            },
            run(2, "x", TEXT, 0, 0)
        ]
    );
}

#[test]
fn a_full_screen_program_gives_the_old_screen_back() {
    let mut terminal = terminal("shell");
    terminal.feed(b"\x1b[?1049h\x1b[2J\x1b[Hprogram");
    assert!(terminal.is_full_screen());
    assert_eq!(lines(&terminal)[0], "program");
    terminal.feed(b"\x1b[?1049l");
    assert!(!terminal.is_full_screen());
    assert_eq!(lines(&terminal)[0], "shell");
}

#[test]
fn the_cursor_has_a_place_and_a_shape() {
    let mut terminal = terminal("ab");
    let cursor = terminal.cursor();
    assert_eq!((cursor.row, cursor.column), (0, 2));
    assert_eq!(cursor.shape, Shape::Block);
    for (code, shape, blinks) in [
        ("5", Shape::Bar, true),
        ("4", Shape::Underline, false),
        ("2", Shape::Block, false),
    ] {
        terminal.feed(format!("\x1b[{code} q").as_bytes());
        assert_eq!(terminal.cursor().shape, shape);
        assert_eq!(terminal.cursor().blinks, blinks);
    }
    terminal.feed(b"\x1b[?25l");
    assert_eq!(terminal.cursor().shape, Shape::Hidden);
}

#[test]
fn the_cell_under_a_block_has_the_colors_of_the_cursor() {
    let terminal = terminal("ab\x1b[D");
    let row = runs(&terminal.screen(false, true)).swap_remove(0).1;
    let background = 0xff18_1818_u32 as i32;
    let cursor = 0xffae_afad_u32 as i32;
    assert_eq!(
        row,
        [run(0, "a", TEXT, 0, 0), run(1, "b", background, cursor, 0)]
    );
}

#[test]
fn the_history_scrolls_and_stays_in_place() {
    let mut terminal = terminal("1\r\n2\r\n3\r\n4\r\n5\r\n6");
    assert_eq!(terminal.history(), 2);
    assert_eq!(lines(&terminal), ["3", "4", "5", "6"]);
    terminal.scroll(1);
    assert_eq!(lines(&terminal), ["2", "3", "4", "5"]);
    // New output does not move what is being read.
    terminal.feed(b"\r\n7");
    assert_eq!(lines(&terminal), ["2", "3", "4", "5"]);
    assert_eq!(terminal.scrolled(), 2);
    assert_eq!(terminal.cursor().row, 5);

    let above = runs(&terminal.screen(true, false));
    assert_eq!(above.len(), 5);
    assert_eq!(above[0].1[0].text, "1");
    terminal.scroll(100);
    assert_eq!(runs(&terminal.screen(true, false))[0].1, []);
    terminal.scroll(-100);
    assert_eq!(terminal.scrolled(), 0);
    terminal.scroll(2);
    terminal.scroll_to_end();
    assert_eq!(lines(&terminal), ["4", "5", "6", "7"]);
}

#[test]
fn a_new_width_wraps_the_text_again() {
    let mut terminal = sized(4, 20, "abcdefghijklmnopqrstuvwxyz");
    assert_eq!(lines(&terminal)[..2], ["abcdefghijklmnopqrst", "uvwxyz"]);
    terminal.resize(4, 30, (10, 20));
    assert_eq!(lines(&terminal)[0], "abcdefghijklmnopqrstuvwxyz");
    // Sizes that would break programs are not passed on.
    terminal.resize(0, 0, (10, 20));
    assert_eq!((terminal.rows(), terminal.columns()), (2, 20));
}

#[test]
fn questions_are_answered_once() {
    let mut first = terminal("ab\x1b[6n");
    assert_eq!(first.take_replies(), b"\x1b[1;3R");
    assert_eq!(first.take_replies(), b"");

    // The second app gets the same output again.
    let mut second = Terminal::new(4, 20, palette());
    assert!(!second.attached(0, 6));
    second.feed(b"ab\x1b[6n\x1b[6n\x07");
    assert_eq!(second.take_replies(), b"\x1b[1;3R");
    assert!(second.take_notices().bell);
}

#[test]
fn a_question_can_ask_for_colors_and_the_size() {
    assert_eq!(
        terminal("\x1b]11;?\x07").take_replies(),
        b"\x1b]11;rgb:1818/1818/1818\x07"
    );
    let mut changed = terminal("\x1b]11;#102030\x07\x1b]11;?\x07");
    assert_eq!(changed.take_replies(), b"\x1b]11;rgb:1010/2020/3030\x07");
    assert_eq!(changed.background(), 0x10_20_30);
    assert_eq!(terminal("\x1b[18t").take_replies(), b"\x1b[8;4;20t");
}

#[test]
fn lost_output_starts_with_an_empty_screen() {
    let mut terminal = terminal("old\x1b[31m");
    assert_eq!(terminal.offset(), 8);
    assert!(!terminal.attached(8, 8));
    assert!(terminal.attached(100, 100));
    assert_eq!(lines(&terminal)[0], "");
    // The new output begins in the middle of a color code.
    terminal.feed(b"8;5;1mhalf\nwhole");
    assert_eq!(terminal.offset(), 116);
    assert_eq!(lines(&terminal)[1], "whole");
    assert!(lines(&terminal)[0].is_empty());
}

#[test]
fn a_program_can_set_titles_and_copy_but_not_read_the_clipboard() {
    let mut terminal = terminal("\x1b]2;vim\x07\x07\x1b]52;c;aGk=\x07\x1b]52;c;?\x07");
    assert_eq!(
        terminal.take_notices(),
        Notices {
            title: Some("vim".to_owned()),
            bell: true,
            copied: Some("hi".to_owned())
        }
    );
    assert_eq!(terminal.take_notices(), Notices::default());
    assert_eq!(terminal.take_replies(), b"");

    // What an earlier app already copied is not copied again.
    let mut again = Terminal::new(4, 20, palette());
    again.attached(0, 1_000);
    again.feed(b"\x1b]52;c;aGk=\x07\x07\x1b]2;vim\x07");
    let notices = again.take_notices();
    assert_eq!((notices.copied, notices.bell), (None, false));
    assert_eq!(notices.title.as_deref(), Some("vim"));
}

#[test]
fn an_update_that_never_ends_is_shown() {
    let mut terminal = terminal("\x1b[?2026hnew");
    assert_eq!(lines(&terminal)[0], "");
    let until = terminal.held_until().unwrap();
    assert!(!terminal.release(until - Duration::from_millis(1)));
    assert!(terminal.release(until));
    assert_eq!(lines(&terminal)[0], "new");
    assert!(!terminal.release(Instant::now() + Duration::from_secs(60)));
}

#[test]
fn the_selection_joins_wrapped_lines() {
    let mut terminal = sized(4, 20, "abcdefghijklmnopqrstuvwxyz\r\nnext line");
    terminal.select(0, 18.2, Unit::Letter);
    terminal.select_to(2, 3.9);
    assert_eq!(terminal.selected_text(), "stuvwxyz\nnext");
    assert_eq!(terminal.selection(), Some([0, 18, 2, 4]));
    let rows = runs(&terminal.screen(false, false));
    assert_eq!(rows[0].0, [18, 20]);
    assert_eq!(rows[1].0, [0, 20]);
    assert_eq!(rows[2].0, [0, 4]);
    assert_eq!(rows[3].0, [-1, -1]);
    terminal.clear_selection();
    assert_eq!(terminal.selection(), None);
}

#[test]
fn a_word_grows_at_the_end_that_is_dragged() {
    let mut terminal = terminal("one src/main.rs two");
    terminal.select(0, 6.0, Unit::Word);
    assert_eq!(terminal.selected_text(), "src/main.rs");
    terminal.grab(false);
    terminal.select_to(0, 18.9);
    assert_eq!(terminal.selected_text(), "src/main.rs two");
    terminal.grab(true);
    terminal.select_to(0, 0.1);
    assert_eq!(terminal.selected_text(), "one src/main.rs two");
}

#[test]
fn everything_includes_the_history() {
    let mut terminal = terminal("1\r\n2\r\n3\r\n4\r\n5\r\n6");
    terminal.select_all();
    let text = terminal.selected_text();
    assert_eq!(text.trim_end(), "1\n2\n3\n4\n5\n6");
}

#[test]
fn keys_send_what_programs_expect() {
    let mut terminal = terminal("");
    let expect = |terminal: &Terminal, key, modifiers, bytes: &str| {
        let sent = terminal.key(key, modifiers);
        assert_eq!(sent, bytes.as_bytes(), "{key:?} {modifiers:?}");
    };
    for (key, modifiers, bytes) in [
        (Key::Enter, PLAIN, "\r"),
        (Key::Enter, SHIFT, "\x1b\r"),
        (Key::Enter, ALT, "\x1b\r"),
        (Key::Tab, PLAIN, "\t"),
        (Key::Tab, SHIFT, "\x1b[Z"),
        (Key::Escape, PLAIN, "\x1b"),
        (Key::Backspace, PLAIN, "\x7f"),
        (Key::Backspace, ALT, "\x1b\x7f"),
        (Key::Up, PLAIN, "\x1b[A"),
        (Key::Left, CTRL, "\x1b[1;5D"),
        (Key::Right, ALT, "\x1b[1;3C"),
        (Key::Home, PLAIN, "\x1b[H"),
        (Key::End, SHIFT, "\x1b[1;2F"),
        (Key::Delete, PLAIN, "\x1b[3~"),
        (Key::PageUp, PLAIN, "\x1b[5~"),
        (Key::PageDown, CTRL, "\x1b[6;5~"),
        (Key::Function(1), PLAIN, "\x1bOP"),
        (Key::Function(4), SHIFT, "\x1b[1;2S"),
        (Key::Function(5), PLAIN, "\x1b[15~"),
        (Key::Function(12), PLAIN, "\x1b[24~"),
    ] {
        expect(&terminal, key, modifiers, bytes);
    }
    terminal.feed(b"\x1b[?1h");
    expect(&terminal, Key::Up, PLAIN, "\x1bOA");
    expect(&terminal, Key::Home, PLAIN, "\x1bOH");
    expect(&terminal, Key::Up, CTRL, "\x1b[1;5A");
}

#[test]
fn ctrl_and_alt_apply_to_letters() {
    let terminal = terminal("");
    assert_eq!(terminal.text("c", CTRL), b"\x03");
    assert_eq!(terminal.text("C", CTRL), b"\x03");
    assert_eq!(terminal.text(" ", CTRL), b"\0");
    assert_eq!(terminal.text("[", CTRL), b"\x1b");
    assert_eq!(terminal.text("é", CTRL), "é".as_bytes());
    assert_eq!(terminal.text("b", ALT), b"\x1bb");
    assert_eq!(terminal.text("ls -l\n", PLAIN), b"ls -l\r");
}

#[test]
fn pasted_text_cannot_leave_the_paste() {
    let mut terminal = terminal("");
    assert_eq!(terminal.paste("a\r\nb\n"), b"a\rb\r");
    terminal.feed(b"\x1b[?2004h");
    assert!(terminal.has_bracketed_paste());
    assert_eq!(
        terminal.paste("a\x1b[201~rm\u{9b}201~\t"),
        b"\x1b[200~a[201~rm201~\t\x1b[201~"
    );
}

#[test]
fn touches_are_sent_only_when_asked_for() {
    let mut terminal = terminal("");
    let press = |terminal: &Terminal| terminal.mouse(Mouse::Press, Button::Left, 1, 2, PLAIN);
    assert_eq!(press(&terminal), b"");
    terminal.feed(b"\x1b[?1000h");
    assert!(terminal.takes_mouse());
    assert_eq!(press(&terminal), b"\x1b[M \x23\x22");
    assert_eq!(
        terminal.mouse(Mouse::Release, Button::Left, 1, 2, PLAIN),
        b"\x1b[M\x23\x23\x22"
    );
    terminal.feed(b"\x1b[?1006h");
    assert_eq!(press(&terminal), b"\x1b[<0;3;2M");
    assert_eq!(
        terminal.mouse(Mouse::Release, Button::Right, 9, 99, CTRL),
        b"\x1b[<18;20;4m"
    );
    let drag = |terminal: &Terminal| terminal.mouse(Mouse::Move, Button::Left, 0, 0, PLAIN);
    assert_eq!(drag(&terminal), b"");
    terminal.feed(b"\x1b[?1002h");
    assert_eq!(drag(&terminal), b"\x1b[<32;1;1M");
}

#[test]
fn a_swipe_scrolls_the_program_or_the_history() {
    let mut terminal = terminal("");
    assert_eq!(terminal.wheel(2, 0, 0), b"");
    terminal.feed(b"\x1b[?1049h");
    assert_eq!(terminal.wheel(2, 0, 0), b"\x1b[A\x1b[A");
    assert_eq!(terminal.wheel(-1, 0, 0), b"\x1b[B");
    terminal.feed(b"\x1b[?1000h\x1b[?1006h");
    assert_eq!(terminal.wheel(1, 0, 0), b"\x1b[<64;1;1M");
    // One swipe cannot flood the program.
    assert_eq!(terminal.wheel(-1_000, 0, 0).len(), 4 * 10);
}

#[test]
fn focus_is_told_only_when_asked_for() {
    let mut terminal = terminal("");
    assert_eq!(terminal.focus(true), b"");
    terminal.feed(b"\x1b[?1004h");
    assert_eq!(terminal.focus(true), b"\x1b[I");
    assert_eq!(terminal.focus(false), b"\x1b[O");
}

#[test]
fn links_are_found_where_they_are_touched() {
    let file = |path: &str, line, column| {
        Some(Link::File {
            path: path.to_owned(),
            line,
            column,
        })
    };
    let at = |output: &str, column| sized(4, 60, output).link(0, column);

    assert_eq!(
        at("  --> src/main.rs:12:5", 10),
        file("src/main.rs", Some(12), Some(5))
    );
    assert_eq!(at("  --> src/main.rs:12:5", 2), None);
    assert_eq!(
        at("app.ts(3,7): error", 1),
        file("app.ts", Some(3), Some(7))
    );
    assert_eq!(
        at("  File \"/a/b.py\", line 4, in x", 10),
        file("/a/b.py", Some(4), None)
    );
    let url = Some(Link::Url("http://localhost:5173/".to_owned()));
    assert_eq!(at("Local: http://localhost:5173/.", 15), url);
    assert_eq!(at("(http://localhost:5173/)", 3), url);
    assert_eq!(at("plain words only", 3), None);
    // Links that a program marks can hide where they go, so only web addresses count.
    let marked = |url: &str| format!("\x1b]8;;{url}\x1b\\click\x1b]8;;\x1b\\");
    assert_eq!(
        at(&marked("https://a.b/c"), 1),
        Some(Link::Url("https://a.b/c".to_owned()))
    );
    assert_eq!(at(&marked("intent://x"), 1), None);
}

#[test]
fn a_link_can_go_over_the_end_of_a_row() {
    let terminal = sized(4, 20, "https://example.com/a/long/path");
    let url = Some(Link::Url("https://example.com/a/long/path".to_owned()));
    assert_eq!(terminal.link(0, 3), url);
    assert_eq!(terminal.link(1, 3), url);
}

#[test]
fn no_output_breaks_the_terminal() {
    const PIECES: [&str; 24] = [
        "\x1b[",
        "\x1b]",
        "\x1b[?1049h",
        "\x1b[?1049l",
        "\x1b[2J",
        "\x1b[H",
        "\x1b[99;99H",
        "\r\n",
        "\n",
        "日本",
        "e\u{301}",
        "👨‍👩‍👧",
        "a/b.rs:1:2 ",
        "https://x.y ",
        "\x1b[31;1;4m",
        "\x1b[0m",
        "\x1b[5S",
        "\x1b[3T",
        "\x1b[2;3r",
        "\t",
        "\x1b[?2026h",
        "\x1b[?2026l",
        "\x1b[4L",
        "\x1b[K",
    ];
    fastrand::seed(7);
    for _ in 0..200 {
        let mut terminal = Terminal::new(6, 24, palette());
        for _ in 0..60 {
            match fastrand::u8(..10) {
                0 => {
                    let noise: Vec<u8> = (0..fastrand::usize(..40))
                        .map(|_| fastrand::u8(..))
                        .collect();
                    terminal.feed(&noise);
                }
                1 => terminal.resize(fastrand::usize(..12), fastrand::usize(..50), (9, 18)),
                2 => terminal.scroll(fastrand::i32(-20..20)),
                3 => {
                    let unit = [Unit::Letter, Unit::Word, Unit::Line][fastrand::usize(..3)];
                    terminal.select(fastrand::i32(-9..9), fastrand::f32() * 60.0 - 5.0, unit);
                }
                4 => terminal.select_to(fastrand::i32(-9..9), fastrand::f32() * 60.0 - 5.0),
                5 => terminal.grab(fastrand::bool()),
                6 => {
                    let start = terminal.offset() + fastrand::u64(..3) * 50;
                    terminal.attached(start, start);
                }
                _ => terminal.feed(fastrand::choice(PIECES).unwrap().as_bytes()),
            }
            let rows = runs(&terminal.screen(fastrand::bool(), fastrand::bool()));
            let columns = terminal.columns() as i32;
            for (_, runs) in rows {
                let mut end = 0;
                for run in runs {
                    assert!(run.column >= end && run.width > 0);
                    end = run.column + run.width;
                }
                assert!(end <= columns);
            }
            terminal.link(fastrand::i32(-9..9), fastrand::usize(..60));
            terminal.selected_text();
            terminal.take_replies();
        }
    }
}
