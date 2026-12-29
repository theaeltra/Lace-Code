# Writing an extension for Lace Code

A Lace extension has the format of a VS Code extension: a folder with a `package.json` and a JavaScript program. Lace runs it with Node.js in Termux and supports a part of the `vscode` API.

An extension has full access to Termux, as extensions have to a computer in VS Code. Only use extensions you trust.

## Start

1. Run **New Extension…** from the Command Palette, and choose a place and a name. Lace creates a working example, opens it, and asks whether to turn it on.
2. Change `main.js` or `package.json`.
3. Run **Restart Extensions**. The page of the extension in the Extensions view shows errors and its output.

Node.js is needed: `pkg install nodejs`.

An existing folder is added with **Add Extension from Folder…**, one in a Git repository with **Add Extension from Git…**.

## Check it without the app

```sh
node ~/.local/share/lace-code/extension-host/check.mjs <extension folder> --project <folder> --open <file>
```

This prints whether the extension starts, and its commands, panels, status items, messages, problems, and output. `--open` is relative to the project.

| Option | Use |
|---|---|
| `--run <command>` | Runs a command. `--with '[1, "a"]'` gives its arguments. |
| `--answer <text>` | The answer to the next question. Repeat it for each question, also to try a wrong answer first. |
| `--type <text>` | Types at the end of the file |
| `--menu editor/context` | Opens a menu for the file. The next `--answer` names the entry. |
| `--fix`, `--format` | Applies the first quick fix, or formats the file |
| `--open` again | Switches to one more file after the start |

Edits and settings reach the extension as in the app, but only in memory. Nothing is written. What your own program does, such as `workspace.fs.writeFile`, is real.

## package.json

`publisher`, `name`, `version`, and `main` are required. Lace uses these parts:

| Part | Used for |
|---|---|
| `activationEvents` | `*`, `onStartupFinished`, `onLanguage:…`, `onCommand:…`, `onView:…`, `workspaceContains:…`. Commands and views in `contributes` start the extension by themselves. |
| `contributes.commands` | Entries in the Command Palette |
| `contributes.keybindings` | Shortcuts of a hardware keyboard or the key row. Two keys one after the other are not supported. |
| `contributes.menus` | `commandPalette`, `editor/context`, `explorer/context`, `view/item/context`. The entries for the editor and the explorer are behind **Extension Actions**. |
| `contributes.views` | Panels, all in one view of the activity bar. The key they are listed under, such as `explorer`, makes no difference. |
| `contributes.configuration` | Settings and their defaults. The user changes them in `settings.json`, and the extension with `update`. |
| `contributes.themes`, `iconThemes`, `snippets`, `languages` | Work without a program. They are only read from a `.vsix` file or Open VSX, not from a linked folder. |

The program can be CommonJS (`require('vscode')`) or an ES module (`import * as vscode from 'vscode'`, with `"type": "module"`).

## Panels

A panel is a tree view. Give `registerTreeDataProvider` or `createTreeView` an object with `getChildren` and `getTreeItem`. An item shows its label, description, and icon. A tap runs its `command`. Without a command, a tap opens or closes an item that has children. The arrow always does that. Fire `onDidChangeTreeData` when the content changes. `main.js` of the example has a complete panel. There are no webviews, so an interface made of HTML does not appear.

## Common tasks

Each example belongs into `activate(context)`. Put what `register…` and `create…` return into `context.subscriptions`.

**Ask for a value and store it as a setting.** `validateInput` returns what is wrong, or `undefined`. `ConfigurationTarget.Global` stores for the user, `Workspace` for the project.

```js
vscode.commands.registerCommand('my.setLimit', async () => {
	const settings = vscode.workspace.getConfiguration('my');
	const text = await vscode.window.showInputBox({
		prompt: 'Longest line',
		value: String(settings.get('limit')),
		validateInput: (value) => (/^[1-9]\d*$/.test(value) ? undefined : 'Enter a number above 0.'),
	});
	if (text === undefined) return; // The user gave up.
	await settings.update('limit', Number(text), vscode.ConfigurationTarget.Global);
});
vscode.workspace.onDidChangeConfiguration((change) => {
	if (change.affectsConfiguration('my.limit')) checkAll();
});
```

The setting must be in `contributes.configuration`:

```json
"configuration": { "properties": { "my.limit": { "type": "number", "default": 100, "description": "Longest line" } } }
```

