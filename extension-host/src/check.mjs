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
  --open <file>        a file of the project that is open in the editor
  --run <command>      a command to run once the extension is active
  --with <json>        its arguments as a JSON array
  --answer <text>      the answer to the next question: a button, an entry, or a text. Can be repeated
  --format             format the open file with this extension
  --wait <seconds>     how long to watch the extension (3)`;

const { values, positionals } = parseArgs({
	allowPositionals: true,
	options: {
		project: { type: 'string' },
		open: { type: 'string' },
		run: { type: 'string' },
		with: { type: 'string', default: '[]' },
		answer: { type: 'string', multiple: true, default: [] },
		format: { type: 'boolean', default: false },
		wait: { type: 'string', default: '3' },
		help: { type: 'boolean', short: 'h', default: false },
	},
});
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
const child = spawn(process.execPath, [fileURLToPath(new URL('./main.mjs', import.meta.url))], {
	cwd: project,
	stdio: ['pipe', 'pipe', 'inherit'],
});
const wire = new Wire(child.stdout, child.stdin);
const answers = [...values.answer];
const latest = new Map();

for (const method of ['lace/extensions', 'lace/commands', 'lace/status', 'lace/trees', 'lace/abilities', 'lace/decorations']) {
	wire.notifications.set(method, (params) => { latest.set(method, params); });
}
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
	return { applied: false, failureReason: 'check.mjs changes no files' };
});
wire.requests.set('lace/show', ({ uri, range }) => {
	say('shows', `${uri}${range ? ` line ${range.start.line + 1}` : ''}`);
	return null;
});
wire.requests.set('lace/insertSnippet', ({ snippet }) => {
	say('snippet', snippet);
	return true;
});
wire.requests.set('lace/setting', ({ key, value }) => {
	say('setting', `${key} = ${JSON.stringify(value)}`);
	return null;
});
wire.requests.set('lace/save', () => false);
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
		initializationOptions: { extensions: [folder], storage: join(temporary, 'storage'), language: 'en' },
	});
	wire.notify('initialized', {});
	const file = values.open && resolve(project, values.open);
	if (file) open(file);
	await pause(Number(values.wait) * 1000);

	if (own()?.state === 'waiting') {
		say('waiting', 'nothing that starts it has happened, so it is started now');
		await wire.request('lace/activate', { id: own().id }).catch(() => {});
		await pause(500);
	}
	if (own()?.state === 'active') say('active', own().id);
	else fail(`it is ${own()?.state ?? 'unknown'}: ${own()?.error ?? 'no reason given'}`);

	if (values.run) {
		try {
			const result = await wire.request('workspace/executeCommand', { command: values.run, arguments: JSON.parse(values.with) });
			say('ran', `${values.run} -> ${JSON.stringify(result ?? null)}`);
		} catch (error) {
			fail(`${values.run}: ${error.message}`);
		}
		await pause(500);
	}
	if (values.format && file) await format(file);
	await tell();
} finally {
	await Promise.race([wire.request('shutdown').catch(() => {}), pause(3000)]);
	wire.notify('exit');
	child.kill();
	rmSync(temporary, { recursive: true, force: true });
}
say('result', failures ? `${failures} problem(s)` : 'works');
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

function open(file) {
	const uri = pathToFileURL(file).href;
	const text = readFileSync(file, 'utf8').replaceAll('\r\n', '\n');
	wire.notify('textDocument/didOpen', { textDocument: { uri, languageId: languageIdOf(file), version: 1, text } });
	const start = { line: 0, character: 0 };
	wire.notify('lace/editor', { uri, selections: [{ anchor: start, active: start }] });
}

async function format(file) {
	const formatter = latest.get('lace/abilities')?.formatters[0];
	if (!formatter) return fail(`no formatter for ${values.open}`);
	try {
		const edits = await wire.request('textDocument/formatting', {
			textDocument: { uri: pathToFileURL(file).href },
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
	for (const { items } of [latest.get('lace/decorations')].filter(Boolean)) {
		for (const { line, text } of items.slice(0, 20)) say('line', `${line + 1}: ${text}`);
	}
	for (const [uri, list] of problems) {
		for (const { range, message } of list.slice(0, 20)) say('problem', `${relative(project, fileURLToPath(uri))}:${range.start.line + 1}: ${message}`);
	}
	for (const { id } of latest.get('lace/abilities')?.formatters ?? []) say('formatter', id);
	const output = own()?.output;
	if (output) {
		const { text } = await wire.request('lace/output', { name: output });
		if (text.trim()) say('output', text.trimEnd());
	}
}

function pause(time) { return new Promise((done) => { setTimeout(done, time); }); }
