import type { Reveal } from "../tabs";
import type { ClassNames, SearchResultEntry, SourceNamespace } from "../types";
import { NAMESPACES, namespaceValue, optimumNamespace, readableDescriptor, readableName } from "../util";
import { useOpenClass } from "../openClass";
import { Copyable } from "./Copyable";

/** The class to open for a result: the class itself, or the owner of a method/field. */
function ownerNames(entry: SearchResultEntry): ClassNames | null {
  const names: ClassNames =
    entry.type === "class"
      ? { yarn: entry.yarn, mojmap: entry.mojmap, intermediary: entry.intermediary, obfuscated: entry.obfuscated }
      : (entry.owner ?? {});
  return names.yarn || names.mojmap || names.intermediary || names.obfuscated ? names : null;
}

/** The declaration the result names. A top-level class opens at the start of its file instead. */
function revealOf(entry: SearchResultEntry, owner: ClassNames): Reveal | undefined {
  const targets: Reveal["targets"] = {};
  for (const ns of ["yarn", "mojmap"] as SourceNamespace[]) {
    const className = owner[ns];
    if (!className) continue;
    if (entry.type === "class") {
      if (className.includes("$")) targets[ns] = { className };
      continue;
    }
    const name = entry[ns]?.split("#")[1];
    const descriptor = (ns === "yarn" ? entry.yarnDescriptor : entry.mojmapDescriptor) ?? "";
    if (name) targets[ns] = { className, member: { type: entry.type, name, descriptor } };
  }
  return Object.keys(targets).length ? { targets } : undefined;
}

export function ResultRow({ entry }: { entry: SearchResultEntry }) {
  const openClass = useOpenClass();
  const best = optimumNamespace(entry);
  const bestValue = best ? namespaceValue(entry, best) : null;
  const heading = bestValue ? readableName(bestValue) : "(unknown)";
  const names = ownerNames(entry);
  const descriptor = (best === "mojmap" ? entry.mojmapDescriptor : best === "yarn" ? entry.yarnDescriptor : null) ?? entry.intermediaryDescriptor;

  return (
    <div className="result">
      <div className="result-head">
        <span className={`badge badge-${entry.type}`} title={entry.type}>
          {entry.type[0]}
        </span>
        {names ? (
          <button
            type="button"
            className="result-name result-open"
            title={`Open the source: ${bestValue}`}
            onClick={() => openClass({ names, reveal: revealOf(entry, names) })}
          >
            {heading}
          </button>
        ) : (
          <span className="result-name">{heading}</span>
        )}
        {descriptor && (
          <span className="result-desc" title={descriptor}>
            {readableDescriptor(descriptor)}
          </span>
        )}
      </div>
      <table className="ns-table">
        <tbody>
          {NAMESPACES.map(({ id, label }) => {
            const value = namespaceValue(entry, id);
            // A version without obfuscation repeats a name that stands above already.
            if (!value || (id === "obfuscated" && value === entry.mojmap)) return null;
            return (
              <tr key={id}>
                <td className="ns-label">{label}</td>
                <td className="ns-value">
                  <Copyable text={value} fromEnd />
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
