import type { SourceToken } from "./types";
import { simpleClassName } from "./util";

/** The token whose range contains the cursor, or null. Ranges are Monaco 1-based, endColumn exclusive. */
export function findTokenAtPosition(
  pos: { lineNumber: number; column: number },
  tokens: SourceToken[],
): SourceToken | null {
  for (const t of tokens) {
    const afterStart =
      pos.lineNumber > t.startLine || (pos.lineNumber === t.startLine && pos.column >= t.startColumn);
    const beforeEnd = pos.lineNumber < t.endLine || (pos.lineNumber === t.endLine && pos.column <= t.endColumn);
    if (afterStart && beforeEnd) return t;
  }
  return null;
}

/** A class or member to act on — from a resolved token, or a bare class (class-scope fallback). */
export interface Target {
  className: string;
  member?: { type: "method" | "field"; name: string; descriptor: string };
}

export function tokenTarget(t: SourceToken): Target {
  if (t.type === "class" || !t.name || !t.descriptor) return { className: t.className };
  return { className: t.className, member: { type: t.type, name: t.name, descriptor: t.descriptor } };
}

const dotted = (c: string) => c.replace(/\//g, ".");

/** Class Tweaker / Access Widener entry. */
export function awEntry(t: Target): string {
  return t.member
    ? `accessible ${t.member.type} ${t.className} ${t.member.name} ${t.member.descriptor}`
    : `accessible class ${t.className}`;
}

/** Forge Access Transformer entry. */
export function atEntry(t: Target): string {
  if (!t.member) return `public ${dotted(t.className)}`;
  return t.member.type === "field"
    ? `public ${dotted(t.className)} ${t.member.name}`
    : `public ${dotted(t.className)} ${t.member.name}${t.member.descriptor}`;
}

/** Mixin `@At` target string. */
export function mixinEntry(t: Target): string {
  if (!t.member) return t.className;
  const sep = t.member.type === "field" ? ":" : "";
  return `L${t.className};${t.member.name}${sep}${t.member.descriptor}`;
}

/** The key the backend and the address bar name a target by: `owner[:name:desc]`. */
export function targetKey(t: Target): string {
  return t.member ? `${t.className}:${t.member.name}:${t.member.descriptor}` : t.className;
}

export function parseTarget(key: string): Target {
  const [className, name, descriptor] = key.split(":");
  if (!name || !descriptor) return { className };
  return { className, member: { type: descriptor.startsWith("(") ? "method" : "field", name, descriptor } };
}

export function targetTitle(t: Target): string {
  const owner = simpleClassName(t.className);
  return t.member ? `${owner}.${t.member.name}` : owner;
}

/**
 * The token to show for a declaration, or for the first use of `use` inside it. `tokens` are in the
 * order of the text. A member the file does not declare, such as an implicit constructor, falls back
 * to its class.
 */
export function revealToken(tokens: SourceToken[], target: Target, use?: Target): SourceToken | undefined {
  const { className, member } = target;
  const declarations = tokens.filter((t) => t.declaration && t.className === className);
  const declared =
    (member &&
      declarations.find(
        (t) => t.type === member.type && t.name === member.name && (!member.descriptor || t.descriptor === member.descriptor),
      )) ??
    declarations.find((t) => t.type === "class");
  if (!use) return declared;

  // A call names the class it is made on, which can be a subclass of the one that was asked about.
  const uses = tokens.filter(
    (t) =>
      !t.declaration &&
      (use.member
        ? t.name === use.member.name && t.descriptor === use.member.descriptor
        : t.className === use.className),
  );
  const at = declared ? tokens.indexOf(declared) : -1;
  const end = tokens.findIndex((t, i) => i > at && t.declaration && t.type === "method");
  return uses.find((t) => tokens.indexOf(t) > at && (end < 0 || tokens.indexOf(t) < end)) ?? declared ?? uses[0];
}
