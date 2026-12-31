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

Lace Code is a development environment for Android phones and tablets. You write, run, and commit code on the device itself, with an interface made for touch and small screens. Its layout and shortcuts will feel familiar if you have used a desktop code editor.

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
| **AI agents** | Chat with the built-in agent, using your own API key or GitHub Copilot plan, or with OpenCode or Gemini CLI. The built-in agent brings skills that you can turn on and off. Review or revert the changed files after each turn |
| **Websites** | A preview of the website you build. The built-in agent can start its server in a terminal tab, read the errors, and test the page |
| **Customization** | Color themes, icon themes, and snippets from [Open VSX](https://open-vsx.org), a settings screen, `settings.json`, and custom shortcuts |
| **Servers** | Projects, terminals, Git, and agents on a Linux server over SSH, with your own keys and `~/.ssh/config` |
| **Extensions** | JavaScript extensions, compatible with a part of the VS Code extension API |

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

Android keeps apps apart, so an editor cannot open the files of Termux by itself. Lace Code therefore has two parts: the app you see, and a small program called `lace-host` that works next to your files.

<p align="center">
  <img src="docs/how-it-works.png" alt="The Lace Code app shows the editor, terminal, Git view, and agent chat. A private connection inside the phone links it to lace-host in Termux, which works with files, Git, shells, language servers, and AI agents. Over SSH, the same program can also run on a Linux server." width="640">
</p>

1. **You open a project.** The app starts `lace-host` in Termux and connects to it. Nothing has to be started by hand.
2. **You type.** The text changes inside the app at once, without waiting for the connection.
3. **You save, search, run, or commit.** `lace-host` does the work in Termux, with the tools you installed there.
4. **You close the app.** Terminals keep running as long as Termux runs, and unsaved text is kept.

For a project on a server, `lace-host` runs there in the same way, and the connection goes through the `ssh` of Termux.

The app brings `lace-host` with it and installs it. [Architecture](docs/ARCHITECTURE.md) and [Protocol](docs/PROTOCOL.md) describe the details.

## Security and privacy

- **Folder trust:** a new folder starts untrusted. Git, tasks, language servers, agents, and extensions do not run in it until you allow them.
- **Local connection:** the app and `lace-host` talk only on the device, and both sides prove who they are before any request is handled.
- **API keys:** keys for the built-in agent and the sign-in for GitHub Copilot are encrypted with the Android Keystore. They are never written to Termux.
- **No sandbox:** agents and extensions with a program have full access to Termux once you turn them on. Lace Code asks first, but cannot limit them afterwards.

## Project status

The current version is 0.4.0. The app has been tested on one phone with Android 16, so problems on other devices are likely.

Known limits:

- Extensions that depend on web views, debuggers, or notebooks do not work.
- TypeScript 7 has no Android version. The TypeScript language server needs version 6.
- The built-in agent has been used with GitHub Copilot. With an API key it has not been verified yet, and neither has the Rust language server.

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
| [Extension guide](app/src/main/assets/extension/GUIDE.md) | Writing extensions, and the supported API |
| [Specification](docs/SPEC.md) | What the app does, and what it leaves out |
| [Architecture](docs/ARCHITECTURE.md) | Components, data flows, and decisions |
| [Protocol](docs/PROTOCOL.md) | Communication between the app and the host |
| [Design](docs/DESIGN.md) | Screens, gestures, colors, and wording |
| [Releasing](docs/RELEASING.md) | How a version is published |

## Credits

Lace Code is inspired by [Visual Studio Code](https://github.com/microsoft/vscode), whose source code is published by Microsoft under the MIT License. Lace Code is not a copy or a port of it: the app and `lace-host` are separate programs in Kotlin and Rust. These parts come from other projects:

| Part | Source | License |
|---|---|---|
| Colors of the built-in themes, some snippets | [Visual Studio Code](https://github.com/microsoft/vscode), Microsoft Corporation | MIT |
| Names of the extension API | [@types/vscode](https://www.npmjs.com/package/@types/vscode), Microsoft Corporation | MIT |
| Interface icons | [Codicons](https://github.com/microsoft/vscode-codicons), Microsoft Corporation | CC BY 4.0 |
| Code font | [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) | SIL OFL 1.1 |
| Skills of the built-in agent | [pstack](https://github.com/cursor/plugins/tree/main/pstack), Lauren Tan | MIT |

Extensions and themes that you install come from [Open VSX](https://open-vsx.org) or from a file you choose, not from the Visual Studio Marketplace. Each has its own license.

### Trademarks

Lace Code is an independent project. It is not made, endorsed, or sponsored by Microsoft, GitHub, or any other company named here. Visual Studio Code and VS Code are trademarks of Microsoft. GitHub and GitHub Copilot are trademarks of GitHub, Inc. All other names belong to their owners. They are used only to say what Lace Code works with and where its parts come from.

## License

Lace Code is available under the [MIT License](LICENSE). The full license texts of the libraries, fonts, icons, themes, and skills it includes are in the app under **About > Licenses** and in [this folder](app/src/main/assets/licenses).
