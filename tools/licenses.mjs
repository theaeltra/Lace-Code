// Collects the licenses of the Rust packages that end up in the app.
//
//   node tools/licenses.mjs          writes app/src/main/assets/licenses/RustPackages.txt
//   node tools/licenses.mjs --check  fails when a package is missing there

import { execFileSync } from 'node:child_process';
import { readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const target = join(root, 'app/src/main/assets/licenses/RustPackages.txt');
const platform = 'aarch64-linux-android';
const cargo = (...args) =>
	execFileSync('cargo', args, { cwd: root, encoding: 'utf8', maxBuffer: 1 << 28, stdio: ['ignore', 'pipe', 'inherit'] });

const used = new Set(
	cargo('tree', '--locked', '-e', 'normal', '--target', platform, '-p', 'lace-host', '-p', 'lace-jni', '--prefix', 'none')
		.split('\n')
		.map((line) => /^(\S+) v(\S+)/.exec(line))
		.filter(Boolean)
		.map(([, name, version]) => `${name} ${version}`),
);
const packages = JSON.parse(cargo('metadata', '--format-version', '1', '--locked', '--filter-platform', platform))
	.packages.filter((it) => it.source && used.has(`${it.name} ${it.version}`))
	.sort((a, b) => a.name.localeCompare(b.name) || a.version.localeCompare(b.version));

if (process.argv.includes('--check')) {
	const listed = new Set(readFileSync(target, 'utf8').split('\n').map((line) => line.split(' | ')[0]));
	const missing = packages.map((it) => `${it.name} ${it.version}`).filter((it) => !listed.has(it));
	if (missing.length > 0) {
		console.error(`Not in RustPackages.txt: ${missing.join(', ')}\nRun node tools/licenses.mjs`);
		process.exit(1);
	}
	process.exit(0);
}

const texts = new Map();
const without = [];
for (const it of packages) {
	const folder = dirname(it.manifest_path);
	const name = `${it.name} ${it.version}`;
	let files = readdirSync(folder, { withFileTypes: true })
		.filter((file) => file.isFile() && /^(licen[cs]e|copying|copyright|notice|unlicense)/i.test(file.name))
		.map((file) => file.name);
	if (it.license_file && !files.includes(it.license_file)) files.push(it.license_file);
	// Where the user may choose, the MIT License is the one that applies here.
	const mit = files.filter((file) => /mit/i.test(file));
	if (mit.length > 0 && /MIT/.test(it.license ?? '') && !/AND/.test(it.license)) {
		files = files.filter((file) => /mit|notice|copyright/i.test(file));
	}
	if (files.length === 0) without.push(it);
	for (const file of files) {
		const text = readFileSync(join(folder, file), 'utf8').replace(/\r/g, '').replace(/[ \t]+$/gm, '').trim();
		const key = text.replace(/\s+/g, ' ').toLowerCase();
		const entry = texts.get(key) ?? { text, names: new Set() };
		entry.names.add(name);
		texts.set(key, entry);
	}
}

const line = '-'.repeat(60);
const parts = [
	'Rust packages in Lace Code',
	'Made by tools/licenses.mjs. Name and version, license, source.',
	packages.map((it) => [`${it.name} ${it.version}`, it.license ?? 'see its text', it.repository ?? ''].join(' | ')).join('\n'),
];
if (without.length > 0) {
	parts.push(
		`These packages bring no license text of their own. The license named above applies, see their source:\n${without
			.map((it) => `${it.name} ${it.version}, by ${it.authors.join(', ') || 'its authors'}`)
			.join('\n')}`,
	);
}
for (const { text, names } of texts.values()) parts.push(`${line}\n${[...names].join(', ')}\n${line}`, text);
writeFileSync(target, `${parts.join('\n\n')}\n`);
console.log(`${packages.length} packages, ${texts.size} texts, ${without.length} without a text`);
