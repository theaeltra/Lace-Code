//! Whole turns against a provider that answers from a script.

use std::{
    fs,
    os::unix::fs::{PermissionsExt, symlink},
    sync::Mutex,
    time::{Duration, Instant},
};

use serde_json::{Value, json};
use tempfile::TempDir;
use tokio_util::sync::CancellationToken;

use crate::{
    chat::{Message, Model, Part, ToolResult},
    fake::{Answer, Fake, answer, events, page},
    http::{ApiError, Http},
    place::Project,
    tools::{Front, Memory, Mode},
    turn::{End, Limits, Turn},
    wire::Wire,
};

/// A user who answers questions in the order of a list.
struct User {
    mode: Mode,
    /// The mode that was chosen in a question.
    switched: Mutex<Option<Mode>>,
    answers: Mutex<Vec<&'static str>>,
    asked: Mutex<Vec<(Value, Value)>>,
    /// Answers to forms, and the forms that were shown.
    filled: Mutex<Vec<Value>>,
    forms: Mutex<Vec<(String, Value)>>,
    /// Answers of the browser, and what it was told. Without any there is none.
    pages: Mutex<Vec<Value>>,
    steps: Mutex<Vec<Value>>,
    /// What a terminal answers, and what was asked of it.
    outputs: Mutex<Vec<Value>>,
    typed: Mutex<Vec<Value>>,
    updates: Mutex<Vec<Value>>,
    kept: Mutex<usize>,
    rewritten: Mutex<usize>,
    stopped: CancellationToken,
    /// Runs while the first question is open.
    meanwhile: Mutex<Option<Box<dyn FnOnce() + Send>>>,
    /// Stops the turn when an update contains this.
    stop_at: Option<&'static str>,
}

impl Front for User {
    fn mode(&self) -> Mode {
        self.switched.lock().unwrap().unwrap_or(self.mode)
    }

    fn switch(&self, mode: Mode) {
        *self.switched.lock().unwrap() = Some(mode);
    }

    fn update(&self, update: Value) {
        if self
            .stop_at
            .is_some_and(|text| update.to_string().contains(text))
        {
            self.stopped.cancel();
        }
        self.updates.lock().unwrap().push(update);
    }

    async fn ask(&self, call: Value, options: Value) -> Option<String> {
        self.asked.lock().unwrap().push((call, options));
        if let Some(meanwhile) = self.meanwhile.lock().unwrap().take() {
            meanwhile();
        }
        let answer = self.answers.lock().unwrap().remove(0);
        if answer == "wait" {
            std::future::pending::<()>().await;
        }
        Some(answer.into())
    }

    fn can_question(&self) -> bool {
        true
    }

    async fn question(&self, message: String, schema: Value) -> Option<Value> {
        self.forms.lock().unwrap().push((message, schema));
        self.filled.lock().unwrap().pop()
    }

    fn can_browse(&self) -> bool {
        !self.pages.lock().unwrap().is_empty()
    }

    async fn browse(&self, step: Value) -> Option<Value> {
        self.steps.lock().unwrap().push(step);
        let page = self.pages.lock().unwrap().remove(0);
        if page == "wait" {
            std::future::pending::<()>().await;
        }
        Some(page)
    }

    async fn terminal(&self, step: Value) -> Option<Value> {
        self.typed.lock().unwrap().push(step);
        let mut outputs = self.outputs.lock().unwrap();
        // The last one stays as it is.
        match outputs.len() {
            0 => None,
            1 => Some(outputs[0].clone()),
            _ => Some(outputs.remove(0)),
        }
    }

    fn kept(&self, _: &Message) {
        *self.kept.lock().unwrap() += 1;
    }

    fn rewritten(&self, _: &[Message]) {
        *self.rewritten.lock().unwrap() += 1;
    }
}

struct Setup {
    folder: TempDir,
    user: User,
    memory: Memory,
    history: Vec<Message>,
    model: Model,
    limits: Limits,
}

