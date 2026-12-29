// Lists what extensions can use, taken from the code itself, and writes it into the guide.
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { createApi } from '../src/api.mjs';
import { types } from '../src/exports.mjs';
import { namespaces } from '../src/names.mjs';

const GUIDE = new URL('../../app/src/main/assets/extension/GUIDE.md', import.meta.url);
const START = '<!-- supported -->\n';
const END = '<!-- /supported -->';
/** There so that extensions load, but without a function. */
const EMPTY = new Set([
	'tasks', 'scm', 'debug', 'window.visibleNotebookEditors', 'workspace.notebookDocuments', 'workspace.updateWorkspaceFolders',
	'languages.createLanguageStatusItem', 'env.createTelemetryLogger',
]);

/** Those of parts that are not supported. */
const UNUSED_ENUMS = /^(Task|Shell|Timeline|Notebook|Debug|Comment|TestRun|Chat|LanguageModel|LanguageStatus|EnvironmentVariable|TerminalShell)/;

export function supported() {
	const anything = new Proxy(() => {}, { get: (_, key) => (key === Symbol.toPrimitive ? () => '' : anything) });
	const api = createApi(anything, anything);
	const lines = [];
	for (const name of Object.keys(namespaces)) {
		if (EMPTY.has(name)) continue;
		const members = Object.entries(api[name])
			.filter(([member, value]) => value !== undefined && !EMPTY.has(`${name}.${member}`))
			.filter(([, value]) => typeof value !== 'function' || value === anything ||
				(!String(value).includes('missing(full)') && String(value) !== '() => new Disposable(() => {})'))
			.map(([member]) => `\`${member}\``);
		if (members.length) lines.push(`- **${name}:** ${members.sort().join(', ')}`);
	}
	const classes = Object.entries(types)
		.filter(([, value]) => typeof value === 'function' && !String(value).includes('is not supported by Lace Code'))
		.map(([name]) => `\`${name}\``);
	lines.push(`- **Classes:** ${classes.sort().join(', ')}`);
	const enums = Object.entries(types)
		.filter(([name, value]) => typeof value !== 'function' && !UNUSED_ENUMS.test(name))
		.map(([name]) => `\`${name}\``);
	lines.push(`- **Enums:** ${enums.sort().join(', ')}`);
	return `${lines.join('\n')}\n`;
}

export const guide = () => readFileSync(GUIDE, 'utf8');
export function withList(text) {
	const start = text.indexOf(START) + START.length;
	return text.slice(0, start) + supported() + text.slice(text.indexOf(END));
}

if (process.argv[1] === fileURLToPath(import.meta.url)) writeFileSync(GUIDE, withList(guide()));
