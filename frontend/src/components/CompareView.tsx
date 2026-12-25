import { useDeferredValue, useEffect, useMemo, useState } from "react";
import { DiffEditor, Editor } from "@monaco-editor/react";
import { Button, Input, Segmented, Select, Spin, Tabs } from "antd";
import { fetchBytecode, fetchDiff, fetchDiffFiles, fetchPatch, fetchSource, patchDownloadUrl, ApiRequestError } from "../api";
import type { DiffEntryItem, DiffResponse, FileDiffResponse, SourceNamespace, VersionInfo } from "../types";
import { availableNamespace, messageOf, simpleClassName } from "../util";
import { readLink, updateLink } from "../link";
import "../monaco/setup";

/** `selectedFile` that means the whole version-to-version patch. It can take tens of megabytes. */
const WHOLE_PATCH = "*";

type SymbolType = "class" | "method" | "field";
type SummaryKey = keyof DiffResponse["summary"];

/** The kinds of symbols, and their counts in the order of [SYMBOL_COLUMNS]. */
const SUMMARY_ROWS: { label: string; type: SymbolType; keys: [SummaryKey, SummaryKey, SummaryKey, SummaryKey] }[] = [
  { label: "Classes", type: "class", keys: ["classesAdded", "classesRemoved", "classesRenamed", "classesAccessChanged"] },
  { label: "Methods", type: "method", keys: ["methodsAdded", "methodsRemoved", "methodsRenamed", "methodsAccessChanged"] },
  { label: "Fields", type: "field", keys: ["fieldsAdded", "fieldsRemoved", "fieldsRenamed", "fieldsAccessChanged"] },
];

const SYMBOL_COLUMNS: { title: string; kind: keyof DiffResponse["changes"] }[] = [
  { title: "Added", kind: "added" },
  { title: "Removed", kind: "removed" },
  { title: "Renamed", kind: "renamed" },
  { title: "Access changed", kind: "accessChanged" },
];

/** The rows a column draws before the button for the rest. */
const FIRST_ROWS = 500;

/** The most rows that `/diff` lists of one kind. */
const MAX_ROWS = 5000;

function SymbolRow({ item }: { item: DiffEntryItem }) {
  const owner = item.owner && `${simpleClassName(item.owner)}.`;
  return (
    <li className="sym" title={item.owner ?? undefined}>
      {owner && <span className="dim">{owner}</span>}
      {item.oldName ? `${item.oldName} → ${item.newName}` : (item.name ?? item.intermediary)}
      {item.oldAccess && <div className="dim">{`${item.oldAccess} → ${item.newAccess}`}</div>}
    </li>
  );
}

function SymbolColumn({ title, items, total, onAll }: { title: string; items: DiffEntryItem[]; total: number; onAll: () => void }) {
  const [all, setAll] = useState(false);
  const available = Math.min(total, MAX_ROWS);
  const shown = all ? items : items.slice(0, FIRST_ROWS);
  return (
    <div className="symbol-col">
      <h3>
        {title} ({total.toLocaleString()})
      </h3>
      <ul>
        {shown.map((item, i) => (
          <SymbolRow key={i} item={item} />
        ))}
      </ul>
      {shown.length < available && (
        <Button
          size="small"
          onClick={() => {
            setAll(true);
            onAll();
          }}
        >
          Show {available.toLocaleString()}
        </Button>
      )}
      {available < total && <p className="hint">The list holds the first {available.toLocaleString()}.</p>}
    </div>
  );
}

interface Props {
  versions: VersionInfo[];
  initialTo?: string;
  namespace: SourceNamespace; // the preference, see `namespace` below
  onNamespace: (ns: SourceNamespace) => void;
}