impl Setup {
    fn new(answers: &[&'static str]) -> Self {
        let folder = TempDir::new().unwrap();
        fs::create_dir_all(folder.path().join("home/p/src")).unwrap();
        Self {
            folder,
            user: User {
                mode: Mode::Ask,
                switched: Mutex::default(),
                answers: Mutex::new(answers.to_vec()),
                asked: Mutex::default(),
                filled: Mutex::default(),
                forms: Mutex::default(),
                pages: Mutex::default(),
                steps: Mutex::default(),
                outputs: Mutex::default(),
                typed: Mutex::default(),
                updates: Mutex::default(),
                kept: Mutex::default(),
                rewritten: Mutex::default(),
                stopped: CancellationToken::new(),
                meanwhile: Mutex::default(),
                stop_at: None,
            },
            memory: Memory::default(),
            history: Vec::new(),
            model: Model {
                id: "m".into(),
                ..Model::default()
            },
            limits: Limits {
                wait: Duration::from_millis(5),
                ..Limits::default()
            },
        }
    }

    fn path(&self, path: &str) -> std::path::PathBuf {
        self.folder.path().join("home/p").join(path)
    }

    fn put(&self, path: &str, text: &str) {
        fs::write(self.path(path), text).unwrap();
    }

    fn text(&self, path: &str) -> String {
        fs::read_to_string(self.path(path)).unwrap()
    }

    async fn run(&mut self, fake: &Fake) -> Result<End, ApiError> {
        self.history
            .push(Message::User(vec![Part::Text("Do it.".into())]));
        self.go(fake, false).await
    }

    /// Runs a turn, or only summarizes.
    async fn go(&mut self, fake: &Fake, is_compact: bool) -> Result<End, ApiError> {
        let project = Project::new(&self.path("."), &self.folder.path().join("home")).unwrap();
        let limits = Limits {
            steps: self.limits.steps,
            wait: self.limits.wait,
        };
        let turn = Turn {
            http: &Http::reaching_local(),
            service: &fake.service("other", Wire::Completions),
            model: &self.model,
            effort: None,
            project: &project,
            front: &self.user,
            stopped: &self.user.stopped,
            memory: &mut self.memory,
            history: &mut self.history,
            limits,
        };
        let end = async {
            if is_compact {
                turn.summarize().await
            } else {
                turn.run().await
            }
        };
        tokio::time::timeout(Duration::from_secs(20), end)
            .await
            .expect("the turn does not end")
    }

    /// Runs one tool, and returns its result.
    async fn call(&mut self, name: &str, input: Value) -> ToolResult {
        let fake = Fake::new([calls(&[(name, input)]), says("ok")]).await;
        self.run(&fake).await.unwrap();
        self.results().pop().unwrap()
    }

    fn results(&self) -> Vec<ToolResult> {
        let results = self.history.iter().filter_map(|message| match message {
            Message::Results(results) => Some(results.clone()),
            _ => None,
        });
        results.flatten().collect()
    }

    fn questions(&self) -> usize {
        self.user.asked.lock().unwrap().len()
    }

    fn updates(&self, kind: &str) -> Vec<Value> {
        let updates = self.user.updates.lock().unwrap();
        let wanted = updates.iter().filter(|it| it["sessionUpdate"] == kind);
        wanted.cloned().collect()
    }
}

pub fn says(text: &str) -> Answer {
    events(&[
        json!({"choices": [{"index": 0, "delta": {"content": text}}]}),
        json!({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}),
        json!({"choices": [], "usage": {"prompt_tokens": 90, "completion_tokens": 10}}),
    ])
}

fn raw_calls(calls: &[(&str, String)]) -> Answer {
    let calls: Vec<Value> = calls
        .iter()
        .enumerate()
        .map(|(index, (name, arguments))| {
            json!({
                "index": index,
                "id": format!("c{index}"),
                "type": "function",
                "function": {"name": name, "arguments": arguments},
            })
        })
        .collect();
    events(&[
        json!({"choices": [{"index": 0, "delta": {"tool_calls": calls}}]}),
        json!({"choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]}),
        json!({"choices": [], "usage": {"prompt_tokens": 90, "completion_tokens": 10}}),
    ])
}

pub fn calls(calls: &[(&str, Value)]) -> Answer {
    let calls: Vec<_> = calls
        .iter()
        .map(|(name, input)| (*name, input.to_string()))
        .collect();
    raw_calls(&calls)
}

#[tokio::test]
async fn a_turn_reads_edits_runs_and_answers() {
    let mut setup = Setup::new(&["once", "once"]);
    setup.put("a.rs", "one\ntwo\n");
    setup.put("AGENTS.md", "Be kind to tests.");
    let fake = Fake::new([
        calls(&[
            ("read_file", json!({"path": "a.rs"})),
            (
                "edit_file",
                json!({"path": "a.rs", "old_text": "two", "new_text": "2"}),
            ),
        ]),
        calls(&[(
            "run_command",
            json!({"command": "cat a.rs; echo oops >&2; exit 3"}),
        )]),
        says("Done."),
    ])
    .await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Done);
    assert_eq!(setup.text("a.rs"), "one\n2\n");

    let results = setup.results();
    assert_eq!(results[0].output, "1\tone\n2\ttwo\n");
    assert_eq!(results[1].output, "Changed.");
    assert_eq!(results[2].output, "one\n2\noops\n[Exit code 3]");
    assert!(results[2].failed && !results[1].failed);

    let system = fake.body(0)["messages"][0]["content"].to_string();
    assert!(system.contains("Be kind to tests."));
    let asked = setup.user.asked.lock().unwrap();
    assert_eq!(asked[0].0["content"][0]["type"], "diff");
    assert_eq!(asked[0].0["content"][0]["newText"], "one\n2\n");
    assert_eq!(
        asked[1].0["rawInput"]["command"],
        "cat a.rs; echo oops >&2; exit 3"
    );
    // Two rounds of tools, and the last answer.
    assert_eq!(*setup.user.kept.lock().unwrap(), 5);
}

#[tokio::test]
async fn a_refusal_changes_nothing() {
    let mut setup = Setup::new(&["reject", "reject"]);
    let result = setup
        .call("write_file", json!({"path": "new.txt", "content": "x"}))
        .await;
    assert_eq!(result.output, "The user rejected this.");
    assert!(!setup.path("new.txt").exists());
    setup
        .call("run_command", json!({"command": "touch made"}))
        .await;
    assert!(!setup.path("made").exists());
}

#[tokio::test]
async fn what_is_always_allowed_is_not_asked_again() {
    let mut setup = Setup::new(&["always", "always", "once", "once"]);
    setup
        .call("write_file", json!({"path": "a/b.txt", "content": "x"}))
        .await;
    setup
        .call("write_file", json!({"path": "c.txt", "content": "x"}))
        .await;
    assert_eq!(setup.questions(), 1);
    setup.call("run_command", json!({"command": "true"})).await;
    setup
        .call("run_command", json!({"command": "echo a"}))
        .await;
    assert_eq!(setup.questions(), 2);
    // A risky command, and a file that changes what agents may do.
    setup
        .call("run_command", json!({"command": "rm -f x"}))
        .await;
    setup
        .call(
            "write_file",
            json!({"path": ".git/hooks/pre-commit", "content": "x"}),
        )
        .await;
    assert_eq!(setup.questions(), 4);
    let asked = setup.user.asked.lock().unwrap();
    let is_always = |option: &Value| option["optionId"] == "always";
    assert!(asked[2].1.as_array().unwrap().iter().any(is_always));
    assert!(!asked[3].1.as_array().unwrap().iter().any(is_always));
}

#[tokio::test]
async fn a_risky_command_is_only_allowed_as_it_is() {
    let mut setup = Setup::new(&["always", "once", "once"]);
    for command in ["rm -f x", "rm -f x", "rm -f y", "true"] {
        setup.call("run_command", json!({"command": command})).await;
    }
    assert_eq!(setup.questions(), 3);
}

#[tokio::test]
async fn auto_asks_only_before_risky_actions() {
    let mut setup = Setup::new(&["reject", "reject", "reject", "reject"]);
    setup.user.mode = Mode::Auto;
    setup.put(".env", "KEY=1");
    setup.put("../notes", "note");
    let result = setup
        .call("run_command", json!({"command": "echo a"}))
        .await;
    assert!(!result.failed);
    let input = json!({"path": "a", "content": "x"});
    assert!(!setup.call("write_file", input).await.failed);
    let result = setup.call("read_file", json!({"path": "../notes"})).await;
    assert!(!result.failed);
    assert_eq!(setup.questions(), 0);

    for (name, input) in [
        ("run_command", json!({"command": "rm a"})),
        ("read_file", json!({"path": ".env"})),
        ("write_file", json!({"path": "../b", "content": "x"})),
        (
            "write_file",
            json!({"path": ".git/hooks/pre-commit", "content": "x"}),
        ),
    ] {
        assert!(setup.call(name, input).await.failed);
    }
    assert_eq!(setup.questions(), 4);
    assert!(setup.path("a").exists() && !setup.path("../b").exists());
}

#[tokio::test]
async fn full_access_never_asks() {
    let mut setup = Setup::new(&[]);
    setup.user.mode = Mode::Full;
    setup.put(".env", "KEY=1");
    for (name, input) in [
        ("write_file", json!({"path": "../b", "content": "x"})),
        (
            "write_file",
            json!({"path": ".lace/commands/a.md", "content": "x"}),
        ),
        ("read_file", json!({"path": ".env"})),
        ("run_command", json!({"command": "rm ../b"})),
    ] {
        let result = setup.call(name, input).await;
        assert!(!result.failed, "{}", result.output);
    }
    assert_eq!(setup.questions(), 0);
    assert!(!setup.path("../b").exists());
}

#[tokio::test]
async fn a_question_can_switch_the_mode_and_the_work_goes_on() {
    let mut setup = Setup::new(&["auto", "full"]);
    setup.user.mode = Mode::Edit;
    for command in ["echo a", "echo b", "rm -f x", "rm -f y"] {
        let result = setup.call("run_command", json!({"command": command})).await;
        assert!(!result.failed, "{}", result.output);
    }
    assert_eq!(setup.questions(), 2);
    assert_eq!(setup.user.mode(), Mode::Full);
    let asked = setup.user.asked.lock().unwrap();
    let ids = |place: usize| -> Vec<String> {
        let options = asked[place].1.as_array().unwrap().iter();
        options
            .map(|option| option["optionId"].as_str().unwrap().to_owned())
            .collect()
    };
    assert_eq!(ids(0), ["once", "always", "auto", "full", "reject"]);
    assert_eq!(ids(1), ["once", "always", "full", "reject"]);
}

#[tokio::test]
async fn plan_mode_is_not_left_by_a_question() {
    let mut setup = Setup::new(&["full"]);
    setup.user.mode = Mode::Plan;
    setup.put(".env", "KEY=1");
    let result = setup.call("read_file", json!({"path": ".env"})).await;
    assert!(result.failed);
    assert_eq!(setup.user.mode(), Mode::Plan);
}

#[tokio::test]
async fn modes_decide_what_is_asked() {
    let mut setup = Setup::new(&["once"]);
    setup.user.mode = Mode::Edit;
    setup
        .call("write_file", json!({"path": "a", "content": "x"}))
        .await;
    assert_eq!((setup.questions(), setup.text("a")), (0, "x".into()));
    setup.call("run_command", json!({"command": "true"})).await;
    assert_eq!(setup.questions(), 1);

    setup.user.mode = Mode::Plan;
    let result = setup
        .call("write_file", json!({"path": "b", "content": "x"}))
        .await;
    assert!(result.failed && !setup.path("b").exists());
    assert!(
        setup
            .call("run_command", json!({"command": "true"}))
            .await
            .failed
    );
    assert_eq!(setup.questions(), 1);
    let fake = Fake::new([says("A plan.")]).await;
    setup.run(&fake).await.unwrap();
    assert!(!fake.body(0)["tools"].to_string().contains("run_command"));
}

#[tokio::test]
async fn reading_outside_or_secrets_is_asked() {
    let mut setup = Setup::new(&["reject", "always", "reject", "reject"]);
    let outside = setup.folder.path().join("home/other");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("x.txt"), "far").unwrap();
    symlink(&outside, setup.path("link")).unwrap();
    setup.put(".env", "PASSWORD=1");

    assert!(
        setup
            .call("read_file", json!({"path": "link/x.txt"}))
            .await
            .failed
    );
    let result = setup
        .call("read_file", json!({"path": "~/other/x.txt"}))
        .await;
    assert_eq!(result.output, "1\tfar\n");
    setup
        .call("read_file", json!({"path": "../other/x.txt"}))
        .await;
    assert_eq!(setup.questions(), 2);
    assert!(
        setup
            .call("read_file", json!({"path": ".env"}))
            .await
            .failed
    );
    let result = setup
        .call("search_text", json!({"pattern": "PASSWORD"}))
        .await;
    assert_eq!(result.output, "(No matches.)");
    // Writing through a link leads outside too.
    setup
        .call("write_file", json!({"path": "link/y.txt", "content": "x"}))
        .await;
    assert!(!outside.join("y.txt").exists());
    assert_eq!(setup.questions(), 4);
}

#[tokio::test]
async fn unknown_or_changed_content_is_never_replaced() {
    let mut setup = Setup::new(&["once", "once"]);
    setup.put("a", "mine");
    let write = json!({"path": "a", "content": "new"});
    let result = setup.call("write_file", write.clone()).await;
    assert!(result.output.contains("Read it first"));

    setup.call("read_file", json!({"path": "a"})).await;
    let path = setup.path("a");
    *setup.user.meanwhile.lock().unwrap() = Some(Box::new(move || {
        fs::write(path, "typed meanwhile").unwrap()
    }));
    let result = setup.call("write_file", write.clone()).await;
    assert!(result.output.contains("changed by someone else"));
    assert_eq!(setup.text("a"), "typed meanwhile");

    fs::set_permissions(setup.path("a"), fs::Permissions::from_mode(0o750)).unwrap();
    setup.call("read_file", json!({"path": "a"})).await;
    assert!(!setup.call("write_file", write).await.failed);
    assert_eq!(setup.text("a"), "new");
    let mode = setup.path("a").metadata().unwrap().permissions().mode();
    assert_eq!(mode & 0o777, 0o750);
    assert_eq!(
        fs::read_dir(setup.path(".")).unwrap().count(),
        2,
        "no leftovers"
    );
}

#[tokio::test]
async fn edits_have_to_be_clear() {
    let mut setup = Setup::new(&[]);
    setup.user.mode = Mode::Edit;
    setup.put("a", "x\r\ny\r\nx\r\n");
    let edit = |from: &str, to: &str, all: bool| json!({"path": "a", "old_text": from, "new_text": to, "replace_all": all});
    assert!(
        setup
            .call("edit_file", edit("x", "z", false))
            .await
            .output
            .contains("2 times")
    );
    assert!(setup.call("edit_file", edit("q", "z", false)).await.failed);
    setup
        .call("edit_file", edit("x\ny\n", "a\nb\n", false))
        .await;
    assert_eq!(setup.text("a"), "a\r\nb\r\nx\r\n");
    setup.put("a", "x x");
    setup.call("edit_file", edit("x", "z", true)).await;
    assert_eq!(setup.text("a"), "z z");
}

#[tokio::test]
async fn files_are_listed_found_and_searched() {
    let mut setup = Setup::new(&[]);
    setup.put(".gitignore", "*.log\n");
    setup.put("src/a.rs", "fn main() {}\nfn other() {}\n");
    setup.put("b.log", "fn main() {}\n");
    setup.put("c.txt", "main\n");
    let listed = setup.call("list_files", json!({})).await.output;
    assert_eq!(listed, "src/\n.gitignore\nb.log\nc.txt\n");
    let found = setup
        .call("find_files", json!({"pattern": "*.rs"}))
        .await
        .output;
    assert_eq!(found, "src/a.rs\n");
    let found = setup
        .call("search_text", json!({"pattern": "ma.n"}))
        .await
        .output;
    assert!(found.contains("src/a.rs:1: fn main() {}\n") && found.contains("c.txt:1: main"));
    assert!(!found.contains("b.log"));
    let input = json!({"pattern": "MAIN", "ignore_case": true, "include": "src/**"});
    let found = setup.call("search_text", input).await.output;
    assert_eq!(found, "src/a.rs:1: fn main() {}\n");
    assert!(
        setup
            .call("search_text", json!({"pattern": "("}))
            .await
            .failed
    );
    let part = json!({"path": "src/a.rs", "offset": 2, "limit": 1});
    assert_eq!(
        setup.call("read_file", part).await.output,
        "2\tfn other() {}\n"
    );
}

#[tokio::test]
async fn busy_services_are_asked_again_but_not_after_text() {
    let mut setup = Setup::new(&[]);
    let busy = || {
        answer(
            529,
            "retry-after: 0\r\n",
            json!({"error": {"message": "busy"}}),
        )
    };
    let fake = Fake::new([busy(), busy(), says("Here.")]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Done);
    assert_eq!(setup.updates("notice").len(), 2);

    let broken = events(&[
        json!({"choices": [{"index": 0, "delta": {"content": "Half"}}]}),
        json!({"error": {"message": "overloaded", "code": 503}}),
    ]);
    let fake = Fake::new([broken, says("never")]).await;
    assert!(setup.run(&fake).await.is_err());
    assert_eq!(fake.asked.lock().unwrap().len(), 1);
    let Some(Message::Agent(reply)) = setup.history.last() else {
        panic!("the part that was read is gone");
    };
    assert_eq!(reply.text, "Half");
}

#[tokio::test]
async fn a_stop_ends_answers_questions_and_commands() {
    let mut setup = Setup::new(&[]);
    setup.user.stop_at = Some("Half");
    let half = events(&[json!({"choices": [{"index": 0, "delta": {"content": "Half"}}]})]);
    let fake = Fake::new([half.hanging()]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);

    let mut setup = Setup::new(&["wait"]);
    let stopped = setup.user.stopped.clone();
    *setup.user.meanwhile.lock().unwrap() = Some(Box::new(move || {
        tokio::spawn(async move { stopped.cancel() });
    }));
    let two = [
        ("run_command", json!({"command": "touch made"})),
        ("read_file", json!({"path": "a"})),
    ];
    let fake = Fake::new([calls(&two)]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);
    assert!(!setup.path("made").exists());
    assert_eq!(setup.results().len(), 2, "every call has a result");

    let mut setup = Setup::new(&["once"]);
    setup.user.stop_at = Some("started");
    let command = "trap 'echo bye; exit' TERM; echo started; while :; do sleep 0.1; done";
    let fake = Fake::new([calls(&[("run_command", json!({"command": command}))])]).await;
    let start = Instant::now();
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);
    // The word is in the command too, so the turn may stop before it runs.
    assert!(start.elapsed() < Duration::from_secs(5));
}

