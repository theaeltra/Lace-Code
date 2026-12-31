//! What the model can do, and what the user is asked before.

mod browser;
mod command;
mod question;
mod read;
mod skill;
mod terminal;
mod web;
mod write;

use std::{
    collections::{HashMap, HashSet},
    fmt::Display,
    hash::{DefaultHasher, Hash, Hasher},
    io,
    path::{Path, PathBuf},
    sync::Arc,
};

use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;

use crate::{
    chat::{Image, Message, Tool, ToolCall, ToolResult},
    cut,
    http::Http,
    place::{Place, Project},
    skills::Skills,
};

/// At most this much of a result is shown in the app.
const MAX_SHOWN: usize = 4 * 1024;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Mode {
    Ask,
    /// Files in the project are changed without asking.
    Edit,
    /// Commands run without asking too, except risky ones.
    Auto,
    /// Never asks.
    Full,
    /// Changes nothing.
    Plan,
}

/// The side of the user.
pub trait Front: Sync {
    fn mode(&self) -> Mode;

    /// The user chose another mode while answering a question.
    fn switch(&self, mode: Mode);

    /// An update of the session in the form of ACP.
    fn update(&self, update: Value);

    /// Returns the id of the chosen option, or nothing when the turn was
    /// stopped.
    fn ask(&self, call: Value, options: Value) -> impl Future<Output = Option<String>> + Send;

    /// Whether the app can show a question with a form.
    fn can_question(&self) -> bool;

    /// Asks with a form. Returns nothing when there was no answer.
    fn question(
        &self,
        message: String,
        schema: Value,
    ) -> impl Future<Output = Option<Value>> + Send;

    /// Whether the app can show a website on this phone.
    fn can_browse(&self) -> bool;

    /// Does one thing in the website that the app shows. Returns nothing when
    /// there was no answer.
    fn browse(&self, step: Value) -> impl Future<Output = Option<Value>> + Send;

    /// Starts, reads, or stops a program in a terminal that the user sees.
    /// Returns nothing when there was no answer.
    fn terminal(&self, step: Value) -> impl Future<Output = Option<Value>> + Send;

    /// A message became part of the conversation.
    fn kept(&self, message: &Message);

    /// A summary took the place of the conversation.
    fn rewritten(&self, history: &[Message]);
}

/// What holds for the rest of a conversation.
#[derive(Default)]
pub struct Memory {
    /// Files as the model knows them.
    seen: HashMap<PathBuf, u64>,
    readable: HashSet<PathBuf>,
    commands: HashSet<String>,
    may_run: bool,
    sites: HashSet<String>,
    page: browser::Shown,
    /// How much of the output of each terminal the model has seen.
    terminals: HashMap<String, u64>,
    /// The model that refused pictures.
    pub(crate) blind: Option<String>,
    may_edit: bool,
    /// Set anew for each turn.
    pub(crate) skills: Arc<Skills>,
    /// The model was told how to follow skills here.
    pub(crate) has_guide: bool,
    /// Numbers answers, and with them their actions.
    pub(crate) answers: u64,
    /// Tokens of the last request with its answer.
    pub(crate) used: u64,
}

impl Memory {
    /// The model no longer sees what it has read. What the user allowed stays.
    pub(crate) fn forget(&mut self) {
        self.seen.clear();
        self.terminals.clear();
        self.has_guide = false;
        self.used = 0;
    }
}

enum Trouble {
    Failed(String),
    Rejected,
    Stopped,
}

impl From<io::Error> for Trouble {
    fn from(error: io::Error) -> Self {
        Self::Failed(error.to_string())
    }
}

fn failed<T>(message: impl Display) -> Result<T, Trouble> {
    Err(Trouble::Failed(message.to_string()))
}

struct Done {
    output: String,
    /// For the app. Changes are shown already.
    shown: Option<String>,
    image: Option<Image>,
}

