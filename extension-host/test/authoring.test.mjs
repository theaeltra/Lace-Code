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

test('the guide lists what is supported now', () => {
	assert.equal(guide(), withList(guide()), 'run node tools/supported.mjs');
});