#[tokio::test]
async fn commands_have_limits_and_leave_nothing_behind() {
    let mut setup = Setup::new(&["once", "once", "once"]);
    let start = Instant::now();
    let input = json!({"command": "echo a; sleep 60", "timeout_seconds": 1});
    let result = setup.call("run_command", input).await;
    assert_eq!(result.output, "a\n[Stopped after 1 seconds]");
    let input = json!({"command": "(sleep 3; touch late) & echo started"});
    let result = setup.call("run_command", input).await;
    assert_eq!(result.output, "started\n[Exit code 0]");
    assert!(start.elapsed() < Duration::from_secs(8));
    let result = setup
        .call("run_command", json!({"command": "seq 1 20000; echo end"}))
        .await;
    assert!(result.output.starts_with("1\n2\n") && result.output.contains("bytes left out"));
    assert!(result.output.ends_with("end\n[Exit code 0]") && result.output.len() < 32 * 1024);
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert!(!setup.path("late").exists());
}

#[tokio::test]
async fn long_conversations_are_summarized() {
    let mut setup = Setup::new(&[]);
    setup.put("a", "x");
    setup.model.context = Some(100);
    let read = || calls(&[("read_file", json!({"path": "a"}))]);
    let fake = Fake::new([read(), says("It is about a."), says("Done.")]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Done);
    assert_eq!(*setup.user.rewritten.lock().unwrap(), 1);
    let sent = fake.body(2)["messages"].to_string();
    assert!(sent.contains("It is about a.") && sent.contains("Do it."));
    assert!(!sent.contains("tool_call_id"));
    let counted = setup.updates("usage_update");
    assert_eq!(counted[0]["size"], 100);
    // The summary costs tokens too, and leaves the model almost empty.
    assert_eq!(counted.len(), 3);
    assert_eq!(counted[1]["used"], 10);
    assert_eq!(
        counted[1]["_meta"]["lace"],
        json!({"input": 90, "output": 10})
    );

    // The service says that it is too long. The old summary is not repeated.
    setup.model.context = None;
    let long = json!({"error": {"message": "too long", "code": "context_length_exceeded"}});
    let fake = Fake::new([answer(400, "", long), says("Shorter."), says("Done.")]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Done);
    let sent = fake.body(2)["messages"].to_string();
    assert!(sent.contains("Shorter.") && !sent.contains("It is about a."));
}

