use std::collections::BTreeSet;
use std::future::Future;
use std::io;
use std::net::Ipv4Addr;
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use lace_link::{Call, Handler, Link, handshake};
use lace_proto::auth::Secret;
use lace_proto::control::{Command, Status};
use lace_proto::{
    AgentAnswer, AgentAttach, AgentAuthenticate, AgentCancel, AgentDelete, AgentId, AgentList,
    AgentOpen, AgentOriginal, AgentPrompt, AgentResume, AgentRevert, AgentSetOption, AgentStop,
    Empty, ErrorCode, FindFiles, FindReplace, FindText, FindUndo, FsArchive, FsCopy, FsCreate,
    FsList, FsMkdir, FsRead, FsRename, FsRestore, FsStage, FsStat, FsTrash, FsTrashResult,
    FsUnstage, FsWrite, GitBranches, GitBranchesResult, GitClone, GitCommit, GitContent,
    GitContentResult, GitDiscard, GitDiscardResult, GitRun, GitStage, GitStageContent, GitStatus,
    GitSwitch, GitUnstage, HostInfo, HostInfoResult, HostPing, HostReplace, HostShutdown, LspFind,
    LspFindResult, LspRest, LspRun, Method, PROTOCOL_VERSION, PathResult, PluginClone,
    PluginInstall, PluginLink, PluginList, PluginRemove, PtyAttach, PtyClose, PtyList, PtyOpen,
    PtyResize, RpcError, SshHosts, SshRun, WatchSet, WatchSetResult, WirePath,
};
use serde_json::Value;
use tokio::net::{TcpStream, UnixListener, UnixStream};
use tokio::runtime::Handle;
use tokio::signal::unix::{SignalKind, signal};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use crate::agents::Agents;
use crate::paths::{Lock, Paths};
use crate::plugins::Plugins;
use crate::start::{RETRY, SETTLE};
use crate::terminals::Terminals;
use crate::watch::Watch;
use crate::{VERSION, control, files, find, git, lsp, ssh};

const IDLE: Duration = Duration::from_secs(10 * 60);

/// State shared by all connections. Normally there is one host per user. A
/// second one exists only while the app asks the user about ending an older
/// host, and does nothing else until then.
#[derive(Clone)]
pub struct Host(Arc<Shared>);

struct Shared {
    paths: Paths,
    trash: files::Trash,
    staging: files::Staging,
    plugins: Plugins,
    terminals: Arc<Terminals>,
    agents: Agents,
    lock: Mutex<Option<Lock>>,
    outdated: Mutex<Option<Status>>,
    links: watch::Sender<Vec<Link>>,
    stop: CancellationToken,
}

impl Host {
    pub fn new(paths: Paths, outdated: Option<Status>) -> Self {
        let terminals = Arc::new(Terminals::new());
        Self(Arc::new(Shared {
            trash: files::Trash::new(paths.trash(), paths.protected()),
            staging: files::Staging::new(paths.staging()),
            plugins: Plugins::new(
                paths.extensions(),
                paths.extension_host(),
                paths.extension_storage(),
            ),
            agents: Agents::new(
                paths.agents(),
                paths.conversations(),
                paths.home.clone(),
                terminals.clone(),
            ),
            terminals,
            paths,
            lock: Mutex::new(None),
            outdated: Mutex::new(outdated),
            links: watch::Sender::new(Vec::new()),
            stop: CancellationToken::new(),
        }))
    }

