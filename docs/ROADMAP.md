# Roadmap

Work through the phases in order. Each one ends with something the owner can try on his phone. A **gate** is a phase whose result can change the plan: stop there and report before going on.

Requirement ids refer to `docs/SPEC.md`.

| Phase | Result | Gate |
|---|---|---|
| 0 | The app starts the host in Termux without typing | Yes |
| 1 | The editor view types smoothly | Yes |
| 2 | Projects and files, safe editing | |
| 3 | Terminal. **Version 0.1**, replaces `sshd` | |
| 4 | Quick Open, search, Git, tasks | |
| 5 | Agent panel | Starts with one |
| 6 | Themes, icons, snippets, settings | |
| 7 | Language servers | |
| 8 | Code plugins, public release | Starts with one |

## Phase 0: prove the connection

The whole product depends on this, so it comes before any interface work.

- [x] Workspace, `lace-proto`, `lace-client`, `lace-host` with `host.info` and `fs.list`
- [x] Handshake and frames, with tests for wrong secrets, replays, oversized frames, and slow connections
- [x] Bootstrap script, tested against a local listener in Termux
- [x] Control socket: hand over, status, shutdown
- [x] Minimal app: setup checklist, connect, list `~/projects`, show timings and a log that can be copied
- [x] CI that builds, signs, and checks the APK. The owner approved the signing key.

**Phone test**

- [x] Fresh install: setup succeeds by following only what is on screen
- [x] Connects with Termux open, in the background, not started since boot, and after a force stop
- [x] A missing permission and `allow-external-apps` are named correctly
- [ ] A missing Termux is named correctly
- [x] The host survives the app being swiped away, and the app reattaches
- [ ] The host survives 30 minutes with the screen off
- [x] Updating the app updates the host
- [ ] Works when Lace Code was installed before Termux

**Done when** all of the above pass and the start times are in `docs/PROGRESS.md`.
**If it fails** from a stopped Termux: test opening Termux for a moment as a fallback. If `RUN_COMMAND` does not work at all, stop and rethink D1 with the owner.

## Phase 1: prove the editor view

- [x] `lace-editor`: buffer, edits, undo, selection, UTF-16 positions, property tests
- [x] Highlighting on a worker for Rust, Kotlin, JavaScript, TypeScript, Python, JSON, TOML, Markdown, HTML, CSS, Bash
- [x] Canvas view: drawing, scrolling, wrap, cursor, handles, magnifier, zoom
- [x] IME connection with composition, plus hardware keys
- [x] A test screen with a 20,000-line file and a frame-time display

**Phone test**

- [x] Gboard, Lace Keyboard, and one more keyboard: suggestions, autocorrect, swipe typing, delete by word, voice, emoji
- [x] Performance targets from the specification are measured
- [x] Select, copy, and paste across screens of text

**Done when** typing is correct on all three keyboards and meets the targets.
**If it fails** after focused fixes: compare with `sora-editor` on the same tests and decide with the owner.

## Phase 2: projects and files

- [x] App shell from `docs/DESIGN.md`: title bar, tabs, drawer, status bar, key row, wide layouts
- [x] Command registry, used by every menu and shortcut
- [x] Start screen, folder browser, recents, restore of the last session (FIL-1, FIL-2)
- [x] Explorer with all file actions, drag, multi-select, trash, and undo (FIL-3 to FIL-5)
- [x] Import, share target, export (FIL-6, FIL-7)
- [x] Watching, external changes, conflict choice (FIL-8, EDT-4). Compare comes with the diff view in Phase 4.
- [x] Safe save and hot exit (EDT-2, EDT-3)
- [x] Reconnect without losing state (CON-5)
- [x] Editing features and find in file (EDT-1, EDT-5, EDT-7 to EDT-11)
- [x] New empty project, shared storage notice (FIL-9 in part, FIL-10)

**Done when** the owner edits a real project for a day without losing text, and these pass: kill the app while typing, stop Termux while saving, fill the storage, and change an open file from Termux.

The day of real use and the full storage are still open. The owner tests them after all phases are built.

## Phase 3: terminal, version 0.1

- [x] PTYs in the host, with replay after reattach
- [x] `lace-term` and the terminal view: colors, Unicode width, alternate screen, mouse, bracketed paste.
- [x] IME and key row in the terminal, with Ctrl, Alt, Esc, and arrows.
- [x] Several terminals, selection, links (TRM-1 to TRM-4).
- [x] One tap to open an agent TUI in the project (AGT-1).
- [x] Icon, version name, and install notes for 0.1. A tag `v0.1.0` gives the version name; tagging needs the owner's request.

**Done when** `opencode`, `vim`, `htop`, and `lazygit` work, `cargo build` output stays smooth, and a running program is still there after Android closes the app.

## Phase 4: navigation, search, Git

- [x] Command Palette and Quick Open (NAV-1).
- [x] Project search and replace with preview (NAV-2).
- [x] Breadcrumbs, back and forward, symbols from tree-sitter (NAV-3).
- [x] Diff view, with Compare for conflicts (rest of EDT-4), reused later for agents.
- [x] Source Control, clone, gutter marks (GIT-1 to GIT-3, FIL-9).
- [x] Folder trust (SEC-1).
- [x] Tasks and the Run button (TRM-5).