#[tokio::test]
async fn wrong_calls_are_answered_and_steps_are_limited() {
    let mut setup = Setup::new(&[]);
    let broken = [("read_file", "{\"path\": ".into()), ("fly", "{}".into())];
    let fake = Fake::new([raw_calls(&broken), says("Sorry.")]).await;
    setup.run(&fake).await.unwrap();
    let results = setup.results();
    assert!(results[0].output.contains("not a JSON object"));
    assert!(results[1].output.contains("no tool named fly"));

    setup.limits.steps = 2;
    let list = || calls(&[("list_files", json!({}))]);
    let fake = Fake::new([list(), list(), list()]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Steps);

    let steps = json!({"entries": [{"content": "First", "status": "in_progress"}]});
    setup.limits.steps = 5;
    setup.call("update_plan", steps).await;
    assert_eq!(setup.updates("plan")[0]["entries"][0]["content"], "First");
}

#[tokio::test]
async fn a_conversation_is_summarized_when_the_user_wants_it() {
    let mut setup = Setup::new(&[]);
    let fake = Fake::new([]).await;
    assert_eq!(setup.go(&fake, true).await.unwrap(), End::Done);
    assert_eq!(setup.updates("notice").len(), 1);

    let fake = Fake::new([says("Hello."), says("They said hello."), says("Hm.")]).await;
    setup.run(&fake).await.unwrap();
    assert_eq!(setup.go(&fake, true).await.unwrap(), End::Done);
    assert_eq!(setup.history.len(), 1);
    setup.run(&fake).await.unwrap();
    let sent = fake.body(2)["messages"].to_string();
    assert!(sent.contains("They said hello.") && !sent.contains("Hello."));

    // A failure keeps everything.
    let before = setup.history.len();
    let no = answer(400, "", json!({"error": {"message": "no"}}));
    let fake = Fake::new([no]).await;
    assert!(setup.go(&fake, true).await.is_err());
    assert_eq!(setup.history.len(), before);
}

