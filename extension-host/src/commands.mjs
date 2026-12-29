// Commands of extensions, where they appear, and the conditions for that.
import { extname, basename } from 'node:path';
import * as to from './convert.mjs';
import { later } from './languages.mjs';
import { Disposable, Position, Range, Uri } from './types.mjs';
import { RpcError, UNKNOWN_METHOD } from './wire.mjs';
import { holds } from './when.mjs';

/** Stands for a command with its real arguments, which only this program can hold. */
const RUN = 'lace.run';

export class Commands {
	#session;
	#handlers = new Map();
	#contexts = new Map();
	#remembered = new Map();
	#nextId = 1;
	#told = '';

	constructor(session) {
		this.#session = session;
		const { requests } = session.wire;
		requests.set('workspace/executeCommand', async ({ command, arguments: values = [] }) => {
			const known = command === RUN ? this.#remembered.get(values[0]) : { command, values };
			if (!known) throw new Error('This entry is too old. Open it again.');
			return plain(await this.execute(known.command, ...known.values));
		});
		requests.set('lace/menu', (params) => this.#menu(params));
	}

	register(id, run, self, isForEditor) {
		if (this.#handlers.has(id)) throw new Error(`command '${id}' already exists`);
		const handler = isForEditor ? (...values) => {
			const editor = this.#session.window.active;
			if (!editor) return undefined;
			return editor.edit((builder) => run.call(self, editor, builder, ...values));
		} : (...values) => run.apply(self, values);
		this.#handlers.set(id, handler);
		return new Disposable(() => {
			if (this.#handlers.get(id) === handler) this.#handlers.delete(id);
		});
	}

	list(hidesInternal) {
		const all = new Set([...this.#handlers.keys(), ...this.#contributed().map(({ command }) => command)]);
		return [...all].filter((id) => !hidesInternal || !id.startsWith('_'));
	}

	async execute(id, ...values) {
		if (id === 'setContext') {
			this.#contexts.set(String(values[0]), values[1]);
			this.tell();
			this.#session.window.tellTrees();
			return undefined;
		}
		if (!this.#handlers.has(id)) await this.#session.activateFor(`onCommand:${id}`);
		const handler = this.#handlers.get(id);
		if (handler) return handler(...values);
		try {
			return await this.#session.wire.request('lace/command', { command: id, arguments: plain(values) });
		} catch (error) {
			if (error instanceof RpcError && error.code === UNKNOWN_METHOD) throw new Error(`command '${id}' not found`);
			throw error;
		}
	}

	/** A command as the app gets it. It comes back through `workspace/executeCommand`. */
	wrap(command) {
		if (!command?.command) return undefined;
		const id = this.#nextId++;
		this.#remembered.set(id, { command: command.command, values: command.arguments ?? [] });
		if (this.#remembered.size > 6000) {
			for (const old of this.#remembered.keys()) {
				if (this.#remembered.size <= 4000) break;
				this.#remembered.delete(old);
			}
		}
		return { title: command.title ?? '', command: RUN, arguments: [id] };
	}

	#contributed() {
		return this.#session.extensions.flatMap((extension) =>
			[extension.manifest.contributes?.commands ?? []].flat().map((entry) => ({ ...entry, extension })));
	}

	/** Whether a `when` clause holds for [place]: `{uri, languageId, view, item}`. */
	holds(when, place = {}) {
		if (!when) return true;
		try {
			return holds(when, (key) => this.#context(key, place));
		} catch {
			return false;
		}
	}

	#context(key, place) {
		if (key in place && (key === 'view' || key === 'viewItem')) return place[key];
		if (key.startsWith('config.')) return this.#session.settings.value(key.slice(7));
		const editor = this.#session.window.active;
		const uri = place.uri ?? editor?.document.uri;
		switch (key) {
			case 'editorLangId': return editor?.document.languageId;
			case 'resourceLangId': return uri && (this.#session.documents.get(uri)?.languageId ?? this.#session.languageOf(uri));
			case 'resourceScheme': return uri?.scheme;
			case 'resource': return uri?.toString();
			case 'resourceFilename': return uri && basename(uri.path);
			case 'resourceExtname': return uri && extname(uri.path);
			case 'resourcePath': return uri?.fsPath;
			case 'resourceSet': return !!uri;
			case 'editorFocus':
			case 'editorTextFocus':
			case 'editorIsOpen':
			case 'textInputFocus': return !!editor;
			case 'editorHasSelection': return !!editor && !editor.selection.isEmpty;
			case 'editorReadonly': return false;
			case 'editorHasDocumentFormattingProvider': return !!editor;
			case 'isWorkspaceTrusted':
			case 'isLinux': return true;
			case 'isMac':
			case 'isWindows':
			case 'isWeb': return false;
			case 'workspaceFolderCount': return this.#session.roots.length;
			default: return this.#contexts.get(key);
		}
	}

	/** Tells the app the entries of the Command Palette when they changed. */
	tell = later(() => {
		const { extensions, wire } = this.#session;
		const hidden = new Set();
		const keys = new Map();
		for (const { manifest } of extensions) {
			for (const { command, when } of manifest.contributes?.menus?.commandPalette ?? []) {
				if (!this.holds(when)) hidden.add(command);
			}
			for (const { command, key, linux, when } of [manifest.contributes?.keybindings ?? []].flat()) {
				if (this.holds(when)) keys.set(command, linux ?? key);
			}
		}
		const commands = this.#contributed().filter(({ command }) => !hidden.has(command)).map((entry) => ({
			command: entry.command,
			title: textOf(entry.title),
			category: textOf(entry.category),
			key: keys.get(entry.command),
			isEnabled: this.holds(entry.enablement),
		}));
		const text = JSON.stringify(commands);
		if (text === this.#told) return;
		this.#told = text;
		wire.notify('lace/commands', { commands });
	});

	/** The entries of a context menu, with what was tapped as their arguments. */
	#menu({ menu, uri, view, item }) {
		const address = uri ? Uri.parse(uri) : undefined;
		const element = view ? this.#session.window.treeElement(view, item) : undefined;
		const place = { uri: address, view, viewItem: element?.contextValue };
		const values = view ? (element ? [element.element] : []) : address ? [address, [address]] : [];
		const titles = new Map(this.#contributed().map((entry) => [entry.command, entry]));
		return this.#session.extensions
			.flatMap(({ manifest }) => manifest.contributes?.menus?.[menu] ?? [])
			.filter(({ command, when }) => titles.has(command) && this.holds(when, place) && this.holds(titles.get(command).enablement, place))
			.sort((a, b) => order(a.group).localeCompare(order(b.group)))
			.map(({ command, group }) => ({
				...this.wrap({ command, title: textOf(titles.get(command).title), arguments: values }),
				group: (group ?? '').split('@')[0],
			}));
	}
}

const order = (group = '') => (group.startsWith('navigation') ? '' : `1${group}`);
const textOf = (text) => (typeof text === 'object' && text !== null ? text.value : text);

/** What can be sent of any value. Addresses and places become those of the protocol. */
export function plain(value, depth = 0) {
	if (value === undefined || value === null || typeof value === 'function' || typeof value === 'symbol') return null;
	if (typeof value === 'bigint') return String(value);
	if (typeof value !== 'object') return value;
	if (value instanceof Uri) return value.toString();
	if (value instanceof Position) return to.position(value);
	if (value instanceof Range) return to.range(value);
	if (depth > 8) return null;
	if (Array.isArray(value)) return value.map((part) => plain(part, depth + 1));
	return Object.fromEntries(Object.entries(value)
		.filter(([, part]) => part !== undefined && typeof part !== 'function')
		.map(([key, part]) => [key, plain(part, depth + 1)]));
}
