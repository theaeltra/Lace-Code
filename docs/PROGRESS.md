# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 1. The owner agreed to start it while two Phase 0 phone tests stay open, see below.
- **Done:** all Phase 1 code: `lace-editor`, its JNI module, `EditorView` with touch, keyboard input, and the test screen ("Try the editor" on the setup screen). It builds in CI. **The view and keyboard input have never run on a phone yet.**
- **Next task:** the Phase 1 gate. Fix what the owner finds in build dev-8, and compare his "Measure" results with the targets in `docs/SPEC.md`. Phase 2 starts only after he confirms.
- **Waiting for the owner:** the editor test and the screen-off test, both below.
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

## Confirmed on the phone

Builds dev-4 and dev-5, Termux 0.118.3, Android 16:

- `startForegroundService` reaches `RunCommandService`, and the result comes back through the `PendingIntent`.
- With `allow-external-apps` off, the app names exactly that step. Termux also shows a notification whose report contains the script with its secret. That secret is useless once the attempt has failed.
- After a restart of the phone, the app connected without Termux being opened first. Seen in the log and from the Termux side.
- Updating to dev-5 replaced the host and removed the dev-4 folder. Seen from the Termux side.
- The owner reports that swiping the app away, Exit in Termux, and a force stop also work. No log for these.

## Waiting for phone test

1. The host survives 30 minutes with the screen off. The owner reported all tests as done, but only 6 minutes lay between getting the list and his log, so this one is still open.
2. The editor, build dev-8, with Gboard, Lace Keyboard, and one more keyboard: suggestions, autocorrect, swipe typing, delete by word, voice, emoji.
3. "Measure" in the test screen on the 20,000-line file: the copied result goes into the table above.
4. Select, copy, and paste across several screens of text, with handles, magnifier, and zoom.
5. Termux missing at first, and Lace Code installed before Termux. **Never ask the owner to test this on his phone:** uninstalling Termux deletes all his projects. Use another phone or an emulator.

## Open problems

| Problem | Known so far |
|---|---|
| `opencode acp` does not answer `session/new` | OpenCode 2.5.1, two tries of 60 seconds, one in an empty folder. `initialize` works. Phase 5 gate. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Terminal crates were compiled in Termux, not with the NDK | CI in the terminal phase will show. The editor crates build with the NDK. |
| Dismissing the permission dialog without an answer may show "Android no longer asks" | Android reports both cases the same way. The app settings still work. |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
