// The open files as the app describes them, and files that extensions read by themselves.
import { statSync, readFileSync } from 'node:fs';
import { extname } from 'node:path';
import { EventEmitter, Position, Range, Uri } from './types.mjs';

export const LANGUAGES = {
	js: 'javascript', cjs: 'javascript', mjs: 'javascript', jsx: 'javascriptreact', ts: 'typescript', mts: 'typescript', cts: 'typescript',
	tsx: 'typescriptreact', json: 'json', jsonc: 'jsonc', html: 'html', htm: 'html', css: 'css', scss: 'scss', less: 'less', vue: 'vue',
	svelte: 'svelte', md: 'markdown', yml: 'yaml', yaml: 'yaml', py: 'python', rs: 'rust', kt: 'kotlin', java: 'java', c: 'c', h: 'c',
	cpp: 'cpp', cc: 'cpp', hpp: 'cpp', cs: 'csharp', go: 'go', rb: 'ruby', php: 'php', swift: 'swift', dart: 'dart', lua: 'lua',
	sh: 'shellscript', bash: 'shellscript', sql: 'sql', xml: 'xml', toml: 'toml', graphql: 'graphql', hbs: 'handlebars',
};
export const languageIdOf = (path) => LANGUAGES[extname(path).slice(1).toLowerCase()] ?? 'plaintext';

