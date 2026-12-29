---
name: lace-code-agents
description: Use when working on AI agent support in Lace Code, including the Agent panel, the Agent Client Protocol (ACP), OpenCode or other agents, permission requests, prompt context, change review and revert, or background agent notifications.
---

# Lace Code agents

Read "Run an agent turn" in `docs/ARCHITECTURE.md`, "Agent panel" in `docs/DESIGN.md`, and Phase 5 in `docs/ROADMAP.md`. This skill is about agents inside the product, not about how to work on this repo.

## Two ways to use an agent

1. **Terminal.** Any agent with a TUI. This always has to work, even if the panel does not.
2. **Agent panel.** Agents that speak ACP, started by `lace-host`.

## What is known about ACP

- JSON-RPC messages over stdio, one per line. The client starts the agent, for example `opencode acp`.
- Build for protocol v1. Version 2 was a preview in December 2026 and removes some client methods. The version is negotiated per connection.
- The host has its own small JSON-RPC client in `crates/lace-host/src/agents/`. It passes agent messages on unchanged and reads only the fields it needs.
- OpenCode 2.5.1 ignores the client's `fs/*` methods and works on the disk directly. Do not rely on `fs/*` to see or stop changes.
- OpenCode supports session list, resume, fork, close, images, and embedded context. Model, effort, and mode come as config options.
- `session/new` can take minutes, because OpenCode loads its plugins first. Never set a short time limit, and show that the agent is still starting.
- Tests use `crates/lace-host/examples/fake-agent.rs`. Run `cargo build -p lace-host --examples` before `cargo test -p lace-host --test agents`.

Agents differ. Use the capabilities each one reports, and never check for an agent by name in shared code.

## Host rules

- The host is the ACP client. It appends each event to the transcript before sending it on.
- Log stderr separately. Anything on stdout that is not JSON-RPC is a fault to report, not to parse.
- A request without an answer shows "still waiting" with Stop. It never blocks the panel.
- Cancel through the protocol first, then stop the process group.
- The agent starts only in a trusted folder.

## Before and after a turn

1. Save dirty buffers. If one has a conflict, solve it before sending.
2. Record the baseline: files that Git tracks or does not ignore, by hash, with content for files that change. Watch sizes and set limits. If a limit is hit, tell the user which files cannot be reverted.
3. After the turn, compare. Changes from the user, a terminal, or another agent can be in the list too, so call it "Changed during this turn" and do not claim the agent made them.
4. Revert only if the file still matches the state after the turn. Otherwise show the conflict view.
5. Never use the user's Git index, stash, or branches for baselines.

## Permission requests

- Show the exact command, path, or diff. Offer only the options the agent sent.
- No default choice, no timeout that approves, no approval from a notification without showing the full request.
- Point out writes to Git hooks, shell startup files, agent settings, MCP settings, and paths outside the project.
- Say plainly in the app that this is not a sandbox. The agent runs with all of Termux's access, and asks only when its own rules say so.

## Untrusted content

Agent text can contain instructions from a web page or file it read.

- Render Markdown with native text. No HTML and no scripts.
- Do not load remote images or open links by themselves. Show the full URL before opening.
- Show bidirectional and zero-width characters in commands and paths visibly.
- Resolve paths before opening them and mark the ones outside the project.

## Privacy

- Attach only what the user can see as a chip. Never add the clipboard, terminal output, or other files silently.
- Never read or store credentials of other agents. For login, open the agent's own command in a terminal, for example `opencode auth login`.
- API keys of the built-in agent are encrypted in the app. They reach the agent only through its input, after it asks for them. Never put them in arguments, the environment, transcripts, logs, or error messages.
- Transcripts stay on the phone with mode 0600 and can be deleted.

## Tests

Write a fake ACP agent in Rust for tests: slow, crashing, printing noise on stdout, asking for permission twice, changing files, and sending very long output. Use a real agent only for the final phone test, because it costs the owner's tokens. Ask before sending prompts to a paid model.