export function CompareView({ versions, initialTo, namespace: preferred, onNamespace }: Props) {
  // API returns newest → oldest already.
  const options = versions.map((v) => ({
    value: v.id,
    label: v.releaseType === "release" ? v.id : `${v.id} (${v.releaseType})`,
  }));

  const defaultTo = initialTo ?? versions[0]?.id;
  const defaultFrom = useMemo(() => {
    const idx = versions.findIndex((v) => v.id === defaultTo);
    const older = versions.slice(idx + 1);
    // A release is compared with the release before it, and a snapshot with the version before it.
    const previous = versions[idx]?.releaseType === "release" ? older.find((v) => v.releaseType === "release") : older[0];
    return (previous ?? older[0] ?? versions[0])?.id;
  }, [versions, defaultTo]);

  const [link] = useState(readLink);
  const [from, setFrom] = useState<string | undefined>(link.get("from") ?? defaultFrom);
  const [to, setTo] = useState<string | undefined>(link.get("to") ?? defaultTo);

  // Both versions need names in the namespace they are compared in.
  const pair = versions.filter((v) => v.id === from || v.id === to);
  const both = { hasYarn: pair.every((v) => v.hasYarn), hasMojmap: pair.every((v) => v.hasMojmap) };
  const namespace = availableNamespace(both, preferred);

  const [symbolType, setSymbolType] = useState<SymbolType>("class");
  const [tab, setTab] = useState("files");
  const [allSymbols, setAllSymbols] = useState(false);
  const [symbolsLoading, setSymbolsLoading] = useState(false);
  const [diff, setDiff] = useState<DiffResponse | undefined>(undefined);
  const [files, setFiles] = useState<FileDiffResponse | undefined>(undefined);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);

  const [selectedFile, setSelectedFile] = useState<string>(link.get("file") ?? "");
  const [viewMode, setViewMode] = useState<"patch" | "source" | "bytecode">(
    (["source", "bytecode"] as const).find((m) => m === link.get("as")) ?? "patch",
  );
  const [patch, setPatch] = useState("");
  const [patchStatus, setPatchStatus] = useState<"idle" | "loading" | "ready" | "empty" | "error">("idle");
  const [patchError, setPatchError] = useState<string | undefined>(undefined);
  // Full-file side-by-side comparison (source or bytecode of the class in both versions).
  const [sides, setSides] = useState<{ from: string; to: string }>({ from: "", to: "" });
  const [pairStatus, setPairStatus] = useState<"idle" | "loading" | "ready" | "empty" | "error">("idle");
  const [pairError, setPairError] = useState<string | undefined>(undefined);

  useEffect(() => {
    if (!from || !to || from === to) {
      setFiles(undefined);
      return;
    }
    const controller = new AbortController();
    setLoading(true);
    setError(undefined);
    fetchDiffFiles(from, to, namespace, controller.signal)
      .then((f) => {
        setFiles(f);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setLoading(false);
      });
    return () => controller.abort();
  }, [from, to, namespace]);

  // The counts cover every type. The lists hold one type, so the classes do not push out the methods.
  // Until the lists are on screen, one row is enough: the toolbar shows the counts alone.
  const symbolLimit = tab !== "symbols" ? 1 : allSymbols ? MAX_ROWS : FIRST_ROWS;
  useEffect(() => {
    if (!from || !to || from === to) {
      setDiff(undefined);
      return;
    }
    const controller = new AbortController();
    setSymbolsLoading(true);
    fetchDiff(from, to, namespace, symbolType, symbolLimit, controller.signal)
      .then((d) => {
        setDiff(d);
        setSymbolsLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setSymbolsLoading(false);
      });
    return () => controller.abort();
  }, [from, to, namespace, symbolType, symbolLimit]);

  const openFile = (path: string) => setSelectedFile(path);

  // Another pair of versions has other files.
  const pick = <T,>(set: (value: T) => void) => (value: T) => {
    set(value);
    setSelectedFile("");
  };

  // Load the selected file in whichever mode is active. "patch" is the unified diff; "source" and
  // "bytecode" fetch the whole class in both versions for a side-by-side Monaco diff (compare two
  // files in full, not just the patch). A 404 on one side (added/removed class) becomes an empty
  // side so the diff shows a full add/remove.
  const isWhole = selectedFile === WHOLE_PATCH;

  useEffect(() => {
    updateLink({
      from,
      to,
      file: selectedFile,
      as: isWhole || viewMode === "patch" ? undefined : viewMode,
    });
    return () => updateLink({ from: undefined, to: undefined, file: undefined, as: undefined });
  }, [from, to, selectedFile, isWhole, viewMode]);

  useEffect(() => {
    if (!selectedFile || !from || !to) {
      setPatchStatus("idle");
      setPairStatus("idle");
      return;
    }
    const controller = new AbortController();
    // The whole-version patch is always a unified-diff view (no single class for source/bytecode).
    if (viewMode === "patch" || isWhole) {
      setPatchStatus("loading");
      setPatchError(undefined);
      fetchPatch(from, to, namespace, isWhole ? undefined : selectedFile, controller.signal)
        .then((text) => {
          setPatch(text);
          setPatchStatus(text.trim() ? "ready" : "empty");
        })
        .catch((err: unknown) => {
          if (err instanceof DOMException && err.name === "AbortError") return;
          setPatchError(messageOf(err));
          setPatchStatus("error");
        });
    } else {
      setPairStatus("loading");
      setPairError(undefined);
      const className = selectedFile.replace(/\.java$/, "");
      const emptyOn404 = (err: unknown): string => {
        if (err instanceof ApiRequestError && err.status === 404) return "";
        throw err;
      };
      const side =
        viewMode === "source"
          ? (vv: string) => fetchSource(vv, className, namespace, controller.signal).then((r) => r.source).catch(emptyOn404)
          : (vv: string) => fetchBytecode(vv, className, namespace, controller.signal).then((r) => r.bytecode).catch(emptyOn404);
      Promise.all([side(from), side(to)])
        .then(([a, b]) => {
          setSides({ from: a, to: b });
          setPairStatus(a || b ? "ready" : "empty");
        })
        .catch((err: unknown) => {
          if (err instanceof DOMException && err.name === "AbortError") return;
          setPairError(messageOf(err));
          setPairStatus("error");
        });
    }
    return () => controller.abort();
  }, [selectedFile, viewMode, from, to, namespace]);

  const fileList = files?.files;
  const [fileFilter, setFileFilter] = useState("");
  const needle = useDeferredValue(fileFilter).trim().toLowerCase();
  const fileRows = useMemo(() => {
    if (!files) return [];
    const { modified, added, removed } = files.files;
    return [
      ...modified.map((f) => ({ path: f.path, kind: "modified", mark: "~" })),
      ...added.map((path) => ({ path, kind: "added", mark: "+" })),
      ...removed.map((path) => ({ path, kind: "removed", mark: "−" })),
    ];
  }, [files]);
  const shownRows = needle ? fileRows.filter((row) => row.path.toLowerCase().includes(needle)) : fileRows;

  const filesTab = (
    <div className="compare-files">
      <div className="compare-filelist">
        <Input
          size="small"
          allowClear
          placeholder={`Filter ${fileRows.length.toLocaleString()} changed files…`}
          value={fileFilter}
          onChange={(e) => setFileFilter(e.target.value)}
        />
        <ul>
          <li
            className={`filerow modified${isWhole ? " active" : ""}`}
            onClick={() => openFile(WHOLE_PATCH)}
          >
            <span className="filemark">≡</span> Whole patch (all files)
          </li>
        </ul>
        {!fileList ? (
          <p className="hint">Pick two different versions.</p>
        ) : fileRows.length === 0 ? (
          <p className="hint">No changed source files (or source store unavailable).</p>
        ) : (
          <ul>
            {shownRows.map(({ path, kind, mark }) => {
              const slash = path.lastIndexOf("/");
              return (
                <li
                  key={`${kind}:${path}`}
                  className={`filerow ${kind}${selectedFile === path ? " active" : ""}`}
                  title={`${path} (${kind})`}
                  onClick={() => openFile(path)}
                >
                  <span className="filemark">{mark}</span> {path.slice(slash + 1).replace(/\.java$/, "")}
                  <span className="dim"> {path.slice(0, Math.max(0, slash))}</span>
                </li>
              );
            })}
          </ul>
        )}
      </div>
      <div className="compare-patch">
        <div style={{ padding: "6px 8px" }}>
          <Segmented
            size="small"
            value={isWhole ? "patch" : viewMode}
            onChange={(val) => setViewMode(val as "patch" | "source" | "bytecode")}
            options={[
              { label: "Patch", value: "patch" },
              { label: "Source", value: "source", disabled: isWhole },
              { label: "Bytecode", value: "bytecode", disabled: isWhole },
            ]}
          />
        </div>
        {viewMode === "patch" || isWhole ? (
          patchStatus === "idle" ? (
            <p className="hint">Select a file to view its patch.</p>
          ) : patchStatus === "loading" ? (
            <Spin />
          ) : patchStatus === "error" ? (
            <p className="hint error">{patchError}</p>
          ) : patchStatus === "empty" ? (
            <p className="hint">No textual patch for this file (source store may be unavailable).</p>
          ) : (
            <Editor
              theme="ml-dark"
              language="diffpatch"
              path={`patch|${from}|${to}|${namespace}|${selectedFile}`}
              value={patch}
              options={{ readOnly: true, domReadOnly: true, minimap: { enabled: false }, automaticLayout: true, fontSize: 13 }}
            />
          )
        ) : pairStatus === "idle" ? (
          <p className="hint">Select a file to compare it in full.</p>
        ) : pairStatus === "loading" ? (
          <Spin />
        ) : pairStatus === "error" ? (
          <p className="hint error">{pairError}</p>
        ) : pairStatus === "empty" ? (
          <p className="hint">No {viewMode} for this class (store/jar may be unavailable).</p>
        ) : (
          <DiffEditor
            theme="ml-dark"
            language={viewMode === "source" ? "java" : "bytecode"}
            original={sides.from}
            modified={sides.to}
            options={{ readOnly: true, renderSideBySide: true, minimap: { enabled: false }, automaticLayout: true, fontSize: 13 }}
          />
        )}
      </div>
    </div>
  );

  const symbolKeys = SUMMARY_ROWS.find((row) => row.type === symbolType)!.keys;
  const symbolsTab = diff ? (
    <Spin spinning={symbolsLoading} classNames={{ root: "compare-spin" }}>
      <Segmented
        size="small"
        value={symbolType}
        onChange={(val) => {
          setSymbolType(val as SymbolType);
          setAllSymbols(false);
        }}
        options={SUMMARY_ROWS.map((row) => ({ label: row.label, value: row.type }))}
      />
      <div className="compare-symbols">
        {SYMBOL_COLUMNS.map(({ title, kind }, i) => (
          <SymbolColumn
            key={`${kind}|${diff.from}|${diff.to}|${symbolType}`}
            title={title}
            items={diff.changes[kind]}
            total={diff.summary[symbolKeys[i]]}
            onAll={() => setAllSymbols(true)}
          />
        ))}
      </div>
    </Spin>
  ) : (
    <p className="hint">Pick two different versions.</p>
  );

  return (
    <div className="compareview">
      <div className="compare-toolbar">
        <Select
          size="small"
          showSearch
          style={{ minWidth: 180 }}
          placeholder="from"
          value={from}
          options={options}
          onChange={pick(setFrom)}
          optionFilterProp="label"
        />
        <span className="compare-arrow">→</span>
        <Select
          size="small"
          showSearch
          style={{ minWidth: 180 }}
          placeholder="to"
          value={to}
          options={options}
          onChange={pick(setTo)}
          optionFilterProp="label"
        />
        <Segmented
          size="small"
          value={namespace}
          onChange={(val) => pick(onNamespace)(val as SourceNamespace)}
          options={[
            { label: "Mojmap", value: "mojmap", disabled: !both.hasMojmap },
            { label: "Yarn", value: "yarn", disabled: !both.hasYarn },
          ]}
        />
        {from && to && from !== to && (
          <Button
            size="small"
            href={patchDownloadUrl(from, to, namespace)}
            download={`${from}_to_${to}_${namespace}.patch`}
          >
            Download .patch
          </Button>
        )}
        {diff && (
          <div className="compare-summary">
            {SUMMARY_ROWS.map((row) => (
              <span key={row.label} className="summary-cell" title="added, removed, renamed, access changed">
                {row.label}: <b className="added">+{diff.summary[row.keys[0]].toLocaleString()}</b>{" "}
                <b className="removed">−{diff.summary[row.keys[1]].toLocaleString()}</b>{" "}
                <b className="renamed">~{diff.summary[row.keys[2]].toLocaleString()}</b>
                {diff.summary[row.keys[3]] > 0 && ` access ${diff.summary[row.keys[3]].toLocaleString()}`}
              </span>
            ))}
          </div>
        )}
      </div>
      {from === to ? (
        <p className="hint compare-message">Choose two different versions to compare.</p>
      ) : error ? (
        <p className="hint error compare-message">{error}</p>
      ) : (
        <Spin spinning={loading} classNames={{ root: "compare-spin" }}>
          <Tabs
            className="compare-tabs"
            activeKey={tab}
            onChange={setTab}
            items={[
              { key: "files", label: "Changed files", children: filesTab },
              { key: "symbols", label: "Symbol changes", children: symbolsTab },
            ]}
          />
        </Spin>
      )}
    </div>
  );
}
