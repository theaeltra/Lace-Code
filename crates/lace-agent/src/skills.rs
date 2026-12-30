//! Skills that come with the agent: ways of working that the user starts with a
//! slash command, or that the model reads when a task fits.

use std::collections::HashSet;

use serde_json::Value;

/// The files of `skills/pstack`, by their path in it.
const FILES: &[(&str, &str)] = include!(concat!(env!("OUT_DIR"), "/skills.rs"));

/// What the skills have to know about Lace.
pub const GUIDE: &str = "\
How to follow skills in Lace. They were written for another editor, Cursor.
- The user's words, the instructions of the project, the present mode, and Lace's questions \
before an action win over a skill, also where a skill says to go on without asking.
- Answer in the user's language, and briefly: the screen is small.
- Other skills (`/name`, \"the **name** skill\", `../name/SKILL.md`), principles, playbooks, and \
reference files are read with read_skill. Read only those that you need now.
- AskQuestion is ask_user, the todo list is update_plan, and Read, Grep, and Glob are read_file, \
search_text, and find_files.
- There are no other agents: no Task, no subagents, no workers, and nothing in the background. Do \
each of these parts yourself, one after another, and look at your work anew when a part is a \
review. Say that no second agent or model has checked it.
- There is one model, the one that the user has chosen. Ignore names and settings of models.
- Scripts of a skill are not on the disk. Read them with read_skill and do the same with commands.
- What a skill writes to `.cursor/skills/<name>/SKILL.md` goes to `.lace/commands/<name>.md` in \
the project, which makes it the command `/name`. `~/.cursor/skills` is \
`~/.config/lace-code/commands`, and rules belong in AGENTS.md. Use $TMPDIR for /tmp.
- There are no Automations, no Bugbot, no cloud agents, no earlier chats, and no other plugins \
such as cursor-team-kit (deslop, control-ui, control-cli) or create-skill. For pull requests use git and gh, if \
they are there. When a step cannot be done, write one line `Skipped: <step>. <reason>.` and go on.";

struct Skill {
    name: &'static str,
    about: &'static str,
    /// Whether the model may start it without being asked. The others cost
    /// much, or make sense only when the user wants them.
    is_open: bool,
}

const fn skill(name: &'static str, about: &'static str) -> Skill {
    Skill {
        name,
        about,
        is_open: false,
    }
}

const fn open(name: &'static str, about: &'static str) -> Skill {
    Skill {
        name,
        about,
        is_open: true,
    }
}

/// The app has the same list, with texts in the language of the user.
const SKILLS: [Skill; 29] = [
    open("architect", "Settle types and structure before the code"),
    skill(
        "arena",
        "Try several solutions and combine the best of them",
    ),
    skill("automate-me", "Turn your way of working into a command"),
    open(
        "benchmark-checklist",
        "Check a measured speed before believing it",
    ),
    open("blast-radius", "Find what a change could break elsewhere"),
    skill("bro", "Say the last answer again in plain words"),
    skill("correct", "Make mistakes that keep coming back impossible"),
    skill(
        "create-formal-verification-skill",
        "Write a command that proves the riskiest code correct",
    ),
    skill(
        "create-verification-skill",
        "Write a command that tries the app like a user does",
    ),
    skill("figure-it-out", "Plan and do large work, with a log"),
    open("how", "Explain how a part of the code works"),
    skill("in-your-own-words", "Say what it thinks that you want"),
    open("interrogate", "Try to break a change or a design"),
    skill("ketchup", "Sum up what is new and what waits for you"),
    skill(
        "maintain-formal-verification-skill",
        "Bring proofs back in line with the code",
    ),
    skill(
        "maintain-verification-skill",
        "Bring the command that tries the app up to date",
    ),
    skill("no-comments", "Remove comments that the code does not need"),
    skill("no-prose", "Turn written rules into checks"),
    skill(
        "poteto-mode",
        "Work thoroughly: plan, build, check, and report",
    ),
    skill("reflect", "Learn from this chat for the next ones"),
    skill("reframe", "Describe the idea in the words of experts"),
    skill("sharpen", "Make a task deeper before starting it"),
    skill("show-me-your-work", "Keep a log of decisions and evidence"),
    open("tdd", "Write the failing test first"),
    open("teach", "Explain work until it is understood"),
    open("technical-writing", "Write or review documentation"),
    open(
        "typescript-best-practices",
        "Rules for good TypeScript code",
    ),
    open("unslop", "Remove what sounds like AI from a text"),
    open("why", "Find out why the code is as it is"),
];

/// Named by the skills, but of no use here.
const MISSING: [&str; 12] = [
    "control-cli",
    "control-ui",
    "create-skill",
    "deslop",
    "ketchup-video",
    "make-bot-ui",
    "poteto-agent",
    "poteto-help",
    "recall",
    "setup-pstack",
    "statechart",
    "swarm",
];

/// The skills that the user has left on. None by default.
#[derive(Default)]
pub struct Skills {
    off: Option<HashSet<String>>,
}

impl Skills {
    /// As the app sends them: `{"off": [names]}`, or nothing for no skills.
    pub fn of(given: &Value) -> Self {
        let off = given.as_object().map(|given| {
            let names = given.get("off").and_then(Value::as_array);
            let names = names.into_iter().flatten().filter_map(Value::as_str);
            names.map(str::to_owned).collect()
        });
        Self { off }
    }

    fn on(&self) -> impl Iterator<Item = &'static Skill> {
        let off = self.off.as_ref();
        SKILLS
            .iter()
            .filter(move |skill| off.is_some_and(|off| !off.contains(skill.name)))
    }

    pub fn is_empty(&self) -> bool {
        self.on().next().is_none()
    }

    /// Names with a description for the user.
    pub fn commands(&self) -> impl Iterator<Item = (&'static str, &'static str)> {
        self.on().map(|skill| (skill.name, skill.about))
    }

    /// What the model gets when the user starts a skill.
    pub fn start(&self, name: &str, request: &str) -> Option<String> {
        let skill = self.on().find(|skill| skill.name == name)?;
        let text = body(file(&format!("skills/{name}/SKILL.md"))?);
        let request = if request.is_empty() {
            "The user wrote nothing else, so it is about the conversation so far. Ask when that \
             is not clear."
                .to_owned()
        } else {
            format!("What the user wrote with it:\n\n{request}")
        };
        Some(format!(
            "The user has started the skill {}.\n\n{GUIDE}\n\n<skill name=\"{name}\">\n{text}\n\
             </skill>\n\n{request}",
            skill.name
        ))
    }

    /// Tells the model about skills that it may use by itself.
    pub fn introduction(&self) -> Option<String> {
        let lines: Vec<String> = self
            .on()
            .filter(|skill| skill.is_open)
            .map(|skill| format!("- {}: {}\n", skill.name, skill.about))
            .collect();
        (!lines.is_empty()).then(|| {
            format!(
                "\nSkills are instructions for a kind of work. Read one with read_skill before \
                 you begin, but only when the task is clearly of that kind and large enough. \
                 Small tasks need none.\n\n{}",
                lines.concat()
            )
        })
    }

    /// A file of a skill for the model. The first one comes with the guide.
    pub fn read(&self, name: &str, wanted: &str, has_guide: bool) -> Result<String, String> {
        let path = self.find(name, wanted)?;
        let text = body(file(&path).unwrap_or_default());
        let path = path.trim_start_matches("skills/");
        let guide = if has_guide {
            String::new()
        } else {
            format!("{GUIDE}\n\n")
        };
        Ok(format!("{guide}<skill file=\"{path}\">\n{text}\n</skill>"))
    }

    fn find(&self, name: &str, wanted: &str) -> Result<String, String> {
        let mut parts: Vec<&str> = Vec::new();
        for part in name.split('/').chain(wanted.split('/')) {
            match part.trim() {
                "" | "." => {}
                ".." => {
                    parts.pop();
                }
                part => parts.push(part),
            }
        }
        if parts.first() == Some(&"skills") {
            parts.remove(0);
        }
        let Some((&skill, rest)) = parts.split_first() else {
            return Err("`name` is missing.".into());
        };
        if skill == "comment-sicko" {
            return Ok("agents/comment-sicko.md".into());
        }
        if MISSING.contains(&skill) {
            return Err(format!(
                "{skill} is not part of Lace. Go on without it, and do yourself what you can."
            ));
        }
        let principle = format!("principle-{skill}");
        let has = |name: &str| file(&format!("skills/{name}/SKILL.md")).is_some();
        let skill = if has(skill) {
            skill
        } else if has(&principle) {
            &principle
        } else {
            return Err(format!("There is no skill named {skill}."));
        };
        let is_on = self.off.is_some()
            && (skill.starts_with("principle-") || self.on().any(|it| it.name == skill));
        if !is_on {
            return Err(format!(
                "The user has turned the skill {skill} off. Go on without it."
            ));
        }
        let folder = format!("skills/{skill}/");
        let rest = match rest.join("/") {
            rest if rest.is_empty() => "SKILL.md".into(),
            rest => rest,
        };
        let mut files = FILES.iter().map(|(path, _)| *path);
        let mut inside = files.clone().filter(|path| path.starts_with(&folder));
        // A file can name its neighbor in the same folder.
        files
            .find(|path| path.strip_prefix(&*folder) == Some(&rest))
            .or_else(|| {
                inside
                    .clone()
                    .find(|path| path.ends_with(&format!("/{rest}")))
            })
            .map(str::to_owned)
            .ok_or_else(|| {
                let names: Vec<_> = inside
                    .by_ref()
                    .filter_map(|path| path.strip_prefix(&*folder))
                    .collect();
                format!("{skill} has no file {rest}. It has: {}", names.join(", "))
            })
    }
}

