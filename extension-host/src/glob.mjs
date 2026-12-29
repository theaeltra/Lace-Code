// Glob patterns as VS Code writes them: *, **, ?, {a,b}, [a-z], [!a-z].
import { opendir } from 'node:fs/promises';
import { join } from 'node:path';

const cache = new Map();

export function globToRegExp(pattern) {
	let regex = cache.get(pattern);
	if (!regex) {
		regex = new RegExp(`^${translate(pattern)}$`);
		if (cache.size > 500) cache.clear();
		cache.set(pattern, regex);
	}
	return regex;
}

function translate(pattern) {
	let out = '';
	let depth = 0;
	for (let i = 0; i < pattern.length; i++) {
		const c = pattern[i];
		if (c === '*') {
			if (pattern[i + 1] === '*') {
				const starts = i === 0 || '/{,'.includes(pattern[i - 1]);
				i++;
				if (starts && pattern[i + 1] === '/') {
					i++;
					out += '(?:[^/]+/)*';
				} else {
					out += '.*';
				}
			} else {
				out += '[^/]*';
			}
		} else if (c === '?') {
			out += '[^/]';
		} else if (c === '{' && pattern.indexOf('}', i) > 0) {
			depth++;
			out += '(?:';
		} else if (c === '}' && depth) {
			depth--;
			out += ')';
		} else if (c === ',' && depth) {
			out += '|';
		} else if (c === '[' && pattern.indexOf(']', i + 2) > 0) {
			const end = pattern.indexOf(']', i + 2);
			const inside = pattern.slice(i + 1, end).replace(/\\/g, '\\\\').replace(/^[!^]/, '^');
			out += `[${inside}]`;
			i = end;
		} else {
			out += c.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&');
		}
	}
	return out + ')'.repeat(depth);
}

/** Whether an absolute path matches. A pattern without a folder part names only the file. */
export function matchesGlob(pattern, path, roots = []) {
	if (typeof pattern !== 'string') {
		const base = pattern.baseUri?.fsPath ?? pattern.base;
		if (path !== base && !path.startsWith(`${base}/`)) return false;
		return globToRegExp(pattern.pattern).test(path.slice(base.length + 1));
	}
	const regex = globToRegExp(pattern);
	if (regex.test(path)) return true;
	return roots.some((root) => path.startsWith(`${root}/`) && regex.test(path.slice(root.length + 1)));
}

const SKIPPED = new Set(['node_modules', '.git', '.hg', '.svn', 'bower_components']);

/** Files below [root] that match, the shallow ones first. */
export async function findFiles(root, include, { exclude, most = Infinity, all = false, signal, folders = 20_000 } = {}) {
	const wanted = globToRegExp(include);
	const unwanted = exclude ? globToRegExp(exclude) : null;
	const found = [];
	const queue = [''];
	for (let index = 0; index < queue.length && index < folders; index++) {
		if (signal?.aborted) break;
		let folder;
		try {
			folder = await opendir(join(root, queue[index]));
		} catch {
			continue;
		}
		try {
			for await (const entry of folder) {
				const path = queue[index] ? `${queue[index]}/${entry.name}` : entry.name;
				if (unwanted?.test(path)) continue;
				if (entry.isDirectory()) {
					if ((all || !SKIPPED.has(entry.name)) && !unwanted?.test(`${path}/`)) queue.push(path);
				} else if (wanted.test(path)) {
					found.push(join(root, path));
					if (found.length >= most) return found;
				}
			}
		} catch {
			// The folder went away meanwhile.
		}
	}
	return found;
}