#[tokio::test]
async fn the_user_can_be_asked() {
    let mut setup = Setup::new(&[]);
    let ask = json!({"question": "Which?", "options": [{"label": "A"}, {"label": "B"}]});
    *setup.user.filled.lock().unwrap() = vec![
        json!({"action": "decline"}),
        json!({"action": "accept", "content": {"answer": "B"}}),
    ];
    let result = setup.call("ask_user", ask.clone()).await;
    assert_eq!(result.output, "The user answered: B");
    let result = setup.call("ask_user", ask.clone()).await;
    assert!(result.output.contains("did not want") && !result.failed);
    assert_eq!(setup.user.forms.lock().unwrap()[0].0, "Which?");
    // The app shows the question, so there is nothing else to show.
    assert!(setup.updates("tool_call").is_empty());
    assert!(setup.updates("tool_call_update").is_empty());
    assert!(setup.call("ask_user", json!({"question": ""})).await.failed);
}

#[tokio::test]
async fn pages_are_read_after_a_question_for_each_site() {
    let mut setup = Setup::new(&["once", "always", "reject"]);
    setup.user.mode = Mode::Plan;
    let html = "content-type: text/html\r\n";
    let web = Fake::new([
        page(200, html, "<h1>Hi</h1><script>bad()</script><p>there"),
        page(302, "location: /moved\r\n", ""),
        page(200, html, "moved here"),
        page(404, html, "gone"),
        page(302, "location: http://localhost.example/x\r\n", ""),
    ])
    .await;
    let input = json!({"url": format!("{}/a", web.url)});
    let result = setup.call("fetch_page", input.clone()).await;
    assert!(result.output.contains("# Hi\n\nthere"), "{}", result.output);
    assert!(!result.output.contains("bad()"));
    let result = setup.call("fetch_page", input.clone()).await;
    assert!(result.output.ends_with("moved here"), "{}", result.output);
    assert!(result.output.contains("/moved"));
    assert_eq!(setup.questions(), 2);
    let result = setup.call("fetch_page", input.clone()).await;
    assert!(result.failed && result.output.contains("404"));
    // Only addresses outside, and encrypted ones, can be opened.
    let result = setup.call("fetch_page", input).await;
    assert!(result.failed);
    assert_eq!(setup.questions(), 2);
    assert_eq!(web.asked.lock().unwrap().len(), 5);
    assert_eq!(setup.user.asked.lock().unwrap()[0].0["kind"], "fetch");

    let other = Fake::new([page(200, html, "never")]).await;
    let input = json!({"url": other.url});
    let result = setup.call("fetch_page", input).await;
    assert_eq!(result.output, "The user rejected this.");
    assert!(other.asked.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_stop_ends_a_page() {
    let mut setup = Setup::new(&["once"]);
    let web = Fake::new([page(200, "content-length: 9\r\n", "part").hanging()]).await;
    let stopped = setup.user.stopped.clone();
    *setup.user.meanwhile.lock().unwrap() = Some(Box::new(move || {
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(300)).await;
            stopped.cancel();
        });
    }));
    let fake = Fake::new([calls(&[("fetch_page", json!({"url": web.url}))])]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);
    assert_eq!(setup.results().len(), 1);
}

