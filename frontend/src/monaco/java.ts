import * as monaco from "monaco-editor/esm/vs/editor/editor.api.js";
import { findTokenAtPosition } from "../tokens";
import type { SourceToken } from "../types";
import { readableDescriptor, simpleClassName } from "../util";
import { describeInteger } from "./integer";

const dotted = (className: string) => className.replace(/\//g, ".");

/** The simple name of a class without the classes around it. */
const ownName = (className: string) => simpleClassName(className).replace(/^.*\$(?=.)/, "");

const memberName = (t: SourceToken) =>
  `${t.name === "<init>" ? ownName(t.className) : t.name}${t.descriptor ? readableDescriptor(t.descriptor) : ""}`.replace(
    // A constructor returns nothing.
    t.name === "<init>" ? /: void$/ : /$^/,
    "",
  );

const rangeOf = (t: SourceToken): monaco.IRange => ({
  startLineNumber: t.startLine,
  startColumn: t.startColumn,
  endLineNumber: t.endLine,
  endColumn: t.endColumn,
});

/** The declarations of the file, each one inside its class. */
export function outline(tokens: SourceToken[]): monaco.languages.DocumentSymbol[] {
  const { SymbolKind } = monaco.languages;
  const kinds = { class: SymbolKind.Class, method: SymbolKind.Method, field: SymbolKind.Field };
  const roots: monaco.languages.DocumentSymbol[] = [];
  const classes = new Map<string, monaco.languages.DocumentSymbol>();
  for (const t of tokens) {
    if (!t.declaration) continue;
    const isClass = t.type === "class";
    const range = rangeOf(t);
    const symbol = {
      name: isClass ? ownName(t.className) : memberName(t),
      detail: "",
      kind: t.name === "<init>" ? SymbolKind.Constructor : kinds[t.type],
      tags: [],
      range,
      selectionRange: range,
      children: [],
    };
    const parent = classes.get(isClass ? t.className.slice(0, Math.max(0, t.className.lastIndexOf("$"))) : t.className);
    if (isClass) classes.set(t.className, symbol);
    (parent?.children ?? roots).push(symbol);
  }
  return roots;
}

/** The hover text and the outline of the source in `editor`. */
export function registerJavaFeatures(editor: monaco.editor.ICodeEditor, tokens: SourceToken[]): monaco.IDisposable {
  // A provider serves every model of the language, and each tab has its own tokens.
  const isMine = (model: monaco.editor.ITextModel) => model === editor.getModel();
  const providers = [
    monaco.languages.registerHoverProvider("java", {
      provideHover(model, position) {
        if (!isMine(model)) return null;
        const number = describeInteger(model.getLineContent(position.lineNumber), position.column);
        if (number) {
          return {
            range: new monaco.Range(position.lineNumber, number.start, position.lineNumber, number.end),
            contents: [{ value: number.text, supportHtml: true }],
          };
        }
        const token = findTokenAtPosition(position, tokens);
        if (!token) return null;
        return {
          range: rangeOf(token),
          contents:
            token.type === "class"
              ? [{ value: `\`${dotted(token.className)}\`` }]
              : [{ value: `\`${memberName(token)}\`` }, { value: `${token.type} of \`${dotted(token.className)}\`` }],
        };
      },
    }),
    monaco.languages.registerDocumentSymbolProvider("java", {
      provideDocumentSymbols: (model) => (isMine(model) ? outline(tokens) : null),
    }),
  ];
  return { dispose: () => providers.forEach((p) => p.dispose()) };
}
