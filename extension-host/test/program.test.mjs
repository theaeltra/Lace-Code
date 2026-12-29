import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { App } from './app.mjs';

/** Runs [check] with an app that has one extension with [source] as its activate function. */
function program(name, { source, manifest = {}, content = {}, project = {}, answers = {}, options = {} }, check) {
	test(name, { timeout: 60_000 }, async () => {
		const app = new App(project);
		try {
			const folder = app.extension('one', manifest, {
				'main.js': `const vscode = require('vscode');\nexports.activate = async (context) => {\n${source}\n};\n`,
				...content,
			});
			await app.start([folder], options, answers);
			await check(app);
		} finally {
			await app.stop();
		}
	});
}

const run = (app, command, ...values) => app.wire.request('workspace/executeCommand', { command, arguments: values });
const at = (line, character) => ({ line, character });
const document = (app, name) => ({ textDocument: { uri: app.uri(name) } });

program('commands run and answer', {
	manifest: { contributes: { commands: [{ command: 'one.add', title: 'Add', category: 'One' }] } },
	source: `
		context.subscriptions.push(vscode.commands.registerCommand('one.add', (a, b) => a + b));
		vscode.commands.registerCommand('one.fail', () => { throw new Error('no luck'); });
	`,
}, async (app) => {
	await app.active();
	const { commands } = await app.until('lace/commands', ({ commands }) => commands.length);
	assert.equal(commands[0].command, 'one.add');
	assert.equal(commands[0].title, 'Add');
	assert.equal(await run(app, 'one.add', 2, 3), 5);
	await assert.rejects(run(app, 'one.fail'), /no luck/);
	await assert.rejects(run(app, 'one.unknown'));
});

program('a command starts its extension', {
	manifest: { activationEvents: [], contributes: { commands: [{ command: 'one.hi', title: 'Hi' }] } },
	source: `vscode.commands.registerCommand('one.hi', () => 'hi');`,
}, async (app) => {
	const { extensions } = await app.until('lace/extensions');
	assert.equal(extensions[0].state, 'waiting');
	assert.equal(await run(app, 'one.hi'), 'hi');
	await app.active();
});

program('messages and questions wait for the user', {
	source: `
		vscode.commands.registerCommand('one.ask', async () => {
			vscode.window.showErrorMessage('broken');
			const button = await vscode.window.showInformationMessage('Go?', 'Yes', 'No');
			const item = await vscode.window.showQuickPick(['a', 'b']);
			const text = await vscode.window.showInputBox({ prompt: 'Name', validateInput: (it) => it === 'bad' ? 'not this' : null });
			const nothing = await vscode.window.showQuickPick(['c']);
			return [button, item, text, nothing ?? 'closed'];
		});
	`,
	answers: {
		'window/showMessageRequest': ({ actions }) => actions[1],
		'lace/pick': ({ items }) => (items.length === 2 ? [1] : null),
		'lace/input': ({ problem }) => (problem ? 'good' : 'bad'),
	},
}, async (app) => {
	await app.active();
	assert.deepEqual(await run(app, 'one.ask'), ['No', 'b', 'good', 'closed']);
	assert.equal((await app.until('window/showMessage')).message, 'broken');
});

program('status items, text behind a line, and trees reach the app', {
	manifest: { contributes: { views: { explorer: [{ id: 'one.tree', name: 'Tree' }] } } },
	project: { 'a.txt': 'x\ny\n' },
	source: `
		const item = vscode.window.createStatusBarItem();
		item.text = '$(check) fine';
		item.command = 'one.click';
		item.show();
		vscode.commands.registerCommand('one.click', () => { item.text = 'clicked'; });
		const mark = vscode.window.createTextEditorDecorationType({ after: { color: new vscode.ThemeColor('foreground') } });
		vscode.window.onDidChangeActiveTextEditor((editor) => editor?.setDecorations(mark, [
			{ range: new vscode.Range(1, 0, 1, 1), renderOptions: { after: { contentText: 'by me' } } },
		]));
		vscode.window.registerTreeDataProvider('one.tree', {
			getChildren: (it) => it ? [it + '.1'] : ['a', 'b'],
			getTreeItem: (it) => new vscode.TreeItem(it, it.length === 1 ? 1 : 0),
		});
	`,
}, async (app) => {
	await app.active();
	const { items } = await app.until('lace/status', ({ items }) => items.length);
	assert.equal(items[0].text, '$(check) fine');
	await app.wire.request('lace/clickStatus', { id: items[0].id });
	await app.until('lace/status', ({ items }) => items[0]?.text === 'clicked');
	app.open('a.txt', 'plaintext', 'x\ny\n');
	const marks = await app.until('lace/decorations', ({ items }) => items.length);
	assert.equal(marks.items[0].line, 1);
	assert.equal(marks.items[0].text.trim(), 'by me');
	await app.until('lace/trees', ({ views }) => views.some(({ id }) => id === 'one.tree'));
	const top = (await app.wire.request('lace/treeChildren', { view: 'one.tree' })).items;
	assert.deepEqual(top.map(({ label }) => label), ['a', 'b']);
	const below = (await app.wire.request('lace/treeChildren', { view: 'one.tree', parent: top[0].id })).items;
	assert.equal(below[0].label, 'a.1');
	assert.equal(below[0].state, 'none');
});

