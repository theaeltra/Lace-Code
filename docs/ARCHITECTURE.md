# Architecture

Statements marked **[phone]** were tested on the owner's phone inside Termux in December 2026.

## Overview

```text
┌──────────────── Lace Code app (own UID) ────────────────┐
│ Kotlin                                                  │
│   Compose shell: explorer, tabs, palette, agent panel   │
│   Canvas views:  editor, terminal                       │
│ ─────────────────────── JNI ─────────────────────────── │
│ Rust                                                    │
│   lace-editor  text, undo, cursors, highlighting        │
│   lace-term    terminal grid                            │
│   lace-client  connection to the host                   │
└────────────┬───────────────────────────────▲────────────┘
     1. RUN_COMMAND intent          2. TCP 127.0.0.1
             ▼                               │ (host dials the app)
┌──────────────── Termux (its own UID) ───────┴───────────┐
│ lace-host (Rust)                                        │
│   files · watch · trash · search · Git · snapshots      │
│   terminals (PTY) · language servers · ACP agents       │
└─────────────────────────────────────────────────────────┘
```

Android isolates apps from each other, so Lace cannot open files in Termux's home. It needs something that runs as Termux. `sshd` is one answer, but the user has to start it. Lace uses Termux's own `RUN_COMMAND` service to start a purpose-built program.

The same program also runs on Linux servers. The host in Termux starts `ssh` with a tunnel back to the app, and the host on the server dials through it, as described in "A host on a server" in `docs/PROTOCOL.md`.

## Components

| Component | Owns | Must not contain |
|---|---|---|
| `app/` (Kotlin) | Screens, gestures, IME connection, drawing, Android pickers, notifications | Handshake and frames, text algorithms, direct project file access |
| `crates/lace-jni` | Conversion between Kotlin and Rust types | Logic. If it needs a test, it belongs elsewhere. |
| `crates/lace-editor` | Text buffer, undo, cursors, selections, IME edits, wrapping, rows and hit testing on a grid of cells, find, folding, highlighting | Android types, pixels, I/O |
| `crates/lace-find` | What a search matches and what replaces it, the same for the open file and the project | I/O |
| `crates/lace-agent` | The built-in agent: services and their formats, tools, permissions, stored conversations | API keys on disk, the app's transcripts |
| `crates/lace-term` | Terminal grid, scrollback, selection, key encoding | PTYs, drawing |
| `crates/lace-client` | Starting the host, handing over the binary, accepting the connection. `Session` turns it into events for `lace-jni`. | UI state |
| `crates/lace-link` | Handshake, requests, and streams, shared by client and host | Methods |
| `crates/lace-proto` | Message types, frame format, authentication | I/O |
| `crates/lace-host` | Everything that touches Termux: files, processes, Git, LSP, agents | UI wording, theme logic |

Everything except `lace-jni` and `app/` builds and tests inside Termux. An end-to-end test runs `lace-client` against a real `lace-host` with no Android involved. Keep it that way, because it is the only fast feedback loop on this phone.

```text
Lace-Code/
  README.md  Cargo.toml  settings.gradle.kts
  app/                      Android app
  crates/lace-{proto,link,client,host,editor,term,jni}/
  docs/
  .github/workflows/        CI
```

## Main flows

### Open a project

1. The start screen shows recent projects from app storage at once.
2. The app connects to the host as described in `docs/PROTOCOL.md`.
3. The project tree loads one level at a time. Expanded folders and open tabs are restored.
4. The host watches expanded folders and open files. It skips `.git/objects`, `node_modules`, `target`, and ignored folders that are not expanded.

### Connect to a server

1. The app asks the host in Termux to run `ssh`. Questions of `ssh`, such as a password, appear in the app and are not stored.
2. The app closes the open workbench: unsaved text goes to its backup, and nothing of it stays in memory.
3. A new workbench opens for the server. It has its own recents, trusted folders, tabs, and backups. Settings, themes, and extensions of the app are shared.

