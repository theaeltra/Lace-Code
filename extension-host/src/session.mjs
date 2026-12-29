// One project with its extensions: starts them when they are needed, and keeps their data.
import { createHash, randomUUID } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, realpathSync, renameSync, writeFileSync } from 'node:fs';
import { extname, basename, join } from 'node:path';
import { createApi } from './api.mjs';
import { Commands } from './commands.mjs';
import { Settings } from './config.mjs';
import { Documents } from './documents.mjs';
import { findFiles } from './glob.mjs';
import { Languages, later } from './languages.mjs';
import { Loader } from './loader.mjs';
import { EventEmitter, Uri, reportListenerErrors } from './types.mjs';
import { Window, printed } from './window.mjs';
import { Workspace } from './workspace.mjs';

const LANGUAGES = {
	js: 'javascript', cjs: 'javascript', mjs: 'javascript', jsx: 'javascriptreact', ts: 'typescript', mts: 'typescript', cts: 'typescript',
	tsx: 'typescriptreact', json: 'json', jsonc: 'jsonc', html: 'html', htm: 'html', css: 'css', scss: 'scss', less: 'less', vue: 'vue',
	svelte: 'svelte', md: 'markdown', yml: 'yaml', yaml: 'yaml', py: 'python', rs: 'rust', kt: 'kotlin', java: 'java', c: 'c', h: 'c',
	cpp: 'cpp', cc: 'cpp', hpp: 'cpp', cs: 'csharp', go: 'go', rb: 'ruby', php: 'php', swift: 'swift', dart: 'dart', lua: 'lua',
	sh: 'shellscript', bash: 'shellscript', sql: 'sql', xml: 'xml', toml: 'toml', graphql: 'graphql', hbs: 'handlebars',
};
const DEACTIVATION_LIMIT = 2000;

export class Session {
	id = randomUUID();
	extensions = [];
	settingsChanged = new EventEmitter();
	#loader = new Loader();
	#storage;
	#ownLanguages = new Map();
	#isStarted = false;

