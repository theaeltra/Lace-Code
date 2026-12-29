// Tries an extension without the app. Prints what it does, and ends with 1 when it does not work.
import { spawn } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { languageIdOf } from './documents.mjs';
import { Wire } from './wire.mjs';

const HELP = `node check.mjs <extension folder> [options]

  --project <folder>   the open project (an empty one when left out)
  --open <file>        a file that is open in the editor, relative to the project. Repeat it
                       to switch to more files after the start
  --type <text>        types this at the end of the file
  --run <command>      runs a command. Can be repeated
  --with <json>        its arguments as a JSON array, one --with for each --run
  --menu <menu>        opens editor/context or explorer/context for the file, and runs the entry
                       that the next --answer names. Its command gets the file as a Uri
  --answer <text>      the answer to the next question: a button, an entry, or a text. Can be repeated
  --fix                applies the first quick fix for a problem in the file
  --format             formats the file with this extension
  --wait <seconds>     how long to watch the extension (3)

The steps run in this order. Edits, settings, and opened files reach the extension as in the app,
but only in memory: no file of the project and no settings.json is written.`;

const { values, positionals } = readOptions();
if (values.help || positionals.length !== 1) {
	console.log(HELP);
	process.exit(values.help ? 0 : 2);
}

const folder = resolve(positionals[0]);
let failures = 0;
const say = (title, text = '') => console.log(`${title.padEnd(10)} ${String(text).replaceAll('\n', `\n${' '.repeat(11)}`)}`);
const fail = (text) => {
	failures += 1;
	say('PROBLEM', text);
};

const manifest = readManifest();
if (failures) process.exit(1);

const temporary = mkdtempSync(join(tmpdir(), 'lace-check-'));
const project = values.project ? resolve(values.project) : temporary;
const files = filesToOpen();
if (failures) {
	rmSync(temporary, { recursive: true, force: true });
	process.exit(2);
}
const child = spawn(process.execPath, [fileURLToPath(new URL('./main.mjs', import.meta.url))], {
	cwd: project,
	stdio: ['pipe', 'pipe', 'inherit'],
});
const wire = new Wire(child.stdout, child.stdin);
const answers = [...values.answer];
/** What the app would have open, by address. */
const texts = new Map();
const settings = { own: {}, project: {} };
let active = null;
const latest = new Map();

for (const method of ['lace/extensions', 'lace/commands', 'lace/status', 'lace/trees']) {
	wire.notifications.set(method, (params) => { latest.set(method, params); });
}
// These come for each file.
for (const method of ['lace/abilities', 'lace/decorations']) {
	latest.set(method, new Map());
	wire.notifications.set(method, (params) => { latest.get(method).set(params.uri, params); });
}
wire.notifications.set('lace/select', ({ uri, selections: [selection] }) => {
	if (texts.has(uri) && selection) show(uri, { start: selection.anchor, end: selection.active });
});
const problems = new Map();
wire.notifications.set('textDocument/publishDiagnostics', ({ uri, diagnostics }) => { problems.set(uri, diagnostics); });
wire.notifications.set('window/showMessage', ({ type, message }) => say(['', 'error', 'warning'][type] ?? 'message', message));
wire.notifications.set('lace/terminal', ({ event, name, text }) => say('terminal', [event, name, text].filter(Boolean).join(' ')));
wire.requests.set('window/showMessageRequest', ({ message, actions }) => {
	const wanted = next(`${message} [${actions.map(({ title }) => title).join('] [')}]`);
	return actions.find(({ title }) => title === wanted) ?? null;
});
wire.requests.set('lace/pick', ({ title, placeholder, items }) => {
	const wanted = next(`${title ?? placeholder ?? 'Pick'} {${items.map(({ label }) => label).join(', ')}}`);
	const index = items.findIndex(({ label }) => label === wanted);
	return index < 0 ? null : [index];
});
wire.requests.set('lace/input', ({ title, prompt, placeholder, problem }) =>
	next([title ?? prompt ?? placeholder ?? 'Input', problem].filter(Boolean).join(': ')));
wire.requests.set('workspace/applyEdit', ({ edit }) => {
	say('edit', JSON.stringify(edit));
	change(edit);
	return { applied: true };
});
wire.requests.set('lace/show', ({ uri, range }) => {
	say('shows', `${uri}${range ? ` line ${range.start.line + 1}` : ''}`);
	if (uri.startsWith('file:')) show(uri, range);
	return null;
});
wire.requests.set('lace/insertSnippet', ({ snippet }) => {
	say('snippet', snippet);
	return true;
});
wire.requests.set('lace/setting', ({ key, value, isRemoved, target, language }) => {
	say('setting', `${key} = ${JSON.stringify(value)} (${target}${language ? `, ${language}` : ''})`);
	const all = settings[target === 'project' ? 'project' : 'own'];
	const place = language ? all[`[${language}]`] ??= {} : all;
	if (isRemoved) delete place[key];
	else place[key] = value;
	wire.notify('workspace/didChangeConfiguration', { settings });
	return null;
});
wire.requests.set('lace/save', ({ uri }) => {
	say('saves', uri);
	if (texts.has(uri)) wire.notify('textDocument/didSave', { textDocument: { uri } });
	return texts.has(uri);
});
wire.requests.set('lace/clipboard', ({ text }) => {
	if (text !== undefined) say('clipboard', text);
	return { text: '' };
});
wire.requests.set('lace/openLink', ({ uri }) => {
	say('link', uri);
	return true;
});

