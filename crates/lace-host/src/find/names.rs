use std::cmp::Reverse;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use ignore::WalkState;
use lace_proto::{FindFilesParams, FindFilesResult, FoundFile, RpcError};
use nucleo_matcher::pattern::{AtomKind, CaseMatching, Normalization, Pattern};
use nucleo_matcher::{Config, Matcher, Utf32Str};
use tokio_util::sync::CancellationToken;

use super::walk::{is_file, walk};
use crate::files::{cancelled, expand};

const MOST_FILES: usize = 100_000;
const MOST_RESULTS: usize = 1_000;

/// The file names of the project that one connection searched last. A list is
/// read once and then answers every key press.
#[derive(Default)]
pub struct Names(Mutex<Option<Arc<Index>>>);

impl Names {
    pub fn find(
        &self,
        home: &Path,
        params: &FindFilesParams,
        cancel: &CancellationToken,
    ) -> Result<FindFilesResult, RpcError> {
        let folder = expand(home, params.folder.as_path())?;
        let index = self.index(folder, params.refresh)?;
        index.find(
            &params.query,
            (params.limit as usize).min(MOST_RESULTS),
            cancel,
        )
    }

    /// Not stopped by a cancelled query, because the next one needs the list too.
    fn index(&self, folder: PathBuf, refresh: bool) -> io::Result<Arc<Index>> {
        let mut last = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        match &*last {
            Some(index) if index.folder == folder && !refresh => Ok(index.clone()),
            _ => {
                let index = Arc::new(Index::read(folder)?);
                *last = Some(index.clone());
                Ok(index)
            }
        }
    }
}

struct Index {
    folder: PathBuf,
    /// Those closest to the top first, then by name.
    files: Vec<Name>,
    truncated: bool,
}

struct Name {
    path: PathBuf,
    text: String,
    /// Where the file name starts in `text`.
    name: usize,
}

impl Name {
    fn new(path: PathBuf) -> Self {
        let text = path.to_string_lossy().into_owned();
        let name = text.rfind('/').map_or(0, |slash| slash + 1);
        Self { path, text, name }
    }
}

impl Index {
    fn read(folder: PathBuf) -> io::Result<Self> {
        let (start, walk) = walk(&folder)?;
        let found = Mutex::new(Vec::new());
        walk.build_parallel().run(|| {
            Box::new(|entry| {
                let Ok(entry) = entry else {
                    return WalkState::Continue;
                };
                if !is_file(&entry) {
                    return WalkState::Continue;
                }
                let path = entry.path().strip_prefix(&start).unwrap_or(entry.path());
                let mut found = found.lock().unwrap_or_else(PoisonError::into_inner);
                found.push(path.to_owned());
                if found.len() > MOST_FILES {
                    WalkState::Quit
                } else {
                    WalkState::Continue
                }
            })
        });
        let found = found.into_inner().unwrap_or_else(PoisonError::into_inner);
        let truncated = found.len() > MOST_FILES;
        let mut files: Vec<_> = found.into_iter().take(MOST_FILES).map(Name::new).collect();
        files.sort_by_cached_key(|file| {
            (
                file.path.components().count(),
                file.text.to_lowercase(),
                file.path.clone(),
            )
        });
        Ok(Self {
            folder,
            files,
            truncated,
        })
    }

    fn find(
        &self,
        query: &str,
        limit: usize,
        cancel: &CancellationToken,
    ) -> Result<FindFilesResult, RpcError> {
        let mut search = Search::new(query);
        let mut found = Vec::new();
        for (index, file) in self.files.iter().enumerate() {
            if index % 1024 == 0 && cancel.is_cancelled() {
                return Err(cancelled());
            }
            if let Some(score) = search.score(file) {
                found.push((Reverse(score), file.text.len(), index));
            }
        }
        let total = found.len() as u32;
        if query.trim().is_empty() {
            // Keeps the order of the list instead of the shortest paths.
            found.truncate(limit);
        } else {
            found.sort_unstable();
            found.truncate(limit);
        }
        let files = found
            .into_iter()
            .map(|(_, _, index)| {
                let file = &self.files[index];
                FoundFile {
                    path: file.path.clone().into(),
                    matches: search.matches(file),
                }
            })
            .collect();
        Ok(FindFilesResult {
            files,
            total,
            truncated: self.truncated,
        })
    }
}

struct Search {
    pattern: Pattern,
    matcher: Matcher,
    letters: Vec<char>,
}