One machine is open at a time. The connection to Termux stays open, because `ssh` runs there.

### Type a character

1. The IME or a hardware key reaches the editor view.
2. JNI applies the edit to the `lace-editor` buffer. The view then fetches the visible rows in one call.
3. The view redraws with the previous highlighting shifted. No other thread is involved yet.
4. A worker reparses incrementally and publishes new highlighting by buffer version. Stale results are dropped.
5. A debounced job writes the hot-exit backup to app storage.

The host is not part of this path.

### Save

1. The app sends the full content with the version the buffer was loaded from (size and content hash).
2. The host resolves symlinks and compares the version on disk. If it differs, it returns `conflict` and writes nothing.
3. The host writes a temporary file in the same folder, syncs it, copies the permissions, renames it over the target, and syncs the folder.
4. The app clears the dirty marker only if the buffer has not changed since the save started. Then it deletes the backup.

If the folder does not allow a temporary file, the host reports it and offers a direct write as a separate, explicit choice.

### Run an agent turn

1. Save all dirty buffers. Agents such as OpenCode read and write the disk directly and cannot see unsaved text.
2. The host records a baseline for the turn.
3. The prompt goes to the agent over ACP. The host stores every event with a sequence number.
4. File watching updates the open editors. A buffer with new unsaved edits gets the conflict choice, never a silent reload.
5. When the turn ends, the host compares the project with the baseline and shows the review list.

## Data and where it lives

| Data | Place |
|---|---|
| Project files | Termux home or shared storage. Only the host touches them. |
| Unsaved buffers, tabs, cursor positions, recents, settings, themes | App private storage |
| The same for a server | App private storage, in a folder of its own for each server |
| Host binary | `~/.local/share/lace-code/bin/<version>/lace-host`, in Termux and on each server |
| Control socket, lock | `~/.local/state/lace-code/` with mode 0700 |
| Trash, agent transcripts, turn baselines | `~/.local/share/lace-code/` with mode 0700, with size limits |

Lace writes nothing into a project unless the user asks for it.

## When things fail

| Failure | What happens |
|---|---|
| Setup is incomplete | The app shows the missing step, not a generic error |
| Host dies or Termux is force-stopped | Editors stay open and editable. The app restarts the host. Terminals are marked as ended. |
| Connection to a server is lost | Editors stay open and editable. The app connects again by itself, and the host on the server keeps terminals and agents. |
| App is killed | The host keeps terminals and agents. On return, the app reattaches and replays missed output. |
| Disk full or permission denied on save | The original file is untouched, the buffer stays dirty, the backup stays |
| File changed outside the editor | Clean buffer: reload and keep the cursor. Dirty buffer: ask. |
| Agent crashes | The transcript and the change review stay. Offer restart and resume. |
| Moving across filesystems | Copy, verify, then delete the source. A rename cannot do it. |
| Inotify is missing or limited | Fall back to checking open files and expanded folders on focus. Expect this on shared storage. |

### Known Android risks

- **Background limits.** Some phones kill Termux to save battery. Setup should offer the battery exemption for Termux only if the problem appears.
- **Phantom process killer.** Android 12 and later may kill child processes of apps when there are many of them across the system. It shows up as terminals ending with signal 9. Android 14 and later have a developer option, "Disable child process restrictions". Lace should detect the pattern and explain it.
- **Memory.** This phone has about 2 GB free in normal use. A language server such as `rust-analyzer` can use much of that, so servers start on demand and stop when idle.

## Technology

Versions were checked in December 2026.

