# Specification

## Goal

Open Lace Code, tap a project that lives in Termux, and work: edit, run, search, commit, and use an AI agent, in an interface that users of desktop code editors already know.

The problem today is that other Android editors need `sshd` started by hand before they can reach a Termux project, or they have an uncomfortable interface.

**The owner's test for success:** from a closed app to an open project without opening Termux or typing a command, every day, after a one-time setup.

## Priorities

When two goals conflict, the higher one wins.

1. Never lose text or files
2. Open Termux projects with zero typing
3. Smooth, correct typing
4. Familiar to users of desktop code editors and comfortable for thumbs
5. Excellent use of AI agents
6. Low battery and memory use
7. More features

## Users and target

| Item | Value |
|---|---|
| First user | The owner, on an Infinix X6833B, Android 16, 7.5 GB RAM |
| Android | minSdk 26, targetSdk 36 |
| ABI | arm64-v8a only |
| Termux | 0.109 or later, GitHub or F-Droid build |
| Application id | `io.github.theaeltra.lacecode` |
| Interface languages | English (default) and Indonesian |
| Distribution | Signed APK from GitHub Actions |

## Out of scope

- Web pages (webviews), custom editors, debuggers, and notebooks of VS Code extensions. Their programs run with a part of the `vscode` API only.
- Microsoft's Marketplace. Its terms limit use to Microsoft products, so Lace uses Open VSX.
- A bundled Linux environment. Termux is the environment.
- Servers that do not run Linux with Bash on x86_64 or arm64.
- A debugger (DAP), Jupyter notebooks, and live collaboration, for now.
- iOS and desktop.

## Requirements

**P** is the development phase that delivers the requirement.

### Connection

| ID | Requirement | P |
|---|---|---|
| CON-1 | The app starts the host in Termux by itself. `sshd` is never needed. | 0 |
| CON-2 | First-run setup takes one permission and one pasted command, with a check that says which step is missing. | 0 |
| CON-3 | The app installs and updates the host without internet. App and host versions always match. | 0 |
| CON-4 | Another app on the phone cannot read files or run commands through Lace. | 0 |
| CON-5 | If the host dies, open editors stay usable, unsaved text stays safe, and the app reconnects by itself. | 2 |
| CON-6 | Terminals and agents survive when Android closes the app. | 3, 5 |
| CON-7 | The app opens projects on a Linux server with the `ssh` of Termux, its keys, and its settings. Projects and unsaved text of the server and the phone never mix. | Later |

### Projects and files

| ID | Requirement | P |
|---|---|---|
| FIL-1 | The start screen lists recent projects and opens one with a tap. | 2 |
| FIL-2 | A folder browser reaches Termux home, `$PREFIX`, and shared storage, with a tappable path and pinned folders. | 2 |
| FIL-3 | The explorer can create, rename, move, copy, duplicate, and delete, for one or many items. | 2 |
| FIL-4 | Move works by drag, and by "Move to…" with a folder browser. | 2 |
| FIL-5 | Delete goes to a Lace trash with Undo. | 2 |
| FIL-6 | Import files or whole folders from the Android picker and the share sheet. | 2 |
| FIL-7 | Export or share files and folders (as a ZIP) to other apps. | 2 |
| FIL-8 | The explorer follows changes made by other programs, such as `git` or an agent. | 2 |
| FIL-9 | Create a project: empty folder, or `git clone` from a URL. | 2, 4 |
| FIL-10 | Projects on shared storage show a notice that executables and symlinks do not work there, with "Copy to Termux home". | 2 |

### Editing

| ID | Requirement | P |
|---|---|---|
| EDT-1 | Tabs, preview tabs, dirty marker, and undo that survives switching tabs. | 2 |
| EDT-2 | Unsaved text survives an app kill, a reboot, and a host crash. | 2 |
| EDT-3 | Save never leaves a half-written file. It keeps permissions, symlinks, encoding, and line endings. | 2 |
| EDT-4 | If a file changed on disk while it had unsaved edits, the user picks: compare, keep mine, or take disk. | 2 |
| EDT-5 | Highlighting for common languages, line numbers, indent guides, bracket matching, word wrap, folding. | 1, 2 |
| EDT-6 | Works with ordinary Android keyboards, with composition and suggestions, and with Lace Keyboard. | 1 |
| EDT-7 | Physical keyboard and mouse, with the usual shortcuts of VS Code. | 2 |
| EDT-8 | Multiple cursors, "select next occurrence", move and duplicate line, toggle comment, auto-close brackets. | 2 |
| EDT-9 | Find and replace in the file with case, word, and regex options. | 2 |
| EDT-10 | A key row above the keyboard: Tab, Esc, Ctrl, Alt, arrows, and symbols. It can be hidden and reordered. | 2 |
| EDT-11 | Large files open without freezing. Above the limits in the architecture, highlighting turns off. | 1 |

### Terminal

| ID | Requirement | P |
|---|---|---|
| TRM-1 | Several terminals, opened in the project folder, with the user's own shell and environment. | 3 |
| TRM-2 | Full-screen programs work: `opencode`, `vim`, `htop`, `lazygit`. | 3 |
| TRM-3 | Selection, copy, paste, scrollback, and pinch to zoom. | 3 |
| TRM-4 | Tapping `path:line:col` opens the file there. Tapping a `localhost` URL offers to open it in the website preview. | 3 |
| TRM-5 | Tasks: run saved commands from a Run menu, and read `.vscode/tasks.json` shell tasks after the folder is trusted. | 4 |

### Navigation, search, Git

