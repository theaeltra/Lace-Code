---
name: lace-code-host
description: Use when working on lace-host, lace-client, or lace-proto in Lace Code, including starting the host through Termux RUN_COMMAND, the bootstrap script, authentication, frames, file operations, watching, search, or Git.
---

# Lace Code host

Read `docs/PROTOCOL.md` first. For file behavior, also read "Save" and "When things fail" in `docs/ARCHITECTURE.md`.

## Add or change a method

1. Define the types in `lace-proto`. Raise the protocol version if the change is incompatible.
2. Implement it in `lace-host`, in the module for its area.
3. Add the call to `lace-client`.
4. Write an end-to-end test with a real host process and a temporary folder. Include one failure and one cancellation.
5. Update the method table in `docs/PROTOCOL.md`.

## Rules

- Nothing is handled before authentication completes, `host.info` included.
- Never log secrets, tokens, file contents, or the environment.
- Never build a shell string. Use `Command` with separate arguments, and `--` before paths.
- Blocking work goes to `spawn_blocking`. One slow folder must not stall terminals.
- Kill the whole process group when stopping a child, and wait for it so no zombies remain.
- Never delete recursively without going through the trash code. Do not follow symlinks when copying or deleting trees.
- Remove files in tests only inside the test's own temporary folder.

## Files

- **Save through a symlink:** resolve it first, then rename over the real file. Otherwise the link is replaced by a file.
- **Permissions:** copy the mode to the temporary file before the rename. Scripts must stay executable.
- **Shared storage** (`~/storage/shared`) does not support modes, symlinks, or execution, and may ignore case. Treat failing `chmod` there as normal.
- **Rename across filesystems** fails with `EXDEV`. Copy, verify, then delete. Trash in Termux home meets this for files on shared storage.
- **Renaming only the case** (`a.rs` to `A.rs`) must not report `exists` for the same file. On shared storage a direct rename silently does nothing, so go through a temporary name.
- **File names** can be invalid UTF-8. Never call `to_str().unwrap()`.
- **Version check:** compare size and hash, never times. Two writes can share a time, and a touch is no change.

## Watching

- Ignore `Access` events from `notify`. Opening a file produces them and can cause a loop.
- Watch folders, not files. Editors and Git replace files by renaming, which ends a watch on the file itself.
- Combine events for about 100 ms before sending.
- Handle a full queue and the watch limit by sending a rescan event.

## Git

- Read status with `git status --porcelain=v2 -z --branch`. Set `GIT_OPTIONAL_LOCKS=0` for background reads so they do not block the user's commands.
- Set `GIT_TERMINAL_PROMPT=0` outside a terminal. When credentials are needed, offer to run the command in a Lace terminal.
- Opening an untrusted folder must not run Git with its config, since options such as `core.fsmonitor` can start programs. Wait for trust.

## Bootstrap script

- Bash and `coreutils` only. No `curl`, `nc`, or Python.
- Bash reads the script from stdin, so any child that reads stdin eats the rest of it. Wrap everything in a function that is called on the last line, and give children `</dev/null`.
- Close the `/dev/tcp` descriptor before `exec`.
- Test: first install, wrong checksum, interrupted download, two starts at the same time, a running host, and no space left.

## Android traps

- Set the RUN_COMMAND `PendingIntent` as mutable, or the result never arrives.
- Termux's output in the result is cut at 100 KB. Do not use it for data.
- Termux's environment comes from its own setup. Start user shells as login shells instead of copying variables.
- Do not assume `/tmp` or `/bin/sh`. Use `$PREFIX` and `$TMPDIR`.