| Need | Choice | Status |
|---|---|---|
| Text buffer | `ropey` 1.6 | Compiles [phone] |
| Parsing | `tree-sitter` 0.27 with bundled grammars | 20,000-line Rust file: full parse 657 ms, edit and reparse 4 ms [phone] |
| Terminal grid | `alacritty_terminal` 0.26 | Works with a PTY [phone] |
| PTY | `portable-pty` 0.9 | Works [phone] |
| Watching | `notify` 9.0 | Works in Termux home [phone]. It also reports file opens, so filter `Access` events. |
| Search | `ignore`, `nucleo-matcher`, `regex` | Works [phone] |
| Fuzzy match | `nucleo-matcher` 0.3 | Compiles [phone] |
| Diff | `similar` 3.3, in `lace-editor`. The app compares, also for Git, so there is one diff view. | Tested in Termux |
| Async | `tokio` 1.55 in host and client | Compiles [phone] |
| Agents | Own JSON-RPC client for ACP v1 in `lace-host` | Tested against a fake agent. The `agent-client-protocol` crate is not used, because the host passes messages on unchanged, also those a crate version does not know. |
| Git | The `git` program in Termux | — |
| UI | Jetpack Compose, plus two custom Canvas views | Compose setup proven in Zetilace Gallery |
| JNI | `jni` 0.22 | Proven in Lace Keyboard |

A full parse takes far longer than a frame, so it always runs on a worker. At 4 ms, an incremental reparse fits a 60 Hz frame but is tight at 120 Hz, so it also runs on the worker.

Starting limits, to be tuned with measurements: no highlighting above 2 MB or with a line longer than 10,000 characters. Read-only view above 20 MB.

## Decisions

| # | Decision | Reason | Cost |
|---|---|---|---|
| D1 | A host inside Termux, started by `RUN_COMMAND` | Termux's own supported way for another app to run code in it, with nothing to type | One-time setup. Depends on Termux. |
| D2 | The host dials the app over loopback TCP | Android's rules block reliable Unix sockets between apps. The app picks a free port, so nothing is guessed. | Needs its own authentication |
| D3 | The host binary ships inside the APK | Works offline, versions always match | Larger APK |
| D4 | One backend for all files, including shared storage | One set of behavior and tests, no all-files permission | Nothing opens without Termux |
| D5 | Native editor and terminal views | Control over IME, latency, and memory | The largest piece of work. Phase 1 is a gate. |
| D6 | Text logic in the app, not in the host | Typing works during a disconnect and never waits | The buffer and the disk must be reconciled |
| D7 | The host runs the ACP client | Agent turns survive an app kill | Transcripts need replay |
| D8 | `git` CLI instead of a library | Same credentials, hooks, and config as the user's terminal | Must parse output. Use `--porcelain=v2 -z`. |
| D9 | Plugins are JavaScript with a part of the `vscode` API, in one Node process that `lace-host` starts. Chosen by the owner. | Simple VS Code extensions run, and agents know this API well. Themes, icons, and snippets still need no program. | About 90 MB while it runs, and it needs `nodejs`. No sandbox: a program can do all that Termux can, as in VS Code. So nothing starts before the user turned it on in a trusted folder. |
| D10 | Baselines for agent turns are stored outside Git | Works in folders without Git and never touches the index or stash | Needs size limits |
| D11 | Text is laid out on a grid of cells in Rust, like a terminal | Wrapping, cursor movement, and hit testing run and are tested in Termux. Kotlin only draws. | The code font must be monospaced. Scripts whose letters join, such as Arabic, are drawn as one run, and the cursor inside them is approximate. |
| D12 | The open project, tabs, and connection belong to the application object, not to a view model | Unsaved text survives when Android recreates or destroys the activity | Views must be released explicitly |
| D16 | GitHub Copilot is one more service of the built-in agent. The agent talks to it through the runtime of GitHub's Copilot SDK, a separate process. Lace keeps its own tools, permissions, and prompt, and all tools of the runtime are off. The app holds the sign-in and renews it, and the agent gets only the access token. | This is the way GitHub offers to other programs, and Lace names itself in it. Calling Copilot's internal API or using the client id of another program is not. | 112 MB to download, about 100 MB of memory while it runs. The runtime is made for Linux with musl, so Lace also fetches musl's loader and OpenSSL from Alpine, both pinned by checksum. Android has no `/etc/resolv.conf`, so a proxy on loopback looks up names, only for GitHub's hosts. It works on 64-bit ARM Android only. |
| D13 | While an agent works, the app runs a foreground service of the type `specialUse` | The connection stays, so the notification can say "done" or "needs your answer". `dataSync` ends after 6 hours a day. Chosen by the owner. | An ongoing notification and three permissions. A store may ask for a reason. Agents of a project that is not open are not followed. |
| D17 | The skills of pstack are built into the host's program, unchanged, with a text of Lace's own that says how to follow them here. A skill is a slash command, and the model reads the other files with the tool `read_skill`. | They work with every model, need no download, and can be updated by copying the folder again. | They were written for Cursor. Parts for several agents are done one after another by the one model, and eight skills that need Cursor are left out. |
| D18 | The website that the user builds is shown in a WebView in the place of the editor, and the built-in agent uses the same page. Chosen by the owner. The editor, the terminal, and the agent panel stay native. | Termux has no browser for an agent, and Android lets no program control another app. The user sees everything the agent does. | Only `localhost` opens. The page gets no interface to the app and no files. The app has to be running, and two conversations share the one page. Frames, shadow DOM, choosing files, and downloads are not supported for the agent. |
| D19 | The built-in agent runs servers in the terminals of the host, through a request that the host answers itself. Chosen by the owner. | The user sees and stops them like his own terminals, they outlive the turn and the agent process, and it works while the app is closed. | The agent can only read and stop what it started in the same conversation. It cannot type into a terminal. A server that the user restarts by hand is his own, so the agent does not see its output. |
| D14 | The built-in agent is a mode of the host's program (`lace-host agent`) that speaks ACP over its input and output, like any other agent | Chat, permissions, transcripts, baselines, and notifications work without a second path. A crash does not end the host. | The host needs an HTTP client with TLS, which makes it larger. The keys are in the memory of a Termux process. It is marked as not dumpable, which should keep other programs of the same user out, but root can still read them. |
| D15 | Servers are reached with the `ssh` program of Termux, not with a library in the app | Keys, agents, jump hosts, and `~/.ssh/config` work as in the terminal, and the app holds no keys | Needs `openssh` in Termux and TCP forwarding on the server. The APK carries two more host programs. The built-in agent runs on the server there, so its API keys are in the memory of a process on it. |

