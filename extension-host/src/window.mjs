// What extensions show: messages, pickers, status items, output, text behind lines, trees.
import * as to from './convert.mjs';
import { types } from './exports.mjs';
import { later } from './languages.mjs';
import { CancellationTokenSource, Disposable, EventEmitter, MarkdownString, Range, Selection, SnippetString, ThemeIcon, Uri, WorkspaceEdit } from './types.mjs';

const { TreeItemCollapsibleState } = types;
const MOST_OUTPUT = 200_000;
const LEVELS = ['off', 'trace', 'debug', 'info', 'warning', 'error'];

class TextEditor {
	#window;
	/** By decoration type: what was set. */
	decorations = new Map();
	viewColumn = 1;

	constructor(window, document) {
		this.#window = window;
		this.document = document;
		this.options = { tabSize: 4, insertSpaces: true, cursorStyle: 1, lineNumbers: 1 };
		this.places = [new Selection(0, 0, 0, 0)];
	}

	get selections() { return this.places; }
	set selections(selections) {
		this.places = selections;
		this.#window.wire.notify('lace/select', {
			uri: this.document.uri.toString(),
			selections: selections.map(({ anchor, active }) => ({ anchor: to.position(anchor), active: to.position(active) })),
		});
	}

	get selection() { return this.places[0]; }
	set selection(selection) { this.selections = [selection]; }

	/** The app does not say what is on the screen, so this is the whole file. */
	get visibleRanges() { return [this.document.validateRange(new Range(0, 0, this.document.lineCount, 0))]; }

	async edit(build) {
		const edit = new WorkspaceEdit();
		const { uri } = this.document;
		await build({
			replace: (place, text) => edit.replace(uri, place instanceof Range ? place : new Range(place, place), text),
			insert: (position, text) => edit.insert(uri, position, text),
			delete: (range) => edit.delete(uri, range),
			setEndOfLine: () => {},
		});
		return this.#window.session.workspace.apply(edit);
	}

	async insertSnippet(snippet, place) {
		const ranges = [place ?? this.selections].flat().map((it) => (it instanceof Range ? it : new Range(it, it)));
		return !!(await this.#window.wire.request('lace/insertSnippet', {
			uri: this.document.uri.toString(),
			range: to.range(ranges[0]),
			snippet: snippet instanceof SnippetString ? snippet.value : String(snippet),
		}));
	}

	setDecorations(type, items) {
		if (items.length) this.decorations.set(type, items);
		else this.decorations.delete(type);
		this.#window.tellDecorations(this);
	}

	revealRange(range) {
		this.#window.wire.notify('lace/reveal', { uri: this.document.uri.toString(), range: to.range(range) });
	}

	show() { this.#window.showDocument(this.document); }
	hide() {}
}

export class Window {
	#editors = new Map();
	#status = new Map();
	#outputs = new Map();
	#trees = new Map();
	#running = new Map();
	#terminals = new Set();
	#picks = new Map();
	#nextId = 1;
	#toldTrees = '';
	#toldStatus = '';
	#awaited;
	#toldLines = new Map();
	#dirty = new Set();

	active = undefined;
	activeChanged = new EventEmitter();
	visibleChanged = new EventEmitter();
	selectionChanged = new EventEmitter();
	tabsChanged = new EventEmitter();
	terminalOpened = new EventEmitter();
	terminalClosed = new EventEmitter();