const WORD = /(-?\d*\.\d\w*)|([^`~!@#%^&*()\-=+[{\]}\\|;:'",.<>/?\s]+)/g;
const MAX_FILE = 20 * 1024 * 1024;

export class TextDocument {
	#lines;
	#text = null;
	#session;

	constructor(session, uri, languageId, version, text) {
		this.#session = session;
		this.uri = uri;
		this.languageId = languageId;
		this.version = version;
		this.isDirty = false;
		this.isClosed = false;
		this.eol = 1;
		this.encoding = 'utf8';
		this.setText(text);
	}

	get fileName() { return this.uri.fsPath; }
	get isUntitled() { return this.uri.scheme === 'untitled'; }
	get lineCount() { return this.#lines.length; }

	save() { return this.#session.save(this.uri); }

	setText(text) {
		this.#lines = text.replace(/\r\n?/g, '\n').split('\n');
		this.#text = null;
	}

	/** Replaces a range and returns what changed, as VS Code reports it. */
	change(range, text) {
		const clean = text.replace(/\r\n?/g, '\n');
		const valid = this.validateRange(range);
		const { start, end } = valid;
		const rangeOffset = this.offsetAt(start);
		const rangeLength = this.offsetAt(end) - rangeOffset;
		const lines = clean.split('\n');
		lines[0] = this.#lines[start.line].slice(0, start.character) + lines[0];
		lines[lines.length - 1] += this.#lines[end.line].slice(end.character);
		this.#lines = [...this.#lines.slice(0, start.line), ...lines, ...this.#lines.slice(end.line + 1)];
		this.#text = null;
		return { range: valid, rangeOffset, rangeLength, text: clean };
	}

	lineAt(place) {
		const line = typeof place === 'number' ? place : this.validatePosition(place).line;
		if (!Number.isInteger(line) || line < 0 || line >= this.#lines.length) throw new Error('Illegal value for `line`');
		const text = this.#lines[line];
		const range = new Range(line, 0, line, text.length);
		const first = text.search(/\S/);
		return {
			lineNumber: line,
			text,
			range,
			rangeIncludingLineBreak: line + 1 < this.#lines.length ? new Range(line, 0, line + 1, 0) : range,
			firstNonWhitespaceCharacterIndex: first < 0 ? text.length : first,
			isEmptyOrWhitespace: first < 0,
		};
	}

	offsetAt(position) {
		const { line, character } = this.validatePosition(position);
		let offset = character;
		for (let index = 0; index < line; index++) offset += this.#lines[index].length + 1;
		return offset;
	}

	positionAt(offset) {
		let rest = Math.max(0, Math.floor(offset));
		for (let line = 0; line < this.#lines.length; line++) {
			if (rest <= this.#lines[line].length) return new Position(line, rest);
			rest -= this.#lines[line].length + 1;
		}
		const last = this.#lines.length - 1;
		return new Position(last, this.#lines[last].length);
	}

	getText(range) {
		if (!range) return (this.#text ??= this.#lines.join('\n'));
		const { start, end } = this.validateRange(range);
		if (start.line === end.line) return this.#lines[start.line].slice(start.character, end.character);
		return [
			this.#lines[start.line].slice(start.character),
			...this.#lines.slice(start.line + 1, end.line),
			this.#lines[end.line].slice(0, end.character),
		].join('\n');
	}

	getWordRangeAtPosition(position, regex) {
		const { line, character } = this.validatePosition(position);
		const flags = regex?.flags ?? '';
		const words = regex ? new RegExp(regex.source, flags.includes('g') ? flags : `${flags}g`) : WORD;
		for (const found of this.#lines[line].matchAll(words)) {
			const end = found.index + found[0].length;
			if (found[0] && found.index <= character && character <= end) return new Range(line, found.index, line, end);
			if (found.index > character) break;
		}
		return undefined;
	}

	validatePosition(position) {
		if (position.line < 0) return new Position(0, 0);
		if (position.line >= this.#lines.length) {
			const last = this.#lines.length - 1;
			return new Position(last, this.#lines[last].length);
		}
		const length = this.#lines[position.line].length;
		if (position.character <= length) return position instanceof Position ? position : new Position(position.line, position.character);
		return new Position(position.line, length);
	}

	validateRange(range) {
		const start = this.validatePosition(range.start);
		const end = this.validatePosition(range.end);
		return start === range.start && end === range.end && range instanceof Range ? range : new Range(start, end);
	}
}

export class Documents {
	#session;
	#open = new Map();
	/** Read by extensions, without a tab in the app. */
	#hidden = new Map();
	#providers = new Map();
	#untitled = 0;

	opened = new EventEmitter();
	closed = new EventEmitter();
	changed = new EventEmitter();
	saved = new EventEmitter();
	willSave = new EventEmitter();

	constructor(session) { this.#session = session; }

	get all() { return [...this.#open.values(), ...[...this.#hidden.values()].map((it) => it.document)]; }
	/** Those with a tab in the app. */
	get shown() { return [...this.#open.values()]; }
	isShown(uri) { return this.#open.has(String(uri)); }
	get(uri) { return this.#open.get(String(uri)) ?? this.#hidden.get(String(uri))?.document; }

	open({ uri, languageId, version, text }) {
		const parsed = Uri.parse(uri);
		const key = String(parsed);
		const hidden = this.#hidden.get(key)?.document;
		this.#hidden.delete(key);
		if (hidden && hidden.languageId === languageId) {
			// The same object goes on, because an extension may hold it.
			this.#open.set(key, hidden);
			const before = hidden.getText();
			hidden.version = Math.max(version, hidden.version);
			if (before !== text) this.#replace(hidden, text);
			return hidden;
		}
		if (hidden) this.#end(hidden);
		const document = new TextDocument(this.#session, parsed, languageId, version, text);
		this.#open.set(key, document);
		this.opened.fire(document);
		return document;
	}

	change({ textDocument, contentChanges }) {
		const document = this.#open.get(String(Uri.parse(textDocument.uri)));
		if (!document) return;
		document.version = textDocument.version;
		document.isDirty = true;
		const changes = [];
		for (const { range, text } of contentChanges) {
			if (range) {
				const { start, end } = range;
				changes.push(document.change(new Range(start.line, start.character, end.line, end.character), text));
			} else {
				changes.push(document.change(new Range(0, 0, document.lineCount, 0), text));
			}
		}
		this.changed.fire({ document, contentChanges: changes, reason: undefined });
	}

	save(uri) {
		const document = this.#open.get(String(Uri.parse(uri)));
		if (!document) return;
		document.isDirty = false;
		this.saved.fire(document);
	}

	close(uri) {
		const key = String(Uri.parse(uri));
		const document = this.#open.get(key);
		if (!document) return;
		this.#open.delete(key);
		this.#end(document);
	}

	#end(document) {
		document.isClosed = true;
		this.closed.fire(document);
	}

	#replace(document, text) {
		const change = document.change(new Range(0, 0, document.lineCount, 0), text);
		this.changed.fire({ document, contentChanges: [change], reason: undefined });
	}

	provide(scheme, provider) {
		this.#providers.set(scheme, provider);
		const listener = provider.onDidChange?.(async (uri) => {
			const document = this.get(uri);
			if (document) this.#replace(document, (await provider.provideTextDocumentContent(uri)) ?? '');
		});
		return () => {
			listener?.dispose();
			if (this.#providers.get(scheme) === provider) this.#providers.delete(scheme);
		};
	}

	async read(target) {
		if (target && typeof target === 'object' && !(target instanceof Uri) && !target.scheme) {
			const uri = Uri.from({ scheme: 'untitled', path: `Untitled-${++this.#untitled}` });
			return this.#hide(uri, target.language ?? 'plaintext', target.content ?? '', null);
		}
		if (target === undefined) return this.read({});
		const uri = typeof target === 'string' ? Uri.file(target) : target;
		const key = String(uri);
		const open = this.#open.get(key);
		if (open) return open;
		const hidden = this.#hidden.get(key);
		if (uri.scheme !== 'file') {
			if (hidden) return hidden.document;
			const provider = this.#providers.get(uri.scheme);
			if (!provider) throw new Error(`cannot open ${uri}: no provider for ${uri.scheme}`);
			const text = (await provider.provideTextDocumentContent(uri)) ?? '';
			return this.#hidden.get(key)?.document ?? this.#hide(uri, this.#session.languageOf(uri), text, null);
		}
		const { mtimeMs, size } = statSync(uri.fsPath);
		if (size > MAX_FILE) throw new Error(`cannot open ${uri.fsPath}: the file is too large`);
		const stamp = `${mtimeMs} ${size}`;
		if (hidden) {
			if (hidden.stamp !== stamp) {
				hidden.stamp = stamp;
				hidden.document.version++;
				this.#replace(hidden.document, readFileSync(uri.fsPath, 'utf8'));
			}
			return hidden.document;
		}
		return this.#hide(uri, this.#session.languageOf(uri), readFileSync(uri.fsPath, 'utf8'), stamp);
	}

	#hide(uri, languageId, text, stamp) {
		const document = new TextDocument(this.#session, uri, languageId, 1, text);
		this.#hidden.set(String(uri), { document, stamp });
		// Extensions may read a whole project. The oldest ones go first.
		if (this.#hidden.size > 100) {
			const [oldest, { document: gone }] = this.#hidden.entries().next().value;
			this.#hidden.delete(oldest);
			this.#end(gone);
		}
		this.opened.fire(document);
		return document;
	}
}
