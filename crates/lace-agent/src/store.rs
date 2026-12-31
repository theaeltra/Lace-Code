//! Conversations on disk, so that they go on after a restart.
//!
//! A conversation is `<id>.jsonl` with one message per line, and `<id>.json` with what was chosen
//! for it. Keys are never part of either.

use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, ErrorKind, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::chat::{Message, ToolResult};
use crate::tools::STOPPED;

/// What the user chose for a conversation.
#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Debug)]
pub struct Choice {
    /// `<service>/<model>`.
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub effort: Option<String>,
    #[serde(default)]
    pub mode: Option<String>,
}

pub struct Store {
    folder: PathBuf,
}

impl Store {
    pub fn new(folder: PathBuf) -> io::Result<Self> {
        DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&folder)?;
        Ok(Self { folder })
    }

    pub fn create(&self, choice: &Choice) -> io::Result<String> {
        let id: String = lace_proto::auth::random()[..16]
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect();
        private().create_new(true).open(self.messages(&id))?;
        self.choose(&id, choice)?;
        Ok(id)
    }

    /// Reads a conversation, and repairs one that was cut off by the end of the process.
    pub fn load(&self, id: &str) -> io::Result<(Choice, Vec<Message>)> {
        if !is_id(id) {
            return Err(ErrorKind::NotFound.into());
        }
        let text = fs::read(self.messages(id))?;
        let mut history = Vec::new();
        let mut is_broken = false;
        for line in text.split_inclusive(|byte| *byte == b'\n') {
            match serde_json::from_slice::<Message>(line) {
                Ok(message) if line.ends_with(b"\n") => history.push(message),
                _ => {
                    is_broken = true;
                    break;
                }
            }
        }
        // Services refuse a conversation in which a call has no result.
        if let Some(Message::Agent(reply)) = history.last()
            && !reply.calls.is_empty()
        {
            let results = reply.calls.iter().map(|call| ToolResult {
                id: call.id.clone(),
                output: STOPPED.into(),
                failed: true,
                image: None,
            });
            history.push(Message::Results(results.collect()));
            is_broken = true;
        }
        if is_broken {
            self.rewrite(id, &history)?;
        }
        let choice = fs::read(self.choice(id))
            .ok()
            .and_then(|text| serde_json::from_slice(&text).ok())
            .unwrap_or_default();
        Ok((choice, history))
    }

    pub fn append(&self, id: &str, message: &Message) -> io::Result<()> {
        let mut line = serde_json::to_vec(message)?;
        line.push(b'\n');
        // A deleted conversation must not come back, so this never creates the file.
        OpenOptions::new()
            .append(true)
            .open(self.messages(id))?
            .write_all(&line)
    }

    pub fn rewrite(&self, id: &str, history: &[Message]) -> io::Result<()> {
        let mut text = Vec::new();
        for message in history {
            serde_json::to_writer(&mut text, message)?;
            text.push(b'\n');
        }
        if !self.messages(id).exists() {
            return Err(ErrorKind::NotFound.into());
        }
        replace(&self.messages(id), &text)
    }

    pub fn choose(&self, id: &str, choice: &Choice) -> io::Result<()> {
        replace(&self.choice(id), &serde_json::to_vec(choice)?)
    }

    /// What the next conversation starts with.
    pub fn last_choice(&self) -> Choice {
        fs::read(self.folder.join("last.json"))
            .ok()
            .and_then(|text| serde_json::from_slice(&text).ok())
            .unwrap_or_default()
    }

    pub fn keep_choice(&self, choice: &Choice) -> io::Result<()> {
        replace(&self.folder.join("last.json"), &serde_json::to_vec(choice)?)
    }

    fn messages(&self, id: &str) -> PathBuf {
        self.folder.join(format!("{id}.jsonl"))
    }

    fn choice(&self, id: &str) -> PathBuf {
        self.folder.join(format!("{id}.json"))
    }
}

/// Removes a conversation. Nothing happens when there is none.
pub fn forget(folder: &Path, id: &str) -> io::Result<()> {
    if !is_id(id) {
        return Ok(());
    }
    for name in [format!("{id}.jsonl"), format!("{id}.json")] {
        match fs::remove_file(folder.join(name)) {
            Err(error) if error.kind() != ErrorKind::NotFound => return Err(error),
            _ => {}
        }
    }
    Ok(())
}

fn is_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn private() -> OpenOptions {
    let mut options = File::options();
    options.write(true).mode(0o600);
    options
}

fn replace(path: &Path, content: &[u8]) -> io::Result<()> {
    let temporary = path.with_extension("new");
    let mut file = private().create(true).truncate(true).open(&temporary)?;
    file.write_all(content)?;
    file.sync_all()?;
    fs::rename(&temporary, path)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chat::{Part, Reply, ToolCall};

    fn user(text: &str) -> Message {
        Message::User(vec![Part::Text(text.into())])
    }

    #[test]
    fn a_cut_off_conversation_is_repaired() {
        let folder = tempfile::tempdir().unwrap();
        let store = Store::new(folder.path().join("talks")).unwrap();
        let choice = Choice {
            model: Some("claude/m".into()),
            ..Choice::default()
        };
        let id = store.create(&choice).unwrap();
        store.append(&id, &user("hello")).unwrap();
        let reply = Reply {
            calls: vec![ToolCall::new("c1", "read_file", "{}")],
            ..Reply::default()
        };
        store.append(&id, &Message::Agent(reply)).unwrap();
        let mut file = OpenOptions::new()
            .append(true)
            .open(store.messages(&id))
            .unwrap();
        file.write_all(b"{\"Results\":[{\"id").unwrap();

        for _ in 0..2 {
            let (read, history) = store.load(&id).unwrap();
            assert_eq!(read, choice);
            assert_eq!(history.len(), 3);
            assert!(matches!(&history[2], Message::Results(results)
                if results[0].id == "c1" && results[0].failed));
        }
    }

    #[test]
    fn a_deleted_conversation_stays_deleted() {
        let folder = tempfile::tempdir().unwrap();
        let store = Store::new(folder.path().into()).unwrap();
        let id = store.create(&Choice::default()).unwrap();
        forget(folder.path(), &id).unwrap();
        forget(folder.path(), &id).unwrap();
        forget(folder.path(), "../../etc/passwd").unwrap();
        assert!(store.append(&id, &user("late")).is_err());
        assert!(store.rewrite(&id, &[user("late")]).is_err());
        assert!(store.load(&id).is_err());
        assert_eq!(fs::read_dir(folder.path()).unwrap().count(), 0);
    }
}
