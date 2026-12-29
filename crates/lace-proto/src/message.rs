use std::fmt;
use std::io;

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Serialize, Deserialize, Debug)]
pub struct Request {
    pub method: String,
    #[serde(default)]
    pub params: Value,
    /// Input frames follow.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub input: bool,
}

#[derive(Serialize, Deserialize, Debug)]
pub struct Event {
    pub event: String,
    #[serde(default)]
    pub data: Value,
}

#[derive(Serialize, Deserialize, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Response {
    Ok(Value),
    Error(RpcError),
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum ErrorCode {
    NotFound,
    Exists,
    Conflict,
    PermissionDenied,
    NoSpace,
    NotADirectory,
    /// A folder, a socket, or a device where a file is needed.
    NotAFile,
    NotEmpty,
    TooLarge,
    Untrusted,
    Unsupported,
    Cancelled,
    ToolMissing,
    /// The folder does not allow a temporary file, so a safe save is impossible.
    FolderReadOnly,
    /// A folder cannot be moved or copied into itself.
    InsideItself,
    /// A regular expression has a mistake. The message says which.
    BadPattern,
    /// An extension cannot be used. The message says why, for the user to read.
    BadExtension,
    /// Git refused. The message is what Git printed, for the user to read.
    GitFailed,
    /// Git wanted to ask for a password, a passphrase, or trust in a server.
    CredentialsNeeded,
    /// An agent refused. The message is its own, for the user to read.
    AgentFailed,
    /// An older host is still running. See `host.replace`.
    HostOutdated,
    /// The connection ended before the answer arrived. Never sent.
    Disconnected,
    #[serde(other)]
    Internal,
}

/// `message` is for logs. The app writes the text the user sees.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct RpcError {
    pub code: ErrorCode,
    pub message: String,
}

impl RpcError {
    pub fn new(code: ErrorCode, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }
}

impl fmt::Display for RpcError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:?}: {}", self.code, self.message)
    }
}

impl std::error::Error for RpcError {}

impl From<io::Error> for RpcError {
    fn from(error: io::Error) -> Self {
        let code = match error.kind() {
            io::ErrorKind::NotFound => ErrorCode::NotFound,
            io::ErrorKind::AlreadyExists => ErrorCode::Exists,
            io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                ErrorCode::PermissionDenied
            }
            io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => ErrorCode::NoSpace,
            io::ErrorKind::NotADirectory => ErrorCode::NotADirectory,
            io::ErrorKind::IsADirectory => ErrorCode::NotAFile,
            io::ErrorKind::DirectoryNotEmpty => ErrorCode::NotEmpty,
            _ => ErrorCode::Internal,
        };
        Self::new(code, error.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unknown_codes_and_fields_are_accepted() {
        let error: RpcError =
            serde_json::from_str(r#"{"code":"from_the_future","message":"m","details":1}"#)
                .unwrap();
        assert_eq!(error.code, ErrorCode::Internal);
        let request: Request = serde_json::from_str(r#"{"method":"host.ping","x":1}"#).unwrap();
        assert!(request.params.is_null());
    }
}
