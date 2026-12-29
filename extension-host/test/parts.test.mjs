import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { Settings } from '../src/config.mjs';
import { Documents } from '../src/documents.mjs';
import { findFiles, globToRegExp, matchesGlob } from '../src/glob.mjs';
import { Range, Uri } from '../src/types.mjs';
import { holds } from '../src/when.mjs';
import { files } from './app.mjs';

test('patterns match as in VS Code', () => {
	const fits = (pattern, path) => globToRegExp(pattern).test(path);
	assert.ok(fits('**/*.js', 'a.js'));
	assert.ok(fits('**/*.js', 'a/b/c.js'));
	assert.ok(!fits('*.js', 'a/b.js'));
	assert.ok(fits('*.{ts,tsx}', 'a.tsx'));
	assert.ok(!fits('*.{ts,tsx}', 'a.js'));
	assert.ok(fits('src/**', 'src/a/b'));
	assert.ok(fits('a?.txt', 'ab.txt'));
	assert.ok(fits('[ab].txt', 'b.txt'));
	assert.ok(!fits('a.txt', 'axtxt'));
	assert.ok(matchesGlob('**/*.json', '/p/x/package.json', ['/p']));
});

test('files are found without the unwanted ones', async () => {
	const folder = mkdtempSync(join(tmpdir(), 'lace-glob-'));
	try {
		files(folder, { 'a.js': '', 'b/c.js': '', 'b/d.txt': '', 'out/e.js': '' });
		const found = await findFiles(folder, '**/*.js', { exclude: 'out/**' });
		assert.deepEqual(found.sort(), [join(folder, 'a.js'), join(folder, 'b/c.js')]);
		assert.equal((await findFiles(folder, '**/*', { most: 1 })).length, 1);
	} finally {
		rmSync(folder, { recursive: true });
	}
});

test('when clauses are evaluated', () => {
	const context = { lang: 'rust', on: true, off: false, n: 3, list: ['a', 'b'] };
	const when = (clause) => holds(clause, (key) => context[key]);
	assert.ok(when(undefined));
	assert.ok(when('on && !off'));
	assert.ok(when("lang == rust || lang == 'go'"));
	assert.ok(when("lang === 'rust'"));
	assert.ok(!when('lang != rust'));
	assert.ok(when('lang =~ /^ru/'));
	assert.ok(when('n >= 3'));
	assert.ok(!when('unknown'));
	assert.ok(when('off || (on && lang == rust)'));
	assert.ok(!when('(off || on) && off'));
});

test('settings of the project win over the ones of the user', () => {
	const settings = new Settings(null);
	settings.declare({ configuration: { properties: { 'x.a': { type: 'number', default: 1 }, 'x.b': { type: 'boolean' }, 'x.o': { default: { p: 1, q: 1 } } } } });
	settings.take({ own: { 'x.a': 2, 'x.o': { q: 2 }, '[rust]': { 'x.a': 5 } }, project: { 'x.b': true } });
	const all = settings.configuration('x');
	assert.equal(all.get('a'), 2);
	assert.equal(all.a, 2);
	assert.equal(all.get('b'), true);
	assert.deepEqual(all.get('o'), { p: 1, q: 2 });
	assert.equal(all.get('none', 7), 7);
	assert.equal(all.has('none'), false);
	assert.equal(settings.configuration('x', { languageId: 'rust' }).get('a'), 5);
	const about = all.inspect('a');
	assert.equal(about.defaultValue, 1);
	assert.equal(about.globalValue, 2);
	assert.equal(about.workspaceValue, undefined);
});

test('only changed settings are reported, and a value cannot reach the prototype', () => {
	const settings = new Settings(null);
	settings.take({ own: { 'x.a': 1, 'x.b': 1 } });
	const affects = settings.take({ own: { 'x.a': 2, 'x.b': 1, '__proto__.bad': 1, 'constructor.prototype.bad': 1 } });
	assert.ok(affects('x'));
	assert.ok(affects('x.a'));
	assert.ok(!affects('x.b'));
	assert.equal({}.bad, undefined);
});

test('a document follows the changes of the app', () => {
	const documents = new Documents({ languageOf: () => 'plaintext' });
	const uri = 'file:///p/a.txt';
	const document = documents.open({ textDocument: { uri, languageId: 'plaintext', version: 1, text: 'one\ntwo 👍 x\n' }, uri, languageId: 'plaintext', version: 1, text: 'one\ntwo 👍 x\n' });
	assert.equal(document.lineCount, 3);
	assert.equal(document.lineAt(1).text, 'two 👍 x');
	documents.change({
		textDocument: { uri, version: 2 },
		contentChanges: [
			{ range: { start: { line: 1, character: 4 }, end: { line: 1, character: 6 } }, text: 'and\nmore' },
			{ range: { start: { line: 0, character: 0 }, end: { line: 1, character: 0 } }, text: '' },
		],
	});
	assert.equal(document.getText(), 'two and\nmore x\n');
	assert.equal(document.version, 2);
	assert.ok(document.isDirty);
	assert.equal(document.getText(new Range(0, 4, 1, 4)), 'and\nmore');
	assert.equal(document.offsetAt(document.positionAt(9)), 9);
	assert.deepEqual({ ...document.getWordRangeAtPosition(document.positionAt(5)).start }, { ...document.positionAt(4) });
	documents.save(uri);
	assert.ok(!document.isDirty);
	documents.close(uri);
	assert.ok(document.isClosed);
	assert.equal(documents.get(Uri.parse(uri)), undefined);
});
