// Plays the app: starts the program and answers what it asks.
import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { Wire } from '../src/wire.mjs';

const MAIN = fileURLToPath(new URL('../src/main.mjs', import.meta.url));

export function files(folder, content) {
	for (const [name, text] of Object.entries(content)) {
		mkdirSync(dirname(join(folder, name)), { recursive: true });
		writeFileSync(join(folder, name), typeof text === 'string' ? text : JSON.stringify(text));
	}
	return folder;
}

export class App {
	folder = mkdtempSync(join(tmpdir(), 'lace-extensions-'));
	project = join(this.folder, 'project');
	/** Everything the program told, in order: `[method, params]`. */
	told = [];
	#waiting = [];
	#version = new Map();

	constructor(content = {}) {
		mkdirSync(this.project);
		files(this.project, content);
	}

	/** Writes an extension and returns its folder. */
	extension(name, manifest, content = {}) {
		return files(join(this.folder, 'extensions', name), {
			'package.json': { name, publisher: 'test', version: '1.0.0', main: './main.js', activationEvents: ['onStartupFinished'], ...manifest },
			...content,
		});
	}

	async start(extensions, options = {}, answers = {}) {
		this.child = spawn(process.execPath, [MAIN], { stdio: ['pipe', 'pipe', 'inherit'], cwd: this.project });
		this.ended = new Promise((resolve) => this.child.on('exit', (code, signal) => resolve({ code, signal })));
		this.wire = new Wire(this.child.stdout, this.child.stdin);
		this.wire.notifications.get = (method) => (params) => {
			this.told.push([method, params]);
			for (const check of [...this.#waiting]) check();
		};
		for (const [method, answer] of Object.entries(answers)) this.wire.requests.set(method, answer);
		const result = await this.wire.request('initialize', {
			processId: process.pid,
			rootUri: pathToFileURL(this.project).href,
			capabilities: {},
			initializationOptions: { extensions, storage: join(this.folder, 'storage'), ...options },
		});
		this.wire.notify('initialized', {});
		return result;
	}

	uri(name) { return pathToFileURL(join(this.project, name)).href; }

	open(name, languageId, text) {
		this.#version.set(name, 1);
		this.wire.notify('textDocument/didOpen', { textDocument: { uri: this.uri(name), languageId, version: 1, text } });
		this.wire.notify('lace/editor', { uri: this.uri(name), selections: [{ anchor: { line: 0, character: 0 }, active: { line: 0, character: 0 } }] });
	}

	change(name, contentChanges) {
		const version = this.#version.get(name) + 1;
		this.#version.set(name, version);
		this.wire.notify('textDocument/didChange', { textDocument: { uri: this.uri(name), version }, contentChanges });
	}

	/** Waits until the program told something that fits, also before now. */
	async until(method, fits = () => true, limit = 20_000) {
		const find = () => this.told.findLast(([name, params]) => name === method && fits(params));
		let found = find();
		if (!found) {
			await new Promise((resolve, reject) => {
				const end = () => {
					clearTimeout(timer);
					this.#waiting.splice(this.#waiting.indexOf(check), 1);
				};
				const check = () => {
					found = find();
					if (!found) return;
					end();
					resolve();
				};
				const timer = setTimeout(() => {
					end();
					const known = this.told.map(([name, params]) => `${name} ${JSON.stringify(params)?.slice(0, 300)}`).join('\n');
					reject(new Error(`${method} did not come. Told:\n${known}`));
				}, limit);
				this.#waiting.push(check);
			});
		}
		return found[1];
	}

	active(id = 'test.one') {
		return this.until('lace/extensions', ({ extensions }) => extensions.some((it) => it.id === id && it.state === 'active'));
	}

	async output(name) { return (await this.wire.request('lace/output', { name })).text; }

	async stop() {
		if (this.child?.exitCode === null) {
			await this.wire.request('shutdown').catch(() => {});
			this.wire.notify('exit');
			await this.ended;
		}
		rmSync(this.folder, { recursive: true, force: true });
	}
}
