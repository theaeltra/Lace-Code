// Tries the real ESLint extension: node test/eslint.mjs <folder of the extension> <project with eslint>
import { symlinkSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { App } from './app.mjs';

const [, , extension, project] = process.argv;
const app = new App({
	'a.js': 'let a = 1\n',
	'package.json': '{"type":"module"}',
	'eslint.config.js': readFileSync(join(project, 'eslint.config.js'), 'utf8'),
});
symlinkSync(join(project, 'node_modules'), join(app.project, 'node_modules'));
const answers = {
	'workspace/applyEdit': (params) => {
		console.log('EDIT', JSON.stringify(params));
		return { applied: true };
	},
};
const started = Date.now();
await app.start([extension], {}, answers);
try {
	app.open('a.js', 'javascript', 'let a = 1\n');
	await app.active('dbaeumer.vscode-eslint');
	console.log('active', Date.now() - started);
	const { diagnostics } = await app.until('textDocument/publishDiagnostics', (it) => it.diagnostics.length > 0, 60_000);
	console.log('diagnostics', Date.now() - started, JSON.stringify(diagnostics, null, 1));
	const range = diagnostics[0].range;
	const textDocument = { uri: app.uri('a.js') };
	console.log('fixes', JSON.stringify(await app.wire.request('textDocument/codeAction', { textDocument, range, context: { diagnostics } }), null, 1));
	console.log('fix all', JSON.stringify(await app.wire.request('textDocument/codeAction', {
		textDocument,
		range: { start: { line: 0, character: 0 }, end: { line: 1, character: 0 } },
		context: { diagnostics: [], only: ['source.fixAll'] },
	}), null, 1));
} catch (error) {
	console.log('FAILED', error);
} finally {
	for (const { extensions } of app.told.filter(([method]) => method === 'lace/extensions').map(([, params]) => params)) console.log(JSON.stringify(extensions));
	const names = app.told.findLast(([method]) => method === 'lace/outputs')?.[1].names ?? [];
	for (const name of names) console.log('---', name, '\n', await app.output(name));
	await app.stop();
}
