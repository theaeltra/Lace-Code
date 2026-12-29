// `when` clauses of menus and commands.
const TOKENS = /\s*(&&|\|\||===?|!==?|=~|<=|>=|<|>|!|\(|\)|'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"|\/(?:[^/\\]|\\.)+\/[a-z]*|[^\s&|=!<>()]+)/gy;

const cache = new Map();

/** Whether a clause holds. One that cannot be read does not hold. */
export function holds(clause, lookup) {
	if (!clause) return true;
	let test = cache.get(clause);
	if (!test) {
		try {
			test = parse(clause);
		} catch {
			test = () => false;
		}
		if (cache.size > 2000) cache.clear();
		cache.set(clause, test);
	}
	return Boolean(test(lookup));
}

function parse(clause) {
	const tokens = [];
	TOKENS.lastIndex = 0;
	while (TOKENS.lastIndex < clause.trimEnd().length) {
		const found = TOKENS.exec(clause);
		if (!found) throw new Error('unreadable');
		tokens.push(found[1]);
	}
	let at = 0;
	const next = (token) => tokens[at] === token && ++at > 0;

	const or = () => {
		const parts = [and()];
		while (next('||')) parts.push(and());
		return parts.length === 1 ? parts[0] : (lookup) => parts.some((part) => part(lookup));
	};
	const and = () => {
		const parts = [not()];
		while (next('&&')) parts.push(not());
		return parts.length === 1 ? parts[0] : (lookup) => parts.every((part) => part(lookup));
	};
	const not = () => {
		if (next('!')) {
			const inner = not();
			return (lookup) => !inner(lookup);
		}
		if (next('(')) {
			const inner = or();
			if (!next(')')) throw new Error('unclosed');
			return inner;
		}
		return compare();
	};
	const compare = () => {
		const key = tokens[at++];
		if (key === undefined || /^[&|=!<>)]/.test(key)) throw new Error('no key');
		if (key === 'true') return () => true;
		if (key === 'false') return () => false;
		const operator = tokens[at];
		if (['==', '===', '!=', '!=='].includes(operator)) {
			at++;
			const value = unquote(tokens[at++]);
			const isEqual = operator[0] === '=';
			return (lookup) => same(lookup(key), value) === isEqual;
		}
		if (operator === '=~') {
			at++;
			const [, source, flags] = /^\/(.*)\/([a-z]*)$/s.exec(tokens[at++]);
			const regex = new RegExp(source, flags.replace('g', ''));
			return (lookup) => regex.test(String(lookup(key) ?? ''));
		}
		if (['<', '<=', '>', '>='].includes(operator)) {
			at++;
			const value = Number(unquote(tokens[at++]));
			return (lookup) => {
				const own = Number(lookup(key));
				return { '<': own < value, '<=': own <= value, '>': own > value, '>=': own >= value }[operator];
			};
		}
		if (operator === 'in' || (operator === 'not' && tokens[at + 1] === 'in')) {
			const isIn = operator === 'in';
			at += isIn ? 1 : 2;
			const list = tokens[at++];
			return (lookup) => {
				const values = lookup(list);
				const own = lookup(key);
				const has = Array.isArray(values) ? values.includes(own) : Boolean(values && typeof values === 'object' && own in values);
				return has === isIn;
			};
		}
		return (lookup) => Boolean(lookup(key));
	};

	const test = or();
	if (at !== tokens.length) throw new Error('trailing text');
	return test;
}

function unquote(token) {
	if (token === undefined) throw new Error('no value');
	return /^['"]/.test(token) ? token.slice(1, -1).replace(/\\(.)/g, '$1') : token;
}

function same(own, value) {
	if (value === 'true') return own === true || own === 'true';
	if (value === 'false') return own === false || own === 'false' || own === undefined;
	return String(own ?? '') === value;
}
