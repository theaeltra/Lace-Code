# Interface design

Someone who knows a desktop code editor should find everything on the first try. Lace Code takes VS Code as its reference for common names, places, and shortcuts, and changes what a thumb and a small screen require. It has its own name, logo, and code, and never uses the name or logo of VS Code as its own.

## Principles

1. **Code gets the screen.** On a phone, only the editor is permanent. The rest slides in and leaves.
2. **Two taps for daily actions.** Open file, save, run, terminal, search, ask agent.
3. **Everything is a command.** Each action has one command id, used by the palette, menus, shortcuts, and plugins.
4. **No hover, no right-click.** Long press opens the context menu. Hover content opens with a tap on "Info".
5. **Gestures are shortcuts.** Every gesture has a visible button that does the same.
6. **Undo over confirm.** Ask only when something cannot be undone.

## Phone, portrait

```text
┌──────────────────────────────┐
│ ☰  lib.rs ▾        ▷   ✦   ⋮ │  title bar 48dp
├──────────────────────────────┤
│ lib.rs ●│ main.rs │ Cargo.to │  tabs 40dp, scrollable
├──────────────────────────────┤
│ 12  pub fn open(path: &Path) │
│ 13      let file = read(path)│
│ 14      parse(&file)|        │
│                              │
│                              │
├──────────────────────────────┤
│ ⎇ main*   ⊗ 0 ⚠ 2    Rust    │  status bar 28dp
├──────────────────────────────┤
│ Esc Tab Ctrl Alt ← ↓ ↑ → { } │  key row 44dp, with keyboard only
└──────────────────────────────┘
```

| Element | Behavior |
|---|---|
| ☰ | Opens the drawer |
| File name ▾ | Quick Open. Long press copies the path. |
| ▷ | Saves all files and runs the last task in its own terminal. Long press lists the saved commands and, in a trusted folder, those of `.vscode/tasks.json`. |
| ✦ | Opens the Agent panel. A dot means it needs an answer. |
| ⋮ | Save, find, split, share, all commands |
| Status bar | The whole bar is one target. It opens a sheet with branch, problems, language, indentation, encoding, and line endings as large rows. |

Below the tabs is a breadcrumb row, 32dp: back, forward, then the folders, the file, and the symbols around the cursor. A folder opens in the Explorer, the file and the symbols open Quick Open with `@`. The status bar shows the line and column, because the path is in the breadcrumbs.

With the keyboard open, hide the status bar and the breadcrumbs. In landscape on a phone, also merge the tabs into the file name.

### Drawer

```text
┌────┬─────────────────────┬───┐
│ 📄 │ EXPLORER            │   │
│ 🔍 │ LACE-CODE    + ▣ ⟳ ⋮│   │
│ ⎇ 3│ ▾ crates            │   │
│ ▣  │   ▾ lace-host       │   │
│ ✦  │     ▾ src           │   │
│    │       main.rs     M │   │
│    │ ▸ docs              │   │
│    │   Cargo.toml        │   │
│ ⚙  │                     │   │
└────┴─────────────────────┴───┘
```

The left strip is the activity bar, 48dp wide: Explorer, Search, Source Control, Extensions, and Settings at the bottom. The agent has its button in the title bar. A rounded mark in the accent color lies behind the icon of the open view. It is there the moment an icon is tapped, before the view is built. The settings menu opens beside the strip and does not cover it. The drawer is a rounded sheet with a small gap to the edges of the window, and the open view is a card in it. Only the card has an edge. The drawer remembers its last view. The drawing above uses placeholders. The app uses Codicons.

Do not open the drawer with a swipe from the screen edge alone, because Android uses that for Back.

### Comparing

A comparison takes the place of the tabs and the editor. It is one list: removed lines, then added ones, each with a sign and a color. Equal lines far from a change fold into a row that opens on tap. Every change has its own button, and the bottom has the buttons for the whole file. A tap on a line goes there in the editor.

### Source Control

The view shows the branch with the commits to pull and push, the message field, and the groups Merge Changes, Staged Changes, and Changes. Every file has a letter besides its color, here and in the explorer. A tap on a file opens the comparison, where single changes can be staged, unstaged, or discarded. With nothing staged, the button says that it commits everything.

Beside the text, a green bar marks new lines, a blue one changed lines, and a red wedge the place of removed lines, compared with what is staged. A tap on a mark opens the comparison.

Discarding does not ask. The file goes to the trash first, and Undo brings it back, with text that was not saved. Aborting a merge asks, because solved conflicts are lost.

When Git needs a sign-in, the view offers to run the same command in a Lace terminal. What Git says is shown as it is.

### Trust

