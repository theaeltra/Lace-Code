//! The Chat Completions format, which Gemini and most other services offer.

use serde_json::{Map, Value, json};

use super::{Reader, add_text, data_url};
use crate::{
    chat::{Ask, Delta, Image, Message, Part, Reply, Stop, ToolCall},
    http::ApiError,
};

pub fn request(ask: &Ask, author: &str) -> Value {
    let mut messages = vec![json!({"role": "system", "content": ask.system})];
    for message in ask.history {
        match message {
            Message::User(parts) => messages.push(json!({
                "role": "user",
                "content": match parts.as_slice() {
                    // Some services take only plain text.
                    [Part::Text(text)] | [Part::Turn(_), Part::Text(text)] => text.as_str().into(),
                    parts => parts.iter().filter_map(part).collect::<Value>(),
                },
            })),
            Message::Agent(reply) => match reply.raw_for(author) {
                Some(raw) => messages.extend_from_slice(raw),
                None if reply.is_empty() => {}
                None => messages.push(rebuilt(reply)),
            },
            Message::Results(results) => {
                messages.extend(results.iter().map(|result| {
                    json!({
                        "role": "tool",
                        "tool_call_id": result.id,
                        "content": result.output,
                    })
                }));
                // Results hold only text here, and nothing may stand between them.
                let images = results.iter().filter_map(|result| result.image.as_ref());
                let mut content: Vec<Value> = images
                    .map(|Image { mime, data }| {
                        json!({"type": "image_url", "image_url": {"url": data_url(mime, data)}})
                    })
                    .collect();
                if !content.is_empty() {
                    let about = "The picture that the tool made.";
                    content.insert(0, json!({"type": "text", "text": about}));
                    messages.push(json!({"role": "user", "content": content}));
                }
            }
        }
    }
    let mut body = json!({
        "model": ask.model.id,
        "stream": true,
        "stream_options": {"include_usage": true},
        "messages": messages,
    });
    if !ask.tools.is_empty() {
        body["tools"] = ask
            .tools
            .iter()
            .map(|tool| {
                json!({
                    "type": "function",
                    "function": {
                        "name": tool.name,
                        "description": tool.description,
                        "parameters": tool.input,
                    },
                })
            })
            .collect();
    }
    if let Some(effort) = ask.effort {
        body["reasoning_effort"] = effort.into();
    }
    body
}

fn part(part: &Part) -> Option<Value> {
    match part {
        Part::Text(text) => Some(json!({"type": "text", "text": text})),
        Part::Image { mime, data } => {
            Some(json!({"type": "image_url", "image_url": {"url": data_url(mime, data)}}))
        }
        Part::Turn(_) => None,
    }
}

fn rebuilt(reply: &Reply) -> Value {
    let mut message = json!({"role": "assistant", "content": reply.text});
    if !reply.calls.is_empty() {
        message["tool_calls"] = reply
            .calls
            .iter()
            .map(|call| {
                json!({
                    "id": call.id,
                    "type": "function",
                    "function": {"name": call.name, "arguments": call.input.to_string()},
                })
            })
            .collect();
    }
    message
}

#[derive(Default)]
pub struct Completions {
    reply: Reply,
    thought: String,
    /// Fields of the answer that only its own service understands.
    others: Map<String, Value>,
    calls: Vec<(u64, Value)>,
    is_over: bool,
}

impl Completions {
    fn call(&mut self, delta: &Value) {
        let index = delta["index"].as_u64().unwrap_or(0);
        let id = delta["id"].as_str().filter(|id| !id.is_empty());
        // Gemini has sent several calls with the same index.
        let known = self.calls.iter().rposition(|(known, call)| {
            *known == index && id.is_none_or(|id| call["id"].as_str().is_none_or(|own| own == id))
        });
        let call = match known {
            Some(known) => &mut self.calls[known].1,
            None => {
                self.calls
                    .push((index, json!({"type": "function", "function": {}})));
                &mut self.calls.last_mut().expect("just added").1
            }
        };
        for (name, value) in delta.as_object().into_iter().flatten() {
            match name.as_str() {
                "index" => {}
                "function" => {
                    if let Some(name) = value["name"].as_str().filter(|name| !name.is_empty()) {
                        call["function"]["name"] = name.into();
                    }
                    match &value["arguments"] {
                        Value::String(part) => add_text(&mut call["function"]["arguments"], part),
                        Value::Null => {}
                        whole => call["function"]["arguments"] = whole.to_string().into(),
                    }
                }
                _ if value.is_null() => {}
                _ => call[name.as_str()] = value.clone(),
            }
        }
    }
}

