# Host protocol

How the app starts `lace-host` in Termux and talks to it. `crates/lace-proto` is the source of truth for exact types. This file explains the rules behind them.

## One-time setup

Termux does not accept commands from other apps by default. The user does this once:

1. Allow Lace Code to "Run commands in Termux environment" (`com.termux.permission.RUN_COMMAND`).
2. Paste this into Termux. The app copies it to the clipboard and opens Termux.

```sh
mkdir -p ~/.termux && f=~/.termux/termux.properties && touch "$f" && sed -i '/^[# ]*allow-external-apps/d' "$f" && printf '\nallow-external-apps = true\n' >> "$f" && termux-reload-settings
```

The file edits were tested on copies: existing settings stay, running it twice is safe, and a missing final newline is handled. `termux-reload-settings` was not run.

Tell the user what the setting means: it lets apps that hold the `RUN_COMMAND` permission run commands in Termux. Android still asks for that permission per app.

## Starting the host

```text
App                                         Termux
 │ listen on 127.0.0.1:0                       │
 │ create secret and boot token (32 bytes each)│
 │── RUN_COMMAND: bash, script on stdin ──────>│
 │                                             │ right version installed?
 │<────────── no: BOOT <token>, over TCP ──────│
 │─────────── host binary ────────────────────>│ check SHA-256, install
 │                                             │ exec lace-host connect
 │                                             │ already running? hand over, exit
 │<────────── host dials the same port ────────│
 │<═════════ mutual authentication ═══════════>│
```

### The intent

| Field | Value |
|---|---|
| Component, action | `com.termux/com.termux.app.RunCommandService`, `com.termux.RUN_COMMAND` |
| `RUN_COMMAND_PATH` | `$PREFIX/bin/bash` |
| `RUN_COMMAND_ARGUMENTS` | `["-s"]` |
| `RUN_COMMAND_STDIN` | The bootstrap script with port, secret, token, version, and SHA-256 filled in |
| `RUN_COMMAND_WORKDIR` | `~/` |
| `RUN_COMMAND_BACKGROUND` | `true` |
| `RUN_COMMAND_PENDING_INTENT` | Mutable (required on API 31 and later), explicit, one-shot |

- All extra names start with `com.termux.`.
- The manifest needs the permission, and `<queries>` for the package `com.termux`.
- Never put a secret in arguments, in the label, or in a log. If Termux refuses the command, its own error report still shows the whole script, so the app closes the attempt at once and the secret stops working.
- Termux documents `startService`. `startForegroundService` is probably needed when Termux is not running, since its service enters the foreground on creation. Phase 0 must test both cases.
- The pending intent reports setup errors, such as a missing `allow-external-apps`. For a successful start it reports only when the host exits.

### The bootstrap script

`crates/lace-client/src/bootstrap.sh` uses only Bash, `coreutils`, and `/dev/tcp`. It:

1. Uses the installed binary if its SHA-256 matches.
2. Otherwise connects to the port, sends `BOOT <token>`, and writes the reply to a temporary file in the version folder. It checks the SHA-256, then runs `chmod 700` and `mv`. This part runs in a subshell with `umask 077`, so the user's terminals keep their own umask.
3. Runs `exec lace-host connect` with the port and secret on stdin.

| Exit code | Meaning |
|---|---|
| 20 | Cannot reach the app |
| 21 | The download was damaged or interrupted |
| 22 | Cannot write, for example because the storage is full |

The checksum arrives by intent, not by TCP, so a wrong download cannot be installed. A Bash script given on stdin was able to receive 5 MB over `/dev/tcp` on this phone, with both ends inside Termux.

A host removes the binaries of other versions after its first connection. It does not while an older host is still running.

### One host at a time

`lace-host connect` first tries the control socket at `~/.local/state/lace-code/host.sock`.

The lock file next to it decides who is the host. The system releases the lock even if the host is killed.

| Found | What the new process does |
|---|---|
| No host | Takes the lock, opens the socket, becomes the host, and dials. It stays in the foreground of its Termux task, which keeps Termux's service alive. |
| Same version, or same protocol and busy | Passes the port and secret with `attach`, then exits. The running host dials the app. Terminals and agents are still there. |
| Another version, not busy | Ends it with `shutdown` and takes its place |
| Another protocol, busy | Dials the app itself and reports the old host in `host.info` as `outdated`. Every other method fails with `host_outdated` until the user agrees and the app sends `host.replace`. If he declines, nothing is ended. |

Busy means that terminals or agents are running.

