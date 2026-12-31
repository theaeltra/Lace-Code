//! An agent for the tests. The prompt says what it does, one word per step.

use std::collections::HashMap;
use std::io::{BufRead, Write, stdin, stdout};
use std::process::exit;
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::Duration;

use serde_json::{Value, json};

#[derive(Default)]
struct Shared {
    state: Mutex<State>,
    changed: Condvar,
}

#[derive(Default)]
struct State {
    answers: HashMap<i64, Value>,
    is_cancelled: bool,
    next: i64,
}

fn send(message: Value) {
    let mut out = stdout().lock();
    writeln!(out, "{message}").unwrap();
    out.flush().unwrap();
}

fn update(update: Value) {
    let params = json!({"sessionId": "s1", "update": update});
    send(json!({"jsonrpc": "2.0", "method": "session/update", "params": params}));
}

fn say(text: &str) {
    let content = json!({"type": "text", "text": text});
    update(json!({"sessionUpdate": "agent_message_chunk", "content": content}));
}

fn options(model: &Value) -> Value {
    json!([{"id": "model", "name": "Model", "type": "select", "currentValue": model,
        "options": [{"value": "small", "name": "Small"}, {"value": "big", "name": "Big"}]}])
}

fn main() {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let has = |name: &str| arguments.iter().any(|argument| argument == name);
    let shared = Arc::new(Shared::default());
    if has("broken") {
        eprintln!("a module is missing");
        exit(3);
    }
    for line in stdin().lock().lines() {
        let message: Value = serde_json::from_str(&line.unwrap()).unwrap();
        let id = message["id"].clone();
        let params = &message["params"];
        let answer = |result: Value| send(json!({"jsonrpc": "2.0", "id": id, "result": result}));
        match message["method"].as_str() {
            Some("initialize") if has("silent") => {}
            Some("initialize") => {
                assert_eq!(params["protocolVersion"], 1);
                let sessions = if has("load") {
                    json!({"close": {}})
                } else {
                    json!({"close": {}, "resume": {}})
                };
                answer(json!({
                    "protocolVersion": 1,
                    "agentInfo": {"name": "fake", "version": "1"},
                    "agentCapabilities": {"loadSession": true, "sessionCapabilities": sessions},
                    "authMethods": [{"id": "key", "name": "Key"}],
                }));
            }
            Some("authenticate") => {
                std::fs::write("signed-in", params["methodId"].as_str().unwrap()).unwrap();
                answer(json!({}));
            }
            Some("session/new") if has("login") && !std::path::Path::new("signed-in").exists() => {
                let error = json!({"code": -32000, "message": "Sign in first"});
                send(json!({"jsonrpc": "2.0", "id": id, "error": error}));
            }
            Some("session/new") => {
                answer(json!({"sessionId": "s1", "configOptions": options(&json!("small"))}));
            }
            Some("session/resume") => answer(json!({})),
            Some("session/load") => {
                say("old text");
                answer(json!({}));
            }
            Some("session/close") => {
                std::fs::write("closed", "").unwrap();
                answer(json!({}));
            }
            Some("session/set_config_option") => {
                answer(json!({"configOptions": options(&params["value"])}));
            }
            Some("session/cancel") => {
                shared.state.lock().unwrap().is_cancelled = true;
                shared.changed.notify_all();
            }
            Some("session/prompt") => {
                shared.state.lock().unwrap().is_cancelled = false;
                let text = params["prompt"][0]["text"].as_str().unwrap().to_owned();
                let shared = shared.clone();
                thread::spawn(move || {
                    let reason = turn(&shared, &text);
                    let result = json!({"stopReason": reason});
                    send(json!({"jsonrpc": "2.0", "id": id, "result": result}));
                });
            }
            Some(method) => panic!("unexpected {method}"),
            None => {
                let id = message["id"].as_i64().unwrap();
                let mut state = shared.state.lock().unwrap();
                state.answers.insert(id, message["result"].clone());
                shared.changed.notify_all();
            }
        }
    }
}

