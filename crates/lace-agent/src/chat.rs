//! A conversation in a form that belongs to no provider.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Part {
    Text(String),
    /// `data` is Base64.
    Image {
        mime: String,
        data: String,
    },
    /// The number that the app gave the turn. No service sees it.
    Turn(u64),
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Message {
    User(Vec<Part>),
    Agent(Reply),
    Results(Vec<ToolResult>),
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
pub struct ToolCall {
    pub id: String,
    pub name: String,
    pub input: Value,
    /// What the model wrote instead of JSON.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub broken: Option<String>,
}

impl ToolCall {
    pub fn new(id: impl Into<String>, name: impl Into<String>, input: &str) -> Self {
        let parsed = match input.trim() {
            "" => Some(json!({})),
            input => serde_json::from_str(input).ok().filter(Value::is_object),
        };
        Self {
            id: id.into(),
            name: name.into(),
            broken: parsed.is_none().then(|| input.to_owned()),
            input: parsed.unwrap_or_else(|| json!({})),
        }
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
pub struct ToolResult {
    pub id: String,
    pub output: String,
    #[serde(default)]
    pub failed: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub image: Option<Image>,
}

/// `data` is Base64.
#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
pub struct Image {
    pub mime: String,
    pub data: String,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Default, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Stop {
    #[default]
    Done,
    /// The answer reached the limit of its length.
    Length,
    Refused,
}

/// An answer of a model.
#[derive(Serialize, Deserialize, Clone, PartialEq, Default, Debug)]
pub struct Reply {
    /// Service and model that wrote `raw`.
    pub author: String,
    pub text: String,
    pub calls: Vec<ToolCall>,
    /// The answer in the provider's own form. It contains signed reasoning
    /// that has to go back unchanged, but only to the same model.
    pub raw: Vec<Value>,
    #[serde(default)]
    pub stop: Stop,
    #[serde(default)]
    pub usage: Usage,
}

impl Reply {
    pub fn is_empty(&self) -> bool {
        self.text.is_empty() && self.calls.is_empty()
    }

    pub fn raw_for(&self, author: &str) -> Option<&[Value]> {
        (self.author == author && !self.raw.is_empty()).then_some(&self.raw)
    }
}

/// Tokens of one request. `input` is the whole conversation, cached or not.
#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Default, Debug)]
pub struct Usage {
    pub input: u64,
    pub output: u64,
}

#[derive(Clone, PartialEq, Debug)]
pub struct Tool {
    pub name: &'static str,
    pub description: &'static str,
    /// JSON schema.
    pub input: Value,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Default, Debug)]
pub struct Model {
    pub id: String,
    pub name: String,
    pub context: Option<u64>,
    pub max_output: Option<u64>,
    pub efforts: Vec<String>,
    /// Unknown for most services.
    pub images: Option<bool>,
    /// Claude only: the model decides by itself how much to think.
    #[serde(default)]
    pub adaptive: bool,
}

/// Everything that a model needs for its next answer.
pub struct Ask<'a> {
    pub model: &'a Model,
    pub system: &'a str,
    pub tools: &'a [Tool],
    pub history: &'a [Message],
    pub effort: Option<&'a str>,
}

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Delta<'a> {
    Text(&'a str),
    Thought(&'a str),
}