    /// Opens the control socket. The lock proves that no other host uses it.
    pub fn take_over(&self, lock: Lock) -> io::Result<()> {
        let paths = &self.0.paths;
        match std::fs::remove_file(&paths.socket) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => {}
        }
        let _ = paths.remove_questions();
        let listener = UnixListener::bind(&paths.socket)?;
        *guard(&self.0.lock) = Some(lock);
        *guard(&self.0.outdated) = None;
        tokio::spawn(self.clone().serve_control(listener));
        Ok(())
    }

    /// Connects to the app that started this process, then serves until there
    /// is nothing left to do. `connected` runs in between.
    pub async fn run(
        self,
        port: u16,
        secret: Secret,
        connected: impl FnOnce() -> io::Result<()>,
    ) -> io::Result<()> {
        let mut terminate = signal(SignalKind::terminate())?;
        let mut interrupt = signal(SignalKind::interrupt())?;
        let result = match self.attach(port, &secret).await {
            Ok(()) => {
                connected()?;
                tokio::task::spawn_blocking({
                    let host = self.clone();
                    move || host.clean_up()
                });
                tokio::select! {
                    () = self.0.stop.cancelled() => {}
                    () = self.idle() => {}
                    _ = terminate.recv() => {}
                    _ = interrupt.recv() => {}
                }
                Ok(())
            }
            Err(error) => Err(io::Error::other(format!(
                "cannot connect to the app: {error}"
            ))),
        };
        self.0.stop.cancel();
        let links = self.0.links.borrow().clone();
        for link in &links {
            link.close();
        }
        for link in &links {
            link.closed().await;
        }
        self.0.terminals.close_all().await;
        self.0.agents.close_all().await;
        if guard(&self.0.lock).is_some() {
            let _ = std::fs::remove_file(&self.0.paths.socket);
        }
        result
    }

    fn clean_up(&self) {
        // The older host may still need its files.
        if guard(&self.0.lock).is_some() {
            let _ = self.0.paths.remove_other_versions();
            let _ = self.0.staging.remove_abandoned();
            let _ = self.0.plugins.remove_abandoned();
        }
    }

    async fn attach(&self, port: u16, secret: &Secret) -> io::Result<()> {
        let stream = handshake::limited(async {
            let mut stream = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).await?;
            stream.set_nodelay(true)?;
            handshake::as_host(&mut stream, secret).await?;
            Ok(stream)
        })
        .await?;
        let link = Link::start_with(stream, |link| Methods {
            host: self.clone(),
            watch: Arc::new(Watch::new(link.clone())),
            staged: Arc::default(),
            names: Arc::default(),
            servers: Arc::default(),
        });
        self.0.links.send_modify(|links| links.push(link.clone()));
        let host = self.clone();
        tokio::spawn(async move {
            link.closed().await;
            host.0
                .links
                .send_modify(|links| links.retain(Link::is_open));
        });
        Ok(())
    }

    /// Ends when nothing was connected and no terminal ran for a while.
    async fn idle(&self) {
        let mut links = self.0.links.subscribe();
        let mut terminals = self.0.terminals.running();
        let mut agents = self.0.agents.running();
        loop {
            // The senders live in `self`.
            let _ = links.wait_for(Vec::is_empty).await;
            let _ = terminals.wait_for(|running| *running == 0).await;
            let _ = agents.wait_for(|running| *running == 0).await;
            let limit = if guard(&self.0.lock).is_some() {
                idle_limit()
            } else {
                Duration::ZERO
            };
            tokio::select! {
                _ = links.wait_for(|links| !links.is_empty()) => {}
                _ = terminals.wait_for(|running| *running > 0) => {}
                _ = agents.wait_for(|running| *running > 0) => {}
                () = tokio::time::sleep(limit) => return,
            }
        }
    }

    async fn serve_control(self, listener: UnixListener) {
        loop {
            let accepted = tokio::select! {
                accepted = listener.accept() => accepted,
                () = self.0.stop.cancelled() => return,
            };
            match accepted {
                Ok((stream, _)) => drop(tokio::spawn(self.clone().answer_control(stream))),
                // Out of file descriptors. Do not spin.
                Err(_) => tokio::time::sleep(RETRY).await,
            }
        }
    }

    async fn answer_control(self, mut stream: UnixStream) -> io::Result<()> {
        match control::read_command(&mut stream).await? {
            Command::Status => control::write_line(&mut stream, &self.status()).await,
            Command::Attach { port, secret } => {
                let secret = Secret::from_hex(&secret).ok_or(io::ErrorKind::InvalidData)?;
                // Without an answer the caller knows that it failed.
                self.attach(port, &secret).await?;
                control::write_line(&mut stream, &self.status()).await
            }
            Command::Shutdown => {
                control::write_line(&mut stream, &self.status()).await?;
                self.0.stop.cancel();
                // Keeps the socket open until this process ends.
                std::future::pending().await
            }
        }
    }

    fn home(&self) -> &Path {
        &self.0.paths.home
    }

    /// Runs after the answer, because counting a large folder takes a while.
    fn purge_after(&self, something_was_trashed: bool) {
        if something_was_trashed {
            let host = self.clone();
            tokio::task::spawn_blocking(move || {
                let _ = host.0.trash.purge();
            });
        }
    }

    fn status(&self) -> Status {
        Status {
            protocol: PROTOCOL_VERSION,
            version: VERSION.into(),
            pid: std::process::id(),
            terminals: *self.0.terminals.running().borrow(),
            agents: *self.0.agents.running().borrow(),
        }
    }

    async fn replace(&self) -> Result<Empty, RpcError> {
        if guard(&self.0.outdated).is_none() {
            return Ok(Empty {});
        }
        // It may have ended by itself, so only the lock decides.
        let _ = control::ask(&self.0.paths.socket, &Command::Shutdown).await;
        let deadline = Instant::now() + SETTLE;
        loop {
            if let Some(lock) = self.0.paths.try_lock()? {
                self.take_over(lock)?;
                self.clean_up();
                return Ok(Empty {});
            }
            if Instant::now() > deadline {
                return Err(RpcError::new(
                    ErrorCode::HostOutdated,
                    "the older host did not end",
                ));
            }
            tokio::time::sleep(RETRY).await;
        }
    }
}

