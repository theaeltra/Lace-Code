# Lace Code

A code editor for Android that opens Termux projects directly, with no `sshd` and no commands to type. It keeps the layout and habits of VS Code, reshaped for a phone, and treats AI coding agents as a core feature.

**Status: version 0.1.0, the first release.** Projects, editing, search, terminal, Git, agents, themes, language servers, and extensions work. It was tested on one phone, so expect rough edges. See [docs/ROADMAP.md](docs/ROADMAP.md).

## How it works

Lace Code follows the model of VS Code Remote. The Android app draws the interface and edits text. A small Rust program, `lace-host`, runs inside Termux and handles files, search, Git, terminals, language servers, and agents. The app starts the host itself.

```text
Lace Code app  <── 127.0.0.1, authenticated ──>  lace-host inside Termux
Kotlin + Rust                                    Rust
```

## Requirements

- Android 8.0 or later, arm64-v8a
- Termux 0.109 or later, from GitHub or F-Droid. Tested with 0.118.3.
- One-time setup: grant one permission and paste one command into Termux

## Install

1. Install Termux and open it once.
2. Download the APK from [Releases](https://github.com/theaeltra/Lace-Code/releases/latest) and install it. Newer builds between releases are artifacts of the [build workflow](https://github.com/theaeltra/Lace-Code/actions/workflows/build.yml). GitHub asks you to sign in for those.
3. Open Lace Code and follow the checklist. It asks for the permission to run commands in Termux, and gives you the command that makes Termux accept them.
4. Tap **Open Folder**, or **New Project**.

An update installs over the old version and brings its own host. All builds of this repository have the same signature. Builds of forks do not.

[docs/GUIDE.md](docs/GUIDE.md) explains how to use the app.

## License

[MIT](LICENSE)

## Documents

| Document | Content |
|---|---|
| [docs/GUIDE.md](docs/GUIDE.md) | How to set up and use the app |
| [Writing extensions](app/src/main/assets/extension/GUIDE.md) | How to write an extension, and what of the VS Code API works |
| [AGENTS.md](AGENTS.md) | Entry point for AI agents working on this repo |
| [docs/SPEC.md](docs/SPEC.md) | What the app must do, and what it will not do |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Components, data flows, decisions |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | How the app starts and talks to the host |
| [docs/DESIGN.md](docs/DESIGN.md) | Screens, gestures, colors, wording |
| [docs/ROADMAP.md](docs/ROADMAP.md) | Phases with exit criteria |
| [docs/PROGRESS.md](docs/PROGRESS.md) | Current state and handover notes |
| [docs/RELEASING.md](docs/RELEASING.md) | How a release is made |