program('language features answer as a language server', {
	project: { 'a.txt': 'bad word\n' },
	source: `
		const all = { language: 'plaintext' };
		const found = vscode.languages.createDiagnosticCollection('one');
		const look = (document) => found.set(document.uri, [new vscode.Diagnostic(new vscode.Range(0, 0, 0, 3), 'is bad', vscode.DiagnosticSeverity.Warning)]);
		vscode.workspace.textDocuments.forEach(look);
		vscode.workspace.onDidOpenTextDocument(look);
		vscode.languages.registerCompletionItemProvider(all, { provideCompletionItems: () => [new vscode.CompletionItem('better')] }, '.');
		vscode.languages.registerHoverProvider(all, { provideHover: () => new vscode.Hover('about it') });
		vscode.languages.registerDocumentFormattingEditProvider(all, {
			provideDocumentFormattingEdits: (document) => [vscode.TextEdit.replace(new vscode.Range(0, 0, 0, 3), 'good')],
		});
		vscode.languages.registerCodeActionsProvider(all, { provideCodeActions: (document, range, context) => context.diagnostics.map((it) => {
			const action = new vscode.CodeAction('Fix ' + it.message, vscode.CodeActionKind.QuickFix);
			action.edit = new vscode.WorkspaceEdit();
			action.edit.replace(document.uri, it.range, 'good');
			return action;
		}) });
		vscode.workspace.onWillSaveTextDocument((event) => event.waitUntil(Promise.resolve([vscode.TextEdit.insert(new vscode.Position(0, 0), '#')])));
	`,
}, async (app) => {
	await app.active();
	app.open('a.txt', 'plaintext', 'bad word\n');
	const uri = app.uri('a.txt');
	const { diagnostics } = await app.until('textDocument/publishDiagnostics', ({ diagnostics }) => diagnostics.length);
	assert.equal(diagnostics[0].message, 'is bad');
	assert.equal(diagnostics[0].severity, 2);
	const able = await app.until('lace/abilities', (it) => it.uri === uri && it.formatters.length);
	assert.equal(able.formatters[0].id, 'test.one');
	assert.ok(able.capabilities.completionProvider.triggerCharacters.includes('.'));
	const place = { ...document(app, 'a.txt'), position: at(0, 1) };
	const list = await app.wire.request('textDocument/completion', { ...place, context: { triggerKind: 1 } });
	assert.equal((list.items ?? list)[0].label, 'better');
	assert.match(JSON.stringify(await app.wire.request('textDocument/hover', place)), /about it/);
	const edits = await app.wire.request('textDocument/formatting', { ...document(app, 'a.txt'), options: { tabSize: 4, insertSpaces: true }, formatter: 'test.one' });
	assert.equal(edits[0].newText, 'good');
	const [fix] = await app.wire.request('textDocument/codeAction', { ...document(app, 'a.txt'), range: { start: at(0, 0), end: at(0, 0) }, context: { diagnostics } });
	assert.equal(fix.title, 'Fix is bad');
	assert.match(JSON.stringify(fix.edit), /good/);
	const saving = await app.wire.request('textDocument/willSaveWaitUntil', { ...document(app, 'a.txt'), reason: 1 });
	assert.equal(saving[0].newText, '#');
});

test('an edit changes the text only through the app', { timeout: 60_000 }, async () => {
	const app = new App({ 'a.txt': 'x\n' });
	try {
		const folder = app.extension('one', {}, {
			'main.js': `const vscode = require('vscode');
			exports.activate = () => {
				vscode.commands.registerCommand('one.edit', async () => {
					const edit = new vscode.WorkspaceEdit();
					const { document } = vscode.window.activeTextEditor;
					edit.insert(document.uri, new vscode.Position(0, 0), 'new ');
					return [await vscode.workspace.applyEdit(edit), document.getText()];
				});
				vscode.commands.registerCommand('one.delete', async (uri) => {
					const edit = new vscode.WorkspaceEdit();
					edit.deleteFile(vscode.Uri.parse(uri));
					return vscode.workspace.applyEdit(edit);
				});
			};`,
		});
		await app.start([folder], {}, {
			'workspace/applyEdit': () => {
				app.change('a.txt', [{ range: { start: at(0, 0), end: at(0, 0) }, text: 'new ' }]);
				return { applied: true };
			},
		});
		await app.active();
		app.open('a.txt', 'plaintext', 'x\n');
		assert.deepEqual(await run(app, 'one.edit'), [true, 'new x\n']);
		assert.equal(readFileSync(join(app.project, 'a.txt'), 'utf8'), 'x\n');
		await run(app, 'one.delete', app.uri('a.txt')).then((done) => assert.equal(done, false), () => {});
		assert.equal(readFileSync(join(app.project, 'a.txt'), 'utf8'), 'x\n');
	} finally {
		await app.stop();
	}
});