fn shop(more: Value) -> Value {
    let mut page = json!({
        "url": "http://localhost:3000/",
        "title": "Shop",
        "text": "Welcome",
        "elements": ["button \"Buy\"", "field \"Name\""],
    });
    page.as_object_mut()
        .unwrap()
        .extend(more.as_object().unwrap().clone());
    page
}

fn picture() -> Value {
    shop(json!({"image": {"mime": "image/jpeg", "data": "AAAA"}}))
}

#[tokio::test]
async fn a_website_is_opened_and_used() {
    let mut setup = Setup::new(&["always"]);
    *setup.user.pages.lock().unwrap() = vec![
        shop(json!({"console": ["error: x"]})),
        shop(json!({})),
        shop(json!({})),
        json!({"error": "The element is gone."}),
        json!({}),
    ];
    let early = setup.call("browser", json!({"action": "read"})).await;
    assert_eq!(early.output, "Open a page first.");
    let outside = json!({"action": "open", "url": "https://example.com"});
    assert!(setup.call("browser", outside).await.failed);
    assert_eq!(setup.questions(), 0);

    let open = json!({"action": "open", "url": "localhost:3000"});
    let result = setup.call("browser", open).await;
    assert!(result.output.contains("error: x") && result.output.contains("[2] field"));
    let click = json!({"action": "click", "element": 1});
    assert!(!setup.call("browser", click.clone()).await.failed);
    let write = json!({"action": "type", "element": "2", "text": ""});
    assert!(!setup.call("browser", write).await.failed);
    let missing = json!({"action": "click", "element": 3});
    assert!(setup.call("browser", missing).await.failed);
    let gone = setup.call("browser", click).await;
    assert_eq!(gone.output, "The element is gone.");

    assert_eq!(setup.questions(), 1);
    let steps = setup.user.steps.lock().unwrap();
    assert_eq!(steps[0]["url"], "http://localhost:3000");
    assert_eq!(steps[1], json!({"action": "click", "element": 1}));
    assert_eq!(steps[2]["text"], "");
    assert_eq!(steps.len(), 4);
    drop(steps);
    let titles = setup.updates("tool_call").into_iter();
    let titles: Vec<Value> = titles.map(|card| card["title"].clone()).collect();
    assert_eq!(titles[2], "Open http://localhost:3000");
    assert_eq!(titles[3], "Press button \"Buy\"");
}

