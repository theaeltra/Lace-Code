---
name: lace-code-extensions
description: Use when working on Lace Code themes, icon themes, snippets, language configuration, VSIX files, the Open VSX registry, settings.json, or the Lace plugin system.
---

# Lace Code extensions

Read D9 in `docs/ARCHITECTURE.md` and Phases 6 and 8 in `docs/ROADMAP.md`.

## What works from a VS Code extension

| `contributes` entry | Support |
|---|---|
| `themes`, `iconThemes`, `snippets` | Yes |
| `languages` (file names, comments, brackets, indentation) | Yes |
| `grammars` (TextMate) | No. Highlighting comes from the bundled tree-sitter grammars. |
| `main` (JavaScript) | Being built in Phase 8. It runs in Node inside Termux with a part of the `vscode` API, never in the app. |
| `browser`, webviews, custom editors, debuggers, notebooks | No |
| Everything else | Ignored |

In search results, mark each extension as "Works", "Partly works", or "Not supported" with the reason. Judge from its manifest before download where possible. An extension with both a theme and code installs its theme only, and says so.

## Open VSX

- Search: `https://open-vsx.org/api/-/search?query=…&size=…`. An entry has `files.download` and `files.sha256`.
- The app downloads. The host is not involved, since extensions live in app storage.
- Check the SHA-256 before unpacking. Send no data except the query.
- Show the license and the publisher.

## Unpacking a VSIX

A VSIX is a ZIP from a stranger.

- Reject absolute paths, `..`, symlinks, and duplicate names. Limit file count, total size, and compression ratio.
- Unpack to a temporary folder, validate, then rename. A failed install leaves nothing behind.
- Manifest paths must stay inside the extension folder after resolving.

## Color themes

- Files are JSON with comments and trailing commas. `include` can chain, so limit depth and detect loops. Some old themes are `.tmTheme` files.
- `colors` drives the whole app. `tokenColors` drives code. Handle `#RGB`, `#RGBA`, `#RRGGBB`, `#RRGGBBAA`. Android expects alpha first.
- Theme rules use TextMate scopes and tree-sitter gives capture names. Keep one mapping table from capture to a list of scopes, most specific first, for example `function.call` to `entity.name.function`, then `support.function`. Then select rules as VS Code does: the most specific wins, and later rules win ties.
- Use `semanticTokenColors` only with language server tokens.
- Compare the result with VS Code screenshots of the same file. Fix the mapping table, not single themes.

## Icon themes

Order of lookup: full file name, longest extension, language id, default. Folders have open and closed forms. Icons can be SVG or fonts. Render SVG without scripts and external references, and cache bitmaps by size.

## Snippets

Support tab stops, placeholders, choices, variables, and nested placeholders. Regex transforms can come later. Insert a snippet that cannot be parsed as plain text.

## Settings

Use the VS Code name only when the behavior is the same, such as `editor.tabSize`. Lace's own settings start with `lace.`. Keep comments and unknown keys when the settings screen writes the file. A project's `.vscode/settings.json` must not change anything that starts a program until the folder is trusted.

## Lace plugins

A Lace plugin is a VS Code extension: a `package.json` and JavaScript. There is no second API.

- One Node process per project runs all programs. It speaks LSP with the app, so the language features of extensions use the app's LSP client. Everything else goes through `lace/*` messages.
- A program starts only when the user turned it on, and only in a trusted folder. Say that it gets full access to Termux. Lists of permissions are information, not protection.
- An API member that is missing must say so by name in the output of the extension, and must not end the process.
- Check changes with the real packages of ESLint, Prettier, and Git Blame.