impl Done {
    fn new(output: String) -> Self {
        let mut shown = cut(&output, MAX_SHOWN).to_owned();
        if shown.len() < output.len() {
            shown += "\n…";
        }
        Self {
            output,
            shown: Some(shown),
            image: None,
        }
    }
}

/// One call of a tool.
struct Action<'a, F> {
    http: &'a Http,
    project: &'a Project,
    memory: &'a mut Memory,
    front: &'a F,
    stopped: &'a CancellationToken,
    input: &'a Value,
    /// The action as the app knows it.
    card: Value,
    is_shown: bool,
}

pub const STOPPED: &str = "The user stopped this.";

/// Runs a tool. The result says whether the turn was stopped meanwhile.
pub async fn run<F: Front>(
    http: &Http,
    project: &Project,
    memory: &mut Memory,
    front: &F,
    stopped: &CancellationToken,
    id: &str,
    call: &ToolCall,
) -> (ToolResult, bool) {
    let mut action = Action {
        http,
        project,
        memory,
        front,
        stopped,
        input: &call.input,
        card: json!({"toolCallId": id, "title": call.name, "kind": "other"}),
        is_shown: false,
    };
    let done = action.run(call).await;
    let (output, image, is_failed) = match done {
        Ok(done) => {
            let mut fields = json!({"status": "completed"});
            if let Some(shown) = done.shown {
                fields["content"] = text_content(&shown);
            }
            action.change(fields);
            (done.output, done.image, false)
        }
        Err(Trouble::Failed(message)) => {
            action.change(json!({"status": "failed", "content": text_content(&message)}));
            (message, None, true)
        }
        Err(Trouble::Rejected) => {
            action.change(json!({"status": "failed"}));
            ("The user rejected this.".into(), None, true)
        }
        Err(Trouble::Stopped) => {
            action.change(json!({"status": "failed"}));
            (STOPPED.into(), None, true)
        }
    };
    let result = ToolResult {
        id: call.id.clone(),
        output,
        failed: is_failed,
        image,
    };
    (result, stopped.is_cancelled())
}

fn text_content(text: &str) -> Value {
    json!([{"type": "content", "content": {"type": "text", "text": text}}])
}

