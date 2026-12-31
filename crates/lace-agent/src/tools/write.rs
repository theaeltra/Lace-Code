use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    path::Path,
    sync::atomic::{AtomicU64, Ordering},
};

use serde_json::{Value, json};

use super::{Action, Done, Front, Mode, Trouble, blocking, failed, mark, read};
use crate::place::Place;

/// The app and the host leave files with this name out everywhere.
pub const TEMPORARY: &str = ".lace-save-";
/// Of larger files only the changed part is shown.
const MAX_DIFF: usize = 100 * 1024;

/// The content now, or nothing when there is no such file.
fn current(path: &Path) -> Result<Option<String>, Trouble> {
    match path.symlink_metadata() {
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        found => found?,
    };
    match String::from_utf8(read::content(path)?) {
        Ok(text) => Ok(Some(text)),
        Err(_) => failed("The file is not UTF-8 text."),
    }
}

/// Replaces a file at once, or not at all.
fn save(path: &Path, content: &[u8]) -> io::Result<()> {
    static NUMBER: AtomicU64 = AtomicU64::new(0);
    let folder = path.parent().ok_or(io::ErrorKind::InvalidInput)?;
    fs::create_dir_all(folder)?;
    let temporary = folder.join(format!(
        "{TEMPORARY}{}-{}",
        std::process::id(),
        NUMBER.fetch_add(1, Ordering::Relaxed)
    ));
    let written = (|| {
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temporary)?;
        file.write_all(content)?;
        if let Ok(old) = path.metadata() {
            // Shared storage has no modes.
            let _ = file.set_permissions(old.permissions());
        }
        file.sync_all()?;
        fs::rename(&temporary, path)
    })();
    if written.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    written
}

/// The lines that differ, with a little around them.
fn changed_part<'a>(old: &'a str, new: &'a str) -> (&'a str, &'a str) {
    const AROUND: usize = 3;
    let old_lines: Vec<&str> = old.split_inclusive('\n').collect();
    let new_lines: Vec<&str> = new.split_inclusive('\n').collect();
    let shorter = old_lines.len().min(new_lines.len());
    let same = |(a, b): &(&&str, &&str)| a == b;
    let before = old_lines.iter().zip(&new_lines).take_while(same).count();
    let after = old_lines
        .iter()
        .rev()
        .zip(new_lines.iter().rev())
        .take(shorter - before)
        .take_while(same)
        .count();
    let part = |text: &'a str, lines: &[&str]| {
        let length = |lines: &[&str]| lines.iter().map(|line| line.len()).sum::<usize>();
        let first = before.saturating_sub(AROUND);
        let end = (lines.len() - after + AROUND).min(lines.len());
        &text[length(&lines[..first])..length(&lines[..end])]
    };
    (part(old, &old_lines), part(new, &new_lines))
}

fn diff(path: &Path, old: Option<&str>, new: &str) -> Value {
    let (old, new) = match old {
        Some(old) if old.len() + new.len() > MAX_DIFF => {
            let (old, new) = changed_part(old, new);
            (Some(old), new)
        }
        old => (old, new),
    };
    json!([{
        "type": "diff",
        "path": path.to_string_lossy(),
        "oldText": old,
        "newText": new,
    }])
}

impl<F: Front> Action<'_, F> {
    pub async fn write_file(&mut self) -> Result<Done, Trouble> {
        let place = self.project.place(self.text("path")?)?;
        let new = self.text("content")?.to_owned();
        let path = place.path.clone();
        let old = match blocking(move || current(&path)).await {
            Ok(old) => old,
            Err(trouble) => {
                self.show(&place.shown, "edit", Some(&place.path), None);
                return Err(trouble);
            }
        };
        if let Some(old) = &old
            && self.memory.seen.get(&place.path) != Some(&mark(old.as_bytes()))
        {
            self.show(&place.shown, "edit", Some(&place.path), None);
            return failed(
                "The file exists, and you do not know its current content. Read it first.",
            );
        }
        self.replace(place, old, new).await
    }

    pub async fn edit_file(&mut self) -> Result<Done, Trouble> {
        let place = self.project.place(self.text("path")?)?;
        let path = place.path.clone();
        let edited = match blocking(move || current(&path)).await {
            Ok(Some(old)) => self.edited(&old).map(|new| (old, new)),
            Ok(None) => failed("There is no such file."),
            Err(trouble) => Err(trouble),
        };
        match edited {
            Ok((old, new)) => self.replace(place, Some(old), new).await,
            Err(trouble) => {
                self.show(&place.shown, "edit", Some(&place.path), None);
                Err(trouble)
            }
        }
    }

    fn edited(&self, old: &str) -> Result<String, Trouble> {
        let mut from = self.text("old_text")?.to_owned();
        let mut to = self.text("new_text")?.to_owned();
        if from.is_empty() {
            return failed("`old_text` is empty.");
        }
        if from == to {
            return failed("`old_text` and `new_text` are the same.");
        }
        // Models write \n, whatever the file has.
        if old.contains("\r\n") && !from.contains('\r') {
            from = from.replace('\n', "\r\n");
            to = to.replace("\r\n", "\n").replace('\n', "\r\n");
        }
        let replaces_all = self.input["replace_all"].as_bool().unwrap_or(false);
        match old.matches(&from).count() {
            0 => failed("`old_text` does not occur in the file. Read the file again."),
            count if count > 1 && !replaces_all => failed(format!(
                "`old_text` occurs {count} times. Add lines around it, or set `replace_all`."
            )),
            _ => Ok(old.replace(&from, &to)),
        }
    }

    async fn replace(
        &mut self,
        place: Place,
        old: Option<String>,
        new: String,
    ) -> Result<Done, Trouble> {
        let content = diff(&place.path, old.as_deref(), &new);
        self.show(&place.shown, "edit", Some(&place.path), Some(content));
        let is_ordinary = place.is_inside && !place.is_powerful() && !place.is_secret();
        let may_edit = self.memory.may_edit || matches!(self.front.mode(), Mode::Edit | Mode::Auto);
        if !(is_ordinary && may_edit) {
            let always =
                is_ordinary.then_some("Always allow changes in this project in this conversation");
            if self.permit(always).await? {
                self.memory.may_edit = true;
            }
        }
        if self.stopped.is_cancelled() {
            return Err(Trouble::Stopped);
        }
        let known = mark(new.as_bytes());
        let path = place.path.clone();
        let is_new = old.is_none();
        blocking(move || {
            // The user agreed to the change of this content, and no other.
            if current(&path)? != old {
                return failed("The file was changed by someone else meanwhile. Read it again.");
            }
            Ok(save(&path, new.as_bytes())?)
        })
        .await?;
        self.memory.seen.insert(place.path, known);
        Ok(Done {
            output: if is_new { "Created." } else { "Changed." }.into(),
            shown: None,
            image: None,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::changed_part;

    #[test]
    fn only_the_changed_lines_of_large_files_are_shown() {
        let old = "1\n2\n3\n4\n5\n6\n7\n8\n9\n";
        let new = "1\n2\n3\n4\nfive\n6\n7\n8\n9\n";
        assert_eq!(
            changed_part(old, new),
            ("2\n3\n4\n5\n6\n7\n8\n", "2\n3\n4\nfive\n6\n7\n8\n")
        );
        assert_eq!(changed_part("a\n", "a\na\n"), ("a\n", "a\na\n"));
        assert_eq!(changed_part("", "a"), ("", "a"));
    }
}