fn turn(shared: &Shared, text: &str) -> &'static str {
    for word in text.split_whitespace() {
        match word {
            "crash" => {
                eprintln!("out of memory");
                exit(9);
            }
            "noise" => {
                println!("npm WARN deprecated");
                stdout().flush().unwrap();
            }
            "long" => {
                for _ in 0..200 {
                    say(&"x".repeat(10_000));
                }
            }
            "ask" => {
                let outcome = ask(shared);
                if outcome["outcome"] == "cancelled" {
                    return "cancelled";
                }
                say(outcome["optionId"].as_str().unwrap());
            }
            "browse" => {
                let step = json!({"sessionId": "s1", "action": "read"});
                let page = request(shared, "_lace/browser", &step);
                say(page["text"].as_str().unwrap_or("nothing"));
            }
            "serve" => {
                let step = |fields: Value| {
                    let mut step = json!({"sessionId": "s1"});
                    step.as_object_mut()
                        .unwrap()
                        .extend(fields.as_object().unwrap().clone());
                    request(shared, "_lace/terminal", &step)
                };
                let command = "echo at $(basename $PWD); read line; echo got $line; exit 3";
                let start = json!({"action": "start", "command": command});
                let first = step(start.clone());
                assert_eq!(first["already"], false);
                let again = step(start.clone());
                assert_eq!(again["already"], true);
                assert_eq!(first["terminal"], again["terminal"]);
                let id = &first["terminal"];
                say(id.as_str().unwrap());
                let read = json!({"action": "read", "terminal": id, "offset": 0});
                let end = loop {
                    let part = step(read.clone());
                    if part["exit"].is_object() {
                        break part;
                    }
                    thread::sleep(Duration::from_millis(20));
                };
                say(&format!("{} {}", end["output"], end["exit"]["code"]));
                let rest = json!({"action": "read", "terminal": id, "offset": end["offset"]});
                assert_eq!(step(rest)["output"], "");
                let other = step(start);
                assert_ne!(other["terminal"], *id);
                assert!(step(read)["error"].is_string());
                let stop = json!({"action": "stop", "terminal": other["terminal"]});
                assert_eq!(step(stop.clone()), json!({}));
                assert!(step(stop)["error"].is_string());
            }
            "peek" => {
                let id = text.split_whitespace().last().unwrap();
                let read = json!({"sessionId": "s1", "action": "read", "terminal": id});
                let part = request(shared, "_lace/terminal", &read);
                return if part["error"].is_string() {
                    "refusal"
                } else {
                    "end_turn"
                };
            }
            "write" => std::fs::write("made.txt", "by the agent").unwrap(),
            "edit" => {
                std::fs::write("changed.txt", "one\n2\nthree\nfour\n").unwrap();
                std::fs::remove_file("gone.sh").unwrap();
                std::fs::create_dir_all("new").unwrap();
                std::fs::write("new/made.txt", "a\nb\n").unwrap();
                std::fs::write("ignored.log", "x").unwrap();
                std::fs::write("large.bin", "small now").unwrap();
                std::fs::write("same.txt", "same").unwrap();
            }
            "wait" => {
                let mut state = shared.state.lock().unwrap();
                while !state.is_cancelled {
                    state = shared.changed.wait(state).unwrap();
                }
                return "cancelled";
            }
            "deaf" => thread::sleep(Duration::from_secs(600)),
            "title" => update(json!({"sessionUpdate": "session_info_update", "title": "A name"})),
            word => say(word),
        }
    }
    "end_turn"
}

fn ask(shared: &Shared) -> Value {
    let options = json!([
        {"optionId": "once", "name": "Once", "kind": "allow_once"},
        {"optionId": "no", "name": "Reject", "kind": "reject_once"},
    ]);
    let call = json!({"toolCallId": "t1", "title": "rm -rf target", "kind": "execute"});
    let params = json!({"sessionId": "s1", "toolCall": call, "options": options});
    request(shared, "session/request_permission", &params)["outcome"].clone()
}

fn request(shared: &Shared, method: &str, params: &Value) -> Value {
    let mut state = shared.state.lock().unwrap();
    state.next += 1;
    let id = state.next;
    send(json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}));
    loop {
        if let Some(answer) = state.answers.remove(&id) {
            return answer;
        }
        state = shared.changed.wait(state).unwrap();
    }
}
