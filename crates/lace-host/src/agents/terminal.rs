use std::path::Path;

use serde_json::{Value, json};

use super::session::Session;
use crate::terminals::Terminals;

/// Runs something in a terminal that the user sees too. The host does this
/// itself, so it also works while the app is closed.
pub const TERMINAL: &str = "_lace/terminal";

/// An agent reaches only the terminals that it started in the same session.
pub async fn answer(
    terminals: &Terminals,
    home: &Path,
    session: &Session,
    params: &Value,
) -> Value {
    let owner = &*session.id;
    let result = match params["action"].as_str() {
        Some("start") => {
            let command = params["command"].as_str().unwrap_or_default();
            terminals
                .run(home, &session.folder, command, owner)
                .map(|ran| {
                    if let Some(old) = &ran.replaced {
                        session.on_terminal(old, true);
                    }
                    if !ran.already {
                        session.on_terminal(&ran.id, false);
                    }
                    json!({"terminal": ran.id, "already": ran.already})
                })
        }
        Some("read") => {
            let offset = params["offset"].as_u64().unwrap_or(0);
            terminals.read(id(params), owner, offset).map(|part| {
                json!({
                    "output": String::from_utf8_lossy(&part.output),
                    "start": part.start,
                    "offset": part.end,
                    "exit": part.exit,
                })
            })
        }
        Some("stop") => terminals.stop(id(params), owner).await.map(|()| {
            session.on_terminal(id(params), true);
            json!({})
        }),
        _ => return json!({"error": "There is no such action."}),
    };
    result.unwrap_or_else(|error| json!({"error": error.message}))
}

fn id(params: &Value) -> &str {
    params["terminal"].as_str().unwrap_or_default()
}