try {
	await wire.request('initialize', {
		processId: process.pid,
		rootUri: pathToFileURL(project).href,
		capabilities: {},
		initializationOptions: { extensions: [folder], storage: join(temporary, 'storage'), language: 'en', settings },
	});
	wire.notify('initialized', {});
	const [first, ...others] = files.map((file) => pathToFileURL(file).href);
	if (first) show(first);
	await pause(Number(values.wait) * 1000);

	if (own()?.state === 'waiting') {
		say('waiting', 'nothing that starts it has happened, so it is started now');
		await wire.request('lace/activate', { id: own().id }).catch(() => {});
		await pause(500);
	}
	if (own()?.state === 'active') say('active', own().id);
	else fail(`it is ${own()?.state ?? 'unknown'}: ${own()?.error ?? 'no reason given'}`);

	for (const uri of others) {
		show(uri);
		await pause(500);
	}
	if (values.type !== undefined && active) {
		texts.get(active).text += values.type;
		changed(active);
		await pause(1000);
	}
	for (const [index, command] of values.run.entries()) await run(command, JSON.parse(values.with[index] ?? '[]'));
	if (values.menu) await openMenu(values.menu);
	if (values.fix) await fix();
	if (values.format) await format();
	await tell();
} finally {
	await Promise.race([wire.request('shutdown').catch(() => {}), pause(3000)]);
	wire.notify('exit');
	child.kill();
	rmSync(temporary, { recursive: true, force: true });
}
say('result', failures ? `${failures} problem(s)` : 'nothing failed. The lines above say whether it did what it should');
process.exit(failures ? 1 : 0);

function readManifest() {
	let found;
	try {
		found = JSON.parse(readFileSync(join(folder, 'package.json'), 'utf8'));
	} catch (error) {
		fail(`package.json: ${error.message}`);
		return {};
	}
	for (const key of ['publisher', 'name', 'version', 'main']) {
		if (typeof found[key] !== 'string' || !found[key]) fail(`package.json needs "${key}"`);
	}
	if (found.main && !['', '.js', '.mjs', '.cjs', '/index.js'].some((end) => existsSync(join(folder, found.main + end)))) {
		fail(`the main file ${found.main} does not exist`);
	}
	return found;
}

function own() { return latest.get('lace/extensions')?.extensions[0]; }

function next(question) {
	const answer = answers.shift() ?? null;
	say('asks', `${question} -> ${answer ?? 'no answer (use --answer)'}`);
	return answer;
}

function readOptions() {
	const text = { type: 'string' };
	const list = { type: 'string', multiple: true, default: [] };
	const options = {
		project: text, open: list, type: text, run: list, with: list, menu: text, answer: list,
		wait: { type: 'string', default: '3' },
		fix: { type: 'boolean', default: false },
		format: { type: 'boolean', default: false },
		help: { type: 'boolean', short: 'h', default: false },
	};
	const args = [];
	for (let i = 2; i < process.argv.length; i++) {
		const arg = process.argv[i];
		// Otherwise a value such as -5 is taken for an option.
		const takesText = arg.startsWith('--') && options[arg.slice(2)]?.type === 'string' && i + 1 < process.argv.length;
		args.push(takesText ? `${arg}=${process.argv[++i]}` : arg);
	}
	try {
		const read = parseArgs({ args, allowPositionals: true, options });
		read.values.with.forEach((json) => {
			if (!Array.isArray(JSON.parse(json))) throw new Error(`--with needs a JSON array: ${json}`);
		});
		return read;
	} catch (error) {
		console.log(`${error.message}\n\n${HELP}`);
		process.exit(2);
	}
}

function filesToOpen() {
	return values.open.map((name) => {
		const found = [resolve(project, name), resolve(name)].find((path) => existsSync(path));
		if (!found) fail(`${name} does not exist in ${project}`);
		return found;
	});
}

/** Shows a file in the editor, with the cursor at [range]. */
function show(uri, range) {
	open(uri);
	active = uri;
	const start = { line: 0, character: 0 };
	const { start: anchor, end } = range ?? { start, end: start };
	wire.notify('lace/editor', { uri, selections: [{ anchor, active: end }] });
}

