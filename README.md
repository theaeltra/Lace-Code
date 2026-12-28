# Lace Code

A code editor for Android that opens Termux projects directly, with no `sshd` and no commands to type. It keeps the layout and habits of VS Code, reshaped for a phone, and treats AI coding agents as a core feature.

**Status: planning.** There is no app code yet. The next step is Phase 0 in [docs/ROADMAP.md](docs/ROADMAP.md).

## How it works

Lace Code follows the model of VS Code Remote. The Android app draws the interface and edits text. A small Rust program, `lace-host`, runs inside Termux and handles files, search, Git, terminals, language servers, and agents. The app starts the host itself.

```text
Lace Code app  <── 127.0.0.1, authenticated ──>  lace-host inside Termux
Kotlin + Rust                                    Rust
```

## Requirements

- Android 8.0 or later, arm64-v8a
- Termux 0.109 or later, from GitHub or F-Droid
- One-time setup: grant one permission and paste one command into Termux

## License

[MIT](LICENSE)

## Documents

| Document | Content |
|---|---|
| [AGENTS.md](AGENTS.md) | Entry point for AI agents working on this repo |
| [docs/SPEC.md](docs/SPEC.md) | What the app must do, and what it will not do |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Components, data flows, decisions |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | How the app starts and talks to the host |
| [docs/DESIGN.md](docs/DESIGN.md) | Screens, gestures, colors, wording |
| [docs/ROADMAP.md](docs/ROADMAP.md) | Phases with exit criteria |
| [docs/PROGRESS.md](docs/PROGRESS.md) | Current state and handover notes |
