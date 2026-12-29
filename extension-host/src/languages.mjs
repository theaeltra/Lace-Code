// Language features of extensions, offered to the app as those of a language server.
import * as to from './convert.mjs';
import { matchesGlob } from './glob.mjs';
import { CancellationTokenSource, Disposable, EventEmitter, Range } from './types.mjs';
import { types } from './exports.mjs';

const { CodeAction, CompletionTriggerKind, SignatureHelpTriggerKind, TextDocumentSaveReason } = types;
/** Extensions may take this long before a file is saved. */
const SAVE_LIMIT = 1500;

export class Languages {
	#session;
	/** By kind: `{selector, provider, extension, more}`, the latest first. */
	#providers = new Map();
	#collections = new Set();
	#changedFiles = new Set();
	#remembered = new Map();
	#nextId = 1;
	#told = new Map();
	diagnosticsChanged = new EventEmitter();

	constructor(session) {
		this.#session = session;
		const { requests } = session.wire;
		const on = (method, work) => requests.set(method, (params, signal) => work(params, CancellationTokenSource.of(signal)));
		on('textDocument/completion', (params, token) => this.#complete(params, token));
		on('completionItem/resolve', (item, token) => this.#resolveCompletion(item, token));
		on('textDocument/hover', (params, token) => this.#hover(params, token));
		on('textDocument/signatureHelp', (params, token) => this.#signature(params, token));
		on('textDocument/definition', (params, token) => this.#places('definition', params, (provider, document, at) =>
			provider.provideDefinition(document, at, token)));
		on('textDocument/references', (params, token) => this.#places('references', params, (provider, document, at) =>
			provider.provideReferences(document, at, { includeDeclaration: true, ...params.context }, token)));
		on('textDocument/prepareRename', (params, token) => this.#prepareRename(params, token));
		on('textDocument/rename', (params, token) => this.#rename(params, token));
		on('textDocument/formatting', (params, token) => this.#format(params, token));
		on('textDocument/codeAction', (params, token) => this.#actions(params, token));
		on('codeAction/resolve', (action, token) => this.#resolveAction(action, token));
		on('textDocument/willSaveWaitUntil', (params, token) => this.#beforeSave(params, token));
	}

	// Registration

	register(kind, extension, selector, provider, more = {}) {
		const entry = { extension, selector, provider, more };
		const list = this.#providers.get(kind) ?? [];
		this.#providers.set(kind, list);
		list.unshift(entry);
		this.tellAbilities();
		return new Disposable(() => {
			const index = list.indexOf(entry);
			if (index >= 0) list.splice(index, 1);
			this.tellAbilities();
		});
	}

	/** How well a selector fits, 0 when it does not. */
	match(selector, document) {
		if (Array.isArray(selector)) return Math.max(0, ...selector.map((part) => this.match(part, document)));
		if (typeof selector === 'string') return selector === '*' ? 5 : selector === document.languageId ? 10 : 0;
		if (!selector || selector.notebookType) return 0;
		let best = 0;
		for (const [wanted, actual] of [[selector.language, document.languageId], [selector.scheme, document.uri.scheme]]) {
			if (wanted === undefined || wanted === null || wanted === '') continue;
			if (wanted !== '*' && wanted !== actual) return 0;
			best = Math.max(best, wanted === '*' ? 5 : 10);
		}
		if (selector.pattern) {
			if (!matchesGlob(selector.pattern, document.uri.fsPath, this.#session.roots)) return 0;
			best = 10;
		}
		return best;
	}

	#for(kind, document) {
		return (this.#providers.get(kind) ?? [])
			.map((entry) => ({ entry, score: this.match(entry.selector, document) }))
			.filter(({ score }) => score > 0)
			.sort((a, b) => b.score - a.score)
			.map(({ entry }) => entry);
	}

	/** Tells the app what can be done with each open file. Only what changed is sent. */
	tellAbilities = later(() => {
		const { documents, wire } = this.#session;
		const seen = new Set();
		for (const document of documents.shown) {
			const uri = document.uri.toString();
			seen.add(uri);
			const has = (kind) => this.#for(kind, document).length > 0;
			const characters = (kind) => [...new Set(this.#for(kind, document).flatMap((entry) => entry.more.characters ?? []))];
			const formatters = this.#formatters(document);
			const abilities = {
				uri,
				capabilities: {
					completionProvider: has('completion')
						? { triggerCharacters: characters('completion'), resolveProvider: true } : undefined,
					hoverProvider: has('hover') || undefined,
					signatureHelpProvider: has('signature') ? { triggerCharacters: characters('signature') } : undefined,
					definitionProvider: has('definition') || undefined,
					referencesProvider: has('references') || undefined,
					renameProvider: has('rename') ? { prepareProvider: true } : undefined,
					documentFormattingProvider: formatters.length > 0 || undefined,
					codeActionProvider: has('action') ? { resolveProvider: true } : undefined,
				},
				formatters: formatters.map(({ extension }) => ({ id: extension.id, name: extension.title })),
			};
			const text = JSON.stringify(abilities);
			if (this.#told.get(uri) === text) continue;
			this.#told.set(uri, text);
			wire.notify('lace/abilities', abilities);
		}
		for (const uri of this.#told.keys()) if (!seen.has(uri)) this.#told.delete(uri);
	});

	// Requests

	#document({ textDocument }) {
		const document = this.#session.documents.get(textDocument.uri);
		if (!document) throw new Error(`${textDocument.uri} is not open`);
		return document;
	}

	/** Asks all, and leaves out those that fail. */
	async #ask(entries, ask) {
		const answers = await Promise.all(entries.map(async (entry) => {
			try {
				return { entry, value: await ask(entry.provider, entry) };
			} catch (error) {
				if (error?.name !== 'Canceled') this.#session.report(entry.extension, error);
				return undefined;
			}
		}));
		return answers.filter((answer) => answer?.value !== undefined && answer.value !== null);
	}

	#remember(kind, value) {
		const id = this.#nextId++;
		this.#remembered.set(id, { kind, ...value });
		if (this.#remembered.size > 6000) {
			for (const old of this.#remembered.keys()) {
				if (this.#remembered.size <= 4000) break;
				this.#remembered.delete(old);
			}
		}
		return id;
	}

	async #complete(params, token) {
		const document = this.#document(params);
		const at = to.toPosition(params.position);
		const trigger = params.context?.triggerCharacter;
		const context = {
			triggerKind: (params.context?.triggerKind ?? 1) - 1 || CompletionTriggerKind.Invoke,
			triggerCharacter: trigger,
		};
		const entries = this.#for('completion', document)
			.filter((entry) => !trigger || entry.more.characters?.includes(trigger));
		const answers = await this.#ask(entries, (provider) => provider.provideCompletionItems(document, at, token, context));
		let isIncomplete = false;
		const items = answers.flatMap(({ entry, value }) => {
			if (!Array.isArray(value)) isIncomplete ||= !!value.isIncomplete;
			return (Array.isArray(value) ? value : value.items ?? []).map((item) => ({
				...to.completionItem(item, this.#session.commands.wrap(item.command)),
				data: this.#remember('completion', { item, entry }),
			}));
		});
		return { isIncomplete, items };
	}

	async #resolveCompletion(sent, token) {
		const known = this.#remembered.get(sent.data);
		if (!known?.entry.provider.resolveCompletionItem) return sent;
		const item = (await known.entry.provider.resolveCompletionItem(known.item, token)) ?? known.item;
		return { ...to.completionItem(item, this.#session.commands.wrap(item.command)), data: sent.data };
	}

	async #hover(params, token) {
		const document = this.#document(params);
		const at = to.toPosition(params.position);
		const answers = await this.#ask(this.#for('hover', document), (provider) => provider.provideHover(document, at, token));
		const parts = answers.flatMap(({ value }) => value.contents.map((part) => to.markdown(part)?.value)).filter(Boolean);
		if (!parts.length) return null;
		return { contents: { kind: 'markdown', value: parts.join('\n\n---\n\n') } };
	}

	async #signature(params, token) {
		const document = this.#document(params);
		const at = to.toPosition(params.position);
		const context = {
			triggerKind: params.context?.triggerKind ?? SignatureHelpTriggerKind.Invoke,
			triggerCharacter: params.context?.triggerCharacter,
			isRetrigger: !!params.context?.isRetrigger,
		};
		for (const entry of this.#for('signature', document)) {
			const [answer] = await this.#ask([entry], (provider) => provider.provideSignatureHelp(document, at, token, context));
			if (answer?.value.signatures.length) return to.signatureHelp(answer.value);
		}
		return null;
	}

	async #places(kind, params, ask) {
		const document = this.#document(params);
		const at = to.toPosition(params.position);
		const answers = await this.#ask(this.#for(kind, document), (provider) => ask(provider, document, at));
		return answers.flatMap(({ value }) => (Array.isArray(value) ? value : [value]).map(to.location));
	}

	async #prepareRename(params, token) {
		const document = this.#document(params);
		const at = to.toPosition(params.position);
		const [entry] = this.#for('rename', document);
		const word = document.getWordRangeAtPosition(at);
		if (!entry) return null;
		if (entry.provider.prepareRename) {
			const answer = await entry.provider.prepareRename(document, at, token);
			if (answer?.placeholder !== undefined) return { range: to.range(answer.range), placeholder: answer.placeholder };
			if (answer) return to.range(answer);
		}
		return word ? { range: to.range(word), placeholder: document.getText(word) } : null;
	}

	async #rename(params, token) {
		const document = this.#document(params);
		const [entry] = this.#for('rename', document);
		const edit = await entry?.provider.provideRenameEdits(document, to.toPosition(params.position), params.newName, token);
		return edit ? to.workspaceEdit(edit) : null;
	}

	#formatters(document) {
		const found = new Map();
		for (const entry of [...this.#for('format', document), ...this.#for('formatRange', document)]) {
			if (!found.has(entry.extension.id)) found.set(entry.extension.id, entry);
		}
		return [...found.values()];
	}

	async #format(params, token) {
		const document = this.#document(params);
		const formatters = this.#formatters(document);
		const entry = params.formatter ? formatters.find(({ extension }) => extension.id === params.formatter) : formatters[0];
		if (!entry) return null;
		const { provider } = entry;
		const edits = provider.provideDocumentFormattingEdits
			? await provider.provideDocumentFormattingEdits(document, params.options, token)
			: await provider.provideDocumentRangeFormattingEdits(document, document.validateRange(new Range(0, 0, document.lineCount, 0)), params.options, token);
		return edits?.map(to.textEdit) ?? null;
	}

	async #actions(params, token) {
		const document = this.#document(params);
		const range = to.toRange(params.range);
		const live = this.get(document.uri).filter((item) => item.range.intersection(range));
		// Extensions compare these with their own objects, so theirs are used where they exist.
		const others = (params.context?.diagnostics ?? [])
			.filter((item) => !live.some((own) => own.message === item.message && own.range.isEqual(to.toRange(item.range))))
			.map(to.toDiagnostic);
		const wanted = params.context?.only?.map(to.kindOf) ?? [undefined];
		const actions = [];
		for (const only of wanted) {
			const entries = this.#for('action', document).filter(({ more }) =>
				!only || !more.kinds?.length || more.kinds.some((kind) => only.intersects(kind)));
			const context = { diagnostics: [...live, ...others], only, triggerKind: params.context?.triggerKind ?? 1 };
			const answers = await this.#ask(entries, (provider) => provider.provideCodeActions(document, range, context, token));
			for (const { entry, value } of answers) {
				for (const action of value) {
					if (only && !(action.kind && only.contains(action.kind))) continue;
					actions.push(this.#action(action, entry));
				}
			}
		}
		return actions;
	}

	#action(action, entry, data) {
		if (typeof action.command === 'string') {
			return { title: action.title, command: this.#session.commands.wrap(action) };
		}
		return {
			title: action.title,
			kind: action.kind?.value,
			isPreferred: action.isPreferred,
			disabled: action.disabled,
			edit: action.edit ? to.workspaceEdit(action.edit) : undefined,
			command: this.#session.commands.wrap(action.command),
			data: data ?? this.#remember('action', { action, entry }),
		};
	}

	async #resolveAction(sent, token) {
		const known = this.#remembered.get(sent.data);
		if (!known?.entry.provider.resolveCodeAction || known.action.edit) return sent;
		const action = (await known.entry.provider.resolveCodeAction(known.action, token)) ?? known.action;
		return this.#action(action instanceof CodeAction ? action : { ...known.action, ...action }, known.entry, sent.data);
	}

	/** Edits that extensions want before a file is stored. */
	async #beforeSave(params) {
		const document = this.#document(params);
		const waiting = [];
		this.#session.documents.willSave.fire({
			document,
			reason: params.reason ?? TextDocumentSaveReason.Manual,
			waitUntil: (thenable) => waiting.push(Promise.resolve(thenable)),
		});
		if (!waiting.length) return [];
		const limit = new Promise((resolve) => setTimeout(resolve, SAVE_LIMIT, undefined).unref());
		const answers = await Promise.all(waiting.map((wait) =>
			Promise.race([wait, limit]).catch((error) => { this.#session.report(undefined, error); })));
		return answers.filter(Array.isArray).flat().map(to.textEdit);
	}

	// Diagnostics

	collection(name) {
		const own = this;
		/** By address: `[uri, diagnostics]`. */
		const entries = new Map();
		const changed = (uri) => own.#changed(uri);
		const collection = {
			name: name ?? '',
			set(first, diagnostics) {
				if (!Array.isArray(first)) return put(first, diagnostics ?? []);
				const found = new Map();
				for (const [uri, list] of first) {
					const key = uri.toString();
					const known = found.get(key);
					found.set(key, [uri, list ? [...(known?.[1] ?? []), ...list] : []]);
				}
				for (const [uri, list] of found.values()) put(uri, list);
			},
			delete(uri) { if (entries.delete(uri.toString())) changed(uri); },
			clear() { for (const [uri] of [...entries.values()]) this.delete(uri); },
			forEach(callback, self) { for (const [uri, list] of entries.values()) callback.call(self, uri, list, this); },
			get: (uri) => entries.get(uri.toString())?.[1],
			has: (uri) => entries.has(uri.toString()),
			dispose() {
				this.clear();
				own.#collections.delete(entries);
			},
			[Symbol.iterator]: () => entries.values(),
		};
		function put(uri, list) {
			entries.set(uri.toString(), [uri, Object.freeze([...list])]);
			changed(uri);
		}
		this.#collections.add(entries);
		return collection;
	}

	/** The diagnostics of a file, or `[uri, diagnostics]` of all files. */
	get(uri) {
		if (uri) return [...this.#collections].flatMap((entries) => entries.get(uri.toString())?.[1] ?? []);
		const found = new Map();
		for (const entries of this.#collections) for (const [key, [address]] of entries) found.set(key, address);
		return [...found.values()].map((address) => [address, this.get(address)]);
	}

	#changed(uri) {
		this.#changedFiles.add(uri.toString());
		this.#publish();
	}

	#publish = later(() => {
		const files = [...this.#changedFiles].map((uri) => types.Uri.parse(uri));
		this.#changedFiles.clear();
		for (const uri of files) {
			this.#session.wire.notify('textDocument/publishDiagnostics', {
				uri: uri.toString(),
				diagnostics: this.get(uri).slice(0, 1000).map(to.diagnostic),
			});
		}
		this.diagnosticsChanged.fire({ uris: files });
	});
}

/** Runs `work` once after the present events, however often it is asked for. */
export function later(work, pause = 0) {
	let timer;
	return () => {
		timer ??= setTimeout(() => {
			timer = undefined;
			work();
		}, pause);
	};
}
