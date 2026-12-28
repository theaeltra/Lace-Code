# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 4, navigation, search, Git. The native editor view stays (Phase 1 gate, dev-9).
- **Phases 2 and 3:** built, and the owner reports that everything works, last in dev-27. Open from "Done when": a day of real use and a full storage. Ask him about them when 0.1 is ready. He did not name them in his reports.
- **Done in Phase 4:** Command Palette and Quick Open (`QuickInput.kt`, `QuickOpen.kt`, `find.files` in the host). Search and replace in all files (`ProjectSearch.kt`, `SearchPane.kt`, `lace-find`, `find.text` in the host). Breadcrumbs, back and forward, and symbols (`Breadcrumbs.kt`, `Places.kt`, `highlight/symbols.rs`). Comparing unsaved text with the disk (`diff.rs`, `Review.kt`, `ReviewPane.kt`). Source Control, clone, and folder trust (`git/` in the host, `HostGit.kt`, `SourceControl.kt`, `SourceControlPane.kt`, `GitReview.kt`). Marks of changed lines beside the text (`gutter.rs`, `Gutter.kt`). Saved commands, tasks of `.vscode/tasks.json`, and the Run button (`TaskFile.kt`, `Tasks.kt`, `TasksDialog.kt`).
- **Next task:** the phone test of Phase 4. Every task of the phase is built.
- **Waiting for the owner:** the Phase 4 list below with dev-36, a day of real use and the screen-off test.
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
| 2026-12 | `lace-editor` with all Phase 2 editing features, same file: open, wrap, first colors | Termux, release build | 50 ms, 22 ms, 257 ms |
| 2026-12 | Same, work behind one key press, fetching 60 rows | Termux, release build | median 2.6 ms, 95th percentile 3.2 ms |
| 2026-12 | `lace-editor` with symbols, same file: open, wrap, first colors | Termux, release build | 50 ms, 23 ms, 263 ms |
| 2026-12 | Same, work behind one key press, fetching 60 rows | Termux, release build | median 2.8 ms, 95th percentile 3.1 ms |
| 2026-12 | APK size with all Phase 2 features | CI, dev-22 | 17.1 MB, before the editing features 16.8 MB |
| 2026-12 | APK size with the terminal | CI, dev-27 | 17.6 MB |
| 2026-12 | APK size with all Phase 4 features | CI, dev-36 | 18.4 MB |
| 2026-12 | `find.files` over 20,000 names, one query | Termux, release build | 6 to 26 ms, 64 ms for three words with 2,294 results |
| 2026-12 | Scrolling the 20,000-line file, 120 Hz screen, 726 frames | Phone, dev-22 | median 7.6 ms, 95th percentile 9.8 ms, 0% over 16.7 ms, 0 missed deadlines |
| 2026-12 | Typing in it, 358 frames | Phone, dev-22 | median 11.9 ms, 95th percentile 14.5 ms, 0.6% over 16.7 ms, 171 missed deadlines |
| 2026-12 | Key press to screen, 176 characters | Phone, dev-22 | median 14.5 ms, 95th percentile 20.5 ms, max 27.4 ms |
| 2026-12 | Open that file | Phone, dev-22 | 58 ms, in dev-9 12 ms. The cause was not looked into. |

## Confirmed on the phone

Builds dev-4 to dev-27, Termux 0.118.3, Android 16:

- `startForegroundService` reaches `RunCommandService`, and the result comes back through the `PendingIntent`.
- With `allow-external-apps` off, the app names exactly that step. Termux also shows a notification whose report contains the script with its secret. That secret is useless once the attempt has failed.
- After a restart of the phone, the app connected without Termux being opened first. Seen in the log and from the Termux side.
- Updating to dev-5 replaced the host and removed the dev-4 folder. Seen from the Termux side.
- The owner reports that swiping the app away, Exit in Termux, and a force stop also work. No log for these.
- Editor in dev-9: the owner reports typing, selection, and the test screen work, after being asked to try three keyboards. He did not name the keyboards.
- App shell in dev-15: the owner tested opening, editing, saving, explorer actions with undo, the key row, killing the app with unsaved text, changes from outside, and rotation, and reports "everything looks normal". No log for these.
- Rest of Phase 2 in dev-22: the owner was given a list with selecting, dragging, import, export, sharing, editing features, find and replace, own key row, New Project, shared storage, and the kill, stop, and outside change tests. He reports that he tested all of it and found nothing odd. No log except the measurements.
- Terminal in dev-27: the owner was given a list with typing, `opencode`, `vim`, `htop`, `lazygit`, long output, selecting and pasting, links, several terminals, swiping the app away, rotation, and emoji. He reports no problems. No log.

## Waiting for phone test

Phase 4, from dev-36:

1. Tap the file name in the title bar, or press Ctrl+P: recent files first, then a few letters of a name, `name:12`, `:12`, and `>` for commands. The keyboard comes up, and after closing the cursor is back in the text.
2. Search in the side bar, or Ctrl+Shift+F: results while typing, a tap opens the place. Limit it to a folder with the `…` button. Then replace one result, one file, and everything, and undo it. Try it also with a file that has unsaved text: the change must appear in the editor and Undo there must work.
3. The row below the tabs shows folders, file, and the function around the cursor. Tap the file name there, or press Ctrl+Shift+O: all symbols of the file, a few letters narrow them. Jump to a few places and files, then use the back and forward arrows.
4. Type in a file without saving, then change the same file from Termux. The banner has Compare: use one change from the disk, undo it, then Keep mine or Use disk version. Without a conflict, the same view is under `⋮`, Compare with Saved.
5. Open a folder: the banner says that Git is off. Choose Trust. The explorer then shows letters and colors, and the status bar shows the branch.
6. Source Control in the side bar, best in a test repository: open a changed file, stage one change, commit, and commit everything at once. Discard a file and undo it. Create a branch and switch back. Push and pull.
7. Clone Repository on the start screen, with a public address and with a private one.
8. Marks beside changed lines: green for new, blue for changed, a red wedge where lines are gone. They follow while typing, go away after staging, and a tap opens the comparison. Folding and selecting lines by the number still work.
9. The Run button ▷: the first tap opens the list. Add a command, run it, and tap ▷ again: it runs in the same terminal. A task that still runs offers a restart. In a trusted folder with `.vscode/tasks.json`, its shell tasks are listed too. Hold ▷ for the list.

For the end of Phase 2:

- A day of work on a real project without losing text.
- A full storage while saving. It was not simulated anywhere yet.

From earlier phases:

1. The host survives 30 minutes with the screen off. The owner reported all tests as done, but only 6 minutes lay between getting the list and his log, so this one is still open.
2. Termux missing at first, and Lace Code installed before Termux. **Never ask the owner to test this on his phone:** uninstalling Termux deletes all his projects. Use another phone or an emulator.

## Open problems

| Problem | Known so far |
|---|---|
| `opencode acp` does not answer `session/new` | OpenCode 2.5.1, two tries of 60 seconds, one in an empty folder. `initialize` works. Phase 5 gate. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Typing misses about half of the 120 Hz deadlines | It meets the 60 Hz target. Worth another look only if typing ever feels slow. |
| Dismissing the permission dialog without an answer may show "Android no longer asks" | Android reports both cases the same way. The app settings still work. |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
