// Between the objects of the `vscode` API and those of the Language Server Protocol.
import {
	CodeActionKind, Diagnostic, DiagnosticRelatedInformation, Location, MarkdownString, Position, Range, SnippetString, Uri,
} from './exports.mjs';

export const position = ({ line, character }) => ({ line, character });
export const range = ({ start, end }) => ({ start: position(start), end: position(end) });
export const toPosition = ({ line, character }) => new Position(line, character);
export const toRange = ({ start, end }) => new Range(start.line, start.character, end.line, end.character);

export const textEdit = (edit) => ({ range: range(edit.range), newText: edit.newText ?? withoutStops(edit.snippet) });

/** The text of a snippet with the usual values in its places. */
function withoutStops(snippet) {
	return snippet.value
		.replace(/\$\{\d+\|([^,|]*)[^}]*\}/g, '$1')
		.replace(/\$\{\d+:([^{}]*)\}/g, '$1')
		.replace(/\$\d+|\$\{\d+\}/g, '')
		.replace(/\\([$}\\])/g, '$1');
}

export function markdown(value) {
	if (value === undefined || value === null) return undefined;
	if (typeof value === 'string') return { kind: 'markdown', value };
	if (value instanceof MarkdownString || value.value !== undefined && value.language === undefined) {
		return { kind: 'markdown', value: value.value };
	}
	return { kind: 'markdown', value: `\`\`\`${value.language}\n${value.value}\n\`\`\`` };
}

export function diagnostic(from) {
	const code = typeof from.code === 'object' && from.code ? from.code : { value: from.code };
	return {
		range: range(from.range),
		message: from.message,
		severity: (from.severity ?? 0) + 1,
		source: from.source,
		code: code.value,
		codeDescription: code.target ? { href: code.target.toString() } : undefined,
		tags: from.tags?.length ? [...from.tags] : undefined,
		relatedInformation: from.relatedInformation?.map((item) => ({ location: location(item.location), message: item.message })),
	};
}

export function toDiagnostic(from) {
	const made = new Diagnostic(toRange(from.range), from.message, (from.severity ?? 1) - 1);
	made.source = from.source;
	made.code = from.codeDescription ? { value: from.code, target: Uri.parse(from.codeDescription.href) } : from.code;
	made.tags = from.tags;
	made.relatedInformation = from.relatedInformation?.map((item) =>
		new DiagnosticRelatedInformation(new Location(Uri.parse(item.location.uri), toRange(item.location.range)), item.message));
	return made;
}

/** A `Location` or a `LocationLink`. */
export function location(from) {
	if (from.targetUri) return { uri: from.targetUri.toString(), range: range(from.targetSelectionRange ?? from.targetRange) };
	return { uri: from.uri.toString(), range: range(from.range) };
}

export function workspaceEdit(edit) {
	return {
		documentChanges: edit.entries().map(([uri, edits]) => ({
			textDocument: { uri: uri.toString(), version: null },
			edits: edits.map(textEdit),
		})),
	};
}

export function completionItem(item, command) {
	const label = typeof item.label === 'string' ? { label: item.label } : item.label;
	const insert = item.textEdit?.newText ?? item.insertText ?? label.label;
	const isSnippet = insert instanceof SnippetString;
	const text = isSnippet ? insert.value : insert;
	const place = item.textEdit?.range ?? item.range;
	const replaced = place?.replacing ?? place;
	return {
		label: label.label,
		labelDetails: label.detail || label.description ? { detail: label.detail, description: label.description } : undefined,
		kind: item.kind === undefined ? undefined : item.kind + 1,
		tags: item.tags?.length ? [...item.tags] : undefined,
		detail: item.detail,
		documentation: markdown(item.documentation),
		preselect: item.preselect,
		sortText: item.sortText,
		filterText: item.filterText,
		insertText: text,
		insertTextFormat: isSnippet ? 2 : 1,
		textEdit: replaced ? { range: range(replaced), newText: text } : undefined,
		additionalTextEdits: item.additionalTextEdits?.map(textEdit),
		command,
	};
}

export function signatureHelp(help) {
	return {
		activeSignature: help.activeSignature,
		activeParameter: help.activeParameter,
		signatures: help.signatures.map((signature) => ({
			label: signature.label,
			documentation: markdown(signature.documentation),
			activeParameter: signature.activeParameter,
			parameters: signature.parameters?.map((parameter) => ({
				label: parameter.label,
				documentation: markdown(parameter.documentation),
			})),
		})),
	};
}

export const kindOf = (value) => new CodeActionKind(value);
