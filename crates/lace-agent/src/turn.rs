//! One turn: the model answers and acts until it has nothing more to do.

use std::time::Duration;

use serde_json::json;
use tokio_util::sync::CancellationToken;

use crate::{
    chat::{Ask, Delta, Message, Model, Part, Reply, Stop, ToolResult, Usage},
    cut,
    http::{ApiError, Http, Reason},
    place::Project,
    prompt,
    tools::{self, Front, Memory},
    wire::Service,
};

/// Used when the service does not tell the size.
const USUAL_CONTEXT: u64 = 128_000;
const MAX_WAIT: Duration = Duration::from_secs(60);
/// Results of tools are cut to this before the conversation is summarized.
const MAX_OLD_OUTPUT: usize = 2_000;

const SUMMARY: &str = "Summary of the conversation so far:";
const SUMMARIZE: &str = "The conversation is getting too long. Do not go on with the task and do \
     not use tools now. Write a summary from which you can continue without the conversation: \
     what the user wants, in their own words where it matters; decisions and rules; what was \
     done, with paths and names; what was found out; what is still open, and the next step.";

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum End {
    Done,
    Length,
    Steps,
    Refused,
    Stopped,
}

impl End {
    /// The name in ACP.
    pub fn reason(self) -> &'static str {
        match self {
            Self::Done => "end_turn",
            Self::Length => "max_tokens",
            Self::Steps => "max_turn_requests",
            Self::Refused => "refusal",
            Self::Stopped => "cancelled",
        }
    }
}

pub struct Limits {
    /// Answers in one turn.
    pub steps: usize,
    /// Before the first repetition of a failed request. It doubles each time.
    pub wait: Duration,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            steps: 100,
            wait: Duration::from_secs(1),
        }
    }
}

pub struct Turn<'a, F> {
    pub http: &'a Http,
    pub service: &'a Service,
    pub model: &'a Model,
    pub effort: Option<&'a str>,
    pub project: &'a Project,
    pub front: &'a F,
    pub stopped: &'a CancellationToken,
    pub memory: &'a mut Memory,
    /// Ends with the message of the user.
    pub history: &'a mut Vec<Message>,
    pub limits: Limits,
}

/// An answer, or how far it came.
enum Answer {
    Whole(Reply),
    Stopped(String),
    Failed(String, ApiError),
}