#[tokio::test]
async fn another_site_is_asked_for_again() {
    let mut setup = Setup::new(&["once", "reject"]);
    let moved = json!({"url": "http://localhost:9000/", "text": "secret"});
    let outside = json!({"url": "https://example.com/", "text": "secret"});
    *setup.user.pages.lock().unwrap() = vec![moved, outside, json!({})];
    let open = json!({"action": "open", "url": "localhost:3000"});
    let result = setup.call("browser", open.clone()).await;
    assert_eq!(result.output, "The user rejected this.");
    setup.user.mode = Mode::Full;
    let result = setup.call("browser", open).await;
    assert!(result.failed && !result.output.contains("secret"));
}

#[tokio::test]
async fn the_browser_can_be_missing_forbidden_or_stopped() {
    let mut setup = Setup::new(&[]);
    let open = json!({"action": "open", "url": "localhost:3000"});
    let result = setup.call("browser", open.clone()).await;
    assert_eq!(result.output, "There is no tool named browser.");

    *setup.user.pages.lock().unwrap() = vec![json!("wait"), json!({})];
    setup.user.mode = Mode::Plan;
    assert!(setup.call("browser", open.clone()).await.failed);
    assert_eq!(setup.user.steps.lock().unwrap().len(), 0);

    setup.user.mode = Mode::Auto;
    let stopped = setup.user.stopped.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(100)).await;
        stopped.cancel();
    });
    let fake = Fake::new([calls(&[("browser", open)])]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);
    assert_eq!(
        setup.results().pop().unwrap().output,
        "The user stopped this."
    );
}

