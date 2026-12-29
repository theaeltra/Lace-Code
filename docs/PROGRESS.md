# Progress

Handover notes between sessions. Keep it short: replace old text instead of adding to it.

## Now

- **Phase:** 8, plugins, on the owner's request. Phase 7 is built, and its phone test is open. The native editor view stays (Phase 1 gate, dev-9).
- **Phases 2 to 6:** built, and the owner accepted them, last in dev-64. For Phase 6 he said to go on, without naming single points. For Phase 5 he reported this in general, without naming single points. Whether he tried the built-in agent with a real API key is not known.
- **Done in Phase 7:** the host finds, runs, and ends language servers (`lsp.*`). The app is the LSP client. Tried in Termux with real servers and one wrong file each: `typescript-language-server`, `clangd` 21.1.8, and `pyright-langserver` all reported the mistake. `lace-editor` reports edits to servers and takes their problems, edits, and suggestions. The app has the client: problems, suggestions, signature help, info, definition, references, rename, format, quick fixes, server state with installation, and two settings. The app part was only tested in CI with a fake server, never with a real one or on a phone.
- **TypeScript:** version 7 is a native program without a package for Android and without `tsserver.js`, so `typescript-language-server` refuses to start with it. The test above used TypeScript 4.9.5, which another package had brought. The app offers `typescript@6` for the installation. That version was not tried yet. When no TypeScript works, the app now uses the one that `vscode-langservers-extracted` brings (tried in Termux by hand: the second `initialize` is accepted and gives completions).
- **Feedback on dev-69:** the owner saw no suggestions in any language. Most likely cause, found by reading: the list only had snippets of installed extensions and answers of servers, so without both it stayed empty, and his TypeScript 7 stops the server. Lace now brings its own snippets, keywords, and words of the file. He said to go on with Phase 8 right after this fix and named no other point of the list.
- **Gate of Phase 8:** decided by the owner, JavaScript in the style of VS Code (D9). He needs ESLint, Prettier, and Git tools.
- **Done in Phase 8:** `extension-host/`, a Node program without dependencies that gives extensions a part of the `vscode` API and speaks LSP plus `lace/*` messages with the app. In Termux, Prettier 12.4.0 formats, ESLint 3.0.34 reports problems and fixes, and Git Blame 14.0.0 shows its status item. The host installs, links, clones, lists, and removes such extensions (`plugin.*`).
- **App part of Phase 8:** installing and turning on extensions with a program, several servers for one file, commands, messages, status items, output, text behind a line, panels, menus, choice of the formatter, tidying before saving, New Extension with a guide and `check.mjs`, licenses page, `docs/GUIDE.md`, `docs/RELEASING.md`. Tested in CI with fakes only. The app and the real extensions never ran together.
- **Next task:** the phone test of Phase 8. An agent already wrote a working extension with only the guide and `check.mjs`, in Termux and not in the app. The gaps it named are filled with examples that the tests run.
- **Other ACP agents in Termux:** Gemini CLI 0.74.1 answers and asks for a sign-in. The ACP adapters of Claude (0.120.1) and Codex (2.18.0), installed without their optional packages, stop because they need a native program for Linux, and the installed GitHub Copilot CLI (1.0.128) finds no package for Android. They were not tried further, so only OpenCode and Gemini CLI are offered. Any other command can be entered.
- **Waiting for the owner:** the lists "Phase 8, from dev-80" and "Phase 7, from dev-80" below, above all whether suggestions appear now (point 3). He tests a day of real use, a full storage while saving, and 30 minutes with the screen off after all phases are built. Do not ask again before that.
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
| 2026-12 | APK size with themes, extensions, and settings | CI, dev-64 | 20.4 MB |
| 2026-12 | APK size with language server support | CI, dev-69 | 20.5 MB |
| 2026-12 | APK size with built-in snippets, keywords, and words as suggestions | CI, dev-72 | 20.6 MB |
| 2026-12 | APK size with extensions that have a program | CI, dev-80 | 20.8 MB |
| 2026-12 | `find.files` over 20,000 names, one query | Termux, release build | 6 to 26 ms, 64 ms for three words with 2,294 results |
| 2026-12 | Scrolling the 20,000-line file, 120 Hz screen, 726 frames | Phone, dev-22 | median 7.6 ms, 95th percentile 9.8 ms, 0% over 16.7 ms, 0 missed deadlines |
| 2026-12 | Typing in it, 358 frames | Phone, dev-22 | median 11.9 ms, 95th percentile 14.5 ms, 0.6% over 16.7 ms, 171 missed deadlines |
| 2026-12 | Key press to screen, 176 characters | Phone, dev-22 | median 14.5 ms, 95th percentile 20.5 ms, max 27.4 ms |
| 2026-12 | `opencode acp` 2.5.1 answers `session/new`, one try each | Termux | 112 s with the owner's three plugins, 15 s without |
| 2026-12 | Open that file | Phone, dev-22 | 58 ms, in dev-9 12 ms. The cause was not looked into. |

## Confirmed on the phone

Builds dev-4 to dev-64, Termux 0.118.3, Android 16:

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
- Phase 6 in dev-64: the owner was given a list with the built-in themes, Open VSX, `.vsix` files, icon themes, snippets, settings, `settings.json`, and shortcuts. He answered that it is fine and to go on. No log, and no word on single points. The comparison of ten themes with VS Code side by side was not done.

## Waiting for phone test

Phase 8, from dev-80. It needs `pkg install nodejs` and a trusted project:

1. Extensions, All: install Prettier. A question explains that it gets full access to Termux. After Turn on, its page says that it runs.
2. Format Document in a JavaScript or CSS file. With a second formatter for the file, a list asks which one to use.
3. Turn on Format on save in the settings and save. With the extension turned off, saving still works at once.
4. ESLint in a project with its own `eslint` and configuration: problems, Quick Fix, and Fix on save.
5. Git Blame in a repository: who changed the line, behind the line and in the status bar.
6. New Extension in the menu of the view: the example shows its panel with TODO lines. Change it, then Restart Extensions.
7. The page of a broken extension shows the error and its output. The others go on.
8. Turn an extension off, remove it, and restart the app: it stays off and gone.
9. About in the gear menu, Licenses: every entry opens.

Phase 7, from dev-80:

1. Open a trusted project and a Python or C file. The status sheet names the language server and its state. For a missing server it shows the command and offers to run it in a terminal.
2. Make a mistake: a wavy line appears under it, the status bar names it at the cursor, and Problems lists it. It goes away after the correction.
3. Type a name, or a dot after one: suggestions appear near the cursor. Tap one, or use the arrows with Enter or Tab. Escape closes them. Typing stays fast. Try each keyboard.
4. Inside the brackets of a call the current parameter is marked.
5. Long press a name: Go to Definition, Info, Quick Fix. Then go back with the arrow. Find the references from the palette.
6. Rename a name that several files use, look at the files, and use Undo.
7. Format a file, and undo it.
8. Leave the app for more than five minutes and come back: problems and suggestions work again.
9. Turn language servers off in the settings: marks and suggestions of servers are gone.
10. TypeScript needs version 6, because version 7 has no program for Android. The status sheet shows what the server says.
11. Memory with a language server and an agent running at the same time.

After all phases, as the owner decided:

- A day of work on a real project without losing text.
- A full storage while saving. It was not simulated anywhere yet.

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
