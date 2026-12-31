//! Runs a program that does not end by itself, such as a server, in a terminal
//! that the user sees too. The host keeps it, so it outlasts the turn.

use std::time::Duration;

use serde_json::{Value, json};
use tokio::time::{Instant, sleep, timeout};

use super::{Action, Done, Front, Trouble, failed};
use crate::cut;

/// For one answer of the host.
const LIMIT: Duration = Duration::from_secs(20);
const PAUSE: Duration = Duration::from_millis(250);
/// A server that says nothing for this long after its address has started.
const QUIET: Duration = Duration::from_millis(700);
/// How long a start is watched when no address shows up.
const START_SECONDS: usize = 10;
const MAX_SECONDS: usize = 60;
const HEAD: usize = 4 * 1024;
const TAIL: usize = 8 * 1024;

/// What the model gets to see of a terminal.
struct Part {
    output: String,
    /// Older output is gone.
    is_cut: bool,
    end: u64,
    exit: Option<String>,
}

#[derive(Clone, Copy, PartialEq)]
enum Until {
    /// The output names an address on this phone.
    Address,
    Output,
}

impl<F: Front> Action<'_, F> {
    pub(super) async fn terminal(&mut self) -> Result<Done, Trouble> {
        let action = self.input["action"].as_str().unwrap_or_default();
        let title = match (action, self.input["command"].as_str()) {
            ("start", Some(command)) => command,
            ("read", _) => "Read the terminal",
            ("stop", _) => "Stop the terminal",
            _ => "terminal",
        };
        self.show(title, "execute", None, None);
        match action {
            "start" => self.start().await,
            "read" => {
                let id = &*self.text("terminal")?.to_owned();
                let from = self.memory.terminals.get(id).copied().unwrap_or(0);
                let part = self
                    .follow(id, from, self.seconds(0), Until::Output)
                    .await?;
                Ok(self.told(id, "", part))
            }
            "stop" => {
                let id = &*self.text("terminal")?.to_owned();
                self.request(json!({"action": "stop", "terminal": id}))
                    .await?;
                self.memory.terminals.remove(id);
                Ok(Done::new("The terminal is closed.".into()))
            }
            _ => failed(format!("There is no action {}.", cut(action, 50))),
        }
    }

    async fn start(&mut self) -> Result<Done, Trouble> {
        let command = &*self.text("command")?.to_owned();
        if command.trim().is_empty() {
            return failed("`command` is empty.");
        }
        self.permit_command(command).await?;
        self.change(json!({"status": "in_progress"}));
        let started = self
            .request(json!({"action": "start", "command": command}))
            .await?;
        let Some(id) = started["terminal"].as_str() else {
            return failed("The terminal could not be opened.");
        };
        let is_known = started["already"] == true;
        let seconds = if is_known { 0 } else { START_SECONDS };
        let part = self
            .follow(id, 0, self.seconds(seconds), Until::Address)
            .await?;
        let note = if is_known {
            "This command was running already. Nothing was started.\n"
        } else {
            ""
        };
        Ok(self.told(id, note, part))
    }

    fn seconds(&self, usual: usize) -> Duration {
        let seconds = self.number("wait_seconds").unwrap_or(usual);
        Duration::from_secs(seconds.min(MAX_SECONDS) as u64)
    }

    fn told(&mut self, id: &str, note: &str, part: Part) -> Done {
        self.memory.terminals.insert(id.into(), part.end);
        let state = part.exit.as_deref().unwrap_or("running");
        let mut text = format!("{note}Terminal {id}: {state}\n");
        text += match (part.output.is_empty(), part.is_cut) {
            (true, _) => "(No new output.)",
            (false, true) => "[Older output is gone.]\n",
            (false, false) => "",
        };
        Done::new(text + &shortened(&part.output))
    }

    /// Reads from an offset on until the wanted has come, the program has
    /// ended, or the time is over.
    async fn follow(
        &self,
        id: &str,
        from: u64,
        limit: Duration,
        until: Until,
    ) -> Result<Part, Trouble> {
        let last = Instant::now() + limit;
        let mut size = from;
        let mut changed = Instant::now();
        loop {
            let step = json!({"action": "read", "terminal": id, "offset": from});
            let answer = self.request(step).await?;
            let part = Part {
                output: plain(answer["output"].as_str().unwrap_or_default()),
                is_cut: answer["start"].as_u64().is_some_and(|start| start > from),
                end: answer["offset"].as_u64().unwrap_or(from),
                exit: exit(&answer["exit"]),
            };
            if part.end != size {
                size = part.end;
                changed = Instant::now();
            }
            let has_come = match until {
                Until::Address => names_address(&part.output),
                Until::Output => part.end > from,
            };
            let is_done = has_come && changed.elapsed() >= QUIET;
            if part.exit.is_some() || is_done || Instant::now() >= last {
                return Ok(part);
            }
            tokio::select! {
                () = self.stopped.cancelled() => return Err(Trouble::Stopped),
                () = sleep(PAUSE) => {}
            }
        }
    }

    async fn request(&self, step: Value) -> Result<Value, Trouble> {
        let answer = tokio::select! {
            biased;
            () = self.stopped.cancelled() => return Err(Trouble::Stopped),
            answer = timeout(LIMIT, self.front.terminal(step)) => answer,
        };
        let Ok(Some(answer)) = answer else {
            return failed("There are no terminals here.");
        };
        match answer["error"].as_str() {
            Some(error) => failed(cut(error, 500)),
            None => Ok(answer),
        }
    }
}