impl Search {
    fn new(query: &str) -> Self {
        Self {
            pattern: Pattern::new(
                query,
                CaseMatching::Ignore,
                Normalization::Smart,
                AtomKind::Fuzzy,
            ),
            matcher: Matcher::new(Config::DEFAULT.match_paths()),
            letters: Vec::new(),
        }
    }

    fn score_of(&mut self, text: &str) -> Option<u32> {
        self.pattern
            .score(Utf32Str::new(text, &mut self.letters), &mut self.matcher)
    }

    /// A match inside the file name counts more than one spread over folders.
    fn score(&mut self, file: &Name) -> Option<u32> {
        let path = self.score_of(&file.text)?;
        let name = self.score_of(&file.text[file.name..]).map(|name| name * 2);
        Some(name.unwrap_or(0).max(path))
    }

    /// The matched letters as UTF-16 positions in the path.
    fn matches(&mut self, file: &Name) -> Vec<u32> {
        if self.pattern.atoms.is_empty() || file.path.to_str().is_none() {
            return Vec::new();
        }
        let start = match self.score_of(&file.text[file.name..]) {
            Some(_) => file.name,
            None => 0,
        };
        let mut letters = Vec::new();
        self.pattern.indices(
            Utf32Str::new(&file.text[start..], &mut self.letters),
            &mut self.matcher,
            &mut letters,
        );
        letters.sort_unstable();
        letters.dedup();
        let mut wanted = letters.into_iter().peekable();
        let mut position = file.text[..start].encode_utf16().count() as u32;
        let mut matches = Vec::new();
        for (index, letter) in file.text[start..].chars().enumerate() {
            if wanted.next_if_eq(&(index as u32)).is_some() {
                matches.push(position);
            }
            position += letter.len_utf16() as u32;
        }
        matches
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn index(paths: &[&str]) -> Index {
        Index {
            folder: PathBuf::new(),
            files: paths.iter().map(|path| Name::new(path.into())).collect(),
            truncated: false,
        }
    }

    fn find(index: &Index, query: &str) -> Vec<(String, Vec<u32>)> {
        let found = index.find(query, 10, &CancellationToken::new()).unwrap();
        let text = |file: FoundFile| {
            (
                file.path.as_path().to_string_lossy().into_owned(),
                file.matches,
            )
        };
        found.files.into_iter().map(text).collect()
    }

    #[test]
    fn a_match_in_the_file_name_comes_first() {
        let index = index(&["main/other/x.rs", "src/domain.rs", "src/main.rs"]);
        let found = find(&index, "main");
        assert_eq!(found[0], ("src/main.rs".into(), vec![4, 5, 6, 7]));
        assert_eq!(found.len(), 3);
    }

    #[test]
    fn folders_and_several_words_narrow_the_search() {
        let index = index(&["app/src/View.kt", "core/src/View.kt", "app/View.java"]);
        assert_eq!(find(&index, "core/view")[0].0, "core/src/View.kt");
        let found = find(&index, "app kt");
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].0, "app/src/View.kt");
        assert!(find(&index, "nothing").is_empty());
    }

    #[test]
    fn positions_count_utf16_units() {
        let index = index(&["😀/catatan-é.md"]);
        assert_eq!(find(&index, "cat")[0].1, [3, 4, 5]);
        assert_eq!(find(&index, "é")[0].1, [11]);
    }

    #[test]
    fn everything_matches_an_empty_query_in_the_given_order() {
        let index = index(&["long-name.txt", "a/b"]);
        let found = find(&index, " ");
        assert_eq!(found[0], ("long-name.txt".into(), vec![]));
        assert_eq!(found.len(), 2);
    }

    /// Run by hand: `cargo test --release -p lace-host measure -- --ignored --nocapture`
    #[test]
    #[ignore = "a measurement"]
    fn measure() {
        let paths: Vec<_> = (0..20_000)
            .map(|n| {
                format!(
                    "app/src/main/kotlin/module{}/screens/Example{n}View.kt",
                    n % 97
                )
            })
            .collect();
        let index = index(&paths.iter().map(String::as_str).collect::<Vec<_>>());
        for query in ["e", "ex", "exam", "example199", "main screens view 77"] {
            let start = std::time::Instant::now();
            let found = index.find(query, 100, &CancellationToken::new()).unwrap();
            println!("{query}: {:?}, {} files", start.elapsed(), found.total);
        }
    }
}
