// The `vscode` module of one extension.
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { types } from './exports.mjs';
import { namespaces, version } from './names.mjs';
import { Disposable, Uri } from './types.mjs';
import { fileSystem } from './workspace.mjs';

const never = () => new Disposable(() => {});

export function createApi(session, extension) {
	const { commands, documents, languages, settings, window, wire, workspace } = session;
	const asked = new Set();
	const missing = (name) => {
		if (asked.has(name)) return;
		asked.add(name);
		extension.output.appendLine(`vscode.${name} is not supported by Lace Code`);
	};
	const provide = (kind, more) => (selector, provider, ...rest) =>
		languages.register(kind, extension, selector, provider, more?.(rest));
	const characters = (rest) => ({ characters: rest.flat().filter((it) => typeof it === 'string') });

	const made = {
		commands: {
			registerCommand: (id, run, self) => commands.register(id, run, self),
			registerTextEditorCommand: (id, run, self) => commands.register(id, run, self, true),
			executeCommand: (id, ...values) => commands.execute(id, ...values),
			getCommands: async (hidesInternal) => commands.list(hidesInternal),
		},
		window: {
			get activeTextEditor() { return window.active; },
			get visibleTextEditors() { return window.visible; },
			get terminals() { return window.terminals; },
			get activeTerminal() { return window.terminals.at(-1); },
			state: { focused: true, active: true },
			activeColorTheme: { kind: session.isLight ? 1 : 2 },
			tabGroups: {
				get all() { return [window.tabs]; },
				get activeTabGroup() { return window.tabs; },
				onDidChangeTabs: window.tabsChanged.event,
				onDidChangeTabGroups: never,
				close: async () => false,
			},
			visibleNotebookEditors: [],
			onDidChangeActiveTextEditor: window.activeChanged.event,
			onDidChangeVisibleTextEditors: window.visibleChanged.event,
			onDidChangeTextEditorSelection: window.selectionChanged.event,
			onDidOpenTerminal: window.terminalOpened.event,
			onDidCloseTerminal: window.terminalClosed.event,
			showTextDocument: (target, options, keepsFocus) =>
				window.showDocument(target, typeof options === 'object' ? options : { preserveFocus: keepsFocus }),
			createTextEditorDecorationType: (options) => window.createDecoration(options),
			showErrorMessage: (message, ...rest) => window.message(1, message, rest),
			showWarningMessage: (message, ...rest) => window.message(2, message, rest),
			showInformationMessage: (message, ...rest) => window.message(3, message, rest),
			showQuickPick: (items, options, token) => window.pick(items, options, token),
			showWorkspaceFolderPick: async () => workspace.folders[0],
			showInputBox: (options, token) => window.input(options, token),
			createQuickPick: () => window.question(true),
			createInputBox: () => window.question(false),
			createOutputChannel: (name, options) => window.output(name, !!options?.log),
			setStatusBarMessage: (text, until) => window.statusMessage(text, until),
			withProgress: (options, task) => window.progress(options, task),
			withScmProgress: (task) => window.progress({ location: 1 }, task),
			createStatusBarItem: (...values) => window.statusItem(...values),
			createTerminal: (...values) => window.terminal(...values),
			registerTreeDataProvider: (id, provider) => window.tree(id, { treeDataProvider: provider }),
			createTreeView: (id, options) => window.tree(id, options),
		},
		workspace: {
			fs: fileSystem,
			rootPath: session.roots[0],
			workspaceFolders: workspace.folders,
			name: workspace.folders[0]?.name,
			workspaceFile: undefined,
			isTrusted: true,
			notebookDocuments: [],
			get textDocuments() { return documents.all; },
			getWorkspaceFolder: (uri) => workspace.folderOf(uri),
			asRelativePath: (target, withFolder) => workspace.relative(target, withFolder),
			updateWorkspaceFolders: () => false,
			createFileSystemWatcher: (...values) => workspace.watch(...values),
			findFiles: (include, exclude, most, token) => workspace.find(include, exclude, most, token),
			applyEdit: (edit) => workspace.apply(edit),
			save: async (uri) => ((await session.save(uri)) ? uri : undefined),
			saveAll: async () => {
				const dirty = documents.shown.filter(({ isDirty }) => isDirty);
				return (await Promise.all(dirty.map((document) => document.save()))).every(Boolean);
			},
			openTextDocument: (target) => documents.read(target),
			registerTextDocumentContentProvider: (scheme, provider) => new Disposable(documents.provide(scheme, provider)),
			getConfiguration: (section, scope) => settings.configuration(section, withLanguage(scope)),
			onDidOpenTextDocument: documents.opened.event,
			onDidCloseTextDocument: documents.closed.event,
			onDidChangeTextDocument: documents.changed.event,
			onDidSaveTextDocument: documents.saved.event,
			onWillSaveTextDocument: documents.willSave.event,
			onDidChangeConfiguration: session.settingsChanged.event,
			decode: async (content) => new TextDecoder().decode(content),
			encode: async (content) => new TextEncoder().encode(content),
		},
		languages: {
			getLanguages: async () => session.languageIds,
			match: (selector, document) => languages.match(selector, document),
			onDidChangeDiagnostics: languages.diagnosticsChanged.event,
			getDiagnostics: (uri) => languages.get(uri),
			createDiagnosticCollection: (name) => languages.collection(name),
			createLanguageStatusItem: (id, selector) => ({
				id, selector, name: undefined, severity: 0, text: '', detail: undefined, busy: false, command: undefined,
				accessibilityInformation: undefined, dispose() {},
			}),
			registerCompletionItemProvider: provide('completion', characters),
			registerHoverProvider: provide('hover'),
			registerSignatureHelpProvider: provide('signature', (rest) => ({
				characters: typeof rest[0] === 'object' ? [...rest[0].triggerCharacters, ...rest[0].retriggerCharacters ?? []] : rest,
			})),
			registerDefinitionProvider: provide('definition'),
			registerReferenceProvider: provide('references'),
			registerRenameProvider: provide('rename'),
			registerDocumentFormattingEditProvider: provide('format'),
			registerDocumentRangeFormattingEditProvider: provide('formatRange'),
			registerCodeActionsProvider: provide('action', ([more]) => ({ kinds: more?.providedCodeActionKinds })),
		},
		env: {
			appName: 'Lace Code',
			appRoot: '',
			appHost: 'desktop',
			uriScheme: 'lace-code',
			language: session.language,
			machineId: session.machineId,
			sessionId: session.id,
			isNewAppInstall: false,
			isAppPortable: false,
			isTelemetryEnabled: false,
			remoteName: undefined,
			shell: process.env.SHELL ?? '',
			uiKind: 1,
			logLevel: 3,
			clipboard: {
				readText: async () => (await wire.request('lace/clipboard', {}))?.text ?? '',
				writeText: async (text) => { await wire.request('lace/clipboard', { text: String(text) }); },
			},
			openExternal: async (uri) => !!(await wire.request('lace/openLink', { uri: String(uri) })),
			asExternalUri: async (uri) => uri,
			createTelemetryLogger: () => ({
				isUsageEnabled: false, isErrorsEnabled: false, onDidChangeEnableStates: never, logUsage() {}, logError() {}, dispose() {},
			}),
		},
		extensions: {
			getExtension: (id) => session.find(id)?.shown,
			get all() { return session.extensions.map(({ shown }) => shown); },
			onDidChange: never,
		},
		l10n: translations(session.language, extension),
		tasks: { fetchTasks: async () => [], taskExecutions: [] },
		scm: {},
		debug: { activeDebugSession: undefined, breakpoints: [], activeDebugConsole: { append() {}, appendLine() {} } },
	};

	const withLanguage = (scope) => {
		if (!scope || scope.languageId !== undefined) return scope;
		const uri = scope instanceof Uri ? scope : scope.uri;
		return uri ? { uri, languageId: documents.get(uri)?.languageId ?? session.languageOf(uri) } : scope;
	};

	const api = { version, ...types };
	for (const [name, members] of Object.entries(namespaces)) {
		const own = (api[name] = made[name] ?? {});
		for (const [member, kind] of Object.entries(members)) {
			if (Object.hasOwn(own, member)) continue;
			const full = `${name}.${member}`;
			if (/^on[A-Z]/.test(member)) {
				own[member] = never;
			} else if (kind !== 'function') {
				own[member] = undefined;
			} else if (/^register|^setLanguageConfiguration$/.test(member)) {
				own[member] = () => {
					missing(full);
					return never();
				};
			} else {
				own[member] = () => {
					missing(full);
					throw new Error(`vscode.${full} is not supported by Lace Code`);
				};
			}
		}
	}
	return api;
}

function translations(language, extension) {
	let bundle = {};
	const folder = extension.manifest.l10n;
	if (folder && language !== 'en') {
		try {
			bundle = JSON.parse(readFileSync(join(extension.folder, folder, `bundle.l10n.${language}.json`), 'utf8'));
		} catch {
			// The extension has no texts in this language.
		}
	}
	return {
		bundle,
		uri: undefined,
		t(first, ...rest) {
			const isObject = typeof first === 'object';
			const message = isObject ? first.message : first;
			const values = isObject ? first.args ?? {} : typeof rest[0] === 'object' && rest[0] !== null ? rest[0] : rest;
			const comment = isObject && first.comment ? `/${[first.comment].flat().join('')}` : '';
			const found = bundle[message + comment] ?? message;
			const text = typeof found === 'string' ? found : found.message;
			return text.replace(/\{([^{}]+)\}/g, (all, name) => (values[name] === undefined ? all : String(values[name])));
		},
	};
}