The control socket has three commands that **must never change**: `attach`, `status`, and `shutdown`. They let a new version talk to an old host. Each is one line of JSON, answered with one line of status. A refused command gets no answer.

A host with no terminals, no agents, and no connected app exits after 10 minutes.

## Authentication

Any app with `INTERNET` permission can connect to a loopback port, and can see that it is open. Both sides must prove they know the secret before either sends anything else.

```text
host → app   HOST <version> <nonce_h>
app  → host  APP <nonce_a> <HMAC(secret, "lace-app"  | version | nonce_h | nonce_a)>
host → app   OK <HMAC(secret, "lace-host" | version | nonce_h | nonce_a)>
```

Each step is one line of at most 256 bytes. Nonces and results are 32 bytes in lowercase hex. The version is little endian, 4 bytes, inside the HMAC. Frames start right after the last line.

- HMAC-SHA256, compared in constant time.
- The secret works for one connection and expires after 30 seconds, or after 10 minutes for a server, because the user may have to type a password. The boot token works once.
- Close after a wrong answer, a frame over the limit, or 5 seconds without completing. A failed attempt does not use up the secret, so another app cannot block the real host.
- Allow at most 8 unauthenticated connections at a time. Stop listening once the host is connected.
- The data is not encrypted. It stays inside the phone, and an app that could read loopback traffic would need root.

## A host on a server

The app can also use a host on a Linux server (x86_64 or arm64). The one in Termux makes the connection with the user's own `ssh`, so keys, `~/.ssh/config`, and known servers apply as in a terminal.

1. The app opens a second listener with its own secret, and a boot token for each kind of server.
2. It calls `ssh.run` with the server, the port of the listener, and a script like the one for Termux.
3. The host runs `ssh -R 127.0.0.1:0:127.0.0.1:<port> <server> 'bash -s'`. The server picks a free port that leads to the app. The host puts it before the script as `LACE_PORT`, sends the script, and reports `started`.
4. The script installs the host for the server's system if needed, checks its SHA-256, and runs `lace-host start`. That starts the host in a session of its own, or passes the port to the one that runs.
5. The host on the server dials the app through the tunnel. The handshake is the same as on the phone, so another user of the server who finds the port gets nowhere.

- `ssh` ends when the connection of the host does. The host on the server goes on with its terminals and agents, and ends by itself like the one on the phone when it is not used.
- When `ssh` has a question, such as a password or an unknown server, it starts `lace-host` through `SSH_ASKPASS`. The question goes to the app as output of `ssh.run`: `{"type": "question", "id", "text", "confirm"}`. The answer is input: `{"id", "text"}`, without `text` if the user declines. Answers are not stored and not logged.
- The answer to `ssh.run` has the exit code, whether the script was sent, and the last words of `ssh` for the user to read. Code 23 means that the server's system is not supported.
- A name that could be an option of `ssh` is refused.

## Frames

```text
u32 length (little endian) │ u8 kind │ u32 stream id │ payload
```

| Number | Kind | Payload |
|---|---|---|
| 1, 2, 3 | `request`, `response`, `event` | JSON |
| 4 | `cancel` | Empty. The answer still arrives, because work that changes files is never dropped halfway. |
| 5 | `input` | Raw bytes for the request, such as the content to save. Only if the request says `"input": true`. |
| 6 | `input_end` | Empty. The input is complete. |
| 7 | `output` | Raw bytes before the response, such as the content of a file |
| 8, 9 | `input_credit`, `output_credit` | `u32`, little endian: bytes the receiver can take in addition |

- Input that stops without `input_end` counts as cancelled, so half a file is never saved. Output is complete only if the response is not an error.
- A frame is at most 64 KB. A longer JSON message is split, and every part except the last has bit `0x80` set in its kind. Joined messages are at most 16 MB. Larger content becomes a stream.
- The side that sends a request picks its stream id. Both sides number their own requests.
- A malformed frame closes the connection.
- Each direction of a request has its own credit, starting at 256 KB. The receiver grants more after using half of it. Sending over the credit closes the connection. A terminal that prints without end must not delay a file save.
- Control frames go before data frames in the send queue.
- JSON is used because it is easy to log and both sides are rarely busy with it. Large or frequent data uses `input` and `output`.
- Unknown fields are ignored. An unknown method returns `unsupported`.
- Paths are bytes on Linux. Send them as a JSON string. Names that are not UTF-8 are sent as `{"raw": "<hex>"}` so they can still be shown, renamed, and deleted.

## Methods

Implemented so far: the host, files, watching, terminals, finding, Git, agents, language servers, extensions with a program, and servers. The rest is the plan.

