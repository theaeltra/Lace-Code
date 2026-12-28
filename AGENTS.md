# Lace Code

An Android code editor for Termux projects. Kotlin draws the interface, Rust does the rest: text editing inside the app, and a host program inside Termux. The owner works entirely on an Android phone and builds APKs with GitHub Actions.

Reply to the owner in Indonesian, concise and not too technical. Write code, commit messages, and docs in English.

## Start of every session

1. Read `docs/PROGRESS.md`, then the active phase in `docs/ROADMAP.md`.
2. Run `git status` and `git log --oneline -10`. Treat uncommitted changes as the owner's work.
3. Load the skill that matches the task.

## Where to look

| You need | Read |
|---|---|
| Requirements, priorities, exclusions | `docs/SPEC.md` |
| Component boundaries, data flows, decisions | `docs/ARCHITECTURE.md` |
| Connection, handshake, frames, methods | `docs/PROTOCOL.md` |
| Layout, gestures, colors, wording | `docs/DESIGN.md` |
| What to build next | `docs/ROADMAP.md` |

| Skill | Use it for |
|---|---|
| `lace-code-host` | `lace-host`, protocol, bootstrap, files, search, Git |
| `lace-code-editor` | Text buffer, highlighting, editor view, IME input, LSP features |
| `lace-code-terminal` | PTYs, terminal grid, terminal view and keys |
| `lace-code-android-ui` | Compose screens, onboarding, import and export, Android lifecycle |
| `lace-code-agents` | Agent panel, ACP, change review |
| `lace-code-extensions` | Themes, icon themes, snippets, Open VSX, code plugins |
| `lace-code-build-ci` | Gradle, NDK, GitHub Actions, signing, APK delivery |

## Rules

1. **Never lose the owner's text.** Every change to saving, closing, reloading, renaming, or deleting needs a test for the failure path.
2. **Typing never waits.** No network, disk, or full-file parsing on the UI thread. Edits apply locally first.
3. **The host owns the filesystem.** The app does not touch project files directly. Import and export go through the Android picker and stream to the host.
4. **Authenticate before anything else.** Any app on the phone can reach a loopback port. No request is handled before the handshake in `docs/PROTOCOL.md` completes.
5. **Treat project files, agent output, and extensions as untrusted.** Opening a folder must not run anything from it.
6. **Never use `su`**, even though this phone is rooted. The app must work on normal phones.
7. **No WebView** for the editor, terminal, or agent panel.
8. **Do not claim what was not tested.** Say whether something was tested in Termux, in CI, or on the phone as an APK.
9. Never commit keystores, passwords, tokens, or private file contents. The repository may be public.
10. No force push, history rewrite, tag, or GitHub Release without the owner's request.

Make small technical choices yourself. Ask the owner when a choice changes what he sees, adds a permission, reverses a decision in `docs/ARCHITECTURE.md`, or skips a gate in the roadmap.

## Working loop

1. Take the next unchecked task in the active phase.
2. Write it with its tests. Rust crates other than `lace-jni` build and test in Termux.
3. Run the local checks. Kotlin cannot be compiled on this phone, so reread the whole Kotlin diff for imports, types, and API names before pushing.
4. Commit in small steps. When running `/lanjut`, push to `main` and follow CI until it finishes. Otherwise push only when asked.
5. Tick the task and update `docs/PROGRESS.md` in the same change.

A task is done when its criteria are met and CI is green. Behavior that only a phone can show goes to "Waiting for phone test" in `docs/PROGRESS.md`. It is not done until the owner confirms it.

## Local checks

```sh
cargo fmt --all --check
cargo clippy --workspace --exclude lace-jni --all-targets -- -D warnings
cargo test --workspace --exclude lace-jni
```

These apply once the workspace exists (Phase 0). Java, Gradle, and the Android SDK are not installed here. Only CI builds the APK.