**Done when** the owner can change, review, commit, and push from Lace without using the terminal.

## Phase 5: agent panel

**Gate passed.** OpenCode 2.5.1 finished a full turn through the host in Termux with a free model: prompt, permission request, file change, end. The test is `opencode_finishes_a_turn` in `crates/lace-host/tests/agents.rs` and runs only by hand. `session/new` is slow, not stuck: 112 seconds with the owner's three plugins, 15 seconds without.

- [x] ACP client in the host, with stored transcripts and replay (AGT-2, CON-6)
- [x] Chat view: streaming, plan, tool calls, terminal output, stop (AGT-4). Built, and changed into a chat that is ready for input after the feedback on dev-46.
- [x] Permission requests and questions (AGT-5).
- [x] Context chips, `@file`, images, "Ask agent" from editor and terminal (AGT-3). Problems follow with the language servers in Phase 7.
- [x] Baselines, review, revert by file and hunk (AGT-6).
- [x] Background turns with notifications (AGT-7). Built with the service type `specialUse` (D13).
- [x] Session list, resume, parallel sessions, agent options (AGT-8, AGT-9).
- [x] Setup for OpenCode, and at least one other ACP agent (AGT-10). Built for OpenCode and Gemini CLI. In Termux, Gemini CLI 0.74.1 starts and asks for a sign-in; no turn was run with it.
- [x] Built-in agent, host part: an ACP agent in the host's own program, with Claude, Gemini, OpenAI, and compatible services, tools, permissions, and stored conversations (AGT-11)
- [x] Built-in agent, app part: API keys in the Android Keystore, choice of service and model (AGT-11, AGT-12). No turn with a real key is known yet.

**Done when** the owner completes a real task: he starts it, leaves the app, returns from the notification, reviews the diff, reverts one hunk, and commits.

## Phase 6: appearance and settings

- [x] VS Code color themes, with scope mapping and workbench colors (EXT-2, EXT-3).
- [x] Icon themes, snippets, language configuration. Snippets come by Tab or from a list until Phase 7 brings suggestions.
- [x] Open VSX: search, details, install, update, remove. Install from `.vsix`.
- [x] Light and high-contrast themes (EXT-1).
- [x] Settings screen, `settings.json`, shortcut editor (EXT-4).

**Done when** ten popular themes from Open VSX look right next to VS Code on the same file, and a broken or hostile `.vsix` does no harm.

## Phase 7: language servers

- [ ] Server management in the host: detect, start when needed, stop when idle, restart limits (LSP-2). Built, waiting for the phone test.
- [ ] Document sync, diagnostics, completion, hover, definition, references (LSP-1). Built, waiting for the phone test.
- [ ] Rename, format, code actions, signature help. Built, waiting for the phone test.
- [ ] First servers: `typescript-language-server`, `clangd`, `rust-analyzer`, and one for Python (Pyright). Built, waiting for the phone test. `rust-analyzer` was never run, because it is not installed on the phone.

**Done when** those servers work on real projects, and memory stays acceptable with an agent running at the same time.

## Phase 8: plugins and public release

**Gate decided by the owner:** plugins are written in JavaScript with a part of VS Code's `vscode` API, and simple VS Code extensions run in the same way. He needs ESLint, Prettier, and Git tools most. On this phone one Node process took about 90 MB, with 1 plugin or with 10, and answered 0.4 s after its start. A WebAssembly version was not measured before he decided.

- [ ] Extension host: a Node program that the host starts, with documents, configuration, commands, messages, and language features. Tried in Termux with ESLint, Prettier, and Git Blame. Built, waiting for the phone test.
- [ ] Install, update, and remove extensions with a program in Termux, from Open VSX, a `.vsix`, a folder, or a Git address. A program is turned on by the user, who is told that it gets full access to Termux. Built, waiting for the phone test.
- [ ] In the app: commands and menus of extensions, messages, pickers, status items, text behind a line, output, their settings, choice of the formatter, format and fix on save. Built, waiting for the phone test. Settings of extensions are only changed in `settings.json`, the settings screen does not list them.
- [ ] ESLint, Prettier, and Git Blame from Open VSX work on real projects. Tried in Termux without the app, on small projects.
- [ ] Panels made of fixed UI parts (tree views). Built, waiting for the phone test.
- [ ] A guide and a template for writing extensions, with a check that runs in Termux. Built, waiting for the phone test. An agent wrote a working extension from it, checked in Termux and not in the app. It needed knowledge of VS Code that the guide lacked, so the guide has tested examples for that now.
- [ ] User guide, licenses screen, release process. Built, waiting for the phone test.

**Done when** the three extensions above work on the phone, an agent can write a working plugin from the documentation alone, and a stranger can set up the app without help.

## Later

- **Web pages of extensions (webviews).** GitLens, Git Graph, and Git History are built around them, so their views do not run. Lace could show the history of a file by itself.
- Debugger (DAP), SSH hosts, notebook view, local web preview, settings sync.
