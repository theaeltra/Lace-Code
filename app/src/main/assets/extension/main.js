const vscode = require('vscode');

const NAME = '__NAME__';

/** The panel. VS Code calls this a tree data provider. */
class Notes {
	changed = new vscode.EventEmitter();
	onDidChangeTreeData = this.changed.event;
	found = [];

	async refresh() {
		const word = vscode.workspace.getConfiguration(NAME).get('word');
		const files = await vscode.workspace.findFiles('**/*.{js,ts,jsx,tsx,py,rs,kt,java,c,cpp,h,go,md,txt}', '**/node_modules/**', 2000);
		const found = [];
		for (const uri of files) {
			const text = new TextDecoder().decode(await vscode.workspace.fs.readFile(uri));
			text.split('\n').forEach((line, number) => {
				const start = line.indexOf(`${word}:`);
				if (start >= 0) found.push({ uri, number, text: line.slice(start + word.length + 1).trim() });
			});
		}
		this.found = found;
		this.changed.fire();
	}

	getChildren(note) {
		return note ? [] : this.found;
	}

	getTreeItem(note) {
		const item = new vscode.TreeItem(note.text || '(empty)');
		item.description = `${vscode.workspace.asRelativePath(note.uri)}:${note.number + 1}`;
		item.command = { title: 'Open', command: `${NAME}.open`, arguments: [note] };
		return item;
	}
}

exports.activate = async (context) => {
	const notes = new Notes();
	const status = vscode.window.createStatusBarItem();
	status.command = `${NAME}.refresh`;

	const refresh = async () => {
		await notes.refresh();
		status.text = `${notes.found.length} notes`;
		status.show();
	};

	context.subscriptions.push(
		status,
		vscode.window.registerTreeDataProvider(`${NAME}.notes`, notes),
		vscode.commands.registerCommand(`${NAME}.refresh`, refresh),
		vscode.commands.registerCommand(`${NAME}.open`, (note) =>
			vscode.window.showTextDocument(note.uri, { selection: new vscode.Range(note.number, 0, note.number, 0) })),
		vscode.commands.registerTextEditorCommand(`${NAME}.add`, async (editor) => {
			const text = await vscode.window.showInputBox({ prompt: 'What is to do?' });
			if (!text) return;
			const word = vscode.workspace.getConfiguration(NAME).get('word');
			await editor.edit((edit) => edit.insert(editor.selection.active, `${word}: ${text}`));
		}),
		vscode.workspace.onDidSaveTextDocument(refresh),
		vscode.workspace.onDidChangeConfiguration((change) => {
			if (change.affectsConfiguration(NAME)) refresh();
		}),
	);
	await refresh();
};

exports.deactivate = () => {};
