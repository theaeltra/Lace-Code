# __TITLE__

An extension for Lace Code, a code editor for Android. It uses the extension API of VS Code, of which Lace supports a part. Read `GUIDE.md` before you write code. It says what is supported.

## Rules

- Plain JavaScript without a build step, unless the owner asks for one.
- Use only what `GUIDE.md` lists. There are no webviews.
- Everything registered goes into `context.subscriptions`.
- Never start a program or change a file without a command from the user.
- Texts are short. The screen is a phone.

## Check every change

```sh
node ~/.local/share/lace-code/extension-host/check.mjs . --project <a project> --open <file in it>
```

It starts the extension without the app and prints commands, panels, messages, problems, and errors. `--run <command>` runs a command, `--answer <text>` answers its questions, `--type`, `--menu`, and `--fix` try the rest. It ends with 1 when something fails. Whether the output is what the owner wanted is for you to judge. `--help` lists the rest.

The check is not the app. Say so, and ask the owner to run **Restart Extensions** and try the change.
