// The classes of the VS Code API that only hold data.
import { posix } from 'node:path';

import { enums } from './names.mjs';

const { DiagnosticSeverity } = enums;

function isPosition(value) {
	return value instanceof Position ||
		(typeof value?.line === 'number' && typeof value?.character === 'number');
}

export class Position {
	constructor(line, character) {
		if (!(line >= 0) || !(character >= 0)) throw new Error('illegal argument: a position is never negative');
		this.line = line;
		this.character = character;
	}
	compareTo(other) {
		return this.line - other.line || this.character - other.character;
	}
	isBefore(other) {
		return this.compareTo(other) < 0;
	}
	isBeforeOrEqual(other) {
		return this.compareTo(other) <= 0;
	}
	isAfter(other) {
		return this.compareTo(other) > 0;
	}
	isAfterOrEqual(other) {
		return this.compareTo(other) >= 0;
	}
	isEqual(other) {
		return this.compareTo(other) === 0;
	}
	translate(lines = 0, characters = 0) {
		if (typeof lines === 'object') return this.translate(lines.lineDelta, lines.characterDelta);
		return new Position(this.line + lines, this.character + characters);
	}
	with(line = this.line, character = this.character) {
		if (typeof line === 'object') return this.with(line.line, line.character);
		return new Position(line, character);
	}
}

export class Range {
	constructor(start, end, endLine, endCharacter) {
		if (typeof start === 'number') {
			start = new Position(start, end);
			end = new Position(endLine, endCharacter);
		}
		if (!isPosition(start) || !isPosition(end)) throw new Error('illegal argument: a range needs two positions');
		start = start instanceof Position ? start : new Position(start.line, start.character);
		end = end instanceof Position ? end : new Position(end.line, end.character);
		const isOrdered = start.isBeforeOrEqual(end);
		this.start = isOrdered ? start : end;
		this.end = isOrdered ? end : start;
	}
	get isEmpty() {
		return this.start.isEqual(this.end);
	}
	get isSingleLine() {
		return this.start.line === this.end.line;
	}
	contains(other) {
		if (isPosition(other)) return this.start.isBeforeOrEqual(other) && this.end.isAfterOrEqual(other);
		return this.contains(other.start) && this.contains(other.end);
	}
	isEqual(other) {
		return this.start.isEqual(other.start) && this.end.isEqual(other.end);
	}
	intersection(other) {
		const start = this.start.isAfter(other.start) ? this.start : other.start;
		const end = this.end.isBefore(other.end) ? this.end : other.end;
		return start.isAfter(end) ? undefined : new Range(start, end);
	}
	union(other) {
		const start = this.start.isBefore(other.start) ? this.start : other.start;
		const end = this.end.isAfter(other.end) ? this.end : other.end;
		return new Range(start, end);
	}
	with(start = this.start, end = this.end) {
		if (!isPosition(start)) return this.with(start.start, start.end);
		return new Range(start, end);
	}
	toJSON() {
		return [this.start, this.end];
	}
}

export class Selection extends Range {
	constructor(anchor, active, activeLine, activeCharacter) {
		if (typeof anchor === 'number') {
			anchor = new Position(anchor, active);
			active = new Position(activeLine, activeCharacter);
		}
		super(anchor, active);
		this.anchor = anchor;
		this.active = active;
	}
	get isReversed() {
		return this.anchor.isAfter(this.active);
	}
}