impl<F: Front> Turn<'_, F> {
    pub async fn run(mut self) -> Result<End, ApiError> {
        for _ in 0..self.limits.steps {
            let size = self.model.context.unwrap_or(USUAL_CONTEXT);
            if self.memory.used > size / 5 * 4
                && self.history.len() > 2
                && !self.compact(true).await?
            {
                return Ok(End::Stopped);
            }
            let mut was_compacted = false;
            let reply = loop {
                self.memory.answers += 1;
                match self.ask(self.history, true).await {
                    Answer::Whole(reply) => break reply,
                    Answer::Stopped(text) => {
                        self.keep_part(text);
                        return Ok(End::Stopped);
                    }
                    Answer::Failed(_, error)
                        if error.reason == Reason::TooLong
                            && !was_compacted
                            && self.history.len() > 2 =>
                    {
                        was_compacted = true;
                        if !self.compact(true).await? {
                            return Ok(End::Stopped);
                        }
                    }
                    // Few services tell before whether a model can see.
                    Answer::Failed(text, error)
                        if error.reason == Reason::Other
                            && !error.can_retry
                            && text.is_empty()
                            && drop_images(self.history) =>
                    {
                        self.memory.blind = Some(self.model.id.clone());
                        self.front.rewritten(self.history);
                    }
                    Answer::Failed(text, error) => {
                        self.keep_part(text);
                        return Err(error);
                    }
                }
            };
            self.memory.used = reply.usage.input + reply.usage.output;
            self.count(reply.usage, self.memory.used);
            let end = match reply.stop {
                Stop::Done => End::Done,
                Stop::Length => End::Length,
                Stop::Refused => End::Refused,
            };
            let calls = reply.calls.clone();
            if !reply.is_empty() {
                self.keep(Message::Agent(reply));
            }
            if calls.is_empty() {
                return Ok(end);
            }

            let mut results = Vec::new();
            let mut is_stopped = false;
            for (index, call) in calls.iter().enumerate() {
                // Every call needs a result, or the services refuse the conversation.
                if is_stopped {
                    results.push(ToolResult {
                        id: call.id.clone(),
                        output: tools::STOPPED.into(),
                        failed: true,
                        image: None,
                    });
                    continue;
                }
                let id = format!("{}-{index}", self.memory.answers);
                let result;
                (result, is_stopped) = tools::run(
                    self.http,
                    self.project,
                    self.memory,
                    self.front,
                    self.stopped,
                    &id,
                    call,
                )
                .await;
                results.push(result);
            }
            let mut results = Message::Results(results);
            if self.is_blind() {
                drop_images(std::slice::from_mut(&mut results));
            }
            self.keep(results);
            if is_stopped {
                return Ok(End::Stopped);
            }
        }
        Ok(End::Steps)
    }

    fn is_blind(&self) -> bool {
        self.model.images == Some(false) || self.memory.blind.as_ref() == Some(&self.model.id)
    }

    /// Only summarizes, because the user asked for it.
    pub async fn summarize(mut self) -> Result<End, ApiError> {
        if self.history.len() < 2 {
            self.notice("There is nothing to summarize yet.", "");
            return Ok(End::Done);
        }
        self.memory.answers += 1;
        Ok(if self.compact(false).await? {
            End::Done
        } else {
            End::Stopped
        })
    }

    /// Tells what a request cost, and how full the model is now. A size of
    /// zero is an unknown one.
    fn count(&self, usage: Usage, used: u64) {
        if usage == Usage::default() {
            return;
        }
        self.front.update(json!({
            "sessionUpdate": "usage_update",
            "used": used,
            "size": self.model.context.unwrap_or(0),
            "_meta": {"lace": {"input": usage.input, "output": usage.output}},
        }));
    }

    fn keep(&mut self, message: Message) {
        self.front.kept(&message);
        self.history.push(message);
    }

    /// What the user has read stays in the conversation.
    fn keep_part(&mut self, text: String) {
        if !text.is_empty() {
            self.keep(Message::Agent(Reply {
                text,
                ..Reply::default()
            }));
        }
    }

    /// Asks the model, and again when the service was only busy.
    async fn ask(&self, history: &[Message], is_shown: bool) -> Answer {
        let mode = self.front.mode();
        let system = prompt::system(self.project, mode, &self.memory.skills);
        let tools = tools::list(
            mode,
            self.front.can_question(),
            self.front.can_browse(),
            !self.memory.skills.is_empty(),
        );
        let ask = Ask {
            model: self.model,
            system: &system,
            tools: &tools,
            history,
            effort: self.effort,
        };
        let id = self.memory.answers;
        let mut wait = self.limits.wait;
        for attempt in 1.. {
            let mut text = String::new();
            let mut show = |delta: Delta| {
                let (kind, part) = match delta {
                    Delta::Text(part) => {
                        text += part;
                        ("agent_message_chunk", part)
                    }
                    Delta::Thought(part) => ("agent_thought_chunk", part),
                };
                if is_shown {
                    self.front.update(json!({
                        "sessionUpdate": kind,
                        "messageId": format!("{id}-{attempt}-{kind}"),
                        "content": {"type": "text", "text": part},
                    }));
                }
            };
            let answer = tokio::select! {
                biased;
                () = self.stopped.cancelled() => None,
                answer = self.service.ask(self.http, &ask, &mut show) => Some(answer),
            };
            let error = match answer {
                None => return Answer::Stopped(text),
                Some(Ok(reply)) => return Answer::Whole(reply),
                Some(Err(error)) => error,
            };
            if !error.can_retry || attempt == 4 || !text.is_empty() {
                return Answer::Failed(text, error);
            }
            let pause = error.retry_after.unwrap_or(wait).min(MAX_WAIT);
            wait *= 2;
            self.notice("The service did not answer. Trying again.", &error.message);
            tokio::select! {
                () = self.stopped.cancelled() => return Answer::Stopped(text),
                () = tokio::time::sleep(pause) => {}
            }
        }
        unreachable!("the last attempt returns")
    }

    fn notice(&self, title: &str, description: &str) {
        self.front.update(json!({
            "sessionUpdate": "notice",
            "severity": "info",
            "title": title,
            "description": description,
        }));
    }

    /// Puts a summary in the place of the conversation. In a turn, the message
    /// that is being worked on stays. Returns false when the user stopped it.
    async fn compact(&mut self, is_in_turn: bool) -> Result<bool, ApiError> {
        self.notice(
            if is_in_turn {
                "The conversation is long. The agent summarizes it."
            } else {
                "The agent summarizes the conversation."
            },
            "The agent goes on with the summary. You can still read everything here.",
        );
        let mut old = self.history.clone();
        drop_images(&mut old);
        for message in &mut old {
            if let Message::Results(results) = message {
                for result in results {
                    if result.output.len() > MAX_OLD_OUTPUT {
                        result.output = format!("{}…", cut(&result.output, MAX_OLD_OUTPUT));
                    }
                }
            }
        }
        old.push(Message::User(vec![Part::Text(SUMMARIZE.into())]));
        let summary = match self.ask(&old, false).await {
            Answer::Whole(reply) => {
                self.count(reply.usage, reply.usage.output);
                reply.text
            }
            Answer::Stopped(_) => return Ok(false),
            Answer::Failed(_, error) => return Err(error),
        };
        if summary.trim().is_empty() {
            return Err(ApiError::new(
                "The conversation is too long, and the model gave no summary. Start a new one.",
            ));
        }
        let mut text = format!("{SUMMARY}\n\n{summary}");
        let mut latest = None;
        if is_in_turn {
            text += "\n\nThe latest message of the user follows, word for word. Go on from where \
                     the summary ends.";
            latest = self.history.iter().rev().find_map(|message| match message {
                Message::User(parts) => Some(parts.clone()),
                _ => None,
            });
        }
        let mut parts = vec![Part::Text(text)];
        // An earlier summary is part of the new one. Without its number, nobody
        // can go back to a message whose conversation is gone.
        parts.extend(latest.into_iter().flatten().filter(|part| match part {
            Part::Text(text) => !text.starts_with(SUMMARY),
            Part::Image { .. } => true,
            Part::Turn(_) => false,
        }));
        *self.history = vec![Message::User(parts)];
        self.memory.forget();
        self.front.rewritten(self.history);
        Ok(true)
    }
}

/// Leaves out the pictures that tools have made. Those of the user stay.
fn drop_images(history: &mut [Message]) -> bool {
    let mut has_changed = false;
    for message in history {
        let Message::Results(results) = message else {
            continue;
        };
        for result in results {
            if result.image.take().is_some() {
                result.output += "\n\n[The picture was left out.]";
                has_changed = true;
            }
        }
    }
    has_changed
}

/// The text of a message, for titles and lists.
pub fn plain(parts: &[Part]) -> String {
    let texts = parts.iter().filter_map(|part| match part {
        Part::Text(text) => Some(text.as_str()),
        Part::Image { .. } | Part::Turn(_) => None,
    });
    texts.collect::<Vec<_>>().join("\n")
}
