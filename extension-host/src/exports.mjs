// Everything of the `vscode` API that is a class or an enum, by name.
import { classes as known, enums } from './names.mjs';
import { classes as made } from './types.mjs';

export const types = { ...enums, ...made };
for (const name of known) {
	types[name] ??= {
		[name]: class {
			constructor() {
				throw new Error(`vscode.${name} is not supported by Lace Code`);
			}
		},
	}[name];
}

export const {
	CodeActionKind, Diagnostic, DiagnosticRelatedInformation, Location, MarkdownString, Position, Range, SnippetString, Uri,
} = types;