| Area | Methods |
|---|---|
| Host | `host.info`, `host.ping`, `host.shutdown`, `host.replace` |
| Files | `fs.list` (`~` or absolute paths, at most 50,000 entries), `fs.stat`, `fs.read`, `fs.write`, `fs.create`, `fs.mkdir`, `fs.rename`, `fs.copy`, `fs.trash`, `fs.restore`, `fs.archive`, `fs.stage`, `fs.unstage` |
| Watching | `watch.set` (the full set of watched paths), event `watch.changed` |
| Finding | `find.files`, `find.text`, `find.replace`, `find.undo` |
| Git | `git.status`, `git.content`, `git.stage`, `git.unstage`, `git.stage_content`, `git.discard`, `git.commit`, `git.branches`, `git.switch`, `git.run` (init, fetch, pull, push, publish, abort, continue, with progress), `git.clone` |
| Terminals | `pty.open`, `pty.attach`, `pty.resize`, `pty.close`, `pty.list` |
| Language servers | `lsp.find`, `lsp.run`, `lsp.rest` |
| Extensions with a program | `plugin.list`, `plugin.install`, `plugin.link`, `plugin.clone`, `plugin.remove` |
| Servers | `ssh.hosts`, `ssh.run` |
| Agents | `agent.open`, `agent.resume`, `agent.authenticate`, `agent.attach`, `agent.prompt`, `agent.cancel`, `agent.answer`, `agent.set_option`, `agent.stop`, `agent.delete`, `agent.list`, `agent.original`, `agent.revert` |
| Agents, earlier messages | `agent.rewind` |
| GitHub Copilot | `copilot.state`, `copilot.install`, `copilot.remove` |

### Rules by area

