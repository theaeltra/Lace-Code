// Reads the type definitions of the VS Code API and writes the names in it to src/names.mjs.
// Usage: node tools/names.mjs <folder of @types/vscode>
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const folder = process.argv[2];
const { version } = JSON.parse(readFileSync(join(folder, 'package.json'), 'utf8'));
const lines = readFileSync(join(folder, 'index.d.ts'), 'utf8').split(/\r?\n/);

const namespaces = {};
const enums = {};
const classes = [];
let space = null;
let list = null;
let next = 0;

for (const line of lines) {
	const top = /^\texport (?:abstract )?(namespace|enum|class) (\w+)/.exec(line);
	if (top) {
		const [, kind, name] = top;
		space = kind === 'namespace' ? (namespaces[name] ??= {}) : null;
		list = kind === 'enum' ? (enums[name] = {}) : null;
		next = 0;
		if (kind === 'class') classes.push(name);
		continue;
	}
	if (/^\t\}/.test(line)) {
		space = null;
		list = null;
	}
	if (space) {
		const member = /^\t\texport (const|let|function) (\w+)/.exec(line);
		if (member) space[member[2]] = member[1] === 'function' ? 'function' : 'value';
	}
	if (list) {
		const value = /^\t\t(\w+)(?: = (-?\d+|'[^']*'|"[^"]*"|\d+ << \d+))?,?\s*$/.exec(line);
		if (value) {
			const given = value[2];
			if (given === undefined) list[value[1]] = next;
			else if (/^['"]/.test(given)) list[value[1]] = given.slice(1, -1);
			else if (given.includes('<<')) {
				const [number, by] = given.split('<<').map(Number);
				list[value[1]] = number << by;
			} else list[value[1]] = Number(given);
			if (typeof list[value[1]] === 'number') next = list[value[1]] + 1;
		}
	}
}

const text = `// Made by tools/names.mjs from @types/vscode ${version}
// (MIT License, Copyright (c) Microsoft Corporation). Do not edit.
export const version = '${version}';
export const namespaces = ${JSON.stringify(namespaces, null, '\t')};
export const enums = ${JSON.stringify(enums, null, '\t')};
export const classes = ${JSON.stringify(classes, null, '\t')};
`;
writeFileSync(new URL('../src/names.mjs', import.meta.url), text);
