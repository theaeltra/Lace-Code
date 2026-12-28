//! Times typing in a 20,000-line file. Run with `--release`.

use std::time::{Duration, Instant};

use lace_editor::{Document, Language, Motion, Utf16Pos};

fn main() {
    let text = include_str!("../src/document.rs").repeat(100);
    let text: String = text.split_inclusive('\n').take(20_000).collect();

    let started = Instant::now();
    let (mut document, highlighter) =
        Document::open(text.as_bytes(), Some(Language::Rust), 4).unwrap();
    let mut highlighter = highlighter.unwrap();
    println!("open {:?}", started.elapsed());

    let started = Instant::now();
    document.set_wrap(Some(45));
    println!("wrap {:?}", started.elapsed());

    let started = Instant::now();
    highlighter.step();
    println!("first colors {:?}", started.elapsed());
    let worker = std::thread::spawn(move || while highlighter.step() {});
    std::thread::sleep(Duration::from_secs(3));

    let middle = document.snapshot().to_bytes().len() / 2;
    document.select(Utf16Pos(middle), Utf16Pos(middle));
    let mut times = Vec::new();
    for i in 0..600 {
        let started = Instant::now();
        match i % 7 {
            6 => document.newline(),
            5 => document.delete(Motion::Left),
            _ => document.insert("a"),
        }
        document.refresh();
        let row = document.locate(document.selection().1).row;
        let rows = document.rows(row - 20..row + 40, 0..60);
        std::hint::black_box(rows);
        times.push(started.elapsed());
        std::thread::sleep(Duration::from_millis(5));
    }
    times.sort();
    println!(
        "key and rows p50 {:?} p95 {:?} max {:?}",
        times[300], times[570], times[599]
    );
    drop(document);
    worker.join().unwrap();
}
