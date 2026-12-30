//! Slash commands: a few of our own, and Markdown files of the project and the user.

use std::{collections::BTreeMap, fs, path::Path};

use serde_json::{Value, json};

use crate::{
    cut,
    place::Project,
    prompt::{OWN_FOLDER, read},
    skills::Skills,
};

/// Summarizes the conversation. The model gets no message for it.
pub const COMPACT: &str = "compact";
const ARGUMENTS: &str = "$ARGUMENTS";
const MAX_FILES: usize = 100;
const MAX_DESCRIPTION: usize = 200;

struct Command {
    description: String,
    /// What the model gets.
    text: String,
}

fn own() -> [(&'static str, Command); 3] {
    let command = |description: &str, text: &str| Command {
        description: description.into(),
        text: text.into(),
    };
    [
        (
            COMPACT,
            command("Summarize the conversation to make room", ""),
        ),
        (
            "init",
            command(
                "Write or improve AGENTS.md for this project",
                "Look at this project and write a file AGENTS.md in its root folder that helps a \
                 coding agent to work here. If there is one already, improve it and keep what is \
                 right. Write down only what you have checked: what the project is, how it is \
                 built, tested, and checked, how the code is laid out, and rules that are not \
                 obvious from the code. Keep it below 60 lines, without general advice.\n\n\
                 $ARGUMENTS",
            ),
        ),
        (
            "review",
            command(
                "Review the changes that are not committed",
                "Review the changes in this project that are not committed yet, staged ones and \
                 new files included. Look for mistakes, lost cases, and security problems, and \
                 read the code around the changes before you judge. List what you find, the \
                 worst first, each with `path:line` and why it matters. Say so when you find \
                 nothing. Change nothing.\n\n$ARGUMENTS",
            ),
        ),
    ]
}

fn all(project: &Project) -> BTreeMap<String, Command> {
    let mut commands = BTreeMap::new();
    // What comes later wins.
    for folder in [
        project.home.join(OWN_FOLDER).join("commands"),
        project.root.join(".lace/commands"),
    ] {
        commands.extend(files(&folder));
    }
    commands.extend(own().map(|(name, command)| (name.to_owned(), command)));
    commands
}

fn files(folder: &Path) -> Vec<(String, Command)> {
    let Ok(entries) = fs::read_dir(folder) else {
        return Vec::new();
    };
    let commands = entries.flatten().take(MAX_FILES).filter_map(|entry| {
        let name = entry.file_name();
        let name = name.to_str()?.strip_suffix(".md")?;
        let is_plain =
            |byte: u8| byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"-_".contains(&byte);
        if name.is_empty() || !name.bytes().all(is_plain) {
            return None;
        }
        Some((name.to_owned(), parsed(&read(&entry.path())?)))
    });
    commands.collect()
}

/// A file can start with lines between `---` that describe it.
fn parsed(content: &str) -> Command {
    let content = content.replace("\r\n", "\n");
    let (head, text) = content
        .strip_prefix("---\n")
        .and_then(|rest| rest.split_once("\n---\n"))
        .unwrap_or(("", &content));
    let described = head
        .lines()
        .find_map(|line| line.strip_prefix("description:"))
        .map(|line| line.trim().trim_matches(['"', '\'']));
    let first = text.lines().map(str::trim).find(|line| !line.is_empty());
    let description = described
        .filter(|text| !text.is_empty())
        .or(first)
        .unwrap_or_default()
        .trim_start_matches('#')
        .trim_start();
    Command {
        description: cut(description, MAX_DESCRIPTION).into(),
        text: text.trim().into(),
    }
}

/// The commands in the form of ACP. Skills come last.
pub fn list(project: &Project, skills: &Skills) -> Value {
    let commands = all(project);
    let skills: Vec<_> = skills
        .commands()
        .filter(|(name, _)| !commands.contains_key(*name))
        .map(|(name, about)| (name.to_owned(), about.to_owned()))
        .collect();
    let commands = commands
        .into_iter()
        .map(|(name, command)| (name, command.description));
    let commands = commands.chain(skills).map(|(name, description)| {
        let mut entry = json!({"name": name, "description": description});
        if name != COMPACT {
            entry["input"] = json!({"hint": ""});
        }
        entry
    });
    commands.collect()
}

/// The name of the command that a message starts with, and what follows it.
pub fn split(message: &str) -> Option<(&str, &str)> {
    let rest = message.trim().strip_prefix('/')?;
    let end = rest.find(char::is_whitespace).unwrap_or(rest.len());
    let (name, arguments) = rest.split_at(end);
    Some((name, arguments.trim()))
}

/// What the model gets for a message. Nothing when it is no known command, so
/// that a message can start with a path.
pub fn expand(project: &Project, skills: &Skills, message: &str) -> Option<String> {
    let (name, arguments) = split(message)?;
    let Some(command) = all(project).remove(name) else {
        return skills.start(name, arguments);
    };
    let mut text = command.text.replace(ARGUMENTS, arguments);
    if !command.text.contains(ARGUMENTS) && !arguments.is_empty() {
        text += "\n\n";
        text += arguments;
    }
    let text = text.trim();
    (!text.is_empty()).then(|| text.to_owned())
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::symlink;

    use tempfile::TempDir;

    use super::*;

    fn setup() -> (TempDir, Project) {
        let home = TempDir::new().unwrap();
        let root = home.path().join("p");
        fs::create_dir_all(root.join(".lace/commands")).unwrap();
        fs::create_dir_all(home.path().join(OWN_FOLDER).join("commands")).unwrap();
        let project = Project::new(&root, home.path()).unwrap();
        (home, project)
    }

    #[test]
    fn files_become_commands() {
        let (home, project) = setup();
        let ours = home.path().join("p/.lace/commands");
        let mine = home.path().join(OWN_FOLDER).join("commands");
        let described = "---\ndescription: \"Fix it\"\nmodel: x\n---\nFix $ARGUMENTS now.\n";
        fs::write(ours.join("fix.md"), described).unwrap();
        fs::write(mine.join("fix.md"), "mine").unwrap();
        fs::write(mine.join("tidy.md"), "# Tidy up\n\nMore.").unwrap();
        fs::write(ours.join("review.md"), "not this").unwrap();
        fs::write(ours.join("Not Good.md"), "x").unwrap();
        fs::write(home.path().join("secret"), "s3").unwrap();
        symlink(home.path().join("secret"), ours.join("link.md")).unwrap();

        let listed = list(&project, &Skills::default());
        let names: Vec<_> = listed
            .as_array()
            .unwrap()
            .iter()
            .map(|it| it["name"].as_str().unwrap())
            .collect();
        assert_eq!(names, ["compact", "fix", "init", "review", "tidy"]);
        assert_eq!(listed[1]["description"], "Fix it");
        assert_eq!(listed[4]["description"], "Tidy up");

        let expand = |text: &str| expand(&project, &Skills::default(), text);
        assert_eq!(expand("/fix  the bug ").unwrap(), "Fix the bug now.");
        assert_eq!(expand("/tidy a b").unwrap(), "# Tidy up\n\nMore.\n\na b");
        assert!(expand("/review").unwrap().starts_with("Review"));
        assert_eq!(expand("/etc/hosts is odd"), None);
        assert_eq!(expand("fix"), None);
    }

    #[test]
    fn skills_give_way_to_files() {
        let (home, project) = setup();
        let skills = Skills::of(&json!({}));
        fs::write(home.path().join("p/.lace/commands/how.md"), "Our way").unwrap();
        let listed = list(&project, &skills);
        let of = |name: &str| {
            let found = listed.as_array().unwrap().iter();
            let found: Vec<_> = found.filter(|it| it["name"] == name).collect();
            assert_eq!(found.len(), 1);
            found[0]["description"].as_str().unwrap().to_owned()
        };
        assert_eq!(of("how"), "Our way");
        assert!(!of("why").is_empty());
        assert_eq!(expand(&project, &skills, "/how").unwrap(), "Our way");
        let why = expand(&project, &skills, "/why this").unwrap();
        assert!(why.contains("skill why") && why.ends_with("this"));
    }

    #[test]
    fn the_first_word_is_the_name() {
        assert_eq!(split("/compact"), Some(("compact", "")));
        assert_eq!(split(" /fix\na b"), Some(("fix", "a b")));
        assert_eq!(split("a /fix"), None);
    }
}