**Follow the text.** `activeTextEditor` is `undefined` when no file is open.

```js
const show = () => {
	const document = vscode.window.activeTextEditor?.document;
	if (document?.languageId === 'markdown') status.text = `${document.lineCount} lines`, status.show();
	else status.hide();
};
vscode.window.onDidChangeActiveTextEditor(show);
vscode.workspace.onDidChangeTextDocument(({ document }) => {
	if (document === vscode.window.activeTextEditor?.document) show();
});
show();
```

**Mark a problem and offer a quick fix.** Lines and characters count from 0.

```js
const problems = vscode.languages.createDiagnosticCollection('my');
const check = (document) => {
	const found = [];
	for (let i = 0; i < document.lineCount; i++) {
		const line = document.lineAt(i);
		if (!/\s$/.test(line.text)) continue;
		const range = new vscode.Range(i, line.text.trimEnd().length, i, line.text.length);
		const problem = new vscode.Diagnostic(range, 'Blanks at the end', vscode.DiagnosticSeverity.Warning);
		problem.code = 'blanks';
		found.push(problem);
	}
	problems.set(document.uri, found);
};
vscode.workspace.textDocuments.forEach(check);
vscode.workspace.onDidOpenTextDocument(check);
vscode.workspace.onDidChangeTextDocument(({ document }) => check(document));
vscode.workspace.onDidCloseTextDocument((document) => problems.delete(document.uri));

vscode.languages.registerCodeActionsProvider('*', {
	provideCodeActions(document, range, { diagnostics }) {
		return diagnostics.filter(({ code }) => code === 'blanks').map((problem) => {
			const fix = new vscode.CodeAction('Remove the blanks', vscode.CodeActionKind.QuickFix);
			fix.edit = new vscode.WorkspaceEdit();
			fix.edit.delete(document.uri, problem.range);
			fix.diagnostics = [problem];
			fix.isPreferred = true;
			return fix;
		});
	},
});
```

**Change the open text.** `editor.edit` is one undo step.

```js
vscode.commands.registerTextEditorCommand('my.stamp', (editor) =>
	editor.edit((edit) => edit.insert(editor.selection.active, new Date().toISOString())));
```

**Ask before something that cannot be undone.**

```js
if (await vscode.window.showWarningMessage('Delete the old logs?', 'Delete') !== 'Delete') return;
```

## Differences from VS Code

- One project folder is open, and it is always trusted, because extensions do not run elsewhere.
- One editor is visible at a time.
- Decorations show text before or after a line. Colors and borders inside the text are not drawn.
- Not supported: webviews, custom editors, debuggers, tasks, source control providers, notebooks, tests, chat, and language models.
- Something unsupported never ends the extension silently. An unsupported `on…` event does not fire. An unsupported `register…` call does nothing and is named in the output. Any other unsupported function throws an error with its name.
- Print with `console.log`. It goes to the output of the extension.

## Supported API

