use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::control::Status;
use crate::{RpcError, WirePath};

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
    FsList = "fs.list" (PathParams) -> FsListResult;
    FsStat = "fs.stat" (FsStatParams) -> FsStatResult;
    /// Sends the content as output.
    FsRead = "fs.read" (FsReadParams) -> FsReadResult;
    /// Takes the content as input. Replaces the file in one step.
    FsWrite = "fs.write" (FsWriteParams) -> FsWriteResult;
    /// A new empty file. Creates missing parent folders.
    FsCreate = "fs.create" (PathParams) -> Empty;
    /// A new folder. Creates missing parent folders.
    FsMkdir = "fs.mkdir" (PathParams) -> Empty;
    FsRename = "fs.rename" (FsMoveParams) -> FsMoveResult;
    FsCopy = "fs.copy" (FsMoveParams) -> FsMoveResult;
    FsTrash = "fs.trash" (PathParams) -> FsTrashResult;
    /// Puts a trashed item back where it was.
    FsRestore = "fs.restore" (FsRestoreParams) -> PathResult;
    /// Sends files and folders as a ZIP file.
    FsArchive = "fs.archive" (FsArchiveParams) -> FsArchiveResult;
    /// A new private folder to receive an import in. Moving the finished import
    /// to its place is one step, so half of it is never in the project. The host
    /// removes the folder when the connection ends.
    FsStage = "fs.stage" (Empty) -> PathResult;
    /// Deletes a folder from `fs.stage` with what is left in it.
    FsUnstage = "fs.unstage" (PathParams) -> Empty;
    /// Replaces the set of folders this connection watches.
    WatchSet = "watch.set" (WatchSetParams) -> WatchSetResult;
    /// Finds files by a few letters of their path. The best match comes first.
    FindFiles = "find.files" (FindFilesParams) -> FindFilesResult;
    /// Finds text in the files of a project. The output has one [`FoundText`]
    /// as JSON per line, in no order.
    FindText = "find.text" (FindTextParams) -> FindTextResult;
    /// Replaces matches that a search has found. A file that has changed since
    /// then is left alone.
    FindReplace = "find.replace" (FindReplaceParams) -> FindReplaceResult;
    /// Puts back what `find.replace` has changed.
    FindUndo = "find.undo" (FindUndoParams) -> FindUndoResult;
    /// The state of the repository that contains a folder.
    GitStatus = "git.status" (GitFolder) -> GitStatusResult;
    /// The output is the file as it is in the last commit or in the index.
    GitContent = "git.content" (GitContentParams) -> GitContentResult;
    GitStage = "git.stage" (GitPathsParams) -> Empty;
    GitUnstage = "git.unstage" (GitPathsParams) -> Empty;
    /// Puts the input into the index as the content of a file.
    GitStageContent = "git.stage_content" (GitStageContentParams) -> Empty;
    /// Brings files back to their staged version, by way of the trash.
    GitDiscard = "git.discard" (GitPathsParams) -> GitDiscardResult;
    GitCommit = "git.commit" (GitCommitParams) -> Empty;
    GitBranches = "git.branches" (GitFolder) -> GitBranchesResult;
    GitSwitch = "git.switch" (GitSwitchParams) -> Empty;
    /// The output is what Git prints about its progress.
    GitRun = "git.run" (GitRunParams) -> Empty;
    /// Clones into a new folder. The output is Git's progress.
    GitClone = "git.clone" (GitCloneParams) -> PathResult;
    /// Starts the user's shell in a new terminal.
    PtyOpen = "pty.open" (PtyOpenParams) -> PtyOpenResult;
    /// Takes keystrokes as input. The output starts with a [`PtyHeader`], then
    /// sends what the terminal prints until the end named in the result.
    PtyAttach = "pty.attach" (PtyAttachParams) -> PtyAttachResult;
    PtyResize = "pty.resize" (PtyResizeParams) -> Empty;
    /// Ends the programs of a terminal and forgets it.
    PtyClose = "pty.close" (PtyParams) -> Empty;
    PtyList = "pty.list" (Empty) -> PtyListResult;
    /// Begins a session with an agent. Answers at once, the events tell the
    /// rest. Only for a folder the user trusts.
    AgentOpen = "agent.open" (AgentOpenParams) -> AgentId;
    /// Starts the agent again for a session that has stopped or failed.
    AgentResume = "agent.resume" (AgentId) -> Empty;
    /// Signs in with a method of the agent, then starts the session again.
    AgentAuthenticate = "agent.authenticate" (AgentAuthenticateParams) -> Empty;
    /// The events of a session, as JSON lines, until it is deleted.
    AgentAttach = "agent.attach" (AgentAttachParams) -> AgentAttachResult;
    AgentPrompt = "agent.prompt" (AgentPromptParams) -> Empty;
    /// Asks the agent to end its turn, and ends the agent if it does not.
    AgentCancel = "agent.cancel" (AgentId) -> Empty;
    /// Answers a `request` event.
    AgentAnswer = "agent.answer" (AgentAnswerParams) -> Empty;
    AgentSetOption = "agent.set_option" (AgentSetOptionParams) -> Empty;
    AgentRewind = "agent.rewind" (AgentRewindParams) -> Empty;
    /// Sends the content that a file had before a turn.
    AgentOriginal = "agent.original" (AgentOriginalParams) -> Empty;
    /// Gives files the content from before a turn.
    AgentRevert = "agent.revert" (AgentRevertParams) -> AgentRevertResult;
    AgentStop = "agent.stop" (AgentId) -> Empty;
    /// Stops a session and removes what is stored of it.
    AgentDelete = "agent.delete" (AgentId) -> Empty;
    AgentList = "agent.list" (AgentListParams) -> AgentListResult;
    CopilotState = "copilot.state" (Empty) -> CopilotStateResult;
    /// Downloads the engine of GitHub Copilot. The output is [`CopilotProgress`],
    /// one per line.
    CopilotInstall = "copilot.install" (Empty) -> CopilotStateResult;
    CopilotRemove = "copilot.remove" (Empty) -> CopilotStateResult;
    /// Which of these programs are installed.
    LspFind = "lsp.find" (LspFindParams) -> LspFindResult;
    /// Runs a language server until it ends. Input and output are its
    /// messages, one JSON object per line.
    LspRun = "lsp.run" (LspRunParams) -> LspRunResult;
    /// Ends the language servers of this connection after a time.
    LspRest = "lsp.rest" (LspRestParams) -> Empty;
    /// The installed extensions with a program, and what runs them.
    PluginList = "plugin.list" (Empty) -> PluginListResult;
    /// Installs a `.vsix` file, which is the input.
    PluginInstall = "plugin.install" (Empty) -> PluginEntry;
    /// Uses an extension from the folder it is written in.
    PluginLink = "plugin.link" (PathParams) -> PluginEntry;
    /// Installs an extension from a Git repository. The output is progress.
    PluginClone = "plugin.clone" (PluginCloneParams) -> PluginEntry;
    PluginRemove = "plugin.remove" (PluginRemoveParams) -> Empty;
    /// The servers that the user's SSH configuration names.
    SshHosts = "ssh.hosts" (Empty) -> SshHostsResult;
    /// Runs a script on a server, which can reach a port of the app from there.
    /// Lasts until the connection to the server ends. The output has one
    /// [`SshReport`] as JSON per line, the input one [`SshAnswer`].
    SshRun = "ssh.run" (SshRunParams) -> SshRunResult;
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
pub struct PathParams {
    /// Absolute, or starting with `~`.
    pub path: WirePath,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PathResult {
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

/// Identifies the content of a file. Times are left out, because two writes can
/// share one and a touched file has not changed.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct Version {
    pub size: u64,
    /// SHA-256 in hex.
    pub hash: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsStatParams {
    pub path: WirePath,
    /// Also read the file for its version.
    #[serde(default)]
    pub version: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsStatResult {
    /// Absolute, with symlinks kept.
    pub path: WirePath,
    pub kind: EntryKind,
    pub size: u64,
    /// Milliseconds since 1970.
    pub modified: i64,
    pub writable: bool,
    /// Only for files, and only when asked for.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<Version>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsReadParams {
    pub path: WirePath,
    /// Larger files fail with `too_large`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub limit: Option<u64>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsReadResult {
    /// Absolute, with symlinks kept.
    pub path: WirePath,
    /// Of exactly the bytes that were sent.
    pub version: Version,
    pub writable: bool,
}

/// What must be on disk for a write to go ahead.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Expected {
    Version(Version),
    /// No file. Fails with `exists`.
    Absent,
    /// Only after the user chose to overwrite.
    Any,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsWriteParams {
    pub path: WirePath,
    pub expected: Expected,
    /// Write into the existing file. A failure can leave half of it, so only
    /// after `folder_read_only` and with the user's consent.
    #[serde(default)]
    pub direct: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsWriteResult {
    pub version: Version,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsMoveParams {
    pub from: WirePath,
    /// The new path itself, not the folder it goes into.
    pub to: WirePath,
    #[serde(default)]
    pub on_conflict: OnConflict,
}

#[derive(Serialize, Deserialize, Clone, Copy, Default, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum OnConflict {
    #[default]
    Fail,
    /// Moves what is there to the trash first.
    Replace,
    /// Picks a free name, such as `a copy.txt`.
    KeepBoth,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsMoveResult {
    /// Differs from the requested path after `keep_both`.
    pub path: WirePath,
    /// The trash id of what was there before.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub replaced: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsTrashResult {
    /// For `fs.restore`.
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsRestoreParams {
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsArchiveParams {
    /// Names in the archive are relative to the folder all of these share.
    pub paths: Vec<WirePath>,
    /// Leave out `.git` and what Git ignores.
    #[serde(default)]
    pub skip_ignored: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FsArchiveResult {
    pub files: u64,
    /// What could not be read, and sockets and the like.
    pub skipped: u64,
}

#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct WatchSetParams {
    /// Folders. What is deeper inside is not watched.
    pub paths: Vec<WirePath>,
}

#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct WatchSetResult {
    /// Folders that cannot be watched. The app checks these by itself.
    pub failed: Vec<WirePath>,
}

/// Data of the event `watch.changed`. It only means "check again".
#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct WatchChanged {
    pub paths: Vec<WirePath>,
    /// Changes were missed, so everything watched may differ.
    #[serde(default)]
    pub rescan: bool,
}

impl WatchChanged {
    pub const NAME: &'static str = "watch.changed";
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyOpenParams {
    pub folder: WirePath,
    pub rows: u16,
    pub columns: u16,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyOpenResult {
    /// Never used again, also not by a later host.
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyParams {
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyAttachParams {
    pub id: String,
    /// How many bytes of this terminal the app already has.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub offset: Option<u64>,
}

/// The first bytes `pty.attach` sends.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct PtyHeader {
    /// The offset of the first byte that follows. When it is above the one the
    /// app asked for, what lies between is lost.
    pub start: u64,
    /// Output before this offset reached an app earlier. Questions of programs
    /// in it were answered then, and must not be answered again.
    pub seen: u64,
}

impl PtyHeader {
    pub const LEN: usize = 16;

    pub fn encode(self) -> [u8; Self::LEN] {
        let mut bytes = [0; Self::LEN];
        bytes[..8].copy_from_slice(&self.start.to_le_bytes());
        bytes[8..].copy_from_slice(&self.seen.to_le_bytes());
        bytes
    }

    pub fn decode(bytes: [u8; Self::LEN]) -> Self {
        let number = |at: usize| {
            let mut part = [0; 8];
            part.copy_from_slice(&bytes[at..at + 8]);
            u64::from_le_bytes(part)
        };
        Self {
            start: number(0),
            seen: number(8),
        }
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
#[serde(tag = "end", rename_all = "snake_case")]
pub enum PtyAttachResult {
    /// The program ended, and all of its output was sent.
    Exited(PtyExit),
    /// The terminal was attached again elsewhere.
    Replaced,
    /// The app took no output for a while. The program goes on, and the app can
    /// attach again with its offset.
    Behind,
}

/// Both are missing when the end could not be observed.
#[derive(Serialize, Deserialize, Clone, Copy, Default, PartialEq, Eq, Debug)]
pub struct PtyExit {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signal: Option<i32>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyResizeParams {
    pub id: String,
    pub rows: u16,
    pub columns: u16,
}

#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct PtyListResult {
    /// In the order they were opened.
    pub terminals: Vec<PtyEntry>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PtyEntry {
    pub id: String,
    /// The folder it was opened in.
    pub folder: WirePath,
    /// The program in the foreground.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub process: Option<String>,
    /// Where that program is now.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub directory: Option<WirePath>,
    /// Something other than the shell runs in the foreground.
    #[serde(default)]
    pub busy: bool,
    /// What an agent runs in it, in the place of a shell.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub command: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit: Option<PtyExit>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentOpenParams {
    pub folder: WirePath,
    /// The program and its arguments, without a shell.
    pub command: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentId {
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentAuthenticateParams {
    pub id: String,
    pub method: String,
    /// The keys for the built-in agent. The host passes them on and keeps nothing.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub secret: Option<AgentSecret>,
}

/// Something that must not appear in a log.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
pub struct AgentSecret(pub Value);

impl std::fmt::Debug for AgentSecret {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("AgentSecret(..)")
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentAttachParams {
    pub id: String,
    /// The number of the last event the app has.
    #[serde(default)]
    pub after: u64,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(tag = "end", rename_all = "snake_case")]
pub enum AgentAttachResult {
    /// The session was deleted.
    Closed,
    /// The app took nothing for a while. It can attach again.
    Behind,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentPromptParams {
    pub id: String,
    /// Content blocks of the Agent Client Protocol.
    pub prompt: Vec<Value>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentAnswerParams {
    pub id: String,
    /// The number of the `request` event.
    pub request: u64,
    /// The result for the agent, as its protocol defines it.
    pub result: Value,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentSetOptionParams {
    pub id: String,
    pub option: String,
    pub value: Value,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentRewindParams {
    pub id: String,
    /// The number of the `prompt` event of the first message to forget.
    pub turn: u64,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentOriginalParams {
    pub id: String,
    /// The number of the `prompt` event.
    pub turn: u64,
    /// Relative to the folder of the session.
    pub path: WirePath,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentRevertParams {
    pub id: String,
    pub turn: u64,
    pub paths: Vec<WirePath>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentRevertResult {
    /// With the replaced content in the trash. A deleted file had none.
    pub reverted: Vec<Discarded>,
    /// Files that changed after the turn fail with `conflict`.
    pub failed: Vec<FailedFile>,
}

#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct AgentListParams {
    /// Only the sessions of this folder.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub folder: Option<WirePath>,
}

#[derive(Serialize, Deserialize, Clone, Default, PartialEq, Eq, Debug)]
pub struct AgentListResult {
    /// The newest first.
    pub sessions: Vec<AgentEntry>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct AgentEntry {
    pub id: String,
    pub folder: WirePath,
    pub command: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    pub state: AgentState,
    /// A turn is in progress.
    pub running: bool,
    /// Questions that wait for the user.
    pub waiting: u32,
    /// Milliseconds since 1970.
    pub created: i64,
    pub updated: i64,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum AgentState {
    Starting,
    Ready,
    Stopped,
    Failed,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindFilesParams {
    pub folder: WirePath,
    /// Letters in their order, with gaps allowed. Words separated by spaces must
    /// all match.
    pub query: String,
    pub limit: u32,
    /// Read the names again instead of using those of the last search.
    #[serde(default)]
    pub refresh: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindFilesResult {
    pub files: Vec<FoundFile>,
    /// All matches, including those above the limit.
    pub total: u32,
    /// The project has more files than the host reads.
    #[serde(default)]
    pub truncated: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FoundFile {
    /// Relative to the searched folder.
    pub path: WirePath,
    /// The matched letters as UTF-16 positions in the path. Empty for a name
    /// that is not UTF-8.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub matches: Vec<u32>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct TextQuery {
    pub text: String,
    #[serde(default)]
    pub match_case: bool,
    #[serde(default)]
    pub whole_word: bool,
    #[serde(default)]
    pub regex: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindTextParams {
    pub folder: WirePath,
    pub query: TextQuery,
    /// Patterns as in `.gitignore`, separated by commas. Empty means all files.
    #[serde(default)]
    pub include: String,
    #[serde(default)]
    pub exclude: String,
    /// Asks for the new text of each match.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub replacement: Option<String>,
    /// Files that the app searches by itself because they have unsaved text.
    /// Relative to the folder.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub skip: Vec<WirePath>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindTextResult {
    pub files: u32,
    pub matches: u32,
    /// There are more matches than the host lists.
    #[serde(default)]
    pub truncated: bool,
    /// Those of `skip` that belong to the searched files.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub skipped: Vec<WirePath>,
}

/// The matches in one file.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FoundText {
    /// Relative to the searched folder.
    pub path: WirePath,
    pub version: Version,
    pub matches: Vec<FoundMatch>,
}

/// Lines and columns start at 1. Columns count characters.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FoundMatch {
    pub line: u32,
    pub column: u32,
    pub end_line: u32,
    pub end_column: u32,
    /// The first line of the match, shortened around it.
    pub text: String,
    /// Where the match is in `text`, in UTF-16.
    pub start: u32,
    pub end: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub replacement: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindReplaceParams {
    pub folder: WirePath,
    pub query: TextQuery,
    pub replacement: String,
    pub files: Vec<ReplaceIn>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct ReplaceIn {
    pub path: WirePath,
    /// The version the search has seen.
    pub version: Version,
    /// Numbers of the matches in the file, from 0. Empty means all.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub matches: Vec<u32>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindReplaceResult {
    /// For `find.undo`. Missing when nothing was changed.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    pub files: u32,
    pub matches: u32,
    /// Files that were left as they were.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub failed: Vec<FailedFile>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FailedFile {
    /// Relative to the folder.
    pub path: WirePath,
    pub error: RpcError,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindUndoParams {
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct FindUndoResult {
    pub files: u32,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub failed: Vec<FailedFile>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitFolder {
    pub folder: WirePath,
}

/// Without `root` the folder is in no repository, and all else is empty.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Default, Debug)]
pub struct GitStatusResult {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub root: Option<WirePath>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub git_dir: Option<WirePath>,
    /// Missing when no branch is checked out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub branch: Option<String>,
    /// Missing before the first commit.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub commit: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub upstream: Option<String>,
    pub ahead: u32,
    pub behind: u32,
    /// What Git has begun and not finished, mostly because of conflicts.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub operation: Option<GitOperation>,
    /// The commit message Git suggests for the operation.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    pub entries: Vec<GitEntry>,
    pub truncated: bool,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum GitOperation {
    Merge,
    Rebase,
    CherryPick,
    Revert,
}

/// A changed file, with the letters of `git status`. A `.` means unchanged.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitEntry {
    /// Relative to the root of the repository, like all paths below.
    pub path: WirePath,
    /// The old name of a renamed file.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub original: Option<WirePath>,
    pub index: char,
    /// `?` is a file that Git does not know yet.
    pub worktree: char,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub conflict: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub submodule: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitContentParams {
    /// The root of the repository, here and in the params below.
    pub folder: WirePath,
    pub path: WirePath,
    pub from: GitSide,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum GitSide {
    Head,
    Index,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitContentResult {
    /// Git's name for this content.
    pub id: String,
}

/// An empty list means nothing, not everything.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitPathsParams {
    pub folder: WirePath,
    pub paths: Vec<WirePath>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitStageContentParams {
    pub folder: WirePath,
    pub path: WirePath,
    /// The id of the staged content that the input is based on. None when the
    /// file is not in the index.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expected: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitDiscardResult {
    pub discarded: Vec<Discarded>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct Discarded {
    pub path: WirePath,
    /// For `fs.restore`. Missing when the file had been deleted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitCommitParams {
    pub folder: WirePath,
    /// May be empty with `amend`, which then keeps the old message.
    pub message: String,
    #[serde(default)]
    pub amend: bool,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitBranchesResult {
    /// The most recently used ones first.
    pub branches: Vec<GitBranch>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitBranch {
    pub name: String,
    pub remote: bool,
    pub current: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub upstream: Option<String>,
    /// Of its last commit, in seconds since 1970.
    pub time: i64,
    pub subject: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitSwitchParams {
    pub folder: WirePath,
    pub branch: String,
    pub action: GitSwitchAction,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum GitSwitchAction {
    Switch,
    Create,
    /// Creates a local branch that follows a remote one.
    Track,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitRunParams {
    pub folder: WirePath,
    pub action: GitAction,
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum GitAction {
    Init,
    Fetch,
    /// As the user's settings say.
    Pull,
    PullMerge,
    PullRebase,
    Push,
    /// The first push of a branch.
    Publish,
    /// Gives up the operation in progress.
    Abort,
    Continue,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct GitCloneParams {
    pub url: String,
    /// The new folder itself.
    pub path: WirePath,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct LspFindParams {
    pub programs: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct LspFindResult {
    pub found: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct LspRunParams {
    pub folder: WirePath,
    /// The program and its arguments.
    pub command: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct LspRunResult {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signal: Option<i32>,
    /// It was ended by `lsp.rest`.
    pub rested: bool,
    /// What was wrong with its output.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub problem: Option<String>,
    /// The end of what it wrote to stderr.
    pub words: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct LspRestParams {
    /// `None` keeps the servers running.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub seconds: Option<u64>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct CopilotStateResult {
    /// Whether the engine exists for this system.
    pub supported: bool,
    pub installed: bool,
    /// How many bytes installing it downloads.
    pub download: u64,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct CopilotProgress {
    pub done: u64,
    pub total: u64,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PluginListResult {
    pub plugins: Vec<PluginEntry>,
    /// What Node has to start.
    pub program: WirePath,
    /// Where the program keeps what extensions store.
    pub storage: WirePath,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PluginEntry {
    /// `publisher.name` in lower case.
    pub id: String,
    pub version: String,
    pub folder: WirePath,
    /// Its folder belongs to the user. Removing it leaves the folder alone.
    pub linked: bool,
    /// Its `package.json`.
    pub manifest: Value,
    /// Its `package.nls.json`, which has the texts for `%name%`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub names: Option<Value>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PluginCloneParams {
    pub url: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct PluginRemoveParams {
    pub id: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct SshHostsResult {
    /// In the order of the file. Patterns are left out.
    pub hosts: Vec<String>,
    /// Whether there is an `ssh` program.
    pub installed: bool,
}

/// Has the secret of a connection in it, so it cannot be printed.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
pub struct SshRunParams {
    /// A name from the configuration, or `user@server:port`.
    pub host: String,
    /// Where the app waits.
    pub port: u16,
    /// For Bash. Finds the port that leads to the app in `LACE_PORT`.
    pub script: String,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum SshReport {
    /// `ssh` waits for an answer.
    Question {
        id: u32,
        text: String,
        /// The answer is yes or no. Otherwise it is a password or alike.
        confirm: bool,
    },
    /// The script was sent.
    Started,
}

/// Can be a password, so it cannot be printed.
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
pub struct SshAnswer {
    pub id: u32,
    /// `None` if the user does not want to answer.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
pub struct SshRunResult {
    /// The one of the script, or 255 for a problem of `ssh`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<i32>,
    pub started: bool,
    /// The end of what `ssh` and the script printed, for the user to read.
    pub words: String,
}
