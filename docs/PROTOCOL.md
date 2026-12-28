# Host protocol

How the app starts `lace-host` in Termux and talks to it. `crates/lace-proto` is the source of truth for exact types once it exists. This file explains the rules behind them.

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
- Never put a secret in arguments, in the label, or in a log.
- Termux documents `startService`. `startForegroundService` is probably needed when Termux is not running, since its service enters the foreground on creation. Phase 0 must test both cases.
- The pending intent reports setup errors, such as a missing `allow-external-apps`. For a successful start it reports only when the host exits.

### The bootstrap script

A short Bash script that uses only Bash, `coreutils`, and `/dev/tcp`. It must:

1. Set `umask 077`, and stop on errors.
2. Use the installed binary if the version folder exists and its SHA-256 matches.
3. Otherwise connect to the port, send `BOOT <token>`, and write the reply to a temporary file in the same folder. Check the SHA-256, then `chmod 700` and `mv` it into place.
4. `exec lace-host connect` and pass the port and secret through a file descriptor.

The checksum arrives by intent, not by TCP, so a wrong download cannot be installed. A Bash script given on stdin was able to receive 5 MB over `/dev/tcp` on this phone, with both ends inside Termux.

Older binaries are removed after a new version connects, except one that is still running.

### One host at a time

`lace-host connect` first tries the control socket at `~/.local/state/lace-code/host.sock`.

- **A host answers:** pass it the port and secret, then exit. The running host dials the app. Terminals and agents are still there.
- **No host answers:** take the lock, open the socket, become the host, and dial. The process stays in the foreground of its Termux task, which keeps Termux's service alive.

The control socket has three commands that **must never change**: `attach`, `status`, and `shutdown`. They let a new version talk to an old host. If the running host has another protocol version, the app says so, lists the running terminals and agents, and asks before restarting it.

A host with no terminals, no agents, and no connected app exits after 10 minutes.

## Authentication

Any app with `INTERNET` permission can connect to a loopback port, and can see that it is open. Both sides must prove they know the secret before either sends anything else.

```text
host → app   HOST, version, nonce_h (32 bytes)
app  → host  nonce_a (32 bytes), HMAC(secret, "lace-app"  | version | nonce_h | nonce_a)
host → app                       HMAC(secret, "lace-host" | version | nonce_h | nonce_a)
```

- HMAC-SHA256, compared in constant time.
- The secret works for one connection and expires after 30 seconds. The boot token works once.
- Close after a wrong answer, a frame over the limit, or 5 seconds without completing. A failed attempt does not use up the secret, so another app cannot block the real host.
- Allow at most 8 unauthenticated connections at a time. Stop listening once the host is connected.
- The data is not encrypted. It stays inside the phone, and an app that could read loopback traffic would need root.

## Frames

```text
u32 length (little endian) │ u8 kind │ u32 stream id │ payload
```

| Kind | Payload |
|---|---|
| `request`, `response`, `event` | JSON |
| `data` | Raw bytes for the stream: file content, terminal output |
| `credit` | Number of bytes the receiver can take |
| `end`, `cancel` | Empty, or a JSON error |

- A frame is at most 64 KB. Larger content becomes a stream.
- Each stream has its own credit, starting at 256 KB. A terminal that prints without end must not delay a file save.
- Control frames go before data frames in the send queue.
- JSON is used because it is easy to log and both sides are rarely busy with it. Large or frequent data uses `data` frames.
- Unknown fields are ignored. An unknown method returns `unsupported`.
- Paths are bytes on Linux. Send them as UTF-8, and give names that are not UTF-8 an opaque id so they can still be shown, renamed, and deleted.

## Methods

| Area | Methods |
|---|---|
| Host | `host.info`, `host.ping`, `host.shutdown` |
| Files | `fs.list`, `fs.stat`, `fs.read`, `fs.write`, `fs.create`, `fs.mkdir`, `fs.rename`, `fs.copy`, `fs.trash`, `fs.restore`, `fs.archive` |
| Watching | `watch.set` (the full set of watched paths), event `watch.changed` |
| Finding | `find.files`, `find.text`, `find.replace` |
| Git | `git.status`, `git.diff`, `git.stage`, `git.unstage`, `git.discard`, `git.commit`, `git.branches`, `git.switch`, `git.run` (fetch, pull, push, clone, with progress) |
| Terminals | `pty.open`, `pty.attach`, `pty.resize`, `pty.close`, `pty.list` |
| Language servers | `lsp.start`, `lsp.stop`, plus one stream of LSP messages per server |
| Agents | `agent.list`, `agent.start`, `agent.attach`, `agent.prompt`, `agent.cancel`, `agent.answer`, `agent.set_option`, `agent.stop` |
| Turns | `turn.changes`, `turn.diff`, `turn.revert` |

### Rules by area

- **`fs.write`** carries `expected`: a version, `absent`, or `any`. The app uses `any` only after the user chose to overwrite.
- **`fs.rename`, `fs.copy`** never overwrite by default. They return `exists`, and the user chooses replace, keep both, or skip.
- **`watch.changed`** only means "check again". The app then asks for the current state. If events overflow, the host sends a rescan event.
- **`pty.attach`** takes the last byte offset the app saw. The host replies from a 1 MB ring buffer per terminal, or says how much was lost. After a loss, the app resets the grid and triggers a resize so full-screen programs redraw.
- **`agent.attach`** takes the last event number and replays what came after it. An unanswered permission request is always sent again.
- **Cancelling** a request stops the work in the host, not only the display.

### Errors

An error has a `code`, a `message` for logs, and optional `details`. The app writes the text the user sees.

`not_found`, `exists`, `conflict`, `permission_denied`, `no_space`, `not_a_directory`, `not_empty`, `too_large`, `untrusted`, `unsupported`, `cancelled`, `tool_missing`, `internal`

## Changing the protocol

App and host ship together, so messages can change freely. Three things stay stable: the first line (`HOST` or `BOOT`), the version field, and the control socket commands. Raise the protocol version on any incompatible change.