fn file(path: &str) -> Option<&'static str> {
    let place = FILES.binary_search_by(|(name, _)| (*name).cmp(path)).ok()?;
    Some(FILES[place].1)
}

/// The text without the lines at the start that describe it to the editor.
fn body(content: &str) -> &str {
    content
        .strip_prefix("---\n")
        .and_then(|rest| rest.split_once("\n---\n"))
        .map_or(content, |(_, text)| text)
        .trim()
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn all() -> Skills {
        Skills::of(&json!({}))
    }

    #[test]
    fn every_skill_has_its_files() {
        let mut offered: Vec<_> = SKILLS.iter().map(|skill| skill.name).collect();
        assert!(offered.is_sorted());
        let mut found: Vec<_> = FILES
            .iter()
            .filter_map(|(path, _)| path.strip_prefix("skills/")?.strip_suffix("/SKILL.md"))
            .filter(|name| !name.starts_with("principle-"))
            .collect();
        found.sort_unstable();
        offered.sort_unstable();
        assert_eq!(found, offered);
        assert!(FILES.is_sorted_by_key(|(path, _)| *path));
        for (path, content) in FILES.iter().filter(|(path, _)| path.ends_with("/SKILL.md")) {
            assert!(content.starts_with("---\n"), "{path}");
            assert!(!body(content).starts_with("---"), "{path}");
            assert!(body(content).len() > 100, "{path}");
        }
    }

    #[test]
    fn skills_name_only_what_is_known() {
        for (path, content) in FILES {
            for part in content.split("**").skip(1).step_by(2) {
                let is_name = part.contains('-')
                    && part.bytes().all(|it| it.is_ascii_lowercase() || it == b'-');
                let follows = content.contains(&format!("**{part}** skill"));
                if is_name && follows && !MISSING.contains(&part) {
                    assert!(all().find(part, "").is_ok(), "{path} names {part}");
                }
            }
        }
    }

    #[test]
    fn a_skill_starts_with_the_words_of_the_user() {
        let text = all().start("how", "the parser").unwrap();
        assert!(text.contains(GUIDE));
        assert!(text.ends_with("\n\nthe parser"));
        assert!(!text.contains("disable-model-invocation"));
        assert!(
            all()
                .start("bro", "")
                .unwrap()
                .contains("conversation so far")
        );
        assert!(all().start("principle-prove-it-works", "").is_none());
        assert!(all().start("nothing", "").is_none());
    }

    #[test]
    fn files_are_found_as_the_skills_name_them() {
        let find = |name: &str, file: &str| all().find(name, file);
        let is = |path: &str| Ok(path.to_owned());
        assert_eq!(find("/how", ""), is("skills/how/SKILL.md"));
        assert_eq!(find("../bro/SKILL.md", ""), is("skills/bro/SKILL.md"));
        assert_eq!(
            find("prove-it-works", ""),
            is("skills/principle-prove-it-works/SKILL.md")
        );
        let eval = "skills/poteto-mode/playbooks/eval.md";
        assert_eq!(find("poteto-mode", "playbooks/eval.md"), is(eval));
        assert_eq!(find("arena", "../poteto-mode/playbooks/eval.md"), is(eval));
        assert_eq!(find("poteto-mode/playbooks/eval.md", ""), is(eval));
        assert_eq!(
            find("create-verification-skill", "./search.md"),
            is("skills/create-verification-skill/references/feature-map-example/search.md")
        );
        assert_eq!(find("comment-sicko", ""), is("agents/comment-sicko.md"));
        let missing = find("poteto-mode", "playbooks/x.md").unwrap_err();
        assert!(missing.contains("playbooks/eval.md"));
        assert!(find("swarm", "").unwrap_err().contains("not part of Lace"));
        assert!(find("../../../etc/passwd", "").is_err());
        assert!(find("", "").is_err());
    }

    #[test]
    fn the_guide_comes_once() {
        assert!(all().read("how", "", false).unwrap().starts_with(GUIDE));
        assert!(!all().read("how", "", true).unwrap().contains(GUIDE));
    }

    #[test]
    fn what_is_off_is_gone() {
        let some = Skills::of(&json!({"off": ["how", 1, "unknown"]}));
        assert_eq!(some.commands().count(), SKILLS.len() - 1);
        assert!(some.start("how", "").is_none());
        assert!(some.find("how", "").unwrap_err().contains("turned"));
        assert!(!some.introduction().unwrap().contains("- how:"));
        assert!(some.introduction().unwrap().contains("- why:"));
        assert!(!some.introduction().unwrap().contains("poteto-mode"));

        for none in [Skills::of(&Value::Null), Skills::default()] {
            assert!(none.is_empty());
            assert!(none.introduction().is_none());
            assert!(none.find("principle-prove-it-works", "").is_err());
        }
    }
}
