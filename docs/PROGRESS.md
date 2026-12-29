# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 5, agent panel. The native editor view stays (Phase 1 gate, dev-9).
- **Phases 2 to 4:** built, and the owner reports that everything works, last in dev-36.
- **Done in Phase 5:** the gate (one full turn with the real OpenCode and a free model, in Termux), the ACP client in the host (`agent.*`), and the agent panel in the app with chat, permission requests, questions, sessions, and options, with attached files, text, terminal output, and images.
- **Feedback on dev-46:** the owner could not start a session in the panel ("Terjadi kesalahan di Termux"), so he only used the agent in the terminal, and the notification he saw was OpenCode's own. Cause: the host dev-37 was kept because a terminal was open, and it does not know `agent.*`. He also expected a chat like GitHub Copilot Chat in VS Code. The app now names an older host and offers to update it, and the panel opens as a chat with the input ready. Neither was seen on a phone yet.
- **Next task:** the phone test of Phase 5, with the chat and the built-in agent (AGT-11, AGT-12). The built-in agent was only tested against a scripted service. No turn with a real service and a real key was run.
- **Other ACP agents in Termux:** Gemini CLI 0.74.1 answers and asks for a sign-in. The ACP adapters of Claude (0.120.1) and Codex (2.18.0), installed without their optional packages, stop because they need a native program for Linux, and the installed GitHub Copilot CLI (1.0.128) finds no package for Android. They were not tried further, so only OpenCode and Gemini CLI are offered. Any other command can be entered.
- **Waiting for the owner:** the list "Phase 5, from dev-53" below. He said that he tests a day of real use, a full storage while saving, and 30 minutes with the screen off after all phases are built. Do not ask again before that.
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
| 2026-12 | APK size with all Phase 5 features except the built-in agent | CI, dev-48 | 18.9 MB |
| 2026-12 | APK size with the built-in agent | CI, dev-53 | 20.2 MB |
| 2026-12 | `find.files` over 20,000 names, one query | Termux, release build | 6 to 26 ms, 64 ms for three words with 2,294 results |
| 2026-12 | Scrolling the 20,000-line file, 120 Hz screen, 726 frames | Phone, dev-22 | median 7.6 ms, 95th percentile 9.8 ms, 0% over 16.7 ms, 0 missed deadlines |
| 2026-12 | Typing in it, 358 frames | Phone, dev-22 | median 11.9 ms, 95th percentile 14.5 ms, 0.6% over 16.7 ms, 171 missed deadlines |
| 2026-12 | Key press to screen, 176 characters | Phone, dev-22 | median 14.5 ms, 95th percentile 20.5 ms, max 27.4 ms |
| 2026-12 | `opencode acp` 2.5.1 answers `session/new`, one try each | Termux | 112 s with the owner's three plugins, 15 s without |
| 2026-12 | Open that file | Phone, dev-22 | 58 ms, in dev-9 12 ms. The cause was not looked into. |

## Confirmed on the phone

Builds dev-4 to dev-36, Termux 0.118.3, Android 16:

- `startForegroundService` reaches `RunCommandService`, and the result comes back through the `PendingIntent`.
- With `allow-external-apps` off, the app names exactly that step. Termux also shows a notification whose report contains the script with its secret. That secret is useless once the attempt has failed.
- After a restart of the phone, the app connected without Termux being opened first. Seen in the log and from the Termux side.
- Updating to dev-5 replaced the host and removed the dev-4 folder. Seen from the Termux side.
- The owner reports that swiping the app away, Exit in Termux, and a force stop also work. No log for these.
- Editor in dev-9: the owner reports typing, selection, and the test screen work, after being asked to try three keyboards. He did not name the keyboards.
- App shell in dev-15: the owner tested opening, editing, saving, explorer actions with undo, the key row, killing the app with unsaved text, changes from outside, and rotation, and reports "everything looks normal". No log for these.
- Rest of Phase 2 in dev-22: the owner was given a list with selecting, dragging, import, export, sharing, editing features, find and replace, own key row, New Project, shared storage, and the kill, stop, and outside change tests. He reports that he tested all of it and found nothing odd. No log except the measurements.
- Terminal in dev-27: the owner was given a list with typing, `opencode`, `vim`, `htop`, `lazygit`, long output, selecting and pasting, links, several terminals, swiping the app away, rotation, and emoji. He reports no problems. No log.
- Phase 4 in dev-36: the owner was given a list with Quick Open, project search and replace, breadcrumbs and symbols, Compare, folder trust, Source Control, clone, gutter marks, and the Run button. He reports that he tested it and that it is fine. No log.

## Waiting for phone test

After all phases, as the owner decided:

- A day of work on a real project without losing text.
- A full storage while saving. It was not simulated anywhere yet.

Phase 5, from dev-53:

0. With a terminal still open in an older host, a banner offers "Close terminals and update". After that the log shows the host with the same version as the app. This ends the running terminals.
1. The sparkle button opens a chat with the input ready. Write a message and send it: with three OpenCode plugins the start took about two minutes in Termux, and the message waits in the conversation meanwhile. Agent, model, and mode are chosen below the input. Older conversations are behind the history button.
2. Send a message. The answer streams, and reading further up is not interrupted. Stop ends the turn.
3. Ask for a change in a file. The permission card shows the path and the diff. Try Reject and Once.
4. Ask for a command. The card shows the full command.
5. Swipe the app away during a turn and come back. The conversation is complete, and an open question is still there.
6. Change the model and the mode, open an older session, delete one.
7. The terminal way still works, from the panel's menu.
8. Select text in the editor, then "Ask agent". Attach a file with `@`, selected terminal output, and an image. Only what the chips show is sent.
9. After a turn that changed files, open one from "Changed during this turn". Revert one change, undo it, revert the file. Back in the list, revert everything and use Undo.
10. Send a longer task. Android asks once about notifications. Leave the app: an ongoing notification shows the agent at work, then "done". Try it with a request in between: tapping "needs your answer" opens the full request. Try Stop in the notification, and swiping the app away during a turn.
11. "Choose agent" offers OpenCode and Gemini CLI. With Gemini CLI, a new chat offers to install it, then to sign in. Only if he wants to use it.
    With "Lace" it asks for an API key instead (Claude, OpenAI, Gemini, or a compatible service). Then nothing has to be installed. Try one small task in Ask mode, change the model, close and open the app (the key is still there), and delete the key (the next message asks for one). This is billed to the key's account, so only if he wants to use it.

From earlier phases:

1. The host survives 30 minutes with the screen off. The owner reported all tests as done, but only 6 minutes lay between getting the list and his log, so this one is still open. He tests it after all phases.
2. Termux missing at first, and Lace Code installed before Termux. **Never ask the owner to test this on his phone:** uninstalling Termux deletes all his projects. Use another phone or an emulator.

## Open problems

| Problem | Known so far |
|---|---|
| `opencode acp` answers `session/new` only after 112 seconds | It loads the owner's plugins one after another first. Why each takes 16 to 50 seconds is not known. The panel must show that the agent is still starting. |
| A full disk during installation is untested | The script handles it, but Termux offers no simple way to simulate it |
| Typing misses about half of the 120 Hz deadlines | It meets the 60 Hz target. Worth another look only if typing ever feels slow. |
| Dismissing the permission dialog without an answer may show "Android no longer asks" | Android reports both cases the same way. The app settings still work. |

## Changes to the plan

Record here when a decision in `docs/ARCHITECTURE.md` changes, with the reason.
