---
name: lace-code-editor
description: Use when working on Lace Code text editing, including the lace-editor buffer, undo, selections, tree-sitter highlighting, the Canvas editor view, Android IME input, find and replace, or language server features.
---

# Lace Code editor

Read "Type a character" and "Save" in `docs/ARCHITECTURE.md`, and "Editor touch behavior" in `docs/DESIGN.md`.

## Split of work

| Rust `lace-editor` | Kotlin view |
|---|---|
| Text, versions, undo, cursors, IME edits, wrapping, rows, hit testing, find, folding, highlight spans | Pixels, font, scrolling, gestures, IME connection |

Text state exists only in Rust. Rust lays text out on a grid of cells: each grapheme takes 0, 1, or 2 cells, and tabs reach the next stop. Kotlin turns cells into pixels and keeps only the visible rows.

## Positions

Three units meet here. Mixing them corrupts text.

| Unit | Used by |
|---|---|
| UTF-8 bytes | tree-sitter |
| `char` | `ropey` |
| UTF-16 code units | Kotlin strings, Android IME, LSP by default |

- Give each unit its own Rust type. No bare `usize` in public functions.
- Convert at the border: IME positions in `lace-jni`, parser positions in the highlighter.
- The cursor moves by grapheme cluster. Test with `é` as two characters, `👨‍👩‍👧`, flags, tabs, and Indonesian and Arabic text.

## Buffer rules

- One edit path. IME, keys, paste, find and replace, and LSP all use it.
- Each edit raises the version. Work done elsewhere carries the version and is dropped if stale.
- With several cursors, apply edits from the end of the file to the start.
- Undo groups typed words. It breaks on cursor moves, newlines, pauses, and paste.
- Keep line endings and the final newline as they were in the file. Normalize inside the buffer and restore on save.
- Text that is not valid UTF-8 opens read-only until the user picks an encoding. Never save replacement characters.

## IME

This is the hardest part. Test on real keyboards early.

- Subclass `BaseInputConnection` with a real editable model. Implement `getTextBeforeCursor`, `getTextAfterCursor`, `getSelectedText`, `setComposingText`, `setComposingRegion`, `finishComposingText`, `commitText`, `deleteSurroundingText`, and `setSelection`.
- Call `updateSelection` after each change, but only once after `endBatchEdit`. Without it, suggestions go wrong.
- Undo and external reloads must end composition: `restartInput`.
- Give the IME a window around the cursor, not the whole file.
- Use a multi-line text type, no auto-capitalization, and `IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN`. Suggestions are on by default with a setting, since `TYPE_TEXT_FLAG_NO_SUGGESTIONS` also turns off swipe typing on some keyboards.
- Lace Keyboard sends real key events with Ctrl, Alt, and Shift, plus Esc, Tab, and arrows. Handle `onKeyDown` as for a hardware keyboard.
- Auto-close and auto-indent must not change text that is being composed.

## Drawing

- Only draw visible rows. A run marked `Plain` is drawn as text at its cell. `Single` and `Shaped` runs are fitted into their cells, because fallback fonts have other widths.
- No allocation in `onDraw`. Fetch visible lines in one JNI call as flat arrays, not one call per token.
- Wrap, folding, and tabs all change which row a line is on. That mapping lives in `layout.rs` and `cells.rs`, never in Kotlin.
- Very long lines: ask `rows` only for the visible window of cells.

## Highlighting

- First parse and later parses run on the worker. Shift old spans right away so colors do not flicker.
- Queries produce capture names. `lace-code-extensions` maps them to theme scopes.
- Injections, such as code inside Markdown, are limited in depth and size.
- Each grammar adds to the APK. Record the size change when adding one.

## Language servers

- Send incremental changes in order. Positions are UTF-16, the default that every server supports, so no other encoding is offered.
- Ask for completion only after typing settles, and cancel the previous request.
- Apply edits from a server only if the document version matches.
- A server's edit in unopened files goes through `fs.write` with a version check.

## Tests

- `cargo run --release -p lace-editor --example measure` times the work behind one key press.
- Property test: random edits, undo, and redo on `lace-editor` and on a plain `String` must agree.
- Replay recorded IME call sequences from Gboard and Lace Keyboard as unit tests. Add one for each IME bug.
- Report frame times from a release build on the phone, never from a debug build.
