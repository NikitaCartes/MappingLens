import { ApiRequestError } from "./api";
import type { Namespace, SearchResultEntry, SourceNamespace, VersionInfo } from "./types";

/** Readable text for anything a failed fetch throws. */
export const messageOf = (err: unknown) =>
  err instanceof ApiRequestError || err instanceof Error ? err.message : String(err);

/** `preferred`, or the other source namespace when `version` has names in that one alone. */
export function availableNamespace(
  version: Pick<VersionInfo, "hasYarn" | "hasMojmap"> | undefined,
  preferred: SourceNamespace,
): SourceNamespace {
  if (!version || version.hasYarn === version.hasMojmap) return preferred;
  return version.hasYarn ? "yarn" : "mojmap";
}

export interface NamespaceMeta {
  id: Namespace;
  label: string;
}

/** Display order: human-readable mappings first, raw obfuscation last. */
export const NAMESPACES: NamespaceMeta[] = [
  { id: "mojmap", label: "Mojmap" },
  { id: "yarn", label: "Yarn" },
  { id: "intermediary", label: "Intermediary" },
  { id: "obfuscated", label: "Obfuscated" },
];

export function namespaceValue(entry: SearchResultEntry, ns: Namespace): string | null {
  switch (ns) {
    case "mojmap":
      return entry.mojmap ?? null;
    case "yarn":
      return entry.yarn ?? null;
    case "intermediary":
      return entry.intermediary ?? null;
    case "obfuscated":
      return entry.obfuscated ?? null;
  }
}

/** The best available namespace for a heading: prefer mapped names over raw obfuscation. */
export function optimumNamespace(entry: SearchResultEntry): Namespace | null {
  for (const { id } of NAMESPACES) {
    if (namespaceValue(entry, id)) return id;
  }
  return null;
}

/**
 * Turns a raw index value into a readable heading.
 *  - class values look like `net/minecraft/world/BossEvent`
 *  - member values look like `net/minecraft/world/BossEvent#setProgress`
 */
export function readableName(value: string): string {
  const hash = value.indexOf("#");
  const owner = hash >= 0 ? value.slice(0, hash) : value;
  const member = hash >= 0 ? value.slice(hash + 1) : null;
  const simpleOwner = owner.slice(owner.lastIndexOf("/") + 1);
  return member ? `${simpleOwner}.${member}` : simpleOwner;
}

/** Last `/`-separated segment of an internal class name (`net/minecraft/Foo` → `Foo`). */
export function simpleClassName(internal: string): string {
  const owner = internal.split("#")[0];
  return owner.slice(owner.lastIndexOf("/") + 1) || owner;
}

const PRIMITIVES: Record<string, string> = {
  B: "byte", C: "char", D: "double", F: "float", I: "int", J: "long", S: "short", V: "void", Z: "boolean",
};

/** `(ILnet/minecraft/Foo;[J)V` as `(int, Foo, long[]): void`, and the type of a field as `: Foo`. */
export function readableDescriptor(descriptor: string): string {
  const types = (part: string) =>
    [...part.matchAll(/(\[*)(?:L([^;]+);|([BCDFIJSVZ]))/g)].map(
      ([, arrays, name, primitive]) => (name ? simpleClassName(name) : PRIMITIVES[primitive]) + "[]".repeat(arrays.length),
    );
  const [, args, result] = /^(?:\((.*)\))?(.*)$/.exec(descriptor)!;
  return `${args === undefined ? "" : `(${types(args).join(", ")})`}: ${types(result)[0] ?? result}`;
}
