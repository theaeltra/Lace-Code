// The project: files, watching, edits, and settings.
import { existsSync, promises as fs, readdirSync, statSync, watch } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import * as to from './convert.mjs';
import { findFiles, matchesGlob } from './glob.mjs';
import { Disposable, EventEmitter, FileSystemError, Uri } from './types.mjs';

const SKIPPED = new Set(['node_modules', '.git', '.hg', '.svn']);
/** Android limits the watched folders of all programs together. */
const MOST_FOLDERS = 2000;
const [FILE, FOLDER, LINK] = [1, 2, 64];

function pathOf(uri) {
	if (uri.scheme !== 'file') throw FileSystemError.Unavailable(`${uri}: only files are supported`);
	return uri.fsPath;
}

async function safely(uri, work) {
	try {
		return await work(pathOf(uri));
	} catch (error) {
		switch (error?.code) {
			case 'ENOENT': throw FileSystemError.FileNotFound(uri);
			case 'EEXIST':
			case 'ENOTEMPTY': throw FileSystemError.FileExists(uri);
			case 'ENOTDIR': throw FileSystemError.FileNotADirectory(uri);
			case 'EISDIR': throw FileSystemError.FileIsADirectory(uri);
			case 'EACCES':
			case 'EPERM': throw FileSystemError.NoPermissions(uri);
			default: throw error;
		}
	}
}

const typeOf = (entry) => (entry.isDirectory() ? FOLDER : entry.isFile() ? FILE : 0);

export const fileSystem = {
	stat: (uri) => safely(uri, async (path) => {
		const link = await fs.lstat(path);
		const found = link.isSymbolicLink() ? await fs.stat(path).catch(() => link) : link;
		return {
			type: typeOf(found) | (link.isSymbolicLink() ? LINK : 0),
			ctime: found.birthtimeMs,
			mtime: found.mtimeMs,
			size: found.size,
		};
	}),
	readDirectory: (uri) => safely(uri, async (path) => {
		const entries = await fs.readdir(path, { withFileTypes: true });
		return Promise.all(entries.map(async (entry) => {
			if (!entry.isSymbolicLink()) return [entry.name, typeOf(entry)];
			const target = await fs.stat(join(path, entry.name)).catch(() => null);
			return [entry.name, LINK | (target ? typeOf(target) : 0)];
		}));
	}),
	createDirectory: (uri) => safely(uri, async (path) => { await fs.mkdir(path, { recursive: true }); }),
	readFile: (uri) => safely(uri, async (path) => new Uint8Array(await fs.readFile(path))),
	writeFile: (uri, content) => safely(uri, async (path) => {
		await fs.mkdir(dirname(path), { recursive: true });
		await fs.writeFile(path, content);
	}),
	delete: (uri, { recursive = false } = {}) => safely(uri, async (path) => {
		if ((await fs.lstat(path)).isDirectory() && !recursive) await fs.rmdir(path);
		else await fs.rm(path, { recursive });
	}),
	rename: (source, target, { overwrite = false } = {}) => safely(source, async (path) => {
		if (!overwrite && existsSync(pathOf(target))) throw FileSystemError.FileExists(target);
		await fs.rename(path, pathOf(target));
	}),
	copy: (source, target, { overwrite = false } = {}) => safely(source, async (path) => {
		await fs.cp(path, pathOf(target), { recursive: true, force: overwrite, errorOnExist: !overwrite });
	}),
	isWritableFileSystem: (scheme) => (scheme === 'file' ? true : undefined),
};

/** Reports changes below a folder. Starts with the first listener. */
class Watcher {
	#folders = new Map();
	#changed = new Set();
	#timer;
	#listeners = new Set();

	constructor(root) { this.root = root; }