fn exit(exit: &Value) -> Option<String> {
    exit.as_object()?;
    Some(match (exit["code"].as_i64(), exit["signal"].as_i64()) {
        (Some(code), _) => format!("ended with exit code {code}"),
        (None, Some(signal)) => format!("ended by signal {signal}"),
        (None, None) => "ended".into(),
    })
}

fn names_address(output: &str) -> bool {
    ["localhost", "127.0.0.1", "0.0.0.0", "[::"]
        .iter()
        .any(|host| output.contains(&format!("://{host}")))
}

/// Start and end of a long output.
fn shortened(text: &str) -> String {
    if text.len() <= HEAD + TAIL {
        return text.into();
    }
    let head = cut(text, HEAD);
    let mut from = text.len() - TAIL;
    while !text.is_char_boundary(from) {
        from += 1;
    }
    let left = from - head.len();
    format!("{head}\n[… {left} bytes left out …]\n{}", &text[from..])
}

/// The output without colors and other orders to the terminal. A line that was
/// written anew, such as a progress bar, is kept as it was last.
fn plain(output: &str) -> String {
    let mut text = String::new();
    let mut line = String::new();
    let mut is_anew = false;
    let mut chars = output.chars().peekable();
    while let Some(char) = chars.next() {
        match char {
            '\n' => {
                text += line.trim_end();
                text.push('\n');
                line.clear();
                is_anew = false;
            }
            '\r' => is_anew = true,
            '\u{8}' => drop(line.pop()),
            '\u{1b}' => match chars.next() {
                // To a column, which is nearly always the first.
                Some('[') if chars.find(|it| ('@'..='~').contains(it)) == Some('G') => {
                    is_anew = true;
                }
                Some(']' | 'P' | 'X' | '^' | '_') => {
                    while let Some(char) = chars.next() {
                        if char == '\u{7}' || char == '\u{1b}' && chars.next_if_eq(&'\\').is_some()
                        {
                            break;
                        }
                    }
                }
                Some(' '..='/') => drop(chars.find(|it| !(' '..='/').contains(it))),
                _ => {}
            },
            char if char.is_control() && char != '\t' => {}
            char => {
                if std::mem::take(&mut is_anew) {
                    line.clear();
                }
                line.push(char);
            }
        }
    }
    text += line.trim_end();
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn orders_to_the_terminal_are_left_out() {
        for (output, text) in [
            ("a\r\nb\r\r\nc", "a\nb\nc"),
            ("\u{1b}[1;32mVITE\u{1b}[0m ready\u{1b}[K\n", "VITE ready\n"),
            ("\u{1b}]0;title\u{7}x\u{1b}]8;;http://a\u{1b}\\y", "xy"),
            ("10%\r50%\r100%\r\nok", "100%\nok"),
            ("|\u{1b}[1G\u{1b}[0K/\u{1b}[1G\u{1b}[0Kdone", "done"),
            ("ab\u{8}c\u{1b}(B\u{1b}7d\te\u{7}", "acd\te"),
            ("cut \u{1b}[3", "cut"),
            ("é → ✓", "é → ✓"),
        ] {
            assert_eq!(plain(output), text, "{output:?}");
        }
    }

    #[test]
    fn long_output_keeps_both_ends() {
        let text = format!("first{}last", "é".repeat(HEAD + TAIL));
        let short = shortened(&text);
        assert!(short.starts_with("first") && short.ends_with("last"));
        assert!(short.len() < HEAD + TAIL + 100);
        assert_eq!(shortened("all"), "all");
    }

    #[test]
    fn an_address_on_the_phone_is_known() {
        assert!(names_address("Local: http://localhost:5173/"));
        assert!(names_address("on http://0.0.0.0:8000"));
        assert!(!names_address("see https://vite.dev or localhost"));
    }
}
