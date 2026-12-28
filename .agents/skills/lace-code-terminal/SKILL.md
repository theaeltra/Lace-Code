---
name: lace-code-terminal
description: Use when working on the Lace Code terminal, including PTYs in lace-host, the lace-term grid, terminal drawing, keyboard and IME input in the terminal, scrollback, reattach and replay, or running agent TUIs such as opencode.
---

# Lace Code terminal

Read the `pty.attach` rules in `docs/PROTOCOL.md` first.

## Path of the data

```text
program ↔ PTY ↔ lace-host (1 MB ring buffer) ↔ stream ↔ lace-term grid ↔ Canvas view
```

The host moves bytes and does not interpret them. The app does all parsing.

## Host side

- Start the user's login shell in the project folder. Read the shell from Termux's setup, and do not assume Bash. The owner uses zsh.
- Set `TERM=xterm-256color`, `COLORTERM=truecolor`, and `TERM_PROGRAM=lace-code`.
- Stop reading the PTY when the stream has no credit. The program then waits, as in any terminal. With no app connected, keep reading into the ring buffer.
- Closing a terminal sends `SIGHUP` to the process group, then `SIGKILL` after a short wait.
- Report the exit code or the signal. Signal 9 with no user action suggests Android's process killer. See "Known Android risks" in `docs/ARCHITECTURE.md`.

## Grid

- `alacritty_terminal` provides the grid. Its `Term` sends events for replies, titles, the bell, and the clipboard. Send replies such as cursor reports back to the PTY, or some programs hang at the start.
- Do not answer queries again while replaying old output. The program would receive stray input.
- Clipboard writes (OSC 52): allow with a short notice. Clipboard reads: refuse.
- Parse on a worker and draw the newest state once per frame. Do not draw per chunk.

## Input

- Use `TYPE_NULL` as the input type. Lace Keyboard detects it as a terminal. Some keyboards still compose text, so handle `commitText` and `setComposingText`.
- Encode keys in `lace-term` by mode: application cursor keys, bracketed paste, modifiers. Test the exact bytes.
- Ctrl on the key row also applies to the next letter from the IME: Ctrl then `c` sends `0x03`.
- Pasting several lines without bracketed paste mode asks first.
- When the program uses mouse mode, a tap clicks and a swipe scrolls. Long press always selects.
- In the alternate screen without mouse mode, a swipe sends arrow keys.

## Size

- Send a resize when the keyboard animation ends, not on every frame of it.
- Keep at least 2 rows and 20 columns.
- After reattach with lost output, reset the grid and change the size by one row and back, so full-screen programs redraw.

## Drawing

- Draw runs of equal style, aligned to the cell grid. Do not trust the font's advance for wide or missing characters.
- Draw box and block characters as shapes so that TUI borders have no gaps.
- Use the `terminal.ansi*` colors of the theme.

## Check before calling it done

`opencode`, `vim`, `htop`, `lazygit`, `less`, `cargo build`, `yes` for 10 seconds with a save at the same time, CJK and emoji text, rotation while a TUI runs, and killing the app during `npm install`.