	constructor(wire, { roots, storage, language = 'en', isLight = false, settings = {}, extensions = [] }) {
		this.wire = wire;
		this.roots = roots;
		this.language = language;
		this.isLight = isLight;
		this.#storage = storage;
		mkdirSync(storage, { recursive: true });
		this.machineId = this.#machine();
		this.settings = new Settings((change) => wire.request('lace/setting', change));
		this.documents = new Documents(this);
		this.commands = new Commands(this);
		this.window = new Window(this);
		this.languages = new Languages(this);
		this.workspace = new Workspace(this);
		this.output = this.window.output('Extensions');
		reportListenerErrors((error) => this.report(undefined, error));

		const { notifications } = wire;
		const { documents } = this;
		notifications.set('textDocument/didOpen', ({ textDocument }) => {
			const document = documents.open(textDocument);
			this.languages.tellAbilities();
			this.#later([`onLanguage:${document.languageId}`, 'onLanguage']);
		});
		notifications.set('textDocument/didChange', (params) => documents.change(params));
		notifications.set('textDocument/didSave', ({ textDocument }) => documents.save(textDocument.uri));
		notifications.set('textDocument/didClose', ({ textDocument }) => {
			documents.close(textDocument.uri);
			this.languages.tellAbilities();
		});
		notifications.set('workspace/didChangeConfiguration', ({ settings: given }) => {
			const affects = this.settings.take(given ?? {});
			this.settingsChanged.fire({
				affectsConfiguration: (section, scope) => affects(section, scope instanceof Uri ? this.#scope(scope) : scope),
			});
			this.commands.tell();
			this.window.tellTrees();
		});
		wire.requests.set('lace/clickStatus', async ({ id }) => { await this.window.clickStatus(id); });
		wire.requests.set('lace/activate', async ({ id }) => {
			const extension = this.find(id);
			if (extension) await this.activate(extension);
		});

		this.settings.take(settings);
		for (const folder of extensions) this.#add(folder);
	}

	#scope(uri) { return { uri, languageId: this.documents.get(uri)?.languageId ?? this.languageOf(uri) }; }

	#machine() {
		const file = join(this.#storage, 'machine');
		if (!existsSync(file)) writeFileSync(file, randomUUID());
		return readFileSync(file, 'utf8');
	}

	get languageIds() { return [...new Set(['plaintext', ...Object.values(LANGUAGES), ...this.#ownLanguages.values()])]; }

	languageOf(uri) {
		const name = basename(uri.path).toLowerCase();
		return this.#ownLanguages.get(name) ?? this.#ownLanguages.get(extname(name)) ?? LANGUAGES[extname(name).slice(1)] ?? 'plaintext';
	}

	save(uri) { return this.wire.request('lace/save', { uri: uri.toString() }); }

	find(id) { return this.extensions.find((it) => it.id.toLowerCase() === String(id).toLowerCase()); }

	// Extensions

	#add(given) {
		let extension;
		try {
			const folder = realpathSync(given);
			const raw = JSON.parse(readFileSync(join(folder, 'package.json'), 'utf8').replace(/^\uFEFF/, ''));
			const manifest = translated(raw, this.#texts(folder));
			const id = `${manifest.publisher}.${manifest.name}`;
			if (this.find(id)) return;
			extension = {
				id, folder, manifest,
				title: manifest.displayName ?? manifest.name,
				state: manifest.main ? 'waiting' : 'active',
				error: undefined, module: undefined, exports: undefined, activating: undefined,
				subscriptions: [],
			};
		} catch (error) {
			this.report(undefined, `${given}: ${error.message}`);
			return;
		}
		const own = this;
		extension.output = this.window.output(extension.title);
		extension.shown = {
			id: extension.id,
			extensionUri: Uri.file(extension.folder),
			extensionPath: extension.folder,
			packageJSON: extension.manifest,
			extensionKind: 1,
			get isActive() { return extension.state === 'active'; },
			get exports() { return extension.exports; },
			activate: async () => {
				await own.activate(extension);
				return extension.exports;
			},
		};
		const { contributes } = extension.manifest;
		this.settings.declare(contributes);
		for (const { id, extensions = [], filenames = [] } of contributes?.languages ?? []) {
			for (const name of [...extensions, ...filenames]) this.#ownLanguages.set(name.toLowerCase(), id);
		}
		this.extensions.push(extension);
	}

	#texts(folder) {
		const read = (name) => {
			try {
				return JSON.parse(readFileSync(join(folder, name), 'utf8').replace(/^\uFEFF/, ''));
			} catch {
				return {};
			}
		};
		return { ...read('package.nls.json'), ...(this.language === 'en' ? {} : read(`package.nls.${this.language}.json`)) };
	}

	/** What starts an extension: what it lists, and what follows from the rest of its manifest. */
	#events({ manifest }) {
		const { commands = [], views = {}, languages = [] } = manifest.contributes ?? {};
		return new Set([
			...(manifest.activationEvents ?? []),
			...[commands].flat().map(({ command }) => `onCommand:${command}`),
			...Object.values(views).flat().map(({ id }) => `onView:${id}`),
			...languages.map(({ id }) => `onLanguage:${id}`),
		]);
	}

	async start() {
		this.#isStarted = true;
		this.tell();
		this.commands.tell();
		this.window.tellTrees();
		const open = this.documents.shown.map(({ languageId }) => `onLanguage:${languageId}`);
		await this.activateFor('*');
		await this.activateFor('onStartupFinished', 'onFileSystem:file', 'onEditSession:file', ...(open.length ? ['onLanguage'] : []), ...open);
		await Promise.all(this.extensions.filter(({ state }) => state === 'waiting').map(async (extension) => {
			for (const event of this.#events(extension)) {
				if (event.startsWith('workspaceContains:') && await this.#contains(event.slice(18))) return this.activate(extension).catch(() => {});
			}
		}));
	}

	async #contains(pattern) {
		for (const root of this.roots) {
			if (existsSync(join(root, pattern.replace(/^\*\*\//, '')))) return true;
			if (/[*?{[]/.test(pattern) && (await findFiles(root, pattern, { most: 1, folders: 2000 })).length) return true;
		}
		return false;
	}

	#later(events) { if (this.#isStarted) this.activateFor(...events); }

	/** Starts those that wait for one of these events. Their failures are only reported. */
	async activateFor(...events) {
		await Promise.all(this.extensions
			.filter((extension) => {
				if (extension.state !== 'waiting' && !extension.activating) return false;
				const own = this.#events(extension);
				return events.some((event) => own.has(event));
			})
			.map((extension) => this.activate(extension).catch(() => {})));
	}

	activate(extension) {
		if (extension.state === 'active') return Promise.resolve();
		extension.activating ??= this.#activate(extension).finally(() => { extension.activating = undefined; });
		return extension.activating;
	}

	async #activate(extension) {
		extension.state = 'starting';
		extension.error = undefined;
		this.tell();
		const begin = performance.now();
		try {
			for (const id of extension.manifest.extensionDependencies ?? []) {
				if (id.startsWith('vscode.')) continue;
				const other = this.find(id);
				if (!other) throw new Error(`It needs the extension ${id}`);
				if (other !== extension && !other.activating) await this.activate(other);
			}
			if (!extension.module) {
				this.#loader.add(extension.folder, createApi(this, extension));
				extension.module = await this.#loader.load(extension.folder, extension.manifest);
			}
			extension.context = this.#context(extension);
			extension.exports = await extension.module.activate?.(extension.context);
			extension.state = 'active';
			extension.output.appendLine(`Started in ${Math.round(performance.now() - begin)} ms`);
		} catch (error) {
			extension.state = 'failed';
			extension.error = String(error?.message ?? error);
			this.report(extension, error);
			throw error;
		} finally {
			this.tell();
		}
	}

	tell = later(() => {
		this.wire.notify('lace/extensions', {
			extensions: this.extensions.map(({ id, state, error, output }) => ({ id, state, error, output: output.name })),
		});
	});

	async stop() {
		const limit = new Promise((resolve) => setTimeout(resolve, DEACTIVATION_LIMIT).unref());
		await Promise.race([limit, Promise.all(this.extensions.filter(({ state }) => state === 'active').map(async (extension) => {
			try {
				await extension.module?.deactivate?.();
				for (const part of extension.subscriptions.reverse()) await part?.dispose?.();
			} catch (error) {
				this.report(extension, error);
			}
		}))]);
	}

	#context(extension) {
		const { folder, id } = extension;
		const base = join(this.#storage, id.toLowerCase());
		const project = createHash('sha256').update(this.roots[0] ?? '').digest('hex').slice(0, 16);
		mkdirSync(base, { recursive: true });
		const secrets = new Map();
		const secretsChanged = new EventEmitter();
		const place = (name) => Uri.file(join(base, name));
		const changeEnvironment = { persistent: false, description: undefined };
		for (const name of ['replace', 'append', 'prepend', 'forEach', 'delete', 'clear', 'get', 'getScoped']) changeEnvironment[name] = () => undefined;
		return {
			subscriptions: extension.subscriptions,
			workspaceState: memento(join(base, `project-${project}.json`)),
			globalState: Object.assign(memento(join(base, 'global.json')), { setKeysForSync() {} }),
			secrets: {
				get: async (key) => secrets.get(key),
				store: async (key, value) => { secrets.set(key, value); secretsChanged.fire({ key }); },
				delete: async (key) => { secrets.delete(key); secretsChanged.fire({ key }); },
				keys: async () => [...secrets.keys()],
				onDidChange: secretsChanged.event,
			},
			extensionUri: Uri.file(folder),
			extensionPath: folder,
			asAbsolutePath: (path) => join(folder, path),
			environmentVariableCollection: changeEnvironment,
			storageUri: place(`project-${project}`),
			storagePath: join(base, `project-${project}`),
			globalStorageUri: place('global'),
			globalStoragePath: join(base, 'global'),
			logUri: place('logs'),
			logPath: join(base, 'logs'),
			extensionMode: 1,
			extension: extension.shown,
			languageModelAccessInformation: { onDidChange: () => ({ dispose() {} }), canSendRequest: () => undefined },
		};
	}

	/** Writes a problem to the output of the extension it belongs to. */
	report(extension, error) {
		const text = printed(error);
		((extension ?? this.#ownerOf(text))?.output ?? this.output).appendLine(text);
	}

	/** Writes what an extension prints to its own output. */
	print(text, callers) {
		(this.#ownerOf(callers)?.output ?? this.output).append(text);
	}

	#ownerOf(stack) {
		return this.extensions.find(({ folder }) => stack.includes(folder));
	}
}

/** Small data of an extension, kept in a file. */
function memento(file) {
	let values = {};
	try {
		values = JSON.parse(readFileSync(file, 'utf8'));
	} catch {
		// Nothing was stored yet.
	}
	return {
		keys: () => Object.keys(values),
		get: (key, otherwise) => (Object.hasOwn(values, key) ? values[key] : otherwise),
		async update(key, value) {
			if (value === undefined) delete values[key];
			else values[key] = value;
			writeFileSync(`${file}.new`, JSON.stringify(values));
			renameSync(`${file}.new`, file);
		},
	};
}

/** Replaces `%key%` by the text of the user's language. */
function translated(value, texts) {
	if (typeof value === 'string') {
		const key = /^%([^%]+)%$/.exec(value)?.[1];
		const text = key && texts[key];
		return text ? (typeof text === 'object' ? text.message : text) : value;
	}
	if (Array.isArray(value)) return value.map((part) => translated(part, texts));
	if (typeof value !== 'object' || value === null) return value;
	return Object.fromEntries(Object.entries(value).map(([key, part]) => [key, translated(part, texts)]));
}