Names and meaning are those of VS Code. See its [API reference](https://code.visualstudio.com/api/references/vscode-api).

<!-- supported -->
- **env:** `appHost`, `appName`, `appRoot`, `asExternalUri`, `clipboard`, `isAppPortable`, `isNewAppInstall`, `isTelemetryEnabled`, `language`, `logLevel`, `machineId`, `openExternal`, `sessionId`, `shell`, `uiKind`, `uriScheme`
- **commands:** `executeCommand`, `getCommands`, `registerCommand`, `registerTextEditorCommand`
- **window:** `activeColorTheme`, `activeTextEditor`, `createInputBox`, `createOutputChannel`, `createQuickPick`, `createStatusBarItem`, `createTerminal`, `createTextEditorDecorationType`, `createTreeView`, `onDidChangeActiveTextEditor`, `onDidChangeTextEditorSelection`, `onDidChangeVisibleTextEditors`, `onDidCloseTerminal`, `onDidOpenTerminal`, `registerTreeDataProvider`, `setStatusBarMessage`, `showErrorMessage`, `showInformationMessage`, `showInputBox`, `showQuickPick`, `showTextDocument`, `showWarningMessage`, `showWorkspaceFolderPick`, `state`, `tabGroups`, `terminals`, `visibleTextEditors`, `withProgress`, `withScmProgress`
- **workspace:** `applyEdit`, `asRelativePath`, `createFileSystemWatcher`, `decode`, `encode`, `findFiles`, `fs`, `getConfiguration`, `getWorkspaceFolder`, `isTrusted`, `name`, `onDidChangeConfiguration`, `onDidChangeTextDocument`, `onDidCloseTextDocument`, `onDidOpenTextDocument`, `onDidSaveTextDocument`, `onWillSaveTextDocument`, `openTextDocument`, `registerTextDocumentContentProvider`, `rootPath`, `saveAll`, `save`, `textDocuments`, `workspaceFolders`
- **languages:** `createDiagnosticCollection`, `getDiagnostics`, `getLanguages`, `match`, `onDidChangeDiagnostics`, `registerCodeActionsProvider`, `registerCompletionItemProvider`, `registerDefinitionProvider`, `registerDocumentFormattingEditProvider`, `registerDocumentRangeFormattingEditProvider`, `registerHoverProvider`, `registerReferenceProvider`, `registerRenameProvider`, `registerSignatureHelpProvider`
- **extensions:** `getExtension`
- **l10n:** `bundle`, `t`
- **Classes:** `CallHierarchyIncomingCall`, `CallHierarchyItem`, `CallHierarchyOutgoingCall`, `CancellationError`, `CancellationTokenSource`, `CodeActionKind`, `CodeAction`, `CodeLens`, `ColorInformation`, `ColorPresentation`, `Color`, `CompletionItem`, `CompletionList`, `CustomExecution`, `DiagnosticRelatedInformation`, `Diagnostic`, `Disposable`, `DocumentDropOrPasteEditKind`, `DocumentHighlight`, `DocumentLink`, `DocumentSymbol`, `EvaluatableExpression`, `EventEmitter`, `FileDecoration`, `FileSystemError`, `FoldingRange`, `Hover`, `InlayHintLabelPart`, `InlayHint`, `InlineCompletionItem`, `InlineCompletionList`, `InlineValueEvaluatableExpression`, `InlineValueText`, `InlineValueVariableLookup`, `LinkedEditingRanges`, `Location`, `MarkdownString`, `ParameterInformation`, `Position`, `ProcessExecution`, `Range`, `RelativePattern`, `SelectionRange`, `Selection`, `SemanticTokensBuilder`, `SemanticTokensEdit`, `SemanticTokensEdits`, `SemanticTokensLegend`, `SemanticTokens`, `ShellExecution`, `SignatureHelp`, `SignatureInformation`, `SnippetString`, `SnippetTextEdit`, `SymbolInformation`, `TabInputCustom`, `TabInputNotebookDiff`, `TabInputNotebook`, `TabInputTerminal`, `TabInputTextDiff`, `TabInputText`, `TabInputWebview`, `TaskGroup`, `Task`, `TelemetryTrustedValue`, `TerminalLink`, `TerminalProfile`, `TextEdit`, `ThemeColor`, `ThemeIcon`, `TreeItem`, `TypeHierarchyItem`, `Uri`, `WorkspaceEdit`
- **Enums:** `CodeActionTriggerKind`, `ColorThemeKind`, `CompletionItemKind`, `CompletionItemTag`, `CompletionTriggerKind`, `ConfigurationTarget`, `DecorationRangeBehavior`, `DiagnosticSeverity`, `DiagnosticTag`, `DocumentHighlightKind`, `DocumentPasteTriggerKind`, `EndOfLine`, `ExtensionKind`, `ExtensionMode`, `FileChangeType`, `FilePermission`, `FileType`, `FoldingRangeKind`, `IndentAction`, `InlayHintKind`, `InlineCompletionTriggerKind`, `InputBoxValidationSeverity`, `LogLevel`, `OverviewRulerLane`, `ProgressLocation`, `QuickInputButtonLocation`, `QuickInputButtons`, `QuickPickItemKind`, `SignatureHelpTriggerKind`, `StatusBarAlignment`, `SymbolKind`, `SymbolTag`, `SyntaxTokenType`, `TerminalExitReason`, `TerminalLocation`, `TextDocumentChangeReason`, `TextDocumentSaveReason`, `TextEditorCursorStyle`, `TextEditorLineNumbersStyle`, `TextEditorRevealType`, `TextEditorSelectionChangeKind`, `TreeItemCheckboxState`, `TreeItemCollapsibleState`, `UIKind`, `ViewColumn`
<!-- /supported -->

## Share it

Put the folder in a Git repository. Others add it with **Add Extension from Git…**. Extensions that need a build must have the finished program in the repository. A `.vsix` file made with `npx @vscode/vsce package` works too.
