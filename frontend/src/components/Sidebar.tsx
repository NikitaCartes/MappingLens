import type { KeyboardEvent } from "react";
import { Popover, Segmented, Select } from "antd";
import type {
  SearchNamespace,
  SearchResultEntry,
  SearchTarget,
  SourceNamespace,
  VersionInfo,
} from "../types";
import { SearchBar } from "./SearchBar";
import { Results } from "./Results";
import { SourceResults } from "./SourceResults";
import { ClassTree } from "./ClassTree";

export type Mode = "search" | "browse" | "compare";

interface Props {
  versions: VersionInfo[];
  selectedVersion?: string;
  onVersion: (v: string) => void;
  showSnapshots: boolean;
  onShowSnapshots: (v: boolean) => void;
  sourceNamespace: SourceNamespace;
  onSourceNamespace: (ns: SourceNamespace) => void;
  mode: Mode;
  onMode: (m: Mode) => void;
  // search
  query: string;
  onQuery: (q: string) => void;
  settledQuery: string; // `query` once the typing stops
  searchNamespace: SearchNamespace;
  onSearchNamespace: (n: SearchNamespace) => void;
  type: SearchTarget;
  onType: (t: SearchTarget) => void;
  searchLoading: boolean;
  searchError?: string;
  results?: SearchResultEntry[];
}

const SEARCH_NAMESPACES: { value: SearchNamespace; label: string }[] = [
  { value: "all", label: "in all names" },
  { value: "mojmap", label: "in Mojmap" },
  { value: "yarn", label: "in Yarn" },
  { value: "intermediary", label: "in Intermediary" },
];

const TYPES: { id: SearchTarget; label: string; title: string }[] = [
  { id: "all", label: "All", title: "Classes, methods and fields" },
  { id: "class", label: "Classes", title: "Class names" },
  { id: "method", label: "Methods", title: "Method names" },
  { id: "field", label: "Fields", title: "Field names" },
  { id: "source", label: "Code", title: "The text of the decompiled source" },
];

/** The numbers of the game build that mods and packs are written against. */
const GAME_NUMBERS: [string, keyof VersionInfo][] = [
  ["Data version", "dataVersion"],
  ["Protocol", "protocolVersion"],
  ["Resource pack", "resourcePackVersion"],
  ["Data pack", "dataPackVersion"],
  ["Java", "javaVersion"],
];

/** The search answers with the best 50 and does not say how many more there are. */
const countText = (count: number) => (count >= 50 ? "The best 50 results" : `${count} result${count === 1 ? "" : "s"}`);

function VersionFacts({ version }: { version: VersionInfo }) {
  const names = [version.hasMojmap && "Mojmap", version.hasYarn && "Yarn", version.hasIntermediary && "Intermediary"];
  const facts: [string, string | number][] = [
    ["Names", names.filter(Boolean).join(", ")],
    ["Classes", version.classCount.toLocaleString()],
    ["Methods", version.methodCount.toLocaleString()],
    ["Fields", version.fieldCount.toLocaleString()],
    ...GAME_NUMBERS.filter(([, key]) => version[key] != null).map(([label, key]): [string, string] => [label, String(version[key])]),
  ];
  return (
    <table className="facts">
      <tbody>
        {facts.map(([label, value]) => (
          <tr key={label}>
            <td className="dim">{label}</td>
            <td>{value}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

export function Sidebar(props: Props) {
  const { versions, selectedVersion, showSnapshots, sourceNamespace, mode } = props;
  const selected = versions.find((v) => v.id === selectedVersion);

  // API returns newest → oldest already.
  const visible = versions.filter(
    (v) => showSnapshots || v.releaseType === "release" || v.id === selectedVersion,
  );

  const settled = props.query === props.settledQuery && !props.searchLoading;

  /** The arrows walk from the search field through the results. Enter in the field opens the first one. */
  const onKeyDown = (e: KeyboardEvent<HTMLElement>) => {
    const step = e.key === "ArrowDown" ? 1 : e.key === "ArrowUp" ? -1 : 0;
    const stops = [...e.currentTarget.querySelectorAll<HTMLElement>(".search-input, .result-open, .source-line")];
    const at = stops.indexOf(document.activeElement as HTMLElement);
    if (at < 0) return;
    if (step) {
      e.preventDefault();
      stops[at + step]?.focus();
    } else if (e.key === "Enter" && at === 0 && settled) {
      stops[1]?.click();
    }
  };

  return (
    <aside className="sidebar" onKeyDown={onKeyDown}>
      <div className="sidebar-head">
        <div className="sidebar-row">
          <Select
            className="sidebar-version"
            aria-label="Version"
            showSearch
            value={selectedVersion}
            onChange={props.onVersion}
            optionFilterProp="label"
            options={visible.map((v) => ({
              value: v.id,
              label: v.releaseType === "release" ? v.id : `${v.id} (${v.releaseType})`,
            }))}
          />
          {selected && (
            <Popover placement="bottomRight" trigger={["hover", "click"]} content={<VersionFacts version={selected} />}>
              <button type="button" className="pill" aria-label="About this version">
                i
              </button>
            </Popover>
          )}
          <label className="checkbox" title="List the snapshots, the pre-releases and the release candidates too">
            <input
              type="checkbox"
              checked={showSnapshots}
              onChange={(e) => props.onShowSnapshots(e.target.checked)}
            />
            Snapshots
          </label>
        </div>
        <div className="sidebar-row">
          <Segmented
            value={mode}
            onChange={(val) => props.onMode(val as Mode)}
            options={[
              { label: "Search", value: "search" },
              { label: "Browse", value: "browse" },
            ]}
          />
          <span className="sidebar-end" title="The names in which the classes open">
            <Segmented
              value={sourceNamespace}
              onChange={(val) => props.onSourceNamespace(val as SourceNamespace)}
              options={[
                { label: "Mojmap", value: "mojmap", disabled: selected && !selected.hasMojmap },
                { label: "Yarn", value: "yarn", disabled: selected && !selected.hasYarn },
              ]}
            />
          </span>
        </div>
        {mode === "search" && (
          <>
            <SearchBar value={props.query} onChange={props.onQuery} />
            <div className="pill-group">
              {TYPES.map((t) => (
                <button
                  key={t.id}
                  type="button"
                  className={`pill${props.type === t.id ? " active" : ""}`}
                  title={t.title}
                  onClick={() => props.onType(t.id)}
                >
                  {t.label}
                </button>
              ))}
            </div>
            {props.type !== "source" && (
              <div className="sidebar-row sidebar-status">
                <span>{props.results && props.query.trim() ? countText(props.results.length) : ""}</span>
                <Select
                  className="sidebar-end"
                  size="small"
                  variant="borderless"
                  popupMatchSelectWidth={false}
                  aria-label="The names to search in"
                  value={props.searchNamespace}
                  onChange={props.onSearchNamespace}
                  options={SEARCH_NAMESPACES}
                />
              </div>
            )}
          </>
        )}
      </div>

      {mode === "browse" ? (
        <div className="sidebar-tree">
          {selectedVersion && <ClassTree version={selectedVersion} namespace={sourceNamespace} />}
        </div>
      ) : (
        <div className="sidebar-results">
          {props.type === "source" ? (
            <SourceResults query={props.settledQuery} version={selectedVersion} namespace={sourceNamespace} />
          ) : (
            <Results
              loading={props.searchLoading}
              error={props.searchError}
              results={props.results}
              query={props.query}
              hasVersion={!!selectedVersion}
            />
          )}
        </div>
      )}
    </aside>
  );
}