- **A version** is the size and SHA-256 of a file. Times are left out: a touched file is not a conflict, and two writes can share a time.
- **`fs.write`** carries `expected`: `{"version": …}`, `"absent"`, or `"any"`. The app uses `"any"` only after the user chose to overwrite. The host checks before it takes the content and again before it replaces the file.
- **A file in a folder without write permission** cannot be replaced safely. `fs.write` returns `folder_read_only`, and the app may ask the user to write in place with `direct`.
- **`fs.rename`, `fs.copy`** never overwrite by default. They return `exists`, and the user chooses `replace`, `keep_both`, or skip. `replace` puts the old item in the trash and returns its id.
- **`fs.trash`** takes one path and returns an id for `fs.restore`. The host keeps deleted items for 30 days and up to 1 GB, and always the newest one. Termux home, `$PREFIX`, shared storage itself, and the host's own folders are refused.
- **`fs.archive`** sends a ZIP file as output. Symlinks stay links. It counts what it could not read instead of failing.
- **`fs.stage`** gives this connection a private folder for an import. The app writes there and then moves each finished item with `fs.rename`, so half an import is never in the project. The host deletes the folder on `fs.unstage` or when the connection ends.
- **`watch.set`** watches folders, not what is below them. It returns the folders it could not watch.
- **`watch.changed`** only means "check again". The app then asks for the current state. If events overflow, the host sends a rescan event.
- **`find.files`** ranks the files of a folder like Quick Open does. It follows `.gitignore` also outside a repository, and leaves out `.git` and `node_modules`. The host keeps the list of names per connection until `refresh` asks for a new one.
- **`find.text`** sends one JSON object per file as output, as soon as the file was read and in no order. It covers the same files as `find.files` without links, binary files, and files above 20 MB, and stops after 20,000 matches. `include` and `exclude` are patterns as in `.gitignore`, separated by commas. `skip` names files with unsaved text, which the app searches by itself, and `skipped` tells which of them the search covers. A search pattern with a mistake returns `bad_pattern` with an explanation.
- **`find.replace`** takes the file versions that the search has seen. A changed file is reported and left alone, and the others are still replaced. The host keeps the old content in the trash. `find.undo` puts it back, except for files that have changed again. Cancelling puts everything back.
- **`git.*`** runs Termux's own `git`, with its credentials and hooks. Git can start programs named in a repository's configuration, so the app calls these only for a trusted folder. Git never asks for anything here: a missing login returns `credentials_needed`, and the app offers a terminal. `folder` is the `root` from `git.status`, and paths are relative to it. An empty list of paths means nothing, not everything.
- **`git.status`** without a `root` in its answer means that the folder is in no repository. It lists at most 10,000 entries.
- **`git.content`** sends a file as it is in `head` or `index`. The app compares texts itself. To stage a part of a file, it builds the new content and sends it with `git.stage_content`, which returns `conflict` when the staged version is no longer the one the app has seen.
- **`git.discard`** puts the current files in the trash first and returns their ids for `fs.restore`.
- **`git.clone`** works in a temporary folder beside the target, so a failed or cancelled clone leaves nothing behind.
- **`pty.open`** starts the user's login shell, through Termux's own `login` script. A terminal belongs to the host and not to the connection. It stays in `pty.list` after its shell ended, until `pty.close`, and the host keeps at most 16 of those. An entry with a `command` was started by an agent: it runs that command and no shell, so its exit code is the one of the command.
- **`pty.attach`** takes the last byte offset the app saw, or none for everything. Its input is what the user types. Its output starts with 16 bytes: the offset at which the following output starts and the highest offset any app has seen, both as little-endian `u64`. The host keeps the newest 1 MB per terminal, so a later start than asked for tells how much was lost. The app then resets the grid and triggers a resize so full-screen programs redraw. Queries of programs are answered only when they are after the seen offset, because the others have been answered.
- **A terminal has one attachment.** A new one ends the old one. The answer tells why it ended: `exited` with a code or signal, `replaced`, or `behind` when the app took nothing for 5 seconds, for example because Android froze it. The app then attaches again.
- **A program waits** when an attached app is 128 KB behind. Without an app it runs freely.
- **`pty.close`** sends `SIGHUP` to the shell and to the program in front, and `SIGKILL` after a second.
- **`agent.*`** starts programs in a folder, so the app calls these only for a trusted folder. The host is the ACP client. Sessions of the same folder and command share one agent process.
- **`agent.open`** returns the id of the session at once. Starting an agent can take minutes, so there is no time limit, and progress arrives as events. `agent.resume` starts the agent again for a stored session. The command `["lace"]` stands for the built-in agent, which the host runs from its own program.
- **`agent.authenticate`** signs in with one of the methods from the failed `state` event. For the built-in agent it carries a `secret` with the services and their API keys: `{services: [{id, name, wire, url, key, model?}]}`. The host hands it to the agent process, keeps no copy, and refuses to pass it to any other agent. The optional field `skills: {off: [names]}` turns the agent's skills on, except for those named. Without it the agent has none. It must not appear in transcripts, logs, or error messages.
- **`agent.attach`** takes the number of the last event the app has and sends every later one as a line of JSON, then new ones as they happen. Several apps can be attached. It ends with `closed` when the session was deleted, or `behind` like a terminal.
- **Events** have a number `n` from 1, a time `at` in milliseconds, and a `kind`: `state`, `agent` (its name and capabilities), `options`, `prompt`, `update`, `request`, `answered`, `turn_end`, `changes`, `baseline`, `rewound`, `terminal`, and `fault`. What the agent sent is passed on as it is, so the app must accept values it does not know. The host writes each event to the transcript before sending it.
- **`agent.answer`** names a `request` event by its number. A request is open until an `answered` event names it. The answer to a permission request must be one of the offered options.
- **`_lace/browser`** is a `request` event of the built-in agent that the app answers by itself. The host announces `_meta.lace.browser` to the agent only in Termux, and does not count the request as waiting for the user. `action` is `open` (with `url`), `read`, `screenshot`, `click` (`element`), `type` (`element`, `text`), or `scroll` (`direction`: `up` or `down`). The answer describes the page after it: `{url, title, text, isCut, elements, console, image?}`, or `{error}`. Elements are texts, numbered from 1 by their place in the list. `image` has a `mime` and base64 `data`, and the host does not store the answer. The agent waits for 60 seconds.
- **`_lace/terminal`** is a request of the built-in agent that the host answers by itself, so it also works while the app is closed. `action` is `start` (with `command`), which returns `{terminal, already}`; `read` (`terminal`, `offset`), which returns `{output, start, offset, exit}` with at most the newest 256 KB and the offset to go on from; or `stop` (`terminal`). A failure returns `{error}`. The command runs in the folder of the session and goes on after the turn. A command that still runs is not started twice, and an ended one is replaced. A session reaches only the terminals it started, and at most 5 run at once.
- **`terminal`** events name a terminal that the agent started, or with `closed` one that is gone. They only mean "look at `pty.list` again", so repeating them does no harm.
- **`agent.cancel`** asks the agent to stop and closes its open requests. If the turn has not ended after 10 seconds, the host ends the agent.
- **`agent.rewind`** makes the agent forget a message and everything after it, so that the message can be changed or sent again. It names the message by the number of its `prompt` event, which the host also passes to the agent as `_meta.lace.turn`. Only an agent that announces `_meta.lace.rewind` in its capabilities can do this. It is refused during a turn. Files stay as they are. A `rewound` event names the message. Earlier events stay stored, and the app hides the ones from that number on.
- **Tokens:** a `usage_update` of the built-in agent carries `_meta.lace` with the `input` and `output` tokens of one request. A `size` of 0 means that the size of the context is unknown.
- **`changes`** follows `turn_end` when files differ from the baseline that the host took before the turn. It names the turn by the number of its `prompt` event and lists each file with `created`, `changed`, or `deleted`, line counts, and whether it can be reverted. Anyone may have made these changes, not only the agent. `incomplete` means that the folder was too large to know every file, and `late` that the comparison was made after a restart of the host. A `baseline` event says why the changes of a turn cannot be shown.
- **Baselines** cover regular files that Git's ignore rules do not leave out: content up to 5 MB per file and 100 MB in total, for the last 30 turns of a session.
- **`agent.original`** sends the content of a changed or deleted file from before the turn.
- **`agent.revert`** puts files back, but only those that are still as the turn left them. Others are reported as `conflict`. The current content goes to the trash first, and its id is returned for undo.
- **A running turn** keeps the host alive without an app.
- **`copilot.install`** downloads GitHub's official engine for Copilot and the few system files it needs, about 112 MB, only when the user asks for it. Both downloads have a fixed address and SHA-512. Its output is one JSON object per line, `{done, total}` in bytes. A failed or cancelled download leaves nothing behind. `copilot.state` tells whether this system is supported (`unsupported` otherwise, so far only Android on arm64 is) and whether the engine is installed, and `copilot.remove` deletes it with everything it stored.
- **Copilot** is a service of the built-in agent with `wire: "copilot"`. Its `key` is the access token of the user's own sign-in, which the app gets and renews. The agent runs the engine without its tools, instructions, and MCP servers, so every action goes through the built-in agent's own tools and permission requests. The engine reaches only GitHub's addresses.
- **`lsp.find`** tells which of the given programs are installed.
- **`lsp.run`** is one language server for as long as the request lasts. Input and output are one JSON message per line, at most 32 MB each. The host adds and removes the `Content-Length` framing and does not look at the content, because the app is the LSP client. The answer comes when the server has ended: its exit code or signal, and the last words of its error output. A missing program is `tool_missing`. The end of the input, a cancel, or a lost connection ends the server and its child processes.
- **`lsp.rest`** ends the servers of this connection after the given number of seconds, unless it is called again without one. The app calls it when it leaves the screen, because Android may freeze the app and its timers. A server that ended this way says `rested`.
- **`plugin.list`** gives each installed extension with its id, version, folder, `package.json`, and texts, and the path of the program that runs them. The host carries that program (`extension-host/` in the repository) and writes it out here, so it always matches the app. The app starts it as `node <program>` with `lsp.run`, only in a trusted folder and only for extensions the user turned on. Installing never runs anything.
- **`plugin.install`** takes a `.vsix` file as input. It refuses unsafe names, too many or too large files, and packages without a program. The old version stays until the new one is complete. A package that cannot be used is `bad_extension`.
- **`plugin.link`** uses a folder in place, so the author of a plugin sees changes at the next start. **`plugin.clone`** gets one from a Git address, with Git's progress as output. **`plugin.remove`** deletes an installed extension, and only the link of a linked one.
- **`ssh.hosts`** lists the names in `~/.ssh/config`, without patterns, and tells whether there is an `ssh` program.
- **`ssh.run`** is one connection to a server for as long as the request lasts. See "A host on a server".
- **Cancelling** a request stops the work in the host, not only the display.

### Errors

An error has a `code`, a `message` for logs, and optional `details`. The app writes the text the user sees. The exceptions are `git_failed`, `agent_failed`, `bad_extension`, and `bad_pattern`, whose message explains the cause and is shown.

`not_found`, `exists`, `conflict`, `permission_denied`, `no_space`, `not_a_directory`, `not_a_file`, `not_empty`, `folder_read_only`, `inside_itself`, `too_large`, `untrusted`, `bad_pattern`, `bad_extension`, `git_failed`, `credentials_needed`, `agent_failed`, `unsupported`, `cancelled`, `tool_missing`, `host_outdated`, `internal`

## Changing the protocol

App and host ship together, so messages can change freely. Three things stay stable: the first line (`HOST` or `BOOT`), the version field, and the control socket commands. Raise the protocol version on any incompatible change.
