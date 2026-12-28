//! Messages on the host's own Unix socket, one JSON object per line.
//!
//! These must never change, because a new version uses them to talk to an old
//! host that is still running. Only optional fields may be added.

use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "command", rename_all = "snake_case")]
pub enum Command {
    /// Dial the app on this port. The answer is a [`Status`].
    Attach {
        port: u16,
        secret: String,
    },
    Status,
    /// The answer comes before the host ends. The socket closes when it has.
    Shutdown,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct Status {
    pub protocol: u32,
    pub version: String,
    pub pid: u32,
    #[serde(default)]
    pub terminals: u32,
    #[serde(default)]
    pub agents: u32,
}

impl Status {
    /// Ending the host now would interrupt something.
    pub fn is_busy(&self) -> bool {
        self.terminals + self.agents > 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_wire_form_is_frozen() {
        let command = |c| serde_json::to_string(&c).unwrap();
        assert_eq!(
            command(Command::Attach {
                port: 5,
                secret: "s".into()
            }),
            r#"{"command":"attach","port":5,"secret":"s"}"#
        );
        assert_eq!(command(Command::Status), r#"{"command":"status"}"#);
        assert_eq!(command(Command::Shutdown), r#"{"command":"shutdown"}"#);
        assert_eq!(
            serde_json::from_str::<Status>(r#"{"protocol":1,"version":"a","pid":2,"new":3}"#)
                .unwrap(),
            Status {
                protocol: 1,
                version: "a".into(),
                pid: 2,
                terminals: 0,
                agents: 0
            }
        );
    }
}
