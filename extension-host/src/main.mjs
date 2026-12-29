// Runs VS Code extensions for Lace Code. Speaks the language server protocol on stdin and stdout.
import { Console } from 'node:console';
import { Writable } from 'node:stream';
import { fileURLToPath } from 'node:url';
import { Session } from './session.mjs';
import { Wire } from './wire.mjs';

const write = process.stdout.write.bind(process.stdout);
const exit = process.exit.bind(process);
let session;

// Stdout belongs to the protocol. What extensions print goes to an output.
const early = [];
const print = (text) => {
	if (session) session.print(text, callers());
	else early.push(text);
};
/** Where the text comes from. Console alone takes more than the usual ten lines. */
const callers = () => {
	const usual = Error.stackTraceLimit;
	Error.stackTraceLimit = 40;
	const { stack } = new Error();
	Error.stackTraceLimit = usual;
	return String(stack);
};
const printer = new Writable({
	decodeStrings: false,
	write(part, _, done) {
		print(String(part));
		done();
	},
});
globalThis.console = new Console(printer, printer);
process.stdout.write = (part, encoding, done) => {
	print(String(part));
	(typeof encoding === 'function' ? encoding : done)?.();
	return true;
};
process.exit = (code) => { print(`An extension asked to end the process (${code ?? 0})\n`); };
const report = (error) => (session ? session.report(undefined, error) : early.push(String(error?.stack ?? error)));
process.on('uncaughtException', report);
process.on('unhandledRejection', report);

const wire = new Wire(process.stdin, { write });

wire.requests.set('initialize', ({ rootUri, initializationOptions = {} }) => {
	session = new Session(wire, { ...initializationOptions, roots: rootUri ? [fileURLToPath(rootUri)] : [] });
	for (const text of early) session.output.append(text);
	return {
		capabilities: {
			textDocumentSync: { openClose: true, change: 2, willSaveWaitUntil: true, save: true },
			executeCommandProvider: { commands: [] },
		},
		serverInfo: { name: 'Lace Code extensions' },
	};
});
wire.notifications.set('initialized', () => session.start());
wire.requests.set('shutdown', async () => { await session?.stop(); });
wire.notifications.set('exit', () => exit(0));
wire.closed.then(async () => {
	await session?.stop();
	exit(0);
});