| ID | Requirement | P |
|---|---|---|
| NAV-1 | Command palette with every command. Quick Open for files, with `>`, `:`, and `@` prefixes as in VS Code. | 4 |
| NAV-2 | Search and replace across the project, respecting `.gitignore`, with results as they arrive. | 4 |
| NAV-3 | Breadcrumbs, back and forward, go to line, go to symbol. | 4 |
| GIT-1 | Source Control view: changes, diff, stage, unstage, discard, commit, branch, push, pull. | 4 |
| GIT-2 | Change marks in the gutter and colors in the explorer. | 4 |
| GIT-3 | Uses the Git, credentials, and hooks already set up in Termux. Lace stores no Git credentials. | 4 |

### AI agents

| ID | Requirement | P |
|---|---|---|
| AGT-1 | Agent TUIs work in the terminal, with one tap to open one in the project. | 3 |
| AGT-2 | A native Agent panel talks to any ACP agent. Lace's own agent is the first choice, and others can be chosen. | 5 |
| AGT-3 | Send context by touch: current file, selection, problem, terminal output, image, `@file`. | 5 |
| AGT-4 | Show the plan, tool calls, and commands while they run. Stop is always visible. | 5 |
| AGT-5 | Permission requests show the exact command or diff, and never disappear by accident. | 5 |
| AGT-6 | After each turn: list changed files, view diffs, keep or revert by file or by hunk. | 5 |
| AGT-7 | A running turn continues with the app closed, and a notification reports "done" or "needs you". | 5 |
| AGT-8 | Sessions can be listed, resumed, and run side by side. | 5 |
| AGT-9 | Model, mode, and slash commands come from the agent itself. | 5 |
| AGT-10 | Other agents keep their own sign-in. Lace never reads or stores their credentials. | 5 |
| AGT-11 | A built-in agent works without installing another one. It talks to Claude, Gemini, OpenAI, or a compatible service with the user's own API key. | 5 |
| AGT-12 | The user's API keys, and the sign-in for GitHub Copilot, are encrypted with a key from the Android Keystore. They are never written to Termux storage, transcripts, logs, or the environment of a program. | 5 |
| AGT-13 | GitHub Copilot can be used as a service of the built-in agent, only through GitHub's official SDK runtime and the user's own sign-in to Lace Code's GitHub App. The runtime is downloaded on request and can be removed. | 9 |
| AGT-14 | The built-in agent brings skills (pstack by Lauren Tan) that work with every model. The user can turn off single ones or all. | 9 |
| AGT-15 | The user decides how much the built-in agent asks, from every change to nothing at all. A new conversation starts with asking. | 9 |
| AGT-16 | The user sees the website of a server on the phone inside the app. The built-in agent can open it, read it with its errors, take pictures, click, type, and scroll. It asks once per site, and only `localhost` opens. | 9 |
| AGT-17 | The built-in agent can start a command that keeps running, such as a development server, in a terminal tab that the user sees and can close. It reads the output and can stop it. Starting asks like any other command. | 9 |

### Appearance, extensions, language features

| ID | Requirement | P |
|---|---|---|
| EXT-1 | Built-in dark, light, and high-contrast themes. | 1, 6 |
| EXT-2 | Install VS Code color themes, icon themes, and snippets from Open VSX or a `.vsix` file. | 6 |
| EXT-3 | A theme colors the whole app, not only the code. | 6 |
| EXT-4 | Settings screen with search, plus `settings.json` using VS Code names where the meaning is the same. | 6 |
| EXT-5 | Plugins in JavaScript with a part of the `vscode` API: commands, language features, messages, and panels. Simple VS Code extensions run in the same way. The user turns each program on and sees what it adds. | 8 |
| LSP-1 | Completion, diagnostics, hover, definition, references, rename, format, code actions. | 7 |
| LSP-2 | Detect language servers installed in Termux, and offer the exact install command for missing ones. | 7 |

### Safety and privacy

| ID | Requirement | P |
|---|---|---|
| SEC-1 | A new folder opens as untrusted. Tasks, language servers, and agents start only after "Trust this folder". | 4 |
| SEC-2 | No telemetry and no account. | 0 |
| SEC-3 | The app needs `INTERNET` for loopback, Open VSX, the sign-in to GitHub, and the website preview, and Termux's `RUN_COMMAND`. It does not ask for all-files access. | 0 |

## Performance targets

These are goals, not measurements. Measure on a real phone.

| Situation | Target |
|---|---|
| Key press to drawn character, 20,000-line Rust file | Within 2 frames at 60 Hz, 95th percentile |
| Scrolling the same file | No visible stutter, under 1% slow frames |
| Tap a recent project to an editable file, host running | 1 second |
| Same, host not running | 3 seconds |
| Quick Open over 20,000 files, per keystroke | 50 ms |
| App memory with 10 tabs open | 250 MB |
| Host memory when idle | 30 MB |
| Host CPU when idle | No timers that wake it more than once a minute |

## First usable version (0.1)

Phases 0 to 3: open a Termux project with a tap, manage and import files, edit safely, and run a terminal, including OpenCode's TUI. At that point the owner can stop using `sshd`.

## Decided by the owner

| Question | Answer, December 2026 |
|---|---|
| License | MIT |
| Order after 0.1 | Git and search (Phase 4), then the agent panel (Phase 5) |
| Built-in agent | Yes, with the user's own API key, as the first choice next to OpenCode and other ACP agents. This replaces the rule that Lace stores no provider keys. |
| VS Code extensions with JavaScript | First not planned, then chosen in Phase 8 as the form of all plugins. ESLint, Prettier, and Git tools come first. |
