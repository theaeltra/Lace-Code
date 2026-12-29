// Loads the program of an extension, and gives it its own `vscode` module.
import Module, { createRequire, registerHooks } from 'node:module';
import { existsSync, realpathSync, statSync } from 'node:fs';
import { extname, join, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const SCHEME = 'lace-vscode:';

export class Loader {
	/** By the real folder of an extension. */
	#apis = new Map();

	constructor() {
		const own = this;
		const load = Module._load;
		Module._load = function (request, parent, ...rest) {
			if (request === 'vscode') return own.#apiFor(parent?.filename);
			return load.call(this, request, parent, ...rest);
		};
		registerHooks({
			resolve(specifier, context, next) {
				if (specifier !== 'vscode') return next(specifier, context);
				const path = context.parentURL?.startsWith('file:') ? fileURLToPath(context.parentURL) : undefined;
				return { url: SCHEME + encodeURIComponent(own.#folderOf(path)), format: 'module', shortCircuit: true };
			},
			load(url, context, next) {
				if (!url.startsWith(SCHEME)) return next(url, context);
				const folder = decodeURIComponent(url.slice(SCHEME.length));
				const names = Object.keys(own.#apis.get(folder)).filter((name) => name !== 'default');
				return { format: 'module', shortCircuit: true, source: source(folder, names) };
			},
		});
		globalThis[Symbol.for('lace.vscode')] = (folder) => own.#apis.get(folder);
	}

	add(folder, api) { this.#apis.set(realpathSync(folder), api); }

	#folderOf(path) {
		for (const folder of this.#apis.keys()) {
			if (path?.startsWith(folder + sep)) return folder;
		}
		throw new Error('Cannot find module \'vscode\'');
	}

	#apiFor(path) { return this.#apis.get(this.#folderOf(path)); }

	async load(folder, manifest) {
		const main = resolveMain(realpathSync(folder), manifest.main);
		const isModule = extname(main) === '.mjs' || (extname(main) !== '.cjs' && manifest.type === 'module');
		if (!isModule) return createRequire(main)(main);
		const loaded = await import(pathToFileURL(main).href);
		return loaded.activate ? loaded : (loaded.default ?? loaded);
	}
}

function source(folder, names) {
	return `const api = globalThis[Symbol.for('lace.vscode')](${JSON.stringify(folder)});
export default api;
${names.map((name, index) => `const v${index} = api[${JSON.stringify(name)}];\nexport { v${index} as ${name} };`).join('\n')}
`;
}

function resolveMain(folder, main) {
	const path = join(folder, main);
	if (path !== folder && !path.startsWith(folder + sep)) throw new Error(`${main} is outside the extension`);
	for (const candidate of [path, `${path}.js`, `${path}.cjs`, `${path}.mjs`, join(path, 'index.js')]) {
		if (existsSync(candidate) && statSync(candidate).isFile()) return candidate;
	}
	throw new Error(`${main} does not exist`);
}