const URI = /^(?:([^:/?#]+):)?(?:\/\/([^/?#]*))?([^?#]*)(?:\?([^#]*))?(?:#(.*))?$/s;

function decoded(text) {
	try {
		return decodeURIComponent(text);
	} catch {
		return text;
	}
}

function encoded(text) {
	return encodeURIComponent(text)
		.replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`)
		.replace(/%2F/g, '/');
}

export class Uri {
	constructor(scheme, authority, path, query, fragment) {
		this.scheme = scheme;
		this.authority = authority;
		this.path = path;
		this.query = query;
		this.fragment = fragment;
	}
	static parse(value) {
		const [, scheme = 'file', authority = '', path = '', query = '', fragment = ''] = URI.exec(value);
		return Uri.from({
			scheme,
			authority: decoded(authority),
			path: decoded(path),
			query: decoded(query),
			fragment: decoded(fragment),
		});
	}
	static file(path) {
		return Uri.from({ scheme: 'file', path });
	}
	static from({ scheme, authority = '', path = '', query = '', fragment = '' }) {
		const isRooted = path.startsWith('/') || (scheme !== 'file' && !authority);
		return new Uri(scheme, authority, isRooted ? path : `/${path}`, query, fragment);
	}
	static joinPath(base, ...parts) {
		return base.with({ path: posix.join(base.path || '/', ...parts) });
	}
	static revive(data) {
		return data && !(data instanceof Uri) ? Uri.from(data) : data;
	}
	static isUri(value) {
		return value instanceof Uri;
	}
	get fsPath() {
		return this.path;
	}
	with(change) {
		const { scheme, authority, path, query, fragment } = this;
		return Uri.from({ scheme, authority, path, query, fragment, ...withoutUndefined(change) });
	}
	toString(skipsEncoding = false) {
		const write = skipsEncoding ? (text) => text : encoded;
		const authority = this.authority || this.scheme === 'file' ? `//${write(this.authority)}` : '';
		const query = this.query ? `?${write(this.query)}` : '';
		const fragment = this.fragment ? `#${write(this.fragment)}` : '';
		return `${this.scheme}:${authority}${write(this.path)}${query}${fragment}`;
	}
	toJSON() {
		return { $mid: 1, fsPath: this.fsPath, external: this.toString(), ...this };
	}
}

function withoutUndefined(object) {
	return Object.fromEntries(Object.entries(object).filter(([, value]) => value != null));
}

export class Disposable {
	#run;
	constructor(run) {
		this.#run = run;
	}
	static from(...items) {
		return new Disposable(() => items.forEach((item) => item?.dispose?.()));
	}
	dispose() {
		const run = this.#run;
		this.#run = undefined;
		return run?.();
	}
	[Symbol.dispose]() {
		this.dispose();
	}
}

/** Where an error of a listener goes, because it must not stop the others. */
let onListenerError = () => {};
export function reportListenerErrors(report) {
	onListenerError = report;
}

export class EventEmitter {
	#listeners = new Set();
	event = (listener, self, disposables) => {
		const entry = { listener, self };
		this.#listeners.add(entry);
		const result = new Disposable(() => this.#listeners.delete(entry));
		if (Array.isArray(disposables)) disposables.push(result);
		else disposables?.add?.(result);
		return result;
	};
	fire(value) {
		for (const { listener, self } of [...this.#listeners]) {
			try {
				const result = listener.call(self, value);
				result?.then?.(undefined, onListenerError);
			} catch (error) {
				onListenerError(error);
			}
		}
	}
	dispose() {
		this.#listeners.clear();
	}
}

export class CancellationError extends Error {
	constructor() {
		super('Canceled');
		this.name = 'Canceled';
	}
}

export class CancellationTokenSource {
	#emitter = new EventEmitter();
	constructor() {
		const emitter = this.#emitter;
		this.token = {
			isCancellationRequested: false,
			onCancellationRequested(listener, self, disposables) {
				if (!this.isCancellationRequested) return emitter.event(listener, self, disposables);
				setTimeout(() => listener.call(self), 0);
				return new Disposable(() => {});
			},
		};
	}
	/** A token that is cancelled together with an AbortSignal. */
	static of(signal) {
		const source = new CancellationTokenSource();
		signal?.addEventListener('abort', () => source.cancel(), { once: true });
		return source.token;
	}
	cancel() {
		if (this.token.isCancellationRequested) return;
		this.token.isCancellationRequested = true;
		this.#emitter.fire(undefined);
	}
	dispose() {
		this.#emitter.dispose();
	}
}

export class ThemeColor {
	constructor(id) {
		this.id = id;
	}
}

export class ThemeIcon {
	constructor(id, color) {
		this.id = id;
		this.color = color;
	}
	static File = new ThemeIcon('file');
	static Folder = new ThemeIcon('folder');
}

export class RelativePattern {
	constructor(base, pattern) {
		this.baseUri = typeof base === 'string' ? Uri.file(base) : (base.uri ?? base);
		this.base = this.baseUri.fsPath;
		this.pattern = pattern;
	}
}

export class Location {
	constructor(uri, place) {
		this.uri = uri;
		this.range = isPosition(place) ? new Range(place, place) : place;
	}
}

export class MarkdownString {
	constructor(value = '', supportsIcons = false) {
		this.value = value;
		this.supportThemeIcons = supportsIcons;
	}
	appendText(text) {
		this.value += text.replace(/[\\`*_{}[\]()#+\-!~]/g, '\\$&').replace(/\n/g, '\n\n');
		return this;
	}
	appendMarkdown(text) {
		this.value += text;
		return this;
	}
	appendCodeblock(text, language = '') {
		this.value += `\n\`\`\`${language}\n${text}\n\`\`\`\n`;
		return this;
	}
}

export class SnippetString {
	#tab = 1;
	constructor(value = '') {
		this.value = value;
	}
	#add(text) {
		this.value += text;
		return this;
	}
	#nested(content) {
		if (typeof content !== 'function') return escaped(String(content ?? ''));
		const inner = new SnippetString();
		inner.#tab = this.#tab;
		content(inner);
		this.#tab = inner.#tab;
		return inner.value;
	}
	appendText(text) {
		return this.#add(escaped(text));
	}
	appendTabstop(number = this.#tab++) {
		return this.#add(`$${number}`);
	}
	appendPlaceholder(content, number = this.#tab++) {
		return this.#add(`\${${number}:${this.#nested(content)}}`);
	}
	appendChoice(values, number = this.#tab++) {
		return this.#add(`\${${number}|${values.map((value) => value.replace(/[\\,|]/g, '\\$&')).join(',')}|}`);
	}
	appendVariable(name, content) {
		return this.#add(content === undefined ? `\${${name}}` : `\${${name}:${this.#nested(content)}}`);
	}
}

function escaped(text) {
	return text.replace(/[\\$}]/g, '\\$&');
}

export class TextEdit {
	constructor(range, newText) {
		this.range = range;
		this.newText = newText ?? '';
	}
	static replace(range, text) {
		return new TextEdit(range, text);
	}
	static insert(position, text) {
		return new TextEdit(new Range(position, position), text);
	}
	static delete(range) {
		return new TextEdit(range, '');
	}
	static setEndOfLine(eol) {
		const edit = new TextEdit(new Range(0, 0, 0, 0), '');
		edit.newEol = eol;
		return edit;
	}
}

export class SnippetTextEdit {
	constructor(range, snippet) {
		this.range = range;
		this.snippet = snippet;
	}
	static replace(range, snippet) {
		return new SnippetTextEdit(range, snippet);
	}
	static insert(position, snippet) {
		return new SnippetTextEdit(new Range(position, position), snippet);
	}
}

export class WorkspaceEdit {
	/** In order: `{uri, edit}` or `{operation, uri, to, options}`. */
	steps = [];
	get size() {
		return this.entries().length;
	}
	replace(uri, range, text) {
		this.steps.push({ uri, edit: new TextEdit(range, text) });
	}
	insert(uri, position, text) {
		this.steps.push({ uri, edit: TextEdit.insert(position, text) });
	}
	delete(uri, range) {
		this.steps.push({ uri, edit: TextEdit.delete(range) });
	}
	has(uri) {
		return this.steps.some((step) => step.edit && step.uri.toString() === uri.toString());
	}
	get(uri) {
		return this.steps.filter((step) => step.edit && step.uri.toString() === uri.toString()).map((step) => step.edit);
	}
	set(uri, edits) {
		this.steps = this.steps.filter((step) => !step.edit || step.uri.toString() !== uri.toString());
		for (const edit of edits ?? []) this.steps.push({ uri, edit: Array.isArray(edit) ? edit[0] : edit });
	}
	entries() {
		const found = new Map();
		for (const { uri, edit } of this.steps) {
			if (!edit) continue;
			const key = uri.toString();
			if (!found.has(key)) found.set(key, [uri, []]);
			found.get(key)[1].push(edit);
		}
		return [...found.values()];
	}
	createFile(uri, options = {}) {
		this.steps.push({ operation: 'create', uri, options });
	}
	deleteFile(uri, options = {}) {
		this.steps.push({ operation: 'delete', uri, options });
	}
	renameFile(uri, to, options = {}) {
		this.steps.push({ operation: 'rename', uri, to, options });
	}
}

export class Diagnostic {
	constructor(range, message, severity = DiagnosticSeverity.Error) {
		this.range = range;
		this.message = message;
		this.severity = severity;
	}
}

class Kind {
	constructor(value) {
		this.value = value;
	}
	append(part) {
		return new this.constructor(this.value ? `${this.value}.${part}` : part);
	}
	contains(other) {
		return this.value === '' || other.value === this.value || other.value.startsWith(`${this.value}.`);
	}
	intersects(other) {
		return this.contains(other) || other.contains(this);
	}
}

export class CodeActionKind extends Kind {
	static Empty = new CodeActionKind('');
	static QuickFix = new CodeActionKind('quickfix');
	static Refactor = new CodeActionKind('refactor');
	static RefactorExtract = new CodeActionKind('refactor.extract');
	static RefactorInline = new CodeActionKind('refactor.inline');
	static RefactorMove = new CodeActionKind('refactor.move');
	static RefactorRewrite = new CodeActionKind('refactor.rewrite');
	static Source = new CodeActionKind('source');
	static SourceOrganizeImports = new CodeActionKind('source.organizeImports');
	static SourceFixAll = new CodeActionKind('source.fixAll');
	static Notebook = new CodeActionKind('notebook');
}

export class DocumentDropOrPasteEditKind extends Kind {
	static Empty = new DocumentDropOrPasteEditKind('');
	static Text = new DocumentDropOrPasteEditKind('text');
	static TextUpdateImports = new DocumentDropOrPasteEditKind('text.updateImports');
}

export class CodeAction {
	constructor(title, kind) {
		this.title = title;
		this.kind = kind;
	}
}

export class Hover {
	constructor(contents, range) {
		this.contents = Array.isArray(contents) ? contents : [contents];
		this.range = range;
	}
}

export class SymbolInformation {
	constructor(name, kind, third, fourth, fifth) {
		this.name = name;
		this.kind = kind;
		if (fourth instanceof Location) {
			this.containerName = third;
			this.location = fourth;
		} else {
			this.containerName = fifth;
			this.location = new Location(fourth, third);
		}
	}
}

export class TreeItem {
	constructor(label, collapsibleState = 0) {
		if (label instanceof Uri) this.resourceUri = label;
		else this.label = label;
		this.collapsibleState = collapsibleState;
	}
}

export class FileSystemError extends Error {
	constructor(about, code = 'Unknown') {
		super(about instanceof Uri ? about.toString() : about);
		this.code = code;
		this.name = `${code} (FileSystemError)`;
	}
	static FileExists = (about) => new FileSystemError(about, 'FileExists');
	static FileNotFound = (about) => new FileSystemError(about, 'FileNotFound');
	static FileNotADirectory = (about) => new FileSystemError(about, 'FileNotADirectory');
	static FileIsADirectory = (about) => new FileSystemError(about, 'FileIsADirectory');
	static NoPermissions = (about) => new FileSystemError(about, 'NoPermissions');
	static Unavailable = (about) => new FileSystemError(about, 'Unavailable');
}

export class SemanticTokensBuilder {
	#data = [];
	push(line, character, length, type, modifiers = 0) {
		if (typeof line === 'number') this.#data.push([line, character, length, type, modifiers]);
	}
	build(resultId) {
		let [line, character] = [0, 0];
		const data = this.#data.flatMap(([l, c, ...rest]) => {
			const step = [l - line, l === line ? c - character : c, ...rest];
			[line, character] = [l, c];
			return step;
		});
		return { data: new Uint32Array(data), resultId };
	}
}

export class TaskGroup {
	constructor(id, label) {
		this.id = id;
		this.label = label;
	}
	static Clean = new TaskGroup('clean', 'Clean');
	static Build = new TaskGroup('build', 'Build');
	static Rebuild = new TaskGroup('rebuild', 'Rebuild');
	static Test = new TaskGroup('test', 'Test');
}

/** Makes a class whose constructor puts its arguments into fields, over some first values. */
function record(name, fields, first = () => ({})) {
	return {
		[name]: class {
			constructor(...values) {
				Object.assign(this, first());
				fields.forEach((field, index) => {
					if (values[index] !== undefined || !(field in this)) this[field] = values[index];
				});
			}
		},
	}[name];
}

export const records = {
	CodeLens: class CodeLens {
		constructor(range, command) {
			this.range = range;
			this.command = command;
		}
		get isResolved() {
			return !!this.command;
		}
	},
	EvaluatableExpression: record('EvaluatableExpression', ['range', 'expression']),
	InlineValueText: record('InlineValueText', ['range', 'text']),
	InlineValueVariableLookup: record('InlineValueVariableLookup', ['range', 'variableName', 'caseSensitiveLookup']),
	InlineValueEvaluatableExpression: record('InlineValueEvaluatableExpression', ['range', 'expression']),
	DocumentHighlight: record('DocumentHighlight', ['range', 'kind'], () => ({ kind: 0 })),
	DocumentSymbol: record('DocumentSymbol', ['name', 'detail', 'kind', 'range', 'selectionRange'], () => ({ children: [] })),
	ParameterInformation: record('ParameterInformation', ['label', 'documentation']),
	SignatureInformation: record('SignatureInformation', ['label', 'documentation'], () => ({ parameters: [] })),
	SignatureHelp: record('SignatureHelp', [], () => ({ signatures: [], activeSignature: 0, activeParameter: 0 })),
	CompletionItem: record('CompletionItem', ['label', 'kind']),
	CompletionList: record('CompletionList', ['items', 'isIncomplete'], () => ({ items: [], isIncomplete: false })),
	InlineCompletionList: record('InlineCompletionList', ['items']),
	InlineCompletionItem: record('InlineCompletionItem', ['insertText', 'range', 'command']),
	DocumentLink: record('DocumentLink', ['range', 'target']),
	Color: record('Color', ['red', 'green', 'blue', 'alpha']),
	ColorInformation: record('ColorInformation', ['range', 'color']),
	ColorPresentation: record('ColorPresentation', ['label']),
	InlayHintLabelPart: record('InlayHintLabelPart', ['value']),
	InlayHint: record('InlayHint', ['position', 'label', 'kind']),
	FoldingRange: record('FoldingRange', ['start', 'end', 'kind']),
	SelectionRange: record('SelectionRange', ['range', 'parent']),
	CallHierarchyItem: record('CallHierarchyItem', ['kind', 'name', 'detail', 'uri', 'range', 'selectionRange']),
	CallHierarchyIncomingCall: record('CallHierarchyIncomingCall', ['from', 'fromRanges']),
	CallHierarchyOutgoingCall: record('CallHierarchyOutgoingCall', ['to', 'fromRanges']),
	TypeHierarchyItem: record('TypeHierarchyItem', ['kind', 'name', 'detail', 'uri', 'range', 'selectionRange']),
	LinkedEditingRanges: record('LinkedEditingRanges', ['ranges', 'wordPattern']),
	DiagnosticRelatedInformation: record('DiagnosticRelatedInformation', ['location', 'message']),
	TerminalLink: record('TerminalLink', ['startIndex', 'length', 'tooltip']),
	TerminalProfile: record('TerminalProfile', ['options']),
	FileDecoration: record('FileDecoration', ['badge', 'tooltip', 'color']),
	SemanticTokens: record('SemanticTokens', ['data', 'resultId']),
	SemanticTokensLegend: record('SemanticTokensLegend', ['tokenTypes', 'tokenModifiers'], () => ({ tokenModifiers: [] })),
	SemanticTokensEdits: record('SemanticTokensEdits', ['edits', 'resultId']),
	SemanticTokensEdit: record('SemanticTokensEdit', ['start', 'deleteCount', 'data']),
	TabInputText: record('TabInputText', ['uri']),
	TabInputTextDiff: record('TabInputTextDiff', ['original', 'modified']),
	TabInputCustom: record('TabInputCustom', ['uri', 'viewType']),
	TabInputWebview: record('TabInputWebview', ['viewType']),
	TabInputNotebook: record('TabInputNotebook', ['uri', 'notebookType']),
	TabInputNotebookDiff: record('TabInputNotebookDiff', ['original', 'modified', 'notebookType']),
	TabInputTerminal: record('TabInputTerminal', []),
	TelemetryTrustedValue: record('TelemetryTrustedValue', ['value']),
	ProcessExecution: record('ProcessExecution', ['process', 'args', 'options']),
	ShellExecution: record('ShellExecution', ['commandLine', 'args', 'options']),
	CustomExecution: record('CustomExecution', ['callback']),
	Task: record('Task', ['definition', 'scope', 'name', 'source', 'execution', 'problemMatchers']),
	QuickInputButtons: { Back: { iconPath: new ThemeIcon('arrow-left') } },
};

export const classes = {
	Position, Range, Selection, Uri, Disposable, EventEmitter, CancellationError, CancellationTokenSource,
	ThemeColor, ThemeIcon, RelativePattern, Location, MarkdownString, SnippetString, TextEdit, SnippetTextEdit,
	WorkspaceEdit, Diagnostic, CodeActionKind, DocumentDropOrPasteEditKind, CodeAction, Hover, SymbolInformation,
	TreeItem, FileSystemError, SemanticTokensBuilder, TaskGroup, ...records,
};

