import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { guide, withList } from '../tools/supported.mjs';

const CHECK = fileURLToPath(new URL('../src/check.mjs', import.meta.url));
const TEMPLATE = fileURLToPath(new URL('../../app/src/main/assets/extension/', import.meta.url));

function folders(t) {
	const folder = mkdtempSync(join(tmpdir(), 'lace-authoring-'));
	t.after(() => rmSync(folder, { recursive: true, force: true }));
	const [extension, project] = ['extension', 'project'].map((name) => join(folder, name));
	mkdirSync(extension);
	mkdirSync(project);
	return { extension, project };
}

const check = (...options) => spawnSync(process.execPath, [CHECK, ...options, '--wait', '2'], { encoding: 'utf8' });

test('the example works as it is', (t) => {
	const { extension, project } = folders(t);
	for (const name of readdirSync(TEMPLATE)) {
		const text = readFileSync(join(TEMPLATE, name), 'utf8').replaceAll('__NAME__', 'my-notes').replaceAll('__TITLE__', 'My Notes');
		writeFileSync(join(extension, name), text);
	}
	writeFileSync(join(project, 'a.js'), 'one\n// TODO: write more\n');
	const { status, stdout, stderr } = check(
		extension, '--project', project, '--open', 'a.js', '--run', 'my-notes.add', '--answer', 'rest a while',
	);
	assert.equal(status, 0, stdout + stderr);
	assert.match(stdout, /active +local\.my-notes/);
	assert.match(stdout, /command +my-notes\.refresh \(Refresh Notes\)/);
	assert.match(stdout, /status +1 notes/);
	assert.match(stdout, /- write more {2}a\.js:2/);
	assert.match(stdout, /edit .*TODO: rest a while/);
});

test('an extension that does not work is named', (t) => {
	const { extension } = folders(t);
	const manifest = { publisher: 'local', name: 'broken', version: '0.1.0', main: './main.js', activationEvents: ['*'] };
	writeFileSync(join(extension, 'package.json'), JSON.stringify({ ...manifest, main: './gone.js' }));
	assert.match(check(extension).stdout, /PROBLEM +the main file \.\/gone\.js does not exist/);
	writeFileSync(join(extension, 'package.json'), JSON.stringify(manifest));
	writeFileSync(join(extension, 'main.js'), 'exports.activate = () => { throw new Error("no luck"); };');
	const { status, stdout } = check(extension);
	assert.equal(status, 1);
	assert.match(stdout, /no luck/);
});

test('the examples of the guide work', (t) => {
	const { extension, project } = folders(t);
	const examples = [...guide().matchAll(/^```js\n([^]*?)^```$/gm)].map(([, code]) => code);
	assert.equal(examples.length, 5);
	const [setting, follow, problem, stamp, question] = examples;
	writeFileSync(join(extension, 'package.json'), JSON.stringify({
		publisher: 'local', name: 'my', version: '0.1.0', main: './main.js',
		contributes: {
			commands: [{ command: 'my.setLimit', title: 'Set Limit' }, { command: 'my.stamp', title: 'Stamp' }],
			configuration: { properties: { 'my.limit': { type: 'number', default: 100 } } },
			menus: { 'editor/context': [{ command: 'my.stamp' }] },
		},
	}));
	writeFileSync(join(extension, 'main.js'), `const vscode = require('vscode');
exports.activate = (context) => {
	const status = vscode.window.createStatusBarItem();
	const checkAll = () => console.log('limit', vscode.workspace.getConfiguration('my').get('limit'));
	${setting}${follow}${problem}${stamp}
	vscode.commands.registerCommand('my.ask', async () => { ${question} console.log('deleted'); });
};`);
	writeFileSync(join(project, 'a.md'), 'one  \ntwo\n');
	writeFileSync(join(project, 'b.txt'), 'three');
	const { status, stdout, stderr } = check(
		extension, '--project', project, '--open', 'a.md',
		'--run', 'my.setLimit', '--answer', '-5', '--answer', '80', '--run', 'my.ask', '--answer', 'Delete',
		'--menu', 'editor/context', '--answer', 'Stamp', '--type', '\nmore ', '--fix',
	);
	assert.equal(status, 0, stdout + stderr);
	assert.match(stdout, /Enter a number above 0\./);
	assert.match(stdout, /setting +my\.limit = 80 \(user\)/);
	assert.match(stdout, /limit 80/);
	assert.match(stdout, /deleted/);
	assert.match(stdout, /status +4 lines/);
	assert.match(stdout, /fixes +Remove the blanks/);
	assert.match(stdout, /problem +a\.md:4: Blanks at the end/);
	assert.doesNotMatch(stdout, /problem +a\.md:1:/);
	assert.equal(readFileSync(join(project, 'a.md'), 'utf8'), 'one  \ntwo\n', 'nothing is written');
	assert.doesNotMatch(check(extension, '--project', project, '--open', 'a.md', '--open', 'b.txt').stdout, /^status/m);
});

test('wrong options are explained', (t) => {
	const { extension } = folders(t);
	const manifest = { publisher: 'local', name: 'plain', version: '0.1.0', main: './main.js' };
	writeFileSync(join(extension, 'package.json'), JSON.stringify(manifest));
	writeFileSync(join(extension, 'main.js'), '');
	for (const options of [['--opne', 'a'], ['--with', '{}'], ['--open', 'gone.txt']]) {
		assert.equal(check(extension, ...options).status, 2, options.join(' '));
	}
});

test('the guide lists what is supported now', () => {
	assert.equal(guide(), withList(guide()), 'run node tools/supported.mjs');
});