	listen(listener) {
		if (!this.#listeners.size) this.#add(this.root, false);
		this.#listeners.add(listener);
		return () => {
			this.#listeners.delete(listener);
			if (this.#listeners.size) return;
			for (const { watcher } of this.#folders.values()) watcher.close();
			this.#folders.clear();
		};
	}

	#add(folder, isNew) {
		const queue = [folder];
		for (let index = 0; index < queue.length; index++) {
			const path = queue[index];
			if (this.#folders.has(path) || this.#folders.size >= MOST_FOLDERS) continue;
			let entries;
			let watcher;
			try {
				watcher = watch(path, { persistent: false }, (_, name) => name && this.#note(join(path, String(name))));
				watcher.on('error', () => {});
				entries = readdirSync(path, { withFileTypes: true });
			} catch {
				watcher?.close();
				continue;
			}
			this.#folders.set(path, { watcher, names: new Set(entries.map(({ name }) => name)) });
			for (const entry of entries) {
				if (entry.isDirectory()) {
					if (!SKIPPED.has(entry.name)) queue.push(join(path, entry.name));
				} else if (isNew) {
					this.#tell('created', join(path, entry.name));
				}
			}
		}
	}

	#note(path) {
		this.#changed.add(path);
		this.#timer ??= setTimeout(() => {
			this.#timer = undefined;
			const paths = [...this.#changed];
			this.#changed.clear();
			for (const changed of paths) this.#check(changed);
		}, 100);
	}

	#check(path) {
		const names = this.#folders.get(dirname(path))?.names;
		if (!names) return;
		const name = basename(path);
		const found = statSync(path, { throwIfNoEntry: false });
		if (!found) {
			for (const [folder, { watcher }] of this.#folders) {
				if (folder !== path && !folder.startsWith(`${path}/`)) continue;
				watcher.close();
				this.#folders.delete(folder);
			}
			if (names.delete(name)) this.#tell('deleted', path);
			return;
		}
		const isNew = !names.has(name);
		names.add(name);
		if (isNew) this.#tell('created', path);
		else if (found.isFile()) this.#tell('changed', path);
		if (isNew && found.isDirectory() && !SKIPPED.has(name)) this.#add(path, true);
	}

	#tell(kind, path) { for (const listener of [...this.#listeners]) listener(kind, path); }
}

export class Workspace {
	#session;
	#watchers = new Map();

	constructor(session) {
		this.#session = session;
		this.folders = session.roots.map((root, index) => ({ uri: Uri.file(root), name: basename(root), index }));
	}

	folderOf(uri) {
		const path = uri?.fsPath;
		return this.folders.find(({ uri: { fsPath } }) => path === fsPath || path?.startsWith(`${fsPath}/`));
	}

	relative(target, withFolder) {
		const path = typeof target === 'string' ? target : target.fsPath;
		const folder = this.folderOf({ fsPath: path });
		if (!folder || path === folder.uri.fsPath) return path;
		const rest = path.slice(folder.uri.fsPath.length + 1);
		return withFolder ? `${folder.name}/${rest}` : rest;
	}

	async find(include, exclude, most, token) {
		const stop = new AbortController();
		token?.onCancellationRequested(() => stop.abort());
		const hasBase = typeof include !== 'string';
		const roots = hasBase ? [include.baseUri?.fsPath ?? include.base] : this.#session.roots;
		const without = typeof exclude === 'string' ? exclude : exclude?.pattern;
		const found = [];
		for (const root of roots) {
			found.push(...await findFiles(root, hasBase ? include.pattern : include, {
				exclude: without || undefined,
				most: (most ?? Infinity) - found.length,
				signal: stop.signal,
			}));
		}
		return found.map((path) => Uri.file(path));
	}

	watch(pattern, ignoresCreated, ignoresChanged, ignoresDeleted) {
		const base = typeof pattern === 'string' ? undefined : pattern.baseUri?.fsPath ?? pattern.base;
		const { roots } = this.#session;
		const isInside = !base || roots.some((root) => base === root || base.startsWith(`${root}/`));
		const events = { created: new EventEmitter(), changed: new EventEmitter(), deleted: new EventEmitter() };
		const ignored = { created: ignoresCreated, changed: ignoresChanged, deleted: ignoresDeleted };
		const ends = (isInside ? roots : [base]).map((root) => {
			const watcher = this.#watchers.get(root) ?? new Watcher(root);
			this.#watchers.set(root, watcher);
			return watcher.listen((kind, path) => {
				if (!ignored[kind] && matchesGlob(pattern, path, roots)) events[kind].fire(Uri.file(path));
			});
		});
		return Object.assign(new Disposable(() => {
			for (const end of ends) end();
			for (const event of Object.values(events)) event.dispose();
		}), {
			ignoreCreateEvents: !!ignoresCreated,
			ignoreChangeEvents: !!ignoresChanged,
			ignoreDeleteEvents: !!ignoresDeleted,
			onDidCreate: events.created.event,
			onDidChange: events.changed.event,
			onDidDelete: events.deleted.event,
		});
	}

	/** Text goes through the app, which may have unsaved text. New files are made here. */
	async apply(edit) {
		if (edit.steps.some(({ operation }) => operation === 'delete')) return false;
		for (const { operation, uri, to: target, options = {} } of edit.steps) {
			if (!operation) continue;
			const place = target ?? uri;
			if (existsSync(place.fsPath) && !options.overwrite) {
				if (options.ignoreIfExists) continue;
				return false;
			}
			if (operation === 'create') await fileSystem.writeFile(uri, options.contents ?? new Uint8Array());
			else await fileSystem.rename(uri, target, { overwrite: true });
		}
		const text = to.workspaceEdit({ steps: edit.steps.filter(({ operation }) => !operation), entries: () => edit.entries() });
		if (!text.documentChanges.length) return true;
		const answer = await this.#session.wire.request('workspace/applyEdit', { edit: text });
		return !!answer?.applied;
	}
}