A new folder opens restricted: Git stays off, because settings inside a folder can make Git start programs. A banner explains this and offers Trust or Not now. Trust can cover the folder around it, for example all of `~/projects`. Projects created in Lace are trusted.

### Panel

Terminal, Problems, and Output share a bottom panel with three heights: closed, half, and full. The terminal opens at full height on a phone when the keyboard is open. Back closes the keyboard first, then the panel, then the drawer.

A terminal tab shows the running program. Its header has a keyboard button, because a tap belongs to the program when it uses the mouse. A terminal that ends with code 0 closes by itself. Others stay and say why they ended.

A command that an agent started gets a tab with the command as its name. The panel does not open by itself, because the user may be typing. A notice offers to go there. Such a tab stays when the command ends, whatever its code, and goes away when the agent stops it.

### Agent panel

A second side bar. Full screen on a phone, a right column on wide screens. It works like Copilot Chat: it opens with the input ready, and the first message starts the session.

```text
┌──────────────────────────────┐
│ Fix path parsing   +  ↺  ⋮ × │  new, history
├──────────────────────────────┤
│ You: the test fails on …     │
│                              │
│ ✓ Read  src/path.rs          │
│ ● Run   cargo test           │
│ ┌──────────────────────────┐ │
│ │ Allow this command?      │ │
│ │ cargo test -p lace-host  │ │
│ │ [Reject] [Always] [Once] │ │
│ └──────────────────────────┘ │
├──────────────────────────────┤
│ 3 files changed  +42 −7  ▸   │
├──────────────────────────────┤
│ lib.rs ×   14–20 ×           │  context chips
│ Ask anything, @ for files    │
│ + Lace ▾ model ▾ mode ▾     ■│  ■ stop, ➤ send
└──────────────────────────────┘
```

- Lace's own agent is the first choice. Without an API key, the empty chat lists the services to choose from, and a tap opens the form for the key. Models are listed as soon as a key is stored, so a wrong key shows before the first message.
- "Agent skills" in the menu has one switch for all skills and one for each, in groups, each with one line that says what it does. Changes reach the agent when the dialog closes.
- GitHub Copilot stands in the same list. Its dialog goes one step at a time: download with its size and progress, sign-in with a large code and one button that copies it and opens GitHub's page, then the account with sign-out and removal. One short sentence for each step. It says whose plan pays. No GitHub logo.
- An empty chat shows suggestions. They fill the input and do not send.
- Model and mode open a sheet from the bottom. The model sheet has the last used models on top, a search when the list is long, and the effort. The mode sheet explains each mode, from asking before everything to never asking. The agent can only be chosen before the first message, so its name leaves the row after that.
- A sent message has a menu with "Edit message", and "Send again" for the last one. Both remove what came after it from the chat, and only once the new message is sent. Files stay as they are, and the line above the input says so.
- Finished steps that only read or search share one row, which opens on tap.
- The list of sessions shows the agent and the time, and has a search when it is long.
- While the agent works, a line above the input says what it does right now (thinking, writing, reading, changing files, running a command) and for how long. Its icon pulses and a light wanders over the text. When the connection is lost, the same line says so. It hides while the agent waits for an answer of the user.
- The status line shows how full the context is and how many tokens the session has used, if the agent reports them.
- A sent message appears at once, also while the agent still starts. If it does not arrive, its text returns to the input.
- If the host in Termux is older than the app, a banner says so and offers the update. It names what the update closes.
- When a service refuses the key, the chat has a button to change it. A stored key is never shown again, only replaced or deleted, and the dialog says where keys are kept and who bills their use.
- Permission buttons have at least 8dp between them, and ignore taps for the first 500 ms so a tap meant for something else cannot approve a command.
- Show the full command, once. Long ones scroll, and are never cut without a sign.
- Text streams in without moving what the user is reading. Follow the end only if the user is at the end.
- "Files changed" opens a review: file list, then a unified diff with Keep and Revert per hunk. Side by side only from 840dp.
- Selected code in the editor has "Ask agent" in its menu, which adds a chip and does not send.

## Wide screens

| Width | Layout |
|---|---|
| Under 600dp | Phone layout |
| 600 to 839dp | Activity bar always visible. The side bar pushes the editor. |
| 840dp and up | Desktop layout: activity bar, side bar, editor groups, agent column, bottom panel, all resizable |

Resize and fold without losing state. Physical keyboards hide the key row.

## Main tasks

### First run

One screen with a checklist. Each row checks itself and shows only the next action.

```text
Set up once

✓ Termux is installed
● Allow Lace Code to run in Termux        [Allow]
○ Let Termux accept it                    [Copy command and open Termux]
○ Connect
```

