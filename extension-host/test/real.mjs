// Tries real extensions: `node test/real.mjs <folder with unpacked extensions>`.
// Needs the packages of Prettier, ESLint, and Git Blame, and a project for ESLint in LACE_ESLINT.
import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { App } from './app.mjs';

const [packages] = process.argv.slice(2);
const place = (name) => join(packages, name, 'extension');

const app = new App({ 'a.js': 'const a = {b:1,\n c:2}\n', '.prettierrc': '{"singleQuote": true}' });
const git = (...values) => execFileSync('git', values, { cwd: app.project, stdio: 'pipe' });
git('init', '-q');
git('-c', 'user.name=Ada', '-c', 'user.email=a@b.c', 'add', '-A');
git('-c', 'user.name=Ada', '-c', 'user.email=a@b.c', 'commit', '-qm', 'First version');
const begin = performance.now();
const time = () => `${Math.round(performance.now() - begin)} ms`;
await app.start(['esbenp.prettier-vscode', 'dbaeumer.vscode-eslint', 'waderyan.gitblame'].map(place));
try {
	app.open('a.js', 'javascript', 'const a = {b:1,\n c:"2"}\n');
	const { extensions } = await app.until('lace/extensions', ({ extensions: all }) => all.every(({ state }) => state === 'active' || state === 'failed'), 60_000);
	console.log(time(), extensions);
	const { formatters } = await app.until('lace/abilities', (it) => it.formatters.length > 0);
	console.log(time(), formatters);
	console.log(await app.wire.request('textDocument/formatting', { textDocument: { uri: app.uri('a.js') }, options: { tabSize: 4, insertSpaces: true } }));
	console.log(time(), await app.until('lace/status', ({ items }) => items.length > 0).catch((error) => error.message));
	console.log(await app.until('lace/commands'));
} catch (error) {
	console.log(error);
} finally {
	for (const name of (app.told.findLast(([it]) => it === 'lace/outputs')?.[1].names ?? [])) console.log(`--- ${name}\n${(await app.output(name)).slice(0, 3000)}`);
	await app.stop();
}