impl Reader for Completions {
    fn take(&mut self, event: &Value, show: &mut dyn FnMut(Delta)) -> Result<(), ApiError> {
        if event.get("error").is_some_and(|error| !error.is_null()) {
            return Err(ApiError::read(event));
        }
        if let Some(input) = event["usage"]["prompt_tokens"].as_u64() {
            self.reply.usage.input = input;
            self.reply.usage.output = event["usage"]["completion_tokens"].as_u64().unwrap_or(0);
        }
        let choice = &event["choices"][0];
        let thought = choice["delta"]["reasoning_content"]
            .as_str()
            .or_else(|| choice["delta"]["reasoning"].as_str());
        for (name, value) in choice["delta"].as_object().into_iter().flatten() {
            match (name.as_str(), value) {
                ("content", Value::String(text)) if !text.is_empty() => {
                    self.reply.text.push_str(text);
                    show(Delta::Text(text));
                }
                ("tool_calls", Value::Array(calls)) => {
                    calls.iter().for_each(|call| self.call(call))
                }
                ("role" | "content" | "tool_calls" | "reasoning_content" | "reasoning", _)
                | (_, Value::Null) => {}
                (_, Value::Array(more)) => {
                    match self.others.entry(name).or_insert_with(|| json!([])) {
                        Value::Array(known) => known.extend_from_slice(more),
                        other => *other = value.clone(),
                    }
                }
                _ => {
                    self.others.insert(name.clone(), value.clone());
                }
            }
        }
        if let Some(thought) = thought.filter(|thought| !thought.is_empty()) {
            self.thought.push_str(thought);
            show(Delta::Thought(thought));
        }
        if let Some(reason) = choice["finish_reason"].as_str() {
            self.is_over = true;
            self.reply.stop = match reason {
                "length" => Stop::Length,
                "content_filter" => Stop::Refused,
                _ => Stop::Done,
            };
        }
        Ok(())
    }

    fn is_over(&self) -> bool {
        self.is_over
    }

    /// The token counts follow the end of the answer.
    fn waits_for_end(&self) -> bool {
        true
    }

    fn finish(self: Box<Self>) -> Reply {
        let mut reply = self.reply;
        let mut calls = Vec::new();
        for (number, (_, mut call)) in self.calls.into_iter().enumerate() {
            if call["id"].as_str().is_none_or(str::is_empty) {
                call["id"] = format!("call_{number}").into();
            }
            let text = |value: &Value| value.as_str().unwrap_or_default().to_owned();
            let read = ToolCall::new(
                text(&call["id"]),
                text(&call["function"]["name"]),
                &text(&call["function"]["arguments"]),
            );
            if read.broken.is_some()
                || call["function"]["arguments"]
                    .as_str()
                    .is_none_or(str::is_empty)
            {
                call["function"]["arguments"] = "{}".into();
            }
            reply.calls.push(read);
            calls.push(call);
        }
        if reply.is_empty() {
            return reply;
        }
        let mut message = Value::Object(self.others);
        message["role"] = "assistant".into();
        message["content"] = reply.text.as_str().into();
        if !calls.is_empty() {
            message["tool_calls"] = calls.into();
            // DeepSeek refuses the results of its calls without it.
            if !self.thought.is_empty() {
                message["reasoning_content"] = self.thought.into();
            }
        }
        reply.raw.push(message);
        reply
    }
}