fn guard<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn idle_limit() -> Duration {
    std::env::var("LACE_HOST_IDLE_MS")
        .ok()
        .and_then(|text| text.parse().ok())
        .map_or(IDLE, Duration::from_millis)
}

struct Methods {
    host: Host,
    watch: Arc<Watch>,
    staged: Arc<files::Staged>,
    names: Arc<find::Names>,
    servers: Arc<lsp::Servers>,
}

impl Handler for Methods {
    async fn handle(&self, method: String, params: Value, call: Call) -> Result<Value, RpcError> {
        let Call {
            cancel,
            mut input,
            output,
        } = call;
        let host = self.host.clone();
        match method.as_str() {
            HostInfo::NAME => {
                answer::<HostInfo, _>(params, |_| async {
                    Ok(HostInfoResult {
                        version: VERSION.into(),
                        pid: std::process::id(),
                        home: host.0.paths.home.clone().into(),
                        outdated: guard(&host.0.outdated).clone(),
                    })
                })
                .await
            }
            HostPing::NAME => answer::<HostPing, _>(params, |_| async { Ok(Empty {}) }).await,
            HostReplace::NAME => answer::<HostReplace, _>(params, |_| host.replace()).await,
            _ if guard(&host.0.outdated).is_some() => {
                Err(RpcError::new(ErrorCode::HostOutdated, method))
            }
            HostShutdown::NAME => {
                answer::<HostShutdown, _>(params, |_| async {
                    // The link still sends this answer before it closes.
                    host.0.stop.cancel();
                    Ok(Empty {})
                })
                .await
            }
            FsList::NAME => {
                files::<FsList>(params, move |params| {
                    files::list(host.home(), params.path.as_path(), &cancel)
                })
                .await
            }
            FsStat::NAME => {
                files::<FsStat>(params, move |params| {
                    files::stat(host.home(), &params, &cancel)
                })
                .await
            }
            FsRead::NAME => {
                files::<FsRead>(params, move |params| {
                    let runtime = Handle::current();
                    files::read(host.home(), &params, &cancel, |bytes| {
                        runtime.block_on(output.send(bytes))
                    })
                })
                .await
            }
            FsWrite::NAME => {
                files::<FsWrite>(params, move |params| {
                    let runtime = Handle::current();
                    files::write(host.home(), &params, &cancel, || {
                        runtime.block_on(input.next())
                    })
                })
                .await
            }
            FsCreate::NAME => {
                files::<FsCreate>(params, move |params| {
                    files::create(host.home(), params.path.as_path())?;
                    Ok(Empty {})
                })
                .await
            }
            FsMkdir::NAME => {
                files::<FsMkdir>(params, move |params| {
                    files::mkdir(host.home(), params.path.as_path())?;
                    Ok(Empty {})
                })
                .await
            }
            FsRename::NAME => {
                files::<FsRename>(params, move |params| {
                    let moved = files::rename(host.home(), &host.0.trash, &params, &cancel)?;
                    host.purge_after(moved.replaced.is_some());
                    Ok(moved)
                })
                .await
            }
            FsCopy::NAME => {
                files::<FsCopy>(params, move |params| {
                    let copied = files::copy(host.home(), &host.0.trash, &params, &cancel)?;
                    host.purge_after(copied.replaced.is_some());
                    Ok(copied)
                })
                .await
            }
            FsTrash::NAME => {
                files::<FsTrash>(params, move |params| {
                    let path = files::expand(host.home(), params.path.as_path())?;
                    let id = host.0.trash.put(&path, &cancel)?;
                    host.purge_after(true);
                    Ok(FsTrashResult { id })
                })
                .await
            }
            FsRestore::NAME => {
                files::<FsRestore>(params, move |params| {
                    let path = host.0.trash.restore(&params.id)?.into();
                    Ok(PathResult { path })
                })
                .await
            }
            FsArchive::NAME => {
                files::<FsArchive>(params, move |params| {
                    let runtime = Handle::current();
                    files::archive(host.home(), &params, &cancel, |bytes| {
                        runtime.block_on(output.send(bytes))
                    })
                })
                .await
            }
            FsStage::NAME => {
                let staged = self.staged.clone();
                files::<FsStage>(params, move |_| {
                    let path = staged.add(&host.0.staging)?.into();
                    Ok(PathResult { path })
                })
                .await
            }
            FsUnstage::NAME => {
                let staged = self.staged.clone();
                files::<FsUnstage>(params, move |params| {
                    staged.remove(params.path.as_path())?;
                    Ok(Empty {})
                })
                .await
            }
            WatchSet::NAME => {
                let watch = self.watch.clone();
                files::<WatchSet>(params, move |params| {
                    let mut failed = Vec::new();
                    let mut folders = BTreeSet::new();
                    for path in params.paths {
                        match files::expand(host.home(), path.as_path()) {
                            Ok(path) => drop(folders.insert(path)),
                            Err(_) => failed.push(path),
                        }
                    }
                    failed.extend(watch.set(folders).into_iter().map(Into::into));
                    Ok(WatchSetResult { failed })
                })
                .await
            }
            FindFiles::NAME => {
                let names = self.names.clone();
                files::<FindFiles>(params, move |params| {
                    names.find(host.home(), &params, &cancel)
                })
                .await
            }
            FindText::NAME => {
                files::<FindText>(params, move |params| {
                    let runtime = Handle::current();
                    find::text(host.home(), &params, &cancel, |bytes| {
                        runtime.block_on(output.send(bytes))
                    })
                })
                .await
            }
            FindReplace::NAME => {
                files::<FindReplace>(params, move |params| {
                    let replaced = find::replace(host.home(), &host.0.trash, &params, &cancel)?;
                    host.purge_after(replaced.id.is_some());
                    Ok(replaced)
                })
                .await
            }
            FindUndo::NAME => {
                files::<FindUndo>(params, move |params| {
                    find::undo(host.home(), &host.0.trash, &params)
                })
                .await
            }
            GitStatus::NAME => {
                answer::<GitStatus, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::status(&folder, &cancel).await
                })
                .await
            }
            GitContent::NAME => {
                answer::<GitContent, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    let (content, id) =
                        git::content(&folder, &params.path, params.from, &cancel).await?;
                    output.send(&content).await?;
                    Ok(GitContentResult { id })
                })
                .await
            }
            GitStage::NAME => {
                answer::<GitStage, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::stage(&folder, &params.paths, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitUnstage::NAME => {
                answer::<GitUnstage, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::unstage(&folder, &params.paths, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitStageContent::NAME => {
                answer::<GitStageContent, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    let mut content = Vec::new();
                    while let Some(part) = input.next().await? {
                        content.extend_from_slice(&part);
                        if content.len() > git::MAX_OUTPUT {
                            return Err(RpcError::new(ErrorCode::TooLarge, "too large to stage"));
                        }
                    }
                    git::stage_content(&folder, &params, content, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitDiscard::NAME => {
                answer::<GitDiscard, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    let trash = &host.0.trash;
                    let discarded = git::discard(&folder, trash, &params.paths, &cancel).await?;
                    host.purge_after(discarded.iter().any(|item| item.id.is_some()));
                    Ok(GitDiscardResult { discarded })
                })
                .await
            }
            GitCommit::NAME => {
                answer::<GitCommit, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::commit(&folder, &params, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitBranches::NAME => {
                answer::<GitBranches, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    let branches = git::branches(&folder, &cancel).await?;
                    Ok(GitBranchesResult { branches })
                })
                .await
            }
            GitSwitch::NAME => {
                answer::<GitSwitch, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::switch(&folder, &params.branch, params.action, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitRun::NAME => {
                answer::<GitRun, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    git::run(&folder, params.action, &output, &cancel).await?;
                    Ok(Empty {})
                })
                .await
            }
            GitClone::NAME => {
                answer::<GitClone, _>(params, |params| async move {
                    let path = files::expand(host.home(), params.path.as_path())?;
                    git::clone(&params.url, &path, &output, &cancel).await?;
                    Ok(PathResult { path: path.into() })
                })
                .await
            }
            PtyOpen::NAME => {
                files::<PtyOpen>(params, move |params| {
                    host.0.terminals.open(host.home(), &params)
                })
                .await
            }
            PtyAttach::NAME => {
                answer::<PtyAttach, _>(params, |params| async move {
                    let terminals = &host.0.terminals;
                    terminals
                        .attach(&params, &cancel, &mut input, &output)
                        .await
                })
                .await
            }
            PtyResize::NAME => {
                answer::<PtyResize, _>(params, |params| async move {
                    host.0.terminals.resize(&params)?;
                    Ok(Empty {})
                })
                .await
            }
            PtyClose::NAME => {
                answer::<PtyClose, _>(params, |params| async move {
                    host.0.terminals.close(&params.id).await?;
                    Ok(Empty {})
                })
                .await
            }
            PtyList::NAME => files::<PtyList>(params, move |_| Ok(host.0.terminals.list())).await,
            AgentOpen::NAME => {
                answer::<AgentOpen, _>(params, |params| async move {
                    let folder = files::expand(host.home(), params.folder.as_path())?;
                    let id = host.0.agents.open(folder, params.command)?;
                    Ok(AgentId { id })
                })
                .await
            }
            AgentResume::NAME => {
                answer::<AgentResume, _>(params, |params| async move {
                    host.0.agents.resume(&params.id)?;
                    Ok(Empty {})
                })
                .await
            }
            AgentAuthenticate::NAME => {
                answer::<AgentAuthenticate, _>(params, |params| async move {
                    host.0.agents.authenticate(params)?;
                    Ok(Empty {})
                })
                .await
            }
            AgentAttach::NAME => {
                answer::<AgentAttach, _>(params, |params| async move {
                    host.0.agents.attach(&params, &cancel, &output).await
                })
                .await
            }
            AgentPrompt::NAME => {
                answer::<AgentPrompt, _>(params, |params| async move {
                    host.0.agents.prompt(&params)?;
                    Ok(Empty {})
                })
                .await
            }
            AgentCancel::NAME => {
                answer::<AgentCancel, _>(params, |params| async move {
                    host.0.agents.cancel(&params.id)?;
                    Ok(Empty {})
                })
                .await
            }
            AgentAnswer::NAME => {
                answer::<AgentAnswer, _>(params, |params| async move {
                    host.0.agents.answer(&params)?;
                    Ok(Empty {})
                })
                .await
            }
            AgentSetOption::NAME => {
                answer::<AgentSetOption, _>(params, |params| async move {
                    host.0.agents.set_option(&params).await?;
                    Ok(Empty {})
                })
                .await
            }
            lace_proto::AgentRewind::NAME => {
                answer::<lace_proto::AgentRewind, _>(params, |params| async move {
                    host.0.agents.rewind(&params).await?;
                    Ok(Empty {})
                })
                .await
            }
            lace_proto::CopilotState::NAME => {
                files::<lace_proto::CopilotState>(params, move |_| {
                    Ok(crate::copilot::state(&host.0.paths))
                })
                .await
            }
            lace_proto::CopilotInstall::NAME => {
                answer::<lace_proto::CopilotInstall, _>(params, |_| async move {
                    crate::copilot::install(&host.0.paths, &output, &cancel).await
                })
                .await
            }
            lace_proto::CopilotRemove::NAME => {
                files::<lace_proto::CopilotRemove>(params, move |_| {
                    crate::copilot::remove(&host.0.paths)
                })
                .await
            }
            AgentOriginal::NAME => {
                answer::<AgentOriginal, _>(params, |params| async move {
                    let content = host.0.agents.original(&params)?;
                    output.send(&content).await?;
                    Ok(Empty {})
                })
                .await
            }
            AgentRevert::NAME => {
                answer::<AgentRevert, _>(params, |params| async move {
                    let reverted = host.0.agents.revert(&host.0.trash, &params, &cancel)?;
                    host.purge_after(true);
                    Ok(reverted)
                })
                .await
            }
            AgentStop::NAME => {
                answer::<AgentStop, _>(params, |params| async move {
                    host.0.agents.stop(&params.id).await?;
                    Ok(Empty {})
                })
                .await
            }
            AgentDelete::NAME => {
                answer::<AgentDelete, _>(params, |params| async move {
                    host.0.agents.delete(&params.id).await?;
                    Ok(Empty {})
                })
                .await
            }
            AgentList::NAME => {
                files::<AgentList>(params, move |params| {
                    let folder = params.folder.as_ref().map(WirePath::as_path);
                    let folder = folder.map(|folder| files::expand(host.home(), folder));
                    host.0.agents.list(folder.transpose()?.as_deref())
                })
                .await
            }
            LspFind::NAME => {
                files::<LspFind>(params, move |params| {
                    let found = lsp::find(host.home(), params.programs);
                    Ok(LspFindResult { found })
                })
                .await
            }
            LspRun::NAME => {
                answer::<LspRun, _>(params, |params| async move {
                    let home = host.home();
                    self.servers
                        .run(home, &params, &cancel, &mut input, &output)
                        .await
                })
                .await
            }
            LspRest::NAME => {
                answer::<LspRest, _>(params, |params| async move {
                    self.servers.rest(params.seconds);
                    Ok(Empty {})
                })
                .await
            }
            PluginList::NAME => files::<PluginList>(params, move |_| host.0.plugins.list()).await,
            PluginInstall::NAME => {
                files::<PluginInstall>(params, move |_| {
                    let runtime = Handle::current();
                    let next = || runtime.block_on(input.next());
                    host.0.plugins.install(&cancel, next)
                })
                .await
            }
            PluginLink::NAME => {
                files::<PluginLink>(params, move |params| {
                    let folder = files::expand(host.home(), params.path.as_path())?;
                    host.0.plugins.link(&folder)
                })
                .await
            }
            PluginClone::NAME => {
                answer::<PluginClone, _>(params, |params| async move {
                    let place = host.0.plugins.reserve()?;
                    git::clone(&params.url, place.path(), &output, &cancel).await?;
                    tokio::task::block_in_place(|| host.0.plugins.adopt(&place))
                })
                .await
            }
            PluginRemove::NAME => {
                files::<PluginRemove>(params, move |params| {
                    host.0.plugins.remove(&params.id)?;
                    Ok(Empty {})
                })
                .await
            }
            SshHosts::NAME => files::<SshHosts>(params, move |_| Ok(ssh::hosts(host.home()))).await,
            SshRun::NAME => {
                answer::<SshRun, _>(params, |params| async move {
                    let questions = host.0.paths.questions();
                    ssh::run(&questions, &params, &cancel, input, &output).await
                })
                .await
            }
            _ => Err(RpcError::new(ErrorCode::Unsupported, method)),
        }
    }
}

async fn answer<M: Method, F: Future<Output = Result<M::Output, RpcError>> + Send>(
    params: Value,
    work: impl FnOnce(M::Params) -> F + Send,
) -> Result<Value, RpcError> {
    let internal = |error: serde_json::Error| RpcError::new(ErrorCode::Internal, error.to_string());
    let output = work(serde_json::from_value(params).map_err(internal)?).await?;
    serde_json::to_value(output).map_err(internal)
}

/// Like [`answer`], for work that blocks.
async fn files<M: Method>(
    params: Value,
    work: impl FnOnce(M::Params) -> Result<M::Output, RpcError> + Send + 'static,
) -> Result<Value, RpcError>
where
    M::Params: 'static,
    M::Output: 'static,
{
    answer::<M, _>(params, |params| async {
        tokio::task::spawn_blocking(move || work(params))
            .await
            .unwrap_or_else(|error| Err(RpcError::new(ErrorCode::Internal, error.to_string())))
    })
    .await
}
