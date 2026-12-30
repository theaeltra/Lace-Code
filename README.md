<div align="center">

<img src="docs/logo.svg" alt="Lace Code logo" width="112">

# Lace Code

**A code editor for Android that opens your Termux projects directly.**

[![Release](https://img.shields.io/github/v/release/theaeltra/Lace-Code)](https://github.com/theaeltra/Lace-Code/releases/latest)
[![Build](https://github.com/theaeltra/Lace-Code/actions/workflows/build.yml/badge.svg)](https://github.com/theaeltra/Lace-Code/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

[Download](https://github.com/theaeltra/Lace-Code/releases/latest) · [User guide](docs/GUIDE.md) · [Write an extension](app/src/main/assets/extension/GUIDE.md) · [Report a problem](https://github.com/theaeltra/Lace-Code/issues)

</div>

## What is Lace Code?

Lace Code is a development environment for Android phones and tablets. It follows the layout, commands, and shortcuts of VS Code, adapted to touch and small screens.

Your code stays in Termux, together with your compilers, Git, and command-line tools. Other Android editors often reach those files through an SSH server that you start by hand. Lace Code needs no `sshd`: after a one-time setup, you open the app and pick a project. Projects on a Linux server can be opened too, with the `ssh` of Termux.

The editor and the terminal are native views, not a web page inside an app.

## Features

| | |
|---|---|
| **Editor** | Syntax highlighting, multiple cursors, folding, find and replace with regular expressions, snippets, a preview for Markdown files, and a configurable key row above the keyboard |
| **Projects** | File explorer with drag and drop, trash and undo, import and export, and recovery of unsaved text after the app closes |
| **Navigation** | Command Palette, Quick Open, project-wide search and replace, breadcrumbs, and symbols |
| **Terminal** | Several terminals that keep running while the app is closed, as long as Termux runs, plus tasks from `.vscode/tasks.json` |
| **Git** | Staging of files or single changes, commits, branches, sync, clone, and change marks in the editor |
| **Language support** | Completion, problems, Go to Definition, rename, formatting, and quick fixes through language servers |
| **AI agents** | Chat with the built-in agent, using your own API key or GitHub Copilot plan, or with OpenCode or Gemini CLI, and review or revert the changed files after each turn |
| **Customization** | Color themes, icon themes, and snippets from [Open VSX](https://open-vsx.org), a settings screen, `settings.json`, and custom shortcuts |
| **Servers** | Projects, terminals, Git, and agents on a Linux server over SSH, with your own keys and `~/.ssh/config` |
| **Extensions** | Extensions written in JavaScript with a supported part of the VS Code API |

## Requirements

- Android 8.0 or later on an arm64-v8a device
- [Termux](https://github.com/termux/termux-app/releases) 0.109 or later, from GitHub or F-Droid

Root access is not needed. Language servers and extensions with a program need extra Termux packages, which the [user guide](docs/GUIDE.md) lists.

## Getting started

1. Install Termux and open it once.
2. Download the APK from the [latest release](https://github.com/theaeltra/Lace-Code/releases/latest) and install it.
3. Open Lace Code and follow the checklist. You grant one permission and paste one command into Termux.
4. Tap **Open Folder**, **New Project**, or **Clone Repository**.

New versions install over the old one and keep your settings.

## How it works

Lace Code uses the same idea as VS Code Remote. The app draws the interface and edits text. A small program called `lace-host` runs inside Termux and does the work that belongs there.

```mermaid
flowchart LR
    subgraph App["Lace Code app"]
        UI["Interface<br>Kotlin, Jetpack Compose"]
        Core["Editor and terminal core<br>Rust"]
        UI --- Core
    end
    subgraph Termux
        Host["lace-host<br>Rust"]
        Tools["Files, Git, shells,<br>language servers, agents"]
        Host --- Tools
    end
    App <-->|"127.0.0.1, authenticated"| Host
```

The app brings `lace-host` with it, installs it, and starts it when needed. Typing never waits for this connection, because edits happen inside the app first. [Architecture](docs/ARCHITECTURE.md) and [Protocol](docs/PROTOCOL.md) describe the details.

## Security and privacy

- **Folder trust:** a new folder starts untrusted. Git, tasks, language servers, agents, and extensions do not run in it until you allow them.
- **Local connection:** the app and `lace-host` talk only on the device, and both sides prove who they are before any request is handled.
- **API keys:** keys for the built-in agent and the sign-in for GitHub Copilot are encrypted with the Android Keystore. They are never written to Termux.
- **No sandbox:** agents and extensions with a program have full access to Termux once you turn them on. Lace Code asks first, but cannot limit them afterwards.

## Project status

The current version is 0.2.0. The app has been tested on one phone with Android 16, so problems on other devices are likely.

Known limits:

- Extensions that depend on web views, debuggers, or notebooks do not work.
- TypeScript 7 has no Android version. The TypeScript language server needs version 6.
- The Rust language server and the built-in agent with a real API key have not been verified yet.

[Reports](https://github.com/theaeltra/Lace-Code/issues) are welcome. Please include the app version, the Android version, the steps, and the log from **Connection and Log** in the gear menu. Remove private file names first.

## Development

| Path | Content |
|---|---|
| `app/` | Android app in Kotlin |
| `crates/` | Rust: editor, terminal, host, protocol, built-in agent |
| `extension-host/` | Node.js program that runs extensions |
| `docs/` | Documentation |

The Rust and Node.js parts can be tested on a computer or in Termux:

```sh
cargo test --workspace --exclude lace-jni
cd extension-host && npm test
```

GitHub Actions builds the APK. The [workflow](.github/workflows/build.yml) lists every step and tool version.

| Document | Content |
|---|---|
| [User guide](docs/GUIDE.md) | Setup, daily use, and troubleshooting |
| [Extension guide](app/src/main/assets/extension/GUIDE.md) | Writing extensions, and the supported VS Code API |
| [Specification](docs/SPEC.md) | What the app does, and what it leaves out |
| [Architecture](docs/ARCHITECTURE.md) | Components, data flows, and decisions |
| [Protocol](docs/PROTOCOL.md) | Communication between the app and the host |
| [Design](docs/DESIGN.md) | Screens, gestures, colors, and wording |
| [Releasing](docs/RELEASING.md) | How a version is published |

## License

Lace Code is available under the [MIT License](LICENSE). The licenses of the libraries, fonts, icons, and themes it includes are listed in the app under **About > Licenses**.