	constructor(session) {
		this.session = session;
		this.wire = session.wire;
		const { notifications, requests } = this.wire;
		notifications.set('lace/editor', (params) => this.#follow(params));
		notifications.set('lace/cancelProgress', ({ id }) => this.#running.get(id)?.cancel());
		requests.set('lace/output', ({ name }) => ({ text: this.#outputs.get(name)?.text ?? '' }));
		requests.set('lace/treeChildren', ({ view, parent }) => this.#children(view, parent));
		notifications.set('lace/treeSelect', ({ view, item }) => this.#trees.get(view)?.select(item));
		notifications.set('lace/treeExpand', ({ view, item, isExpanded }) => this.#trees.get(view)?.expand(item, isExpanded));
		session.documents.opened.event((document) => {
			if (document.uri.toString() === this.#awaited?.uri) this.#follow(this.#awaited);
		});
		session.documents.closed.event((document) => {
			this.#editors.delete(document.uri.toString());
			this.#toldLines.delete(document.uri.toString());
		});
	}

	// Editors

	editorOf(document) {
		const key = document.uri.toString();
		let editor = this.#editors.get(key);
		if (editor?.document !== document) {
			editor = new TextEditor(this, document);
			this.#editors.set(key, editor);
		}
		return editor;
	}

	#follow({ uri, selections, options }) {
		const document = uri ? this.session.documents.get(Uri.parse(uri)) : undefined;
		// The app can tell what it shows before it has sent the text.
		this.#awaited = uri && !document ? { uri: Uri.parse(uri).toString(), selections, options } : undefined;
		const editor = document && this.editorOf(document);
		if (editor && options) Object.assign(editor.options, options);
		const places = selections?.map(({ anchor, active }) =>
			new Selection(anchor.line, anchor.character, active.line, active.character));
		const isMoved = editor && places?.length
			&& (places.length !== editor.places.length || places.some((place, index) => !place.isEqual(editor.places[index])));
		if (isMoved) editor.places = places;
		if (editor !== this.active) {
			this.active = editor;
			this.activeChanged.fire(editor);
			this.visibleChanged.fire(this.visible);
			this.tabsChanged.fire({ opened: [], closed: [], changed: [] });
		} else if (isMoved) {
			this.selectionChanged.fire({ textEditor: editor, selections: editor.places, kind: undefined });
		}
		this.session.commands.tell();
	}

	get visible() { return this.active ? [this.active] : []; }

	async showDocument(target, options) {
		const document = target instanceof Uri ? await this.session.documents.read(target) : target;
		const range = options?.selection;
		await this.wire.request('lace/show', {
			uri: document.uri.toString(),
			range: range ? to.range(range) : undefined,
			isPreview: options?.preview,
			keepsFocus: !!options?.preserveFocus,
			// Only this program knows what is not a file.
			...(document.uri.scheme === 'file' ? {} : { text: document.getText(), languageId: document.languageId }),
		});
		return this.editorOf(this.session.documents.get(document.uri) ?? document);
	}

	get tabs() {
		const group = { isActive: true, viewColumn: 1, activeTab: undefined };
		group.tabs = this.session.documents.shown.map((document) => ({
			label: document.uri.path.split('/').at(-1),
			group,
			input: new types.TabInputText(document.uri),
			isActive: this.active?.document === document,
			isDirty: document.isDirty,
			isPinned: false,
			isPreview: false,
		}));
		group.activeTab = group.tabs.find(({ isActive }) => isActive);
		return group;
	}

	// Text behind lines

	createDecoration(options) {
		const type = { key: `lace-${this.#nextId++}`, options };
		type.dispose = () => {
			for (const editor of this.#editors.values()) if (editor.decorations.delete(type)) this.tellDecorations(editor);
		};
		return type;
	}

	tellDecorations(editor) {
		this.#dirty.add(editor);
		this.#sendDecorations();
	}

	#sendDecorations = later(() => {
		for (const editor of this.#dirty) {
			const uri = editor.document.uri.toString();
			if (!this.session.documents.isShown(uri)) continue;
			const items = [];
			for (const [type, places] of editor.decorations) {
				for (const place of places) {
					const range = place.range ?? place;
					for (const part of ['before', 'after']) {
						const style = { ...type.options?.[part], ...place.renderOptions?.[part] };
						if (!style.contentText) continue;
						items.push({
							line: (part === 'before' ? range.start : range.end).line,
							text: style.contentText,
							color: style.color?.id ?? style.color,
							isItalic: !!style.fontStyle?.includes('italic'),
							hover: hoverOf(place.hoverMessage),
						});
					}
				}
			}
			const text = JSON.stringify(items);
			if ((this.#toldLines.get(uri) ?? '[]') === text) continue;
			this.#toldLines.set(uri, text);
			this.wire.notify('lace/decorations', { uri, items: items.slice(0, 2000) });
		}
		this.#dirty.clear();
	});

	// Messages and questions

	async message(type, message, rest) {
		const [first] = rest;
		const hasOptions = typeof first === 'object' && first !== null && first.title === undefined;
		const items = rest.slice(hasOptions ? 1 : 0).flat().filter(Boolean);
		const text = first?.detail ? `${message}\n\n${first.detail}` : String(message);
		if (!items.length) {
			this.wire.notify('window/showMessage', { type, message: text });
			return undefined;
		}
		const titles = items.map((item) => item.title ?? String(item));
		const answer = await this.wire.request('window/showMessageRequest', {
			type,
			message: text,
			actions: titles.map((title) => ({ title })),
			isModal: !!first?.modal,
		});
		if (answer?.title !== undefined) return items[titles.indexOf(answer.title)];
		return items.find((item) => item.isCloseAffordance);
	}

	#ask(method, params, token) {
		const id = this.#nextId++;
		token?.onCancellationRequested(() => this.wire.notify('lace/closeQuestion', { id }));
		return { id, answer: this.wire.request(method, { id, ...params }) };
	}

	async pick(given, options = {}, token) {
		const items = [...(await given)];
		if (token?.isCancellationRequested) return undefined;
		const answer = await this.#ask('lace/pick', {
			title: options.title,
			placeholder: options.placeHolder,
			canPickMany: !!options.canPickMany,
			items: items.map(pickItem),
		}, token).answer;
		if (!answer) return undefined;
		const chosen = answer.map((index) => items[index]);
		return options.canPickMany ? chosen : chosen[0];
	}

	async input(options = {}, token) {
		let value = options.value ?? '';
		let problem;
		for (;;) {
			const answer = await this.#ask('lace/input', {
				title: options.title,
				prompt: options.prompt,
				placeholder: options.placeHolder,
				isSecret: !!options.password,
				value,
				problem,
			}, token).answer;
			if (typeof answer !== 'string') return undefined;
			const refused = await options.validateInput?.(answer);
			const isProblem = typeof refused === 'string' ? refused : refused?.severity === 3 && refused.message;
			if (!isProblem) return answer;
			value = answer;
			problem = isProblem;
		}
	}

	/** The object forms of [pick] and [input], which stay open while an extension works. */
	question(isPick) {
		const events = { accept: new EventEmitter(), hide: new EventEmitter(), value: new EventEmitter(), selection: new EventEmitter(), active: new EventEmitter(), button: new EventEmitter(), item: new EventEmitter() };
		let open;
		const show = async () => {
			if (open) return update();
			const asked = this.#ask(isPick ? 'lace/pick' : 'lace/input', describe());
			open = asked.id;
			const answer = await asked.answer.catch(() => null);
			if (open !== asked.id) return;
			open = undefined;
			if (answer === null || answer === undefined) return void events.hide.fire({ reason: 1 });
			if (isPick) {
				self.selectedItems = answer.map((index) => self.items[index]);
				self.activeItems = self.selectedItems;
				events.selection.fire(self.selectedItems);
			} else {
				self.value = answer;
				events.value.fire(answer);
			}
			hidden = false;
			events.accept.fire({ inBackground: false });
			// Without an answer to the event the question is still open, as in VS Code.
			setTimeout(() => {
				if (hidden || open) return;
				if (!isPick && self.validationMessage) show();
				else events.hide.fire({ reason: 1 });
			}, 50);
		};
		let hidden = false;
		const describe = () => ({
			title: self.title,
			placeholder: self.placeholder,
			...(isPick
				? { canPickMany: self.canSelectMany, isBusy: self.busy, items: self.items.map(pickItem) }
				: { prompt: self.prompt, value: self.value, isSecret: self.password, problem: self.validationMessage?.message ?? self.validationMessage }),
		});
		const update = later(() => {
			if (open) this.wire.notify('lace/updateQuestion', { id: open, ...describe() });
		});
		const self = observed({
			title: undefined, step: undefined, totalSteps: undefined, enabled: true, busy: false, ignoreFocusOut: false,
			value: '', placeholder: undefined, prompt: undefined, password: false, validationMessage: undefined, valueSelection: undefined,
			items: [], canSelectMany: false, matchOnDescription: false, matchOnDetail: false, keepScrollPosition: false,
			activeItems: [], selectedItems: [], buttons: [],
		}, update);
		return Object.assign(self, {
			show,
			hide: () => {
				hidden = true;
				if (open) this.wire.notify('lace/closeQuestion', { id: open });
				open = undefined;
				events.hide.fire({ reason: 1 });
			},
			dispose: () => {
				hidden = true;
				if (open) this.wire.notify('lace/closeQuestion', { id: open });
				open = undefined;
			},
			onDidAccept: events.accept.event,
			onDidHide: events.hide.event,
			onDidChangeValue: events.value.event,
			onDidChangeSelection: events.selection.event,
			onDidChangeActive: events.active.event,
			onDidTriggerButton: events.button.event,
			onDidTriggerItemButton: events.item.event,
		});
	}

	// Status items and progress

	statusItem(first, second, third) {
		const [id, side, priority] = typeof first === 'string' ? [first, second, third] : [undefined, first, second];
		const own = this.#nextId++;
		let isShown = false;
		const item = observed({
			id: id ?? `lace.${own}`, alignment: side ?? 1, priority, name: undefined, text: '', tooltip: undefined,
			color: undefined, backgroundColor: undefined, command: undefined, accessibilityInformation: undefined,
		}, () => isShown && this.#tellStatus());
		this.#status.set(own, { item, isShown: () => isShown });
		return Object.assign(item, {
			show: () => { isShown = true; this.#tellStatus(); },
			hide: () => { isShown = false; this.#tellStatus(); },
			dispose: () => { this.#status.delete(own); this.#tellStatus(); },
		});
	}

	clickStatus(id) {
		const command = this.#status.get(id)?.item.command;
		if (!command) return undefined;
		return typeof command === 'string'
			? this.session.commands.execute(command)
			: this.session.commands.execute(command.command, ...(command.arguments ?? []));
	}

	statusMessage(text, until) {
		const item = this.statusItem(1, -1);
		item.text = text;
		item.show();
		const end = () => item.dispose();
		if (typeof until === 'number') setTimeout(end, until).unref();
		else until?.then(end, end);
		return new Disposable(end);
	}

	#tellStatus = later(() => {
		const items = [...this.#status]
			.filter(([, { item, isShown }]) => isShown() && item.text)
			.sort(([, a], [, b]) => a.item.alignment - b.item.alignment || (b.item.priority ?? 0) - (a.item.priority ?? 0))
			.map(([id, { item }]) => ({
				id,
				text: item.text,
				tooltip: textOf(item.tooltip),
				color: item.color?.id ?? item.color,
				background: item.backgroundColor?.id,
				canClick: !!item.command,
			}));
		const text = JSON.stringify(items);
		if (text === this.#toldStatus) return;
		this.#toldStatus = text;
		this.wire.notify('lace/status', { items });
	}, 20);

	async progress(options, task) {
		const id = this.#nextId++;
		const stop = new CancellationTokenSource();
		const location = options.location?.viewId ? 1 : options.location;
		const tell = (more) => this.wire.notify('lace/progress', { id, title: options.title, location, canCancel: !!options.cancellable, ...more });
		let percent;
		this.#running.set(id, stop);
		tell({});
		try {
			return await task({
				report: ({ message, increment } = {}) => {
					if (increment !== undefined) percent = Math.min(100, (percent ?? 0) + increment);
					tell({ message, percent });
				},
			}, stop.token);
		} finally {
			this.#running.delete(id);
			tell({ isDone: true });
		}
	}

	// Output

	output(name, isLog) {
		const known = this.#outputs.get(name);
		const channel = known ?? { text: '', uses: 0 };
		channel.uses++;
		if (!known) {
			this.#outputs.set(name, channel);
			this.#tellOutputs();
		}
		const append = (text) => {
			channel.text += text;
			if (channel.text.length > MOST_OUTPUT) channel.text = channel.text.slice(-MOST_OUTPUT / 2);
		};
		const line = (text) => append(`${text}\n`);
		const log = (level) => (message, ...values) =>
			line(`${new Date().toISOString()} [${level}] ${[message, ...values].map(printed).join(' ')}`);
		return {
			name,
			append: (text) => append(String(text)),
			appendLine: line,
			replace: (text) => { channel.text = String(text); },
			clear: () => { channel.text = ''; },
			show: () => this.wire.notify('lace/showOutput', { name }),
			hide: () => {},
			dispose: () => {
				if (--channel.uses > 0 || this.#outputs.get(name) !== channel) return;
				this.#outputs.delete(name);
				this.#tellOutputs();
			},
			...(isLog ? {
				logLevel: 3,
				onDidChangeLogLevel: () => new Disposable(() => {}),
				trace: () => {},
				debug: () => {},
				info: log(LEVELS[3]),
				warn: log(LEVELS[4]),
				error: log(LEVELS[5]),
			} : {}),
		};
	}

	#tellOutputs = later(() => this.wire.notify('lace/outputs', { names: [...this.#outputs.keys()] }));

	// Terminals

	get terminals() { return [...this.#terminals]; }

	terminal(first, shellPath, shellArgs) {
		const options = typeof first === 'object' && first !== null ? first : { name: first, shellPath, shellArgs };
		if (options.pty) throw new Error('A terminal drawn by an extension is not supported by Lace Code');
		const id = this.#nextId++;
		const tell = (event, more) => this.wire.notify('lace/terminal', { id, event, ...more });
		const cwd = options.cwd instanceof Uri ? options.cwd.fsPath : options.cwd;
		const terminal = {
			name: options.name ?? 'Terminal',
			processId: Promise.resolve(undefined),
			creationOptions: options,
			exitStatus: undefined,
			state: { isInteractedWith: false, shell: undefined },
			shellIntegration: undefined,
			sendText: (text, addsNewLine = true) => tell('text', { text: addsNewLine ? `${text}\r` : text }),
			show: (keepsFocus) => tell('show', { keepsFocus: !!keepsFocus }),
			hide: () => tell('hide'),
			dispose: () => {
				if (!this.#terminals.delete(terminal)) return;
				terminal.exitStatus = { code: undefined, reason: 4 };
				tell('close');
				this.terminalClosed.fire(terminal);
			},
		};
		this.#terminals.add(terminal);
		tell('open', {
			name: terminal.name,
			cwd,
			program: options.shellPath ? [options.shellPath, ...[options.shellArgs ?? []].flat()] : undefined,
			env: options.env,
			isHidden: !!options.hideFromUser,
		});
		this.terminalOpened.fire(terminal);
		return terminal;
	}

	// Trees

	tree(id, options) {
		this.#trees.get(id)?.view.dispose();
		const provider = options.treeDataProvider;
		const elements = new Map();
		const handles = new Map();
		const events = { selection: new EventEmitter(), expand: new EventEmitter(), collapse: new EventEmitter(), visible: new EventEmitter(), checkbox: new EventEmitter() };
		const root = Symbol('root');
		const remember = (element, item) => {
			let handle = handles.get(element);
			if (!handle) {
				handle = this.#nextId++;
				handles.set(element, handle);
				if (elements.size > 20_000) forget();
			}
			elements.set(handle, { element, contextValue: item.contextValue });
			return handle;
		};
		const forget = () => {
			elements.clear();
			handles.clear();
		};
		const tree = {
			elements,
			children: async (parent) => {
				const known = parent === undefined || parent === null ? root : elements.get(parent)?.element;
				if (known === undefined) return [];
				const children = (await provider.getChildren(known === root ? undefined : known)) ?? [];
				return Promise.all(children.slice(0, 2000).map(async (element) => {
					const item = await provider.getTreeItem(element);
					return this.#treeItem(item, remember(element, item));
				}));
			},
			select: (item) => {
				const element = elements.get(item)?.element;
				view.selection = element === undefined ? [] : [element];
				events.selection.fire({ selection: view.selection });
			},
			expand: (item, isExpanded) => {
				const element = elements.get(item)?.element;
				if (element !== undefined) events[isExpanded ? 'expand' : 'collapse'].fire({ element });
			},
		};
		const listener = provider.onDidChangeTreeData?.((changed) => {
			const items = [changed ?? []].flat().map((element) => handles.get(element)).filter(Boolean);
			if (!items.length) forget();
			this.wire.notify('lace/treeChanged', { view: id, items: items.length ? items : null });
		});
		const view = observed({ title: undefined, description: undefined, message: undefined, badge: undefined, selection: [], visible: true },
			() => this.tellTrees());
		tree.view = view;
		Object.assign(view, {
			reveal: async () => {},
			dispose: () => {
				listener?.dispose();
				if (this.#trees.get(id) === tree) this.#trees.delete(id);
				this.tellTrees();
			},
			onDidChangeSelection: events.selection.event,
			onDidExpandElement: events.expand.event,
			onDidCollapseElement: events.collapse.event,
			onDidChangeVisibility: events.visible.event,
			onDidChangeCheckboxState: events.checkbox.event,
			onDidChangeActiveItem: events.selection.event,
			activeItem: undefined,
		});
		this.#trees.set(id, tree);
		this.tellTrees();
		return view;
	}

	treeElement(view, item) { return this.#trees.get(view)?.elements.get(item); }

	async #children(view, parent) {
		if (!this.#trees.has(view)) await this.session.activateFor(`onView:${view}`);
		return { items: (await this.#trees.get(view)?.children(parent)) ?? [] };
	}

	#treeItem(item, id) {
		const label = typeof item.label === 'object' ? item.label?.label : item.label;
		return {
			id,
			label: label ?? item.resourceUri?.path.split('/').at(-1) ?? '',
			description: item.description === true ? item.resourceUri && this.session.workspace.relative(item.resourceUri) : item.description || undefined,
			tooltip: textOf(item.tooltip),
			icon: item.iconPath instanceof ThemeIcon ? item.iconPath.id : undefined,
			uri: item.resourceUri?.toString(),
			state: ['none', 'collapsed', 'expanded'][item.collapsibleState ?? TreeItemCollapsibleState.None],
			hasMenu: !!item.contextValue,
			command: this.session.commands.wrap(item.command),
		};
	}

	/** The panels that the side bar can show. */
	tellTrees = later(() => {
		const views = [];
		for (const { id: extension, manifest } of this.session.extensions) {
			for (const [container, list] of Object.entries(manifest.contributes?.views ?? {})) {
				for (const { id, name, when, type } of list) {
					if (type === 'webview' || !this.session.commands.holds(when)) continue;
					const view = this.#trees.get(id)?.view;
					const place = Object.values(manifest.contributes.viewsContainers ?? {}).flat().find((it) => it.id === container);
					views.push({
						id,
						extension,
						name: view?.title ?? name,
						container: place?.title,
						description: view?.description,
						message: textOf(view?.message),
						badge: view?.badge?.value,
					});
				}
			}
		}
		const text = JSON.stringify(views);
		if (text === this.#toldTrees) return;
		this.#toldTrees = text;
		this.wire.notify('lace/trees', { views });
	});
}

/** An object whose properties call [changed] when they are set. */
function observed(values, changed) {
	const object = {};
	for (const key of Object.keys(values)) {
		Object.defineProperty(object, key, {
			enumerable: true,
			get: () => values[key],
			set: (value) => {
				if (values[key] === value) return;
				values[key] = value;
				changed();
			},
		});
	}
	return object;
}

function pickItem(item) {
	if (typeof item === 'string') return { label: item };
	return {
		label: item.label,
		description: item.description,
		detail: item.detail,
		isPicked: !!item.picked,
		isSeparator: item.kind === -1,
	};
}

const textOf = (text) => (text instanceof MarkdownString ? text.value : text === undefined ? undefined : String(text));
const hoverOf = (message) => message && [message].flat().map((part) => to.markdown(part)?.value).join('\n\n');

export function printed(value) {
	if (value instanceof Error) return value.stack ?? value.message;
	if (typeof value !== 'object' || value === null) return String(value);
	try {
		return JSON.stringify(value);
	} catch {
		return String(value);
	}
}
