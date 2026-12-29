// JSON-RPC over a pair of streams, framed as the language server protocol does it.

export class RpcError extends Error {
	constructor(code, message) {
		super(message);
		this.code = code;
	}
}

export const UNKNOWN_METHOD = -32601;
export const FAILED = -32603;
export const CANCELLED = -32800;

export class Wire {
	#out;
	#next = 1;
	#waiting = new Map();
	#running = new Map();
	#buffer = Buffer.alloc(0);

	/** `requests` and `notifications` map a method to a function of its params. */
	constructor(input, output) {
		this.#out = output;
		this.requests = new Map();
		this.notifications = new Map();
		this.closed = new Promise((resolve) => {
			input.on('end', resolve);
			input.on('error', resolve);
		});
		input.on('data', (part) => this.#read(part));
	}

	notify(method, params) {
		this.#send({ jsonrpc: '2.0', method, params });
	}

	request(method, params) {
		const id = this.#next++;
		return new Promise((resolve, reject) => {
			this.#waiting.set(id, { resolve, reject });
			this.#send({ jsonrpc: '2.0', id, method, params });
		});
	}

	#send(message) {
		const body = Buffer.from(JSON.stringify(message));
		this.#out.write(Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`), body]));
	}

	#read(part) {
		this.#buffer = this.#buffer.length ? Buffer.concat([this.#buffer, part]) : part;
		for (;;) {
			const end = this.#buffer.indexOf('\r\n\r\n');
			if (end < 0) return;
			const size = Number(/content-length: *(\d+)/i.exec(this.#buffer.toString('latin1', 0, end))?.[1]);
			const from = end + 4;
			if (this.#buffer.length < from + size) return;
			const text = this.#buffer.toString('utf8', from, from + size);
			this.#buffer = this.#buffer.subarray(from + size);
			this.#receive(JSON.parse(text));
		}
	}

	async #receive(message) {
		if (message.method === undefined) {
			const waiting = this.#waiting.get(message.id);
			this.#waiting.delete(message.id);
			if (message.error) waiting?.reject(new RpcError(message.error.code, message.error.message));
			else waiting?.resolve(message.result ?? undefined);
			return;
		}
		if (message.id === undefined) {
			if (message.method === '$/cancelRequest') this.#running.get(message.params?.id)?.abort();
			else await this.notifications.get(message.method)?.(message.params ?? {});
			return;
		}
		const stop = new AbortController();
		this.#running.set(message.id, stop);
		const answer = { jsonrpc: '2.0', id: message.id };
		try {
			const run = this.requests.get(message.method);
			if (!run) throw new RpcError(UNKNOWN_METHOD, `unknown method ${message.method}`);
			answer.result = (await run(message.params ?? {}, stop.signal)) ?? null;
			if (stop.signal.aborted) throw new RpcError(CANCELLED, 'cancelled');
		} catch (error) {
			delete answer.result;
			answer.error = {
				code: stop.signal.aborted ? CANCELLED : (Number.isInteger(error?.code) ? error.code : FAILED),
				message: String(error?.message ?? error),
			};
		}
		this.#running.delete(message.id);
		this.#send(answer);
	}
}
