use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

use crate::WirePath;
use crate::control::Status;

/// Ties a method name to its types.
pub trait Method {
    const NAME: &'static str;
    type Params: Serialize + DeserializeOwned + Send;
    type Output: Serialize + DeserializeOwned + Send;
}

macro_rules! methods {
    ($($(#[$doc:meta])* $method:ident = $name:literal ($params:ty) -> $output:ty;)*) => {$(
        $(#[$doc])*
        pub struct $method;
        impl Method for $method {
            const NAME: &'static str = $name;
            type Params = $params;
            type Output = $output;
        }
    )*};
}

/// For methods without parameters or without a result.
#[derive(Serialize, Deserialize, Clone, Copy, Default, PartialEq, Eq, Debug)]
pub struct Empty {}

methods! {
    HostInfo = "host.info" (Empty) -> HostInfoResult;
    HostPing = "host.ping" (Empty) -> Empty;
    /// Ends the host with its terminals and agents.
    HostShutdown = "host.shutdown" (Empty) -> Empty;
    /// Ends the older host named in [`HostInfoResult::outdated`] and takes its place.
    HostReplace = "host.replace" (Empty) -> Empty;
    FsList = "fs.list" (FsListParams) -> FsListResult;
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct HostInfoResult {
    pub version: String,
    pub pid: u32,
    pub home: WirePath,
    /// An older host that still has work and speaks another protocol. Until
    /// `host.replace`, every other method fails with `host_outdated`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub outdated: Option<Status>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsListParams {
    /// Absolute, or starting with `~`.
    pub path: WirePath,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsListResult {
    /// The absolute path that was listed. Symlinks are kept.
    pub path: WirePath,
    /// Folders first, then by name without case.
    pub entries: Vec<Entry>,
    /// There were more entries than the host sends.
    #[serde(default)]
    pub truncated: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct Entry {
    pub name: WirePath,
    /// What the entry is after following a symlink.
    pub kind: EntryKind,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub symlink: bool,
    #[serde(default)]
    pub size: u64,
    /// Milliseconds since 1970.
    #[serde(default)]
    pub modified: i64,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum EntryKind {
    Folder,
    File,
    /// Sockets, devices, and broken symlinks.
    Other,
}