program('settings reach the extension and are changed by the app', {
	manifest: { contributes: { configuration: { properties: { 'one.size': { type: 'number', default: 1 } } } } },
	options: { settings: { own: { 'one.size': 4 }, project: {} } },
	source: `
		vscode.commands.registerCommand('one.size', () => vscode.workspace.getConfiguration('one').get('size'));
		vscode.commands.registerCommand('one.set', () => vscode.workspace.getConfiguration('one').update('size', 9, true));
		vscode.workspace.onDidChangeConfiguration((event) => {
			if (event.affectsConfiguration('one.size')) vscode.window.showWarningMessage('changed');
		});
	`,
	answers: { 'lace/setting': (change) => { asked = change; return null; } },
}, async (app) => {
	await app.active();
	assert.equal(await run(app, 'one.size'), 4);
	await run(app, 'one.set');
	assert.equal(asked.key, 'one.size');
	assert.equal(asked.value, 9);
	assert.equal(asked.target, 'user');
	app.wire.notify('workspace/didChangeConfiguration', { settings: { own: { 'one.size': 9 }, project: {} } });
	await app.until('window/showMessage', ({ message }) => message === 'changed');
	assert.equal(await run(app, 'one.size'), 9);
});
let asked;

program('extensions write as ES modules too', {
	manifest: { type: 'module' },
	content: {
		'main.js': `import { commands } from 'vscode';\nimport * as all from 'vscode';\nimport { word } from './more.js';\n
			export function activate() { commands.registerCommand('one.word', () => word + typeof all.window.showQuickPick); }`,
		'more.js': `export const word = 'more ';`,
	},
	source: '',
}, async (app) => {
	await app.active();
	assert.equal(await run(app, 'one.word'), 'more function');
});

test('one broken extension does not stop the others', { timeout: 60_000 }, async () => {
	const app = new App();
	try {
		const bad = app.extension('bad', {}, { 'main.js': `exports.activate = () => { throw new Error('cannot start'); };` });
		const loud = app.extension('loud', {}, {
			'main.js': `const vscode = require('vscode');
			exports.activate = () => {
				console.log('to the output');
				process.stdout.write('raw noise\\n');
				vscode.commands.registerCommand('loud.crash', () => { setTimeout(() => { throw new Error('later'); }, 0); Promise.reject(new Error('lost')); return 1; });
				vscode.commands.registerCommand('loud.exit', () => { try { process.exit(3); } catch {} return 'alive'; });
				vscode.commands.registerCommand('loud.view', () => vscode.window.createWebviewPanel('a', 'b', 1));
			};`,
		});
		const outside = app.extension('outside', { main: '../bad/main.js' });
		await app.start([bad, loud, outside]);
		await app.active('test.loud');
		const { extensions } = await app.until('lace/extensions', ({ extensions }) => extensions.filter(({ state }) => state === 'failed').length === 2);
		assert.match(extensions.find(({ id }) => id === 'test.bad').error, /cannot start/);
		assert.equal(await run(app, 'loud.crash'), 1);
		await new Promise((resolve) => setTimeout(resolve, 100));
		assert.equal(await run(app, 'loud.exit'), 'alive');
		await assert.rejects(run(app, 'loud.view'), /createWebviewPanel is not supported/);
		const { output } = extensions.find(({ id }) => id === 'test.loud');
		assert.match(await app.output(output), /to the output/);
	} finally {
		await app.stop();
	}
});

program('files are watched, and values are kept', {
	project: { 'a.txt': 'x' },
	source: `
		const watcher = vscode.workspace.createFileSystemWatcher('**/*.txt');
		watcher.onDidCreate((uri) => vscode.window.showInformationMessage('new ' + vscode.workspace.asRelativePath(uri)));
		await context.globalState.update('n', 7);
		vscode.commands.registerCommand('one.kept', () => context.globalState.get('n'));
		vscode.commands.registerCommand('one.find', async () => (await vscode.workspace.findFiles('**/*.txt')).length);
	`,
}, async (app) => {
	await app.active();
	assert.equal(await run(app, 'one.find'), 1);
	await new Promise((resolve) => setTimeout(resolve, 500));
	writeFileSync(join(app.project, 'b.txt'), 'y');
	await app.until('window/showMessage', ({ message }) => message === 'new b.txt');
	assert.equal(await run(app, 'one.kept'), 7);
});

test('the program ends when the app is gone', { timeout: 60_000 }, async () => {
	const app = new App();
	try {
		await app.start([app.extension('one', {}, { 'main.js': `exports.activate = () => { setInterval(() => {}, 1000); };` })]);
		await app.active();
		app.child.stdin.end();
		assert.equal((await app.ended).signal, null);
	} finally {
		app.wire = { request: async () => {}, notify() {} };
		await app.stop();
	}
});
