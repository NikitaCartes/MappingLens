import type { Target } from "./tokens";
import type { ClassNames, SourceNamespace } from "./types";
import { simpleClassName } from "./util";

/** Where to put the cursor once the class is loaded. A new object moves the cursor again. */
export interface Reveal {
  line?: number;
  /** The declaration to show, spelled in each namespace the tab can be in. */
  targets?: Partial<Record<SourceNamespace, Target>>;
  /** Show the first use of this target inside that declaration instead. */
  use?: Target;
  /** Back brought the tab up. The source keeps its place when the cursor is on `line` already. */
  back?: boolean;
}

export interface CodeTab {
  kind: "code";
  key: string;
  version: string;
  names: ClassNames;
  namespace: SourceNamespace;
  bytecode?: boolean;
  reveal?: Reveal;
}

export type ViewKind = "hierarchy" | "references" | "history" | "validate";
export const VIEW_KINDS: ViewKind[] = ["hierarchy", "references", "history", "validate"];

/** A tab that answers one question about a class or a member. */
export interface ViewTab {
  kind: ViewKind;
  key: string;
  version: string;
  target: Target;
  namespace: SourceNamespace;
}

export type Tab = CodeTab | ViewTab;

/** Pick a class's name in a namespace, falling back through the others when absent. */
export function nameIn(names: ClassNames, ns: SourceNamespace): string | null {
  const order: (keyof ClassNames)[] =
    ns === "mojmap"
      ? ["mojmap", "yarn", "intermediary", "obfuscated"]
      : ["yarn", "mojmap", "intermediary", "obfuscated"];
  for (const k of order) {
    const value = names[k];
    if (value) return value;
  }
  return null;
}

export function tabLabel(tab: CodeTab): string {
  const name = nameIn(tab.names, tab.namespace);
  return name ? simpleClassName(name) : "class";
}

/** Stable identity for a class across namespaces (intermediary is the obf-stable key). */
export function classKey(version: string, names: ClassNames): string {
  const id = names.intermediary ?? names.obfuscated ?? names.yarn ?? names.mojmap ?? "?";
  return `${version} ${id}`;
}

/** Whether two sets of names, of which one can be incomplete, belong to one class of one version. */
export function sameClass(a: ClassNames, b: ClassNames): boolean {
  return (["mojmap", "yarn", "intermediary"] as const).some((ns) => !!a[ns] && a[ns] === b[ns]);
}
