//! A small program with most kinds of tokens.

use std::collections::HashMap;
use std::fmt::{self, Display};

const LIMIT: usize = 1_000;

/// A word and how often it was seen.
#[derive(Debug, Clone, PartialEq)]
pub struct Count<'a> {
    word: &'a str,
    times: u32,
}

impl Display for Count<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:>4}  {}\n", self.times, self.word)
    }
}

fn count(text: &str) -> Vec<Count<'_>> {
    let mut seen: HashMap<&str, u32> = HashMap::new();
    for word in text.split_whitespace().take(LIMIT) {
        *seen.entry(word).or_default() += 1;
    }
    let mut counts: Vec<_> = seen
        .into_iter()
        .map(|(word, times)| Count { word, times })
        .collect();
    counts.sort_by(|a, b| b.times.cmp(&a.times).then(a.word.cmp(b.word)));
    counts
}

fn main() {
    let text = "satu dua dua tiga tiga tiga";
    match count(text).as_slice() {
        [] => println!("nothing"),
        [first, ..] if first.times > 2 => print!("{first}"),
        all => all.iter().for_each(|count| print!("{count}")),
    }
}