impl<F: Front> Action<'_, F> {
    async fn run(&mut self, call: &ToolCall) -> Result<Done, Trouble> {
        if let Some(broken) = &call.broken {
            self.show(&call.name, "other", None, None);
            return failed(format!(
                "The arguments are not a JSON object, or were cut off: {}",
                cut(broken, 200)
            ));
        }
        let is_writing = matches!(
            &*call.name,
            "write_file" | "edit_file" | "run_command" | "terminal" | "browser"
        );
        if is_writing && self.front.mode() == Mode::Plan {
            self.show(&call.name, "other", None, None);
            return failed("Plan mode: nothing can be changed or run now.");
        }
        match &*call.name {
            "read_file" => self.read_file().await,
            "list_files" => self.list_files().await,
            "find_files" => self.find_files().await,
            "search_text" => self.search_text().await,
            "write_file" => self.write_file().await,
            "edit_file" => self.edit_file().await,
            "run_command" => self.run_command().await,
            "terminal" => self.terminal().await,
            "fetch_page" => self.fetch_page().await,
            "browser" if self.front.can_browse() => self.browser().await,
            "ask_user" => self.ask_user().await,
            "read_skill" => self.read_skill(),
            "update_plan" => self.update_plan(),
            name => {
                self.show(name, "other", None, None);
                failed(format!("There is no tool named {name}."))
            }
        }
    }

    fn text(&self, name: &str) -> Result<&str, Trouble> {
        match self.input[name].as_str() {
            Some(text) => Ok(text),
            None => failed(format!("`{name}` is missing, or is no text.")),
        }
    }

    fn number(&self, name: &str) -> Option<usize> {
        let value = &self.input[name];
        let number = value.as_u64().or_else(|| value.as_str()?.parse().ok())?;
        usize::try_from(number).ok()
    }

    fn show(&mut self, title: &str, kind: &str, path: Option<&Path>, content: Option<Value>) {
        self.card["title"] = title.into();
        self.card["kind"] = kind.into();
        self.card["status"] = "pending".into();
        self.card["rawInput"] = self.input.clone();
        if let Some(path) = path {
            self.card["locations"] = json!([{"path": path.to_string_lossy()}]);
        }
        if let Some(content) = content {
            self.card["content"] = content;
        }
        let mut update = self.card.clone();
        update["sessionUpdate"] = "tool_call".into();
        self.is_shown = true;
        self.front.update(update);
    }

    fn change(&self, mut fields: Value) {
        if !self.is_shown {
            return;
        }
        fields["sessionUpdate"] = "tool_call_update".into();
        fields["toolCallId"] = self.card["toolCallId"].clone();
        self.front.update(fields);
    }

    /// Asks the user, unless nothing is ever asked. `always` says what would be
    /// allowed from now on. Returns whether that was chosen. The user can also
    /// pick a mode that asks less, so that the work need not be stopped for it.
    async fn permit(&self, always: Option<&str>) -> Result<bool, Trouble> {
        let mode = self.front.mode();
        if mode == Mode::Full {
            return Ok(false);
        }
        let mut options = vec![json!({
            "optionId": "once", "name": "Allow once", "kind": "allow_once"
        })];
        if let Some(always) = always {
            options.push(json!({
                "optionId": "always", "name": always, "kind": "allow_always"
            }));
        }
        // Plan promises to change nothing, so it is not left by the way.
        let has_auto = matches!(mode, Mode::Ask | Mode::Edit);
        let has_full = mode != Mode::Plan;
        if has_auto {
            options.push(json!({
                "optionId": "auto",
                "name": "Allow, and switch to Auto: ask only before risky actions",
                "kind": "allow_always",
            }));
        }
        if has_full {
            options.push(json!({
                "optionId": "full",
                "name": "Allow, and switch to Full access: never ask again",
                "kind": "allow_always",
            }));
        }
        options.push(json!({
            "optionId": "reject", "name": "Reject", "kind": "reject_once"
        }));
        let chosen = tokio::select! {
            biased;
            () = self.stopped.cancelled() => None,
            chosen = self.front.ask(self.card.clone(), options.into()) => chosen,
        };
        match chosen.as_deref() {
            Some("once") => Ok(false),
            Some("always") if always.is_some() => Ok(true),
            Some("auto") if has_auto => {
                self.front.switch(Mode::Auto);
                Ok(false)
            }
            Some("full") if has_full => {
                self.front.switch(Mode::Full);
                Ok(false)
            }
            Some(_) => Err(Trouble::Rejected),
            None => Err(Trouble::Stopped),
        }
    }

    async fn permit_reading(&mut self, place: &Place) -> Result<(), Trouble> {
        let is_known = if place.is_secret() {
            self.memory.readable.contains(&place.path)
        } else {
            place.is_inside
                || self.front.mode() == Mode::Auto
                || self
                    .memory
                    .readable
                    .iter()
                    .any(|folder| place.path.starts_with(folder))
        };
        if !is_known
            && self
                .permit(Some("Always allow reading this path in this conversation"))
                .await?
        {
            self.memory.readable.insert(place.path.clone());
        }
        Ok(())
    }

    fn update_plan(&mut self) -> Result<Done, Trouble> {
        let entries: Vec<Value> = self.input["entries"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|entry| {
                let status = entry["status"]
                    .as_str()
                    .filter(|status| ["in_progress", "completed"].contains(status))
                    .unwrap_or("pending");
                let content = entry["content"].as_str()?;
                Some(json!({"content": content, "priority": "medium", "status": status}))
            })
            .collect();
        if entries.is_empty() {
            self.show("update_plan", "think", None, None);
            return failed("`entries` is missing or empty.");
        }
        self.front
            .update(json!({"sessionUpdate": "plan", "entries": entries}));
        Ok(Done {
            output: "The plan is shown to the user.".into(),
            shown: None,
            image: None,
        })
    }
}