#[tokio::test]
async fn pictures_go_only_to_models_that_take_them() {
    let open = || {
        calls(&[(
            "browser",
            json!({"action": "open", "url": "localhost:3000"}),
        )])
    };
    let mut setup = Setup::new(&[]);
    setup.user.mode = Mode::Full;
    *setup.user.pages.lock().unwrap() = vec![picture(), picture(), picture(), json!({})];
    let refusal = answer(400, "", json!({"error": {"message": "no pictures"}}));
    let fake = Fake::new([open(), refusal, open(), says("ok")]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Done);
    let sent = |index: usize| fake.body(index)["messages"].to_string();
    assert!(sent(1).contains("data:image/jpeg;base64,AAAA"));
    // Refused once, and never sent again.
    assert!(!sent(2).contains("AAAA") && sent(2).contains("left out"));
    assert!(!sent(3).contains("AAAA"));
    assert_eq!(*setup.user.rewritten.lock().unwrap(), 1);

    setup.model.id = "other".into();
    setup.model.images = Some(false);
    let fake = Fake::new([open(), says("ok")]).await;
    setup.run(&fake).await.unwrap();
    assert!(!fake.body(1)["messages"].to_string().contains("AAAA"));
}

#[tokio::test]
async fn a_server_runs_in_a_terminal() {
    let mut setup = Setup::new(&["once", "reject"]);
    let address = "\u{1b}[32mLocal\u{1b}[0m: http://localhost:5173/\r\n";
    let set = |setup: &Setup, outputs: Value| {
        *setup.user.outputs.lock().unwrap() = outputs.as_array().unwrap().clone();
        setup.user.typed.lock().unwrap().clear();
    };
    set(
        &setup,
        json!([
            {"terminal": "t1", "already": false},
            {"output": "", "start": 0, "offset": 0, "exit": null},
            {"output": address, "start": 0, "offset": 40, "exit": null},
        ]),
    );
    let start = json!({"action": "start", "command": "npm run dev"});
    let begun = Instant::now();
    let result = setup.call("terminal", start.clone()).await;
    assert!(
        begun.elapsed() < Duration::from_secs(8),
        "waited to the end"
    );
    assert_eq!(
        result.output,
        "Terminal t1: running\nLocal: http://localhost:5173/\n"
    );
    assert_eq!(setup.questions(), 1);
    assert_eq!(setup.updates("tool_call")[0]["title"], "npm run dev");
    assert_eq!(setup.user.typed.lock().unwrap()[0], start);

    // Only what is new, and without a question.
    let read = json!({"action": "read", "terminal": "t1"});
    set(
        &setup,
        json!([{"output": "Error: x", "start": 40, "offset": 48, "exit": {"code": 1}}]),
    );
    let result = setup.call("terminal", read.clone()).await;
    assert_eq!(
        result.output,
        "Terminal t1: ended with exit code 1\nError: x"
    );
    assert_eq!(setup.user.typed.lock().unwrap()[0]["offset"], 40);
    set(&setup, json!([{"error": "This terminal is closed."}]));
    let result = setup.call("terminal", read).await;
    assert!(result.failed && result.output == "This terminal is closed.");
    set(&setup, json!([{}]));
    let stop = json!({"action": "stop", "terminal": "t1"});
    assert!(!setup.call("terminal", stop).await.failed);
    assert_eq!(setup.questions(), 1);

    set(&setup, json!([]));
    let result = setup.call("terminal", start.clone()).await;
    assert_eq!(result.output, "The user rejected this.");
    setup.user.mode = Mode::Plan;
    assert!(setup.call("terminal", start).await.failed);
    assert!(setup.user.typed.lock().unwrap().is_empty());
}

#[tokio::test]
async fn waiting_for_a_server_can_be_stopped() {
    let mut setup = Setup::new(&[]);
    setup.user.mode = Mode::Full;
    *setup.user.outputs.lock().unwrap() = vec![
        json!({"terminal": "t1", "already": false}),
        json!({"output": "building", "start": 0, "offset": 8, "exit": null}),
    ];
    let stopped = setup.user.stopped.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(400)).await;
        stopped.cancel();
    });
    let start = json!({"action": "start", "command": "npm start", "wait_seconds": 60});
    let fake = Fake::new([calls(&[("terminal", start)])]).await;
    assert_eq!(setup.run(&fake).await.unwrap(), End::Stopped);
}