function open(uri) {
	if (texts.has(uri)) return;
	const path = fileURLToPath(uri);
	const text = existsSync(path) ? readFileSync(path, 'utf8').replaceAll('\r\n', '\n') : '';
	texts.set(uri, { version: 1, text });
	wire.notify('textDocument/didOpen', { textDocument: { uri, languageId: languageIdOf(path), version: 1, text } });
}

function changed(uri) {
	const document = texts.get(uri);
	document.version += 1;
	wire.notify('textDocument/didChange', {
		textDocument: { uri, version: document.version },
		contentChanges: [{ text: document.text }],
	});
}

function change({ changes = {}, documentChanges }) {
	const all = documentChanges?.map(({ textDocument, edits }) => [textDocument.uri, edits]) ?? Object.entries(changes);
	for (const [uri, edits] of all) {
		open(uri);
		const document = texts.get(uri);
		const starts = [0];
		for (let at = document.text.indexOf('\n'); at >= 0; at = document.text.indexOf('\n', at + 1)) starts.push(at + 1);
		const offset = ({ line, character }) => Math.min((starts[line] ?? document.text.length) + character, document.text.length);
		const steps = edits.map(({ range, newText }, index) => ({ from: offset(range.start), to: offset(range.end), newText, index }));
		for (const { from, to, newText } of steps.sort((a, b) => b.from - a.from || b.index - a.index)) {
			document.text = document.text.slice(0, from) + newText + document.text.slice(to);
		}
		changed(uri);
	}
}

async function run(command, args) {
	try {
		const result = await wire.request('workspace/executeCommand', { command, arguments: args });
		say('ran', `${command} -> ${JSON.stringify(result ?? null)}`);
	} catch (error) {
		fail(`${command}: ${error.message}`);
	}
	await pause(500);
}

async function openMenu(menu) {
	const entries = await wire.request('lace/menu', { menu, uri: active ?? undefined });
	if (!entries.length) return fail(`${menu} has no entries here`);
	const wanted = next(`${menu} {${entries.map(({ title }) => title).join(', ')}}`);
	const entry = entries.find(({ title }) => title === wanted);
	if (entry) await run(entry.command, entry.arguments ?? []);
}

async function fix() {
	for (const problem of problems.get(active) ?? []) {
		const actions = await wire.request('textDocument/codeAction', {
			textDocument: { uri: active },
			range: problem.range,
			context: { diagnostics: [problem], triggerKind: 1 },
		});
		if (!actions?.length) continue;
		say('fixes', actions.map(({ title }) => title).join('\n'));
		const [action] = actions;
		const { edit, command } = action.data === undefined || action.edit ? action : await wire.request('codeAction/resolve', action);
		if (edit) {
			say('edit', JSON.stringify(edit));
			change(edit);
		}
		if (command) await run(command.command, command.arguments ?? []);
		return pause(1000);
	}
	fail(active ? 'there is no quick fix for the problems of the file' : '--fix needs --open');
}

async function format() {
	const { formatters: [formatter] = [] } = latest.get('lace/abilities')?.get(active) ?? {};
	if (!formatter) return fail(active ? `no formatter for ${active}` : '--format needs --open');
	try {
		const edits = await wire.request('textDocument/formatting', {
			textDocument: { uri: active },
			options: { tabSize: 4, insertSpaces: true },
			formatter: formatter.id,
		});
		say('format', JSON.stringify(edits));
	} catch (error) {
		fail(`formatting: ${error.message}`);
	}
}

async function tell() {
	const known = new Set((latest.get('lace/commands')?.commands ?? []).map(({ command }) => command));
	for (const { command, title } of manifest.contributes?.commands ?? []) {
		say('command', `${command} (${title})${known.has(command) ? '' : ', hidden here'}`);
	}
	for (const { text, tooltip } of latest.get('lace/status')?.items ?? []) say('status', [text, tooltip].filter(Boolean).join(' | '));
	for (const { id, name } of latest.get('lace/trees')?.views ?? []) {
		try {
			const { items } = await wire.request('lace/treeChildren', { view: id });
			say('panel', [`${name} (${items.length})`, ...items.slice(0, 20).map(({ label, description }) => `- ${[label, description].filter(Boolean).join('  ')}`)].join('\n'));
		} catch (error) {
			fail(`panel ${id}: ${error.message}`);
		}
	}
	for (const { items } of latest.get('lace/decorations').values()) {
		for (const { line, text } of items.slice(0, 20)) say('line', `${line + 1}: ${text}`);
	}
	for (const [uri, list] of problems) {
		for (const { range, message } of list.slice(0, 20)) say('problem', `${relative(project, fileURLToPath(uri))}:${range.start.line + 1}: ${message}`);
	}
	for (const { id } of latest.get('lace/abilities').get(active)?.formatters ?? []) say('formatter', id);
	const output = own()?.output;
	if (output) {
		const { text } = await wire.request('lace/output', { name: output });
		if (text.trim()) say('output', text.trimEnd());
	}
}

function pause(time) { return new Promise((done) => { setTimeout(done, time); }); }