/// Recognizes a content again. Not safe against intention, and need not be.
fn mark(content: &[u8]) -> u64 {
    let mut hasher = DefaultHasher::new();
    content.hash(&mut hasher);
    hasher.finish()
}

/// Runs work with files away from the threads that serve everything else.
async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> Result<T, Trouble> + Send + 'static,
) -> Result<T, Trouble> {
    match tokio::task::spawn_blocking(work).await {
        Ok(done) => done,
        Err(error) => failed(error),
    }
}

/// The tools for a mode.
pub fn list(mode: Mode, can_question: bool, can_browse: bool, has_skills: bool) -> Vec<Tool> {
    let object = |properties: Value, required: Value| {
        json!({
            "type": "object",
            "properties": properties,
            "required": required,
            "additionalProperties": false,
        })
    };
    let path = json!({
        "type": "string",
        "description": "Relative to the project folder, or absolute, or starting with ~."
    });
    let folder = json!({
        "type": "string",
        "description": "Folder to look in. The project folder when left out."
    });
    let mut tools = vec![
        Tool {
            name: "read_file",
            description: "Reads a text file. Each line starts with its number and a tab, which \
                          are not part of the file. Long files are cut: read on with `offset`.",
            input: object(
                json!({
                    "path": path,
                    "offset": {"type": "integer", "description": "First line, from 1."},
                    "limit": {"type": "integer", "description": "Number of lines, at most 2000."},
                }),
                json!(["path"]),
            ),
        },
        Tool {
            name: "list_files",
            description: "Lists one folder. Folders end with a slash.",
            input: object(json!({"path": folder}), json!([])),
        },
        Tool {
            name: "find_files",
            description: "Finds files by a glob such as `*.rs` or `src/**/*.ts`. Files ignored \
                          by Git are left out.",
            input: object(
                json!({"pattern": {"type": "string"}, "path": folder}),
                json!(["pattern"]),
            ),
        },
        Tool {
            name: "search_text",
            description: "Searches the content of files with a regular expression (Rust syntax, \
                          no look-around). Files ignored by Git are left out.",
            input: object(
                json!({
                    "pattern": {"type": "string"},
                    "path": {"type": "string", "description": "File or folder to search."},
                    "include": {"type": "string", "description": "Glob for the files to search."},
                    "ignore_case": {"type": "boolean"},
                }),
                json!(["pattern"]),
            ),
        },
        Tool {
            name: "update_plan",
            description: "Shows your steps to the user. Use it for work with several steps, and \
                          send the whole list each time something changes.",
            input: object(
                json!({"entries": {"type": "array", "items": object(
                    json!({
                        "content": {"type": "string"},
                        "status": {
                            "type": "string",
                            "enum": ["pending", "in_progress", "completed"]
                        },
                    }),
                    json!(["content", "status"]),
                )}}),
                json!(["entries"]),
            ),
        },
    ];
    tools.push(Tool {
        name: "fetch_page",
        description: "Reads a page of the public web as text. Long pages are cut: read on with \
                      `start`. The user is asked before each new site.",
        input: object(
            json!({
                "url": {"type": "string", "description": "Starts with https://."},
                "start": {"type": "integer", "description": "Where to read on, in bytes."},
            }),
            json!(["url"]),
        ),
    });
    if can_question {
        tools.push(Tool {
            name: "ask_user",
            description: "Asks the user one question and waits for the answer. Use it when the \
                          request can mean different things, or for a decision that is the \
                          user's. Do not ask what you can find out yourself.",
            input: object(
                json!({
                    "question": {"type": "string"},
                    "options": {
                        "type": "array",
                        "description": "Short answers to choose from. The user can always write \
                                        another one. Leave this out for a free answer.",
                        "items": object(
                            json!({
                                "label": {"type": "string"},
                                "description": {"type": "string"},
                            }),
                            json!(["label"]),
                        ),
                    },
                    "multiple": {"type": "boolean", "description": "Several can be chosen."},
                }),
                json!(["question"]),
            ),
        });
    }
    if has_skills {
        tools.push(Tool {
            name: "read_skill",
            description: "Reads a skill, which is a set of instructions for a kind of work, or \
                          one of its files.",
            input: object(
                json!({
                    "name": {"type": "string", "description": "Name of the skill."},
                    "file": {
                        "type": "string",
                        "description": "A file that the skill names. The skill itself when left \
                                        out."
                    },
                }),
                json!(["name"]),
            ),
        });
    }
    if mode == Mode::Plan {
        return tools;
    }
    if can_browse {
        tools.push(Tool {
            name: "browser",
            description: "Opens a website that runs on this phone, such as \
                          http://localhost:3000, in a view that the user sees too, and tests it. \
                          Each action returns the address, the title, messages of the console and \
                          failed requests since the last action, the elements with their numbers, \
                          and the text. `open` needs `url`, and opening the same address again \
                          loads it anew. `read` changes nothing. `screenshot` adds a picture of \
                          the visible part. `click` needs `element`, a number of the last result. \
                          `type` needs `element` and `text`, and replaces what is in the field. \
                          A line break at the end presses Enter there. \
                          `scroll` moves by one screen. The server has to run already: start \
                          it with the tool `terminal`.",
            input: object(
                json!({
                    "action": {
                        "type": "string",
                        "enum": ["open", "read", "screenshot", "click", "type", "scroll"]
                    },
                    "url": {"type": "string", "description": "Only on localhost."},
                    "element": {"type": "integer", "description": "Number of the element."},
                    "text": {"type": "string"},
                    "direction": {"type": "string", "enum": ["down", "up"]},
                }),
                json!(["action"]),
            ),
        });
    }
    tools.extend([
        Tool {
            name: "edit_file",
            description: "Replaces text in a file. `old_text` has to occur exactly once, letter \
                          by letter with its indentation, unless `replace_all` is set.",
            input: object(
                json!({
                    "path": path,
                    "old_text": {"type": "string"},
                    "new_text": {"type": "string"},
                    "replace_all": {"type": "boolean"},
                }),
                json!(["path", "old_text", "new_text"]),
            ),
        },
        Tool {
            name: "write_file",
            description: "Creates a file, or replaces its whole content. Read an existing file \
                          first. Use edit_file for changes.",
            input: object(
                json!({"path": path, "content": {"type": "string"}}),
                json!(["path", "content"]),
            ),
        },
        Tool {
            name: "run_command",
            description: "Runs a command with Bash in the project folder, without a terminal and \
                          without input. Everything that it started is stopped when it ends, so \
                          it cannot leave a server running. Use the tool `terminal` for that.",
            input: object(
                json!({
                    "command": {"type": "string"},
                    "timeout_seconds": {
                        "type": "integer",
                        "description": "300 when left out, at most 3600."
                    },
                }),
                json!(["command"]),
            ),
        },
        Tool {
            name: "terminal",
            description: "Runs a program that does not end by itself, such as the server of a \
                          website or a watcher, in a terminal tab that the user sees and can \
                          stop. It runs on after your turn. `start` needs `command`, runs it with \
                          Bash in the project folder, and returns the name of the terminal \
                          with the first output, as soon as a local address shows up. Do not put \
                          the command in the background. The same command is not started twice. \
                          `read` returns what is new since you looked last, such as errors of \
                          the server, and `stop` ends the program. Both need `terminal`. You \
                          reach only terminals that you have started, and cannot type into them. \
                          Use run_command for everything that ends.",
            input: object(
                json!({
                    "action": {"type": "string", "enum": ["start", "read", "stop"]},
                    "command": {"type": "string"},
                    "terminal": {"type": "string", "description": "As `start` returned it."},
                    "wait_seconds": {
                        "type": "integer",
                        "description": "How long to wait for output, at most 60. When left out, \
                                        10 for `start` and 0 for `read`."
                    },
                }),
                json!(["action"]),
            ),
        },
    ]);
    tools
}