If Termux is missing, link to its GitHub releases and F-Droid pages. Explain in one sentence why each step is needed.

### Start screen

Recent projects first, with name, folder, and branch. Below: Open Folder, New Project, Clone Repository, Import. With "reopen last project" on, which is the default, the app skips this screen.

### Folder browser

Used for Open Folder, Move to, Copy to, and Import into.

```text
┌──────────────────────────────┐
│ ×  Open Folder            🔍 │
│ Home › projects › Lace-Code  │  each part is tappable
│ [Home] [Shared] [projects] + │  pinned folders
├──────────────────────────────┤
│ 📁 app                       │
│ 📁 crates                    │
│ 📄 Cargo.toml                │
├──────────────────────────────┤
│ New folder      [Open here]  │
└──────────────────────────────┘
```

Tap enters a folder. The button confirms. Remember the last place for each purpose. Holding a path part lists its sibling folders, for fast jumps.

### Explorer

| Action | How |
|---|---|
| Preview, keep open | Tap, double tap |
| Menu | Long press, then lift |
| Drag to move | Long press, then move. Folders open after a short hover. The list scrolls at its edges. |
| Select many | "Select" in the menu, then tap items. An action bar offers Move, Copy, Delete, Share. |
| Rename | In place, with the name selected but not the extension |
| Import | "Import here…", or share from another app and pick a folder |

After a move or delete, show Undo for 8 seconds.

## Editor touch behavior

| Gesture | Result |
|---|---|
| Tap | Place the cursor and show the keyboard |
| Double tap, triple tap | Select word, line |
| Long press | Select the word and show the menu: Cut, Copy, Paste, Ask agent, More |
| Drag handles | Change the selection, with a magnifier |
| Drag on line numbers | Select whole lines |
| Tap on the fold arrow | Fold |
| Pinch | Text size |
| Alt in the key row, then tap | Add a cursor. The same with Alt+click. |

- The cursor line stays above the keyboard and the key row.
- Scrolling never moves the cursor.
- Word wrap is on by default on phones and off on wide screens.
- The key row's Ctrl and Alt apply to the next key. Double tap locks them. Holding an arrow repeats. The user can change its keys or hide it.

### Markdown preview

The button at the right end of the tab row switches a Markdown file between its text and its preview. Both belong to the same tab, and Back returns to the text. The preview follows unsaved text. Native views draw it, without HTML or scripts. Pictures come only from the project, and a picture from the web is a link. Wide tables scroll sideways.

### Website preview

"Website: Preview" in the menu, or a tap on a `localhost` link, shows the website in the place of the editor. Close and Back return to the code, and the address stays for the next time. The bar has the previous page, the address, reload, and the browser of the phone. When the page does not open, a note says why, with "Try again". When an agent opens a page, the agent panel stays where it is, and the page is behind it. Questions of the page (`alert` and the like) use the dialogs of Lace. While an agent works they are accepted, and the agent is told.

### Language help

- Suggestions appear in a list below the cursor's line, or above it when there is no room. It shows up to five rows and never covers the line being typed. A tap, Enter, or Tab takes one. Enter only takes a suggestion that changes the text, so a finished word still gets its new line.
- The list also works without a language server and in folders that are not trusted: Lace brings snippets for the common languages, keywords, and the words of the file. Keywords and words leave the list when a server answers. Strings, comments, and Markdown stay quiet unless the list is asked for with Ctrl+Space.
- A line above the cursor shows the call being typed, with the current parameter marked.
- Problems are wavy underlines in the severity's color. The status bar shows the message at the cursor, and otherwise the counts. The Problems sheet lists all of them, with an icon per severity.
- Info, Go to Definition, and Quick Fix are in the long press menu, because there is no hover.
- The status sheet has a row for the language server: its state, its own words when it failed, Restart, and Install in a terminal. Nothing is installed without a tap.
- A rename across files leaves open files unsaved and writes closed ones. The notice gives the counts and Undo.

## Visual system

Every color comes from a VS Code color id, such as `editor.background`. Installed themes then apply to the whole app. Compose code never contains a literal color.

Default theme, "Lace Dark", with colors adapted from the theme Dark 2026 of VS Code (MIT License). Lace Light uses Light 2026:

| Color id | Value |
|---|---|
| `editor.background` | `#121314` |
| `sideBar.background`, `activityBar.background`, `statusBar.background` | `#191A1B` |
| Borders | `#2A2B2C` |
| `editor.foreground`, `foreground` | `#BBBEBF`, `#BFBFBF` |
| `descriptionForeground` | `#8C8C8C` |
| `focusBorder`, `button.background` | `#3994BC`, `#297AA0` |
| `errorForeground` | `#F48771` |

