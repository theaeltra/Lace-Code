# User guide

Lace Code edits projects that live in Termux or on a Linux server. Commands are named as in VS Code. Most of them are in the Command Palette (gear menu, or Ctrl+Shift+P), so look there when you do not find a button.

## Set up

1. Install Termux from its [GitHub releases](https://github.com/termux/termux-app/releases) or from F-Droid, and open it once. The version in the Play Store is not tested.
2. Download the Lace Code APK from its [releases](https://github.com/theaeltra/Lace-Code/releases/latest), install it, and open it.
3. Follow the checklist. Android asks whether Lace Code may run commands in Termux. Then you copy one command, paste it into Termux, and press Enter. It sets `allow-external-apps = true` in `~/.termux/termux.properties`.
4. Tap **Connect**. Lace Code puts its own small program into Termux and starts it. From then on this happens by itself.

After an update of the app, a line may ask you to **Close terminals and update**. The program in Termux then has another version than the app. Updating it ends the terminals and agents that run.

## Projects

- **Open Folder** and **New Project** on the start screen. **Clone Repository** gets one with Git.
- Projects on shared storage (`/sdcard`) can be edited, but programs do not run there. Lace Code offers to copy such a project to Termux.
- **Trust:** a new folder is not trusted. Until you tap Trust, Lace Code runs neither Git, tasks, language servers, agents, nor extensions in it, because files in a folder can start programs. Trust only what you know.
- Hold a file in the explorer for its menu. Hold and move to drag it. Deleted files go to a trash and can be brought back with Undo.
- **Import** and **Export** use Android's file picker. Other apps can share files into Lace Code.

## Projects on a server

**Connect to SSH Server…** on the start screen or in the Command Palette opens the projects of a Linux server (x86_64 or arm64, with Bash).

1. Run `pkg install openssh` in Termux once.
2. Choose a name from your `~/.ssh/config`, or enter `user@server` or `user@server:port`.
3. Answer what `ssh` asks, such as a password or whether you know the server. Lace Code does not keep the answers. With a key you are not asked each time.

- Lace Code puts its small program into `~/.local/share/lace-code` on the server. You need no root access there. The server must allow TCP forwarding, which is the default.
- Files, terminals, Git, language servers, and agents are then those of the server. The status bar shows its name.
- Recent projects, trust, and unsaved text are kept apart for each server. **Close SSH Connection** brings back the projects of the phone.
- Terminals on the server go on when the connection is lost, and Lace Code connects again.
- The built-in agent runs on the server while you use it there, and gets your API key for that time. Use it only on servers you trust.

## Edit

- Changes stay safe when the app closes, but they reach the project only when you save. A dot on the tab means not saved.
- The row above the keyboard has Esc, Tab, Ctrl, Alt, arrows, and symbols. Tap Ctrl, then a letter. Tap Ctrl twice to keep it. **Key Row** in the gear menu changes the keys.
- Ctrl+D selects the next same word. Alt and then a tap adds a cursor.
- Tap the file name at the top for Quick Open. `:12` goes to a line, `@` to a symbol, `>` to a command.
- When a file changes on disk while you have unsaved text, Lace Code asks. **Compare** shows both versions.
- A Markdown file has a preview: tap the button at the right end of the tabs, or press Ctrl+Shift+V. It shows headings, tables, code, and pictures from the project, also from text you have not saved yet. Links open the file or the heading they name. Pictures from the web are shown as links and are not loaded.
- **See your website:** ask the Lace agent to start it, or start its server in the terminal yourself. Then tap the `localhost` link it prints, or choose **Website: Preview** in the menu. Only websites on this phone open there. The link button opens the page in your browser.

## Suggestions and problems

Snippets, keywords, and words of the file are suggested everywhere. Real completion, problems, and Go to Definition come from language servers. They need a trusted folder and a program in Termux. Tap the status bar at the bottom to see which server the file uses, its state, and a button that installs a missing one.

| Language | Command |
|---|---|
| Python | `npm install -g pyright` |
| C, C++ | `pkg install clang` |
| Rust | `pkg install rust-analyzer` |
| TypeScript, JavaScript | `npm install -g typescript@6 typescript-language-server` |
| HTML, CSS, JSON | `npm install -g vscode-langservers-extracted` |

Commands with `npm` need `pkg install nodejs` first. TypeScript 7 does not run on Android, so version 6 is named here.

## Terminal and tasks

The terminal button opens a panel. Terminals keep running when Lace Code is closed, as long as Termux runs. ▷ runs the last task. Hold it to choose one, to save a command, or to use the tasks in `.vscode/tasks.json`.

## Git

Source Control shows changes, stages files or single changes, commits, and syncs. Lace Code uses the Git of Termux with your settings. When GitHub asks who you are, sign in once in a terminal, for example with `gh auth login`.

## Agents

✦ opens the chat with an AI agent. Below the input you choose the agent, the model, and the mode.

- **Lace** is built in. It needs an API key of Claude, OpenAI, Gemini, OpenRouter, DeepSeek, Groq, xAI, or a compatible service. The key is stored encrypted on the phone. The provider bills your account.
- **GitHub Copilot** works with Lace's agent as well, through your own Copilot plan. Choose it in the list of services. It needs GitHub's own program, which Lace Code downloads once (112 MB) after you agree. Then you sign in on GitHub's page with a code. Every message counts towards your plan. If a company or school gives you Copilot, its rules apply. The same dialog signs you out and removes the program.
- **OpenCode** and **Gemini CLI** are programs in Termux with their own sign-in.

The mode decides how often Lace's agent asks. Every new chat starts with **Ask**, and you can switch while the agent works.

| Mode | Runs without asking | Still asks before |
|---|---|---|
| **Ask** | Reading in the project | Every change and command |
| **Edit** | Changes in the project | Every command |
| **Auto** | Changes in the project, commands, web pages, reading elsewhere | Commands that look risky, such as `rm`, `git push`, or `sudo`, files with secrets, settings that can start programs, and changes outside the project |
| **Full access** | Everything | Nothing |
| **Plan** | Reading in the project | Reading elsewhere. It changes nothing |

A question can also switch the chat to **Auto** or **Full access**. The agent then goes on at once.

"Always allow commands" in a question does the same for commands as **Auto**, in this chat only. Lace finds risky commands by their names. That prevents accidents, but a script can still do anything.

With Lace you can also:

- **Edit or resend a message** with the menu beside it. The chat goes on from there. Files stay as they are.
- **Let it read a web page** by giving it the address. It asks before it opens a site.
- **Let it start your server:** the agent runs it in a terminal tab, which you can watch and close. It reads the output there, so it sees the errors of the server. The server goes on after the answer. To end it, close its tab or ask the agent.
- **Let it test your website:** ask the agent to look at the page. It can open it, read errors, take a picture, click, and type, and you see the same page. Lace Code has to stay open meanwhile. Other agents do not have this.
- **Use commands:** `/init` writes an `AGENTS.md` for the project, `/review` looks at your uncommitted changes, `/compact` shortens a long chat. Your own commands are Markdown files in `.lace/commands` of the project or in `~/.config/lace-code/commands`. `deploy.md` becomes `/deploy`, and `$ARGUMENTS` stands for the text after it.
- **Use skills:** 29 ways of working come with Lace, for every model. Type `/` to see them. `/how` explains how code works, `/interrogate` tries to break a change, and `/poteto-mode` works through a task from the plan to the report. Lace uses some of them by itself when they fit. The menu of the panel has **Agent skills**, where you turn off single ones or all. They make the agent do more, so they use more tokens.
- **Give it rules** in `AGENTS.md` of the project, and in `~/.config/lace-code/AGENTS.md` for all projects.

An agent has full access to Termux. It asks before some actions, but that is no safe barrier. After a turn, **Changed during this turn** lists the files, and you can take changes back one by one.

## Themes and extensions

**Extensions** in the side bar searches Open VSX.

- **Themes, icon themes, and snippets** work without Termux.
- **Extensions with a program**, such as Prettier and ESLint, run in Termux and need `pkg install nodejs`. You turn each one on yourself. It can then read and change every file in Termux, and Lace Code cannot limit it.
- Only a part of the VS Code API exists here. Extensions that are built around web pages, debuggers, or notebooks do not work.

To write one yourself, use **New Extension…** in the menu of the view. It makes a working example with a guide ([read it here](../app/src/main/assets/extension/GUIDE.md)).

## When something does not work

| You see | Try |
|---|---|
| Lace Code cannot connect | **Connection and Log** in the gear menu shows which step is missing. Open Termux once, then try again. |
| No connection to a server | Try `ssh` with the same name in a Termux terminal. If that works, look at the text and the log that Lace Code shows. |
| Terminals end after a while | Android stops programs in the background. Turn off battery optimization for Termux. |
| No Git, no language server, no extension | Is the folder trusted? See **Manage Folder Trust** in the gear menu. |
| No problems or completion in a language | Tap the status bar: it names the server and what it said. |
| An extension fails | Its page shows the error and its output. **Restart Extensions** starts all of them again. |
| Two formatters | **Format Document With…** lets you choose one and remembers it. |

To report a problem, copy the log from **Connection and Log**, and look for file names you do not want to share.
