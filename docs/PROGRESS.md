# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 0. All code is written. The Rust side is tested in Termux. The app is compiled, unit tested, and signed in CI, and the owner has started testing it on his phone.
- **Next task:** the phone test below. Phase 0 is a gate, so Phase 1 starts after it passes.
- **Waiting for the owner:** results of the phone test, best with the text from "Copy log".
- **Signing key:** `~/lace-signing/lace-code.p12` and `lace-code-password.txt` on the phone, with copies in the GitHub secrets. Secrets cannot be read back, so the owner should back up that folder.

## Measurements

| Date | What | Where | Result |
|---|---|---|---|
| 2026-12 | tree-sitter Rust, 20,000 lines, full parse | Termux, release build | 657 ms |
| 2026-12 | Same file, one edit and reparse | Termux, release build | 4.0 ms |
| 2026-12 | Loopback round trip, 64 bytes | Within Termux | median 47 µs, 99th percentile 187 µs |
| 2026-12 | Bash receives 5 MB over `/dev/tcp` | Within Termux | 48 ms |
| 2026-12 | Host built by CI: first install and connection | Within Termux | 332 ms |
| 2026-12 | Same, already installed | Within Termux | 92 ms |

## Confirmed on the phone

Build dev-4, Termux 0.118.3 open, Android 16:

- `startForegroundService` reaches `RunCommandService`, and the result comes back through the `PendingIntent`.
- With `allow-external-apps` off, the app names exactly that step. Termux also shows a notification whose report contains the script with its secret. That secret is useless once the attempt has failed.
- After the setup command, the app installed the host in Termux and started it. This was seen from the Termux side. The app's own log and timings are still to come.

## Waiting for phone test

The list in Phase 0 of `docs/ROADMAP.md`. Order that needs the fewest reinstalls:

1. Install and follow only the screen. Started with dev-4, see above. Still needed: the log after connecting.
2. Note the connection time, then swipe the app away and open it again. The log should show the same process number.
3. Repeat with Termux in the background, after a force stop, and before Termux was opened after a restart.
4. Screen off for 30 minutes, then open the app again.
5. Install the next build over this one. The helper version should change.

## Open problems

| Problem | Known so far |
|---|---|
| `opencode acp` does not answer `session/new` | OpenCode 2.5.1, two tries of 60 seconds, one in an empty folder. `initialize` works. Phase 5 gate. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Editor and terminal crates were compiled in Termux, not with the NDK | CI in Phase 1 will show. The Phase 0 crates build with the NDK. |
| Dismissing the permission dialog without an answer may show "Android no longer asks" | Android reports both cases the same way. The app settings still work. |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