### Rejected

| Option | Why |
|---|---|
| WebView with Monaco or CodeMirror | Weak behavior with Android keyboards. This is the approach the owner wants to leave. |
| `code-server` in a WebView | A desktop interface on a phone, heavy, and still a server to start |
| Rust GUI (egui, Slint, and similar) | Text input with Android keyboards is the weakest part, and it is the most important one here |
| Termux files through Android's document picker | Slow, no watching, no processes. Still used for import and export. |
| Sharing Termux's user id | Needs an APK signed with Termux's key |

### Fallback for D5

If the native editor view fails the Phase 1 gate, use `sora-editor` (Kotlin and Java, LGPL-2.1) for the view and keep the rest. Its license requirements must be reviewed first.

## Tests

| Layer | How | Where |
|---|---|---|
| Buffer, undo, UTF-16 conversion, find | Unit and property tests against a simple `String` model | Termux, CI |
| Protocol and authentication | Unit tests, malformed frames, wrong secrets | Termux, CI |
| Files | Temporary folders: disk full, read-only, symlinks, changes during save, non-UTF-8 names | Termux, CI |
| Host with client | End-to-end over loopback, with kill and reconnect | Termux, CI |
| Terminal | Recorded byte streams compared with the expected grid | Termux, CI |
| Kotlin logic | JVM unit tests | CI |
| Cross-app start, IME, touch, battery | Manual checklist | Owner's phone |
