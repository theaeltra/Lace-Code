// Settings: what extensions declare, what the user set, what the project sets.
const isTree = (value) => typeof value === 'object' && value !== null && !Array.isArray(value);
const FORBIDDEN = new Set(['__proto__', 'constructor', 'prototype']);

function put(tree, key, value) {
	const parts = key.split('.');
	if (parts.some((part) => FORBIDDEN.has(part))) return;
	let node = tree;
	for (const part of parts.slice(0, -1)) {
		if (!isTree(node[part])) node[part] = {};
		node = node[part];
	}
	const last = parts.at(-1);
	node[last] = isTree(value) && isTree(node[last]) ? merge(node[last], value) : structuredClone(value);
}

function merge(below, above) {
	const result = { ...below };
	for (const [key, value] of Object.entries(above)) {
		if (FORBIDDEN.has(key)) continue;
		result[key] = isTree(value) && isTree(result[key]) ? merge(result[key], value) : structuredClone(value);
	}
	return result;
}

function find(tree, key) {
	if (!key) return tree;
	let node = tree;
	for (const part of key.split('.')) {
		if (!isTree(node) || !Object.hasOwn(node, part)) return undefined;
		node = node[part];
	}
	return node;
}

/** One source of settings, with a part for each `[language]`. */
class Layer {
	tree = {};
	languages = new Map();

	constructor(settings = {}) { this.add(settings); }

	add(settings) {
		for (const [key, value] of Object.entries(settings ?? {})) {
			if (!key.startsWith('[')) {
				put(this.tree, key, value);
			} else if (isTree(value)) {
				for (const [, language] of key.matchAll(/\[([^\]]+)\]/g)) {
					const tree = this.languages.get(language) ?? {};
					for (const [name, own] of Object.entries(value)) put(tree, name, own);
					this.languages.set(language, tree);
				}
			}
		}
	}
}

export class Settings {
	#usual = new Layer();
	#own = new Layer();
	#project = new Layer();
	#merged = new Map();
	#change;

	/** [change] stores a setting of the user or the project in the app. */
	constructor(change) { this.#change = change; }

	/** The defaults of an extension's manifest. */
	declare(contributes) {
		for (const part of [contributes?.configuration ?? []].flat()) {
			for (const [key, setting] of Object.entries(part?.properties ?? {})) {
				put(this.#usual.tree, key, 'default' in setting ? setting.default : usual(setting.type));
			}
		}
		this.#usual.add(contributes?.configurationDefaults);
		this.#merged.clear();
	}

	/** Returns a test for the settings that changed. */
	take({ own, project }) {
		const before = new Settings(null);
		before.#usual = this.#usual;
		before.#own = this.#own;
		before.#project = this.#project;
		this.#own = new Layer(own);
		this.#project = new Layer(project);
		this.#merged.clear();
		return (section, scope) => {
			const language = languageOf(scope);
			const languages = language ? [language] : [undefined, ...this.#own.languages.keys(), ...this.#project.languages.keys(), ...before.#own.languages.keys()];
			return languages.some((it) => JSON.stringify(find(before.#all(it), section)) !== JSON.stringify(find(this.#all(it), section)));
		};
	}

	#all(language) {
		let all = this.#merged.get(language);
		if (!all) {
			const layers = [this.#usual, this.#own, this.#project];
			all = layers.reduce((below, layer) => merge(below, layer.tree), {});
			if (language) all = layers.reduce((below, layer) => merge(below, layer.languages.get(language) ?? {}), all);
			this.#merged.set(language, all);
		}
		return all;
	}

	value(key, language) { return find(this.#all(language), key); }

	configuration(section, scope) {
		const settings = this;
		const language = languageOf(scope);
		const full = (key) => (section ? (key ? `${section}.${key}` : section) : key);
		const copy = (value) => (typeof value === 'object' && value !== null ? structuredClone(value) : value);
		const configuration = {
			get(key, otherwise) {
				const value = copy(find(settings.#all(language), full(key)));
				return value === undefined ? otherwise : value;
			},
			has: (key) => find(settings.#all(language), full(key)) !== undefined,
			inspect(key) {
				const name = full(key);
				const read = (layer) => copy(find(layer.tree, name));
				const readLanguage = (layer) => (language ? copy(find(layer.languages.get(language) ?? {}, name)) : undefined);
				const layers = [settings.#usual, settings.#own, settings.#project];
				return {
					key: name,
					defaultValue: read(settings.#usual),
					globalValue: read(settings.#own),
					workspaceValue: read(settings.#project),
					workspaceFolderValue: undefined,
					defaultLanguageValue: readLanguage(settings.#usual),
					globalLanguageValue: readLanguage(settings.#own),
					workspaceLanguageValue: readLanguage(settings.#project),
					workspaceFolderLanguageValue: undefined,
					languageIds: [...new Set(layers.flatMap((layer) => [...layer.languages].filter(([, tree]) => find(tree, name) !== undefined).map(([id]) => id)))],
				};
			},
			async update(key, value, target, isForLanguage) {
				const isOwn = target === true || target === 1;
				await settings.#change({
					key: full(key),
					value: value === undefined ? null : value,
					isRemoved: value === undefined,
					target: isOwn ? 'user' : 'project',
					language: isForLanguage && language ? language : null,
				});
			},
		};
		const tree = find(this.#all(language), section);
		if (isTree(tree)) {
			for (const [key, value] of Object.entries(tree)) {
				if (!(key in configuration)) Object.defineProperty(configuration, key, { value: copy(value), enumerable: true });
			}
		}
		return Object.freeze(configuration);
	}
}

const languageOf = (scope) => (scope && typeof scope === 'object' ? scope.languageId : undefined);

function usual(type) {
	switch (Array.isArray(type) ? type[0] : type) {
		case 'boolean': return false;
		case 'integer':
		case 'number': return 0;
		case 'string': return '';
		case 'array': return [];
		case 'object': return {};
		default: return null;
	}
}
