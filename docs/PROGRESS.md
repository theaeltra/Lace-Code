# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 0. The Rust side is done and tested in Termux with the real script and a real host process. Both ends ran inside Termux, so the connection from a separate app is still unproven.
- **Next task:** `lace-jni` and the minimal app, then the APK build in CI.
- **Waiting for the owner:** before the first signed APK, he must approve a signing key and the GitHub secrets.

## Measurements

| Date | What | Where | Result |
|---|---|---|---|
| 2026-12 | tree-sitter Rust, 20,000 lines, full parse | Termux, release build | 657 ms |
| 2026-12 | Same file, one edit and reparse | Termux, release build | 4.0 ms |
| 2026-12 | Loopback round trip, 64 bytes | Within Termux | median 47 µs, 99th percentile 187 µs |
| 2026-12 | Bash receives 5 MB over `/dev/tcp` | Within Termux | 48 ms |

## Waiting for phone test

Nothing yet.

## Open problems

| Problem | Known so far |
|---|---|
| Starting the host from a separate app is untested | Read in Termux's documentation and source only. Phase 0. |
| `opencode acp` does not answer `session/new` | OpenCode 2.5.1, two tries of 60 seconds, one in an empty folder. `initialize` works. Phase 5 gate. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Crates were compiled in Termux, not with the NDK | CI in Phase 0 and 1 will show |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