If a theme leaves out a color, derive it as VS Code does. If text contrast falls under 4.5:1 in the app's own controls, use the default instead. Code colors stay as the theme author chose.

The theme list ("Color Theme" in the gear menu) opens at the bottom without darkening the app. A tap uses a theme at once. The built-in themes are Lace Dark, Lace Light, High Contrast Dark, and High Contrast Light. The app can follow the dark mode of the phone, with one theme for each.

Extensions is a view in the side bar: what is installed, then what Open VSX offers under Themes, Snippets, or All: the most downloaded ones, or the results of a search. A page shows the publisher, license, version, and what works in Lace Code before anything is installed. Installed extensions are shown from their own files. Updates are looked up only when the user asks, because the registry then learns what is installed. No remote images are loaded.

An extension with a program is installed in Termux too. It stays off until the user turns it on in a dialog that says what the program can do. Its page shows the state: off, starting, running, or failed with the error, and a button for its output. What extensions add looks like the rest of the app: commands in the palette, items in the status bar (at most three, all of them in the status sheet), quiet text behind a line, and their own entry in the activity bar for panels, which only appears while there is one. A question of an extension with buttons stays above the status bar until it is answered. "Extension actions…" lists what extensions offer for a file.

| Item | Choice |
|---|---|
| Interface font | System font, 14sp body, 11sp section headers |
| Code font | JetBrains Mono (OFL), 13sp, ligatures off, adjustable from 8 to 32 |
| Icons | Codicons (CC BY 4.0, credit in About) |
| Spacing | Multiples of 4dp |
| Corners | 8dp for controls and rows, 12dp for cards, menus, and dialogs, 16dp for the drawer |
| Cards | The side bar, editor, terminal, and agent are cards with a thin border, 4dp apart. The border stays quiet, even in a theme that draws its borders in a loud color. |
| Menus | Rounded, with the edge of a card. Entries are rounded rows in groups, with a thin line between the groups. |
| Dialogs | A card with a short title. The main action is a filled button, the others are plain text beside it, or below it when the line is too narrow. |
| Motion | 180 to 260 ms for sheets, quick at first and slow at the end. The answer to a tap is shown at once. Motion that repeats only shows work that is going on. None when the system turns animations off. |
| Touch targets | At least 48dp, even if the drawn part is smaller. Tree rows are 40dp by default, with a compact option. |

One soft gradient lies behind the cards. It is the title bar color with a little of the theme's accent, so it fits every installed theme, and it gets weaker where text on it would be hard to read. The mark in the activity bar is the only other gradient. High contrast themes have neither, and show outlines instead.

No gradients behind code or lists, no glass effects, and no Material default purple. A bar to which a theme gives a color of its own keeps it.

## Wording

- Use the usual terms of code editors: Explorer, Source Control, Command Palette, Quick Open, Problems.
- Indonesian strings keep these names and translate the sentences around them.
- An error says what happened and what to do: "Couldn't save lib.rs. The storage is full. Your changes are kept." Never show only a code.
- Buttons name the action: "Delete", not "OK".

## Accessibility

- Every icon button has a label for TalkBack.
- The editor reports the current line and the selection to accessibility services.
- Color is never the only sign. Git states also have a letter, problems also have an icon.
- The interface follows the system font size up to 200%. Code size is separate.
- High-contrast themes are built in.

## Settings

"Settings" in the gear menu is a page of its own, with a search field and groups. A change counts at once. Changed values have a button that puts the usual one back. The page writes `settings.json` in the app's private storage and keeps comments and unknown keys. The file can be edited as text too, and is only saved when it can be read. Names are those of VS Code where the meaning is the same, and start with `lace.` otherwise.

A project's `.vscode/settings.json` can set editor values only, never a command.

## Shortcuts

VS Code's defaults for Linux. The user can change them on the "Shortcuts" page, stored in the format of VS Code's `keybindings.json`. Two combinations in a row and `when` are not supported.

| Keys | Command |
|---|---|
| Ctrl+P, Ctrl+Shift+P | Quick Open, Command Palette |
| Ctrl+S, Ctrl+W | Save, close tab |
| Ctrl+B, Ctrl+J, Ctrl+\` | Side bar, panel, terminal |
| Ctrl+Shift+E / F / G | Explorer, Search, Source Control |
| Ctrl+F, Ctrl+H | Find, replace |
| Ctrl+D, Ctrl+/ | Next occurrence, toggle comment |
| Alt+↑/↓, Shift+Alt+↑/↓ | Move line, copy line |
| F12, F2, Ctrl+. | Definition, rename, code actions |
| Ctrl+Alt+I | Agent panel |

In the terminal, keys go to the program first, except for the panel and palette shortcuts.
