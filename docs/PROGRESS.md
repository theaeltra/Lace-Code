# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 2. The owner confirmed the Phase 1 gate with build dev-9: "all fine, I tested it". The native editor view stays.
- **Done in Phase 2:** the host's file operations, and the first usable app: start screen, folder browser, explorer, tabs, saving, hot exit, conflicts, reconnecting, key row. The logic behind saving, closing, and moving is covered by JVM tests in CI with a fake host. **The screens have never been seen on a phone.**
- **Next task:** fix what the owner finds in the test below. Then drag and multi-select in the explorer, import and export, Compare for conflicts, and the editing features.
- **Waiting for the owner:** the test of the app shell (dev-15 or later), and the screen-off test whenever it suits him.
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
| 2026-12 | Connection right after a phone restart, host already installed | Phone, dev-5 | 2,296 ms |
| 2026-12 | Request round trip, median of 21 | Phone, dev-5, right after restart | 1,425 µs |
| 2026-12 | List `~/projects`, 9 entries | Phone, dev-5, right after restart | 18 ms |
| 2026-12 | `lace-editor`, 20,000-line Rust file: open, wrap at 45 columns, first colors | Termux, release build | 48 ms, 20 ms, 250 ms |
| 2026-12 | Same file, work behind one key press, fetching 60 rows | Termux, release build | median 2.4 ms, 95th percentile 2.8 ms |
| 2026-12 | APK size with the editor, 11 grammar crates, and the font | CI, dev-8 | 15.4 MB, before 2.6 MB. `liblace_jni.so` is 13.6 MB, stored uncompressed. |
| 2026-12 | Scrolling the 20,000-line file, 120 Hz screen, 724 frames | Phone, dev-9 | median 7.3 ms, 95th percentile 10.0 ms, 0% over 16.7 ms, 2 missed deadlines |
| 2026-12 | Typing in it, 363 frames | Phone, dev-9 | median 12.0 ms, 95th percentile 14.6 ms, 0% over 16.7 ms, 178 missed deadlines |
| 2026-12 | Key press to screen, 181 characters | Phone, dev-9 | median 15.0 ms, 95th percentile 20.8 ms, max 22.8 ms. The target is 33 ms. |
| 2026-12 | Install the new host and connect; list `~/projects` | Phone, dev-9 | 479 ms; 6 ms |

## Confirmed on the phone

Builds dev-4 to dev-9, Termux 0.118.3, Android 16:

- `startForegroundService` reaches `RunCommandService`, and the result comes back through the `PendingIntent`.
- With `allow-external-apps` off, the app names exactly that step. Termux also shows a notification whose report contains the script with its secret. That secret is useless once the attempt has failed.
- After a restart of the phone, the app connected without Termux being opened first. Seen in the log and from the Termux side.
- Updating to dev-5 replaced the host and removed the dev-4 folder. Seen from the Termux side.
- The owner reports that swiping the app away, Exit in Termux, and a force stop also work. No log for these.
- Editor in dev-9: the owner reports typing, selection, and the test screen work, after being asked to try three keyboards. He did not name the keyboards.

## Waiting for phone test

App shell, from dev-15:

- Open Folder, choose a project, open files, edit, and save. Check the result from Termux.
- Explorer: new file and folder, rename, duplicate, cut and paste, delete with Undo.
- Key row: Esc, Tab, arrows, and Ctrl followed by a letter from the soft keyboard.
- Kill the app while there is unsaved text. It must be back on the next start.
- Change an open file from Termux, once without and once with unsaved text in the app.
- Run `exit` in Termux from its notification while the app is open. The app must connect again by itself.
- Rotation, and a tablet or landscape width of 600dp and more.

From earlier phases:

1. The host survives 30 minutes with the screen off. The owner reported all tests as done, but only 6 minutes lay between getting the list and his log, so this one is still open.
2. Termux missing at first, and Lace Code installed before Termux. **Never ask the owner to test this on his phone:** uninstalling Termux deletes all his projects. Use another phone or an emulator.

## Open problems

| Problem | Known so far |
|---|---|
| `opencode acp` does not answer `session/new` | OpenCode 2.5.1, two tries of 60 seconds, one in an empty folder. `initialize` works. Phase 5 gate. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Terminal crates were compiled in Termux, not with the NDK | CI in the terminal phase will show. The editor crates build with the NDK. |
| Typing misses about half of the 120 Hz deadlines | It meets the 60 Hz target. Worth another look only if typing ever feels slow. |
| Dismissing the permission dialog without an answer may show "Android no longer asks" | Android reports both cases the same way. The app settings still work. |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
