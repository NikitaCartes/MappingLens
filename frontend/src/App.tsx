import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from "react";
import { App as AntApp, ConfigProvider, Segmented, Spin, Splitter, Tabs, theme } from "antd";
import { fetchVersions, search } from "./api";
import { availableNamespace, messageOf } from "./util";
import type {
  SearchNamespace,
  SearchResponse,
  SearchResultEntry,
  SearchTarget,
  SourceNamespace,
  VersionInfo,
} from "./types";
import { Sidebar, type Mode } from "./components/Sidebar";
import { StartPage } from "./components/StartPage";
import { readLink, startStep, updateLink, useRestore } from "./link";
import { OpenClassProvider, type OpenClassRequest, type OpenCompareRequest, type OpenViewRequest } from "./openClass";
import { classKey, nameIn, sameClass, tabLabel, VIEW_KINDS, type CodeTab, type Tab, type ViewKind, type ViewTab } from "./tabs";
import { parseTarget, targetKey, targetTitle } from "./tokens";

// The first paint needs none of these, and the editor of three of them is most of the program.
const loadCodeView = () => import("./components/CodeView");
const CodeView = lazy(() => loadCodeView().then((m) => ({ default: m.CodeView })));
const CompareView = lazy(() => import("./components/CompareView").then((m) => ({ default: m.CompareView })));
const HistoryView = lazy(() => import("./components/HistoryView").then((m) => ({ default: m.HistoryView })));
const InheritanceView = lazy(() => import("./components/InheritanceView").then((m) => ({ default: m.InheritanceView })));
const ReferencesView = lazy(() => import("./components/ReferencesView").then((m) => ({ default: m.ReferencesView })));
const ResourcesView = lazy(() => import("./components/ResourcesView").then((m) => ({ default: m.ResourcesView })));
const ValidateView = lazy(() => import("./components/ValidateView").then((m) => ({ default: m.ValidateView })));

/** `value` after a pause of `ms`, and a function that sets the result at once. */
function useDebounced<T>(value: T, ms: number) {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const id = window.setTimeout(() => setDebounced(value), ms);
    return () => window.clearTimeout(id);
  }, [value, ms]);
  return [debounced, setDebounced] as const;
}

function pickDefaultVersion(versions: VersionInfo[]): string | undefined {
  // API returns newest → oldest.
  const latestRelease = versions.find((v) => v.releaseType === "release");
  return (latestRelease ?? versions[0])?.id;
}

/** The colors of index.css, so the controls of antd match the page around them. */
const THEME = {
  algorithm: theme.darkAlgorithm,
  token: {
    colorPrimary: "#5b9dff",
    colorBgContainer: "#1e222b",
    colorBgElevated: "#262b36",
    colorBorder: "#2a2f3a",
    colorBorderSecondary: "#2a2f3a",
    colorText: "#e6e8ec",
  },
  components: {
    Segmented: { trackBg: "#0f1115", itemSelectedBg: "#2d3749" },
    Tabs: { horizontalMargin: "0", cardBg: "#171a21" },
    Tree: { colorBgContainer: "transparent" },
  },
};

const isAbort = (err: unknown) => err instanceof DOMException && err.name === "AbortError";

const VIEW_ICON: Record<ViewKind, string> = { hierarchy: "⇕", references: "↗", history: "⟲", validate: "✓" };

/** `prev` with the class open, and the key of its tab. A class that is open already keeps its tab. */
function withClass(prev: Tab[], req: OpenClassRequest & { version: string; namespace: SourceNamespace }) {
  const { version, names, namespace, reveal } = req;
  const open = prev.find((t): t is CodeTab => t.kind === "code" && t.version === version && sameClass(t.names, names));
  if (!open) {
    const tab: Tab = { kind: "code", key: classKey(version, names), version, names, namespace, reveal };
    return { tabs: [...prev, tab], key: tab.key };
  }
  // The position is found in the source, in the namespace the request names it in.
  const shown = reveal
    ? { ...open, reveal, bytecode: reveal.back && open.bytecode, namespace: reveal.targets?.[open.namespace] ? open.namespace : namespace }
    : open;
  return { tabs: prev.map((t) => (t === open ? shown : t)), key: open.key };
}

function withView(prev: Tab[], { kind, target, version, namespace }: OpenViewRequest) {
  const key = `${kind} ${version} ${targetKey(target)} ${namespace}`;
  const tabs = prev.some((t) => t.key === key) ? prev : [...prev, { kind, key, version, target, namespace }];
  return { tabs, key };
}

/** The tabs survive a refresh in the session. The address names the active one, so a link to it can be shared. */
const TABS_KEY = "mappinglens.tabs";

function initialTabs(link: URLSearchParams): { tabs: Tab[]; key?: string } {
  let tabs: Tab[] = [];
  try {
    tabs = JSON.parse(sessionStorage.getItem(TABS_KEY) ?? "[]") as Tab[];
  } catch {
    // Storage is blocked or holds something else. The address still opens the active tab.
  }
  const opened = withLink(tabs, link);
  return { ...opened, key: opened.key ?? tabs[0]?.key };
}

/** `prev` with the tab open that the address names, and the key of this tab. */
function withLink(prev: Tab[], link: URLSearchParams, back?: boolean): { tabs: Tab[]; key?: string } {
  const target = link.get("target");
  const version = link.get("tabVersion") ?? link.get("version");
  if (!target || !version) return { tabs: prev };
  const namespace: SourceNamespace = (link.get("tabNs") ?? link.get("ns")) === "yarn" ? "yarn" : "mojmap";
  const kind = VIEW_KINDS.find((k) => k === link.get("view"));
  if (kind) return withView(prev, { kind, target: parseTarget(target), version, namespace });
  const line = Number(link.get("line")) || (back ? 1 : undefined);
  return withClass(prev, { names: { [namespace]: target }, version, namespace, reveal: line ? { line, back } : undefined });
}

/** The parameters of the address that name one tab. */
function tabLink(tab: Tab | undefined, version: string | undefined, namespace: SourceNamespace) {
  const target = tab && (tab.kind === "code" ? nameIn(tab.names, tab.namespace) : targetKey(tab.target));
  return {
    view: tab && tab.kind !== "code" ? tab.kind : undefined,
    target,
    tabVersion: tab && tab.version !== version ? tab.version : undefined,
    tabNs: tab && tab.namespace !== namespace ? tab.namespace : undefined,
  };
}

const oneOf = <T extends string>(value: string | null, options: readonly T[], fallback: T): T =>
  options.find((o) => o === value) ?? fallback;

/** The state that the address holds, apart from the tab. */
const stateOf = (link: URLSearchParams) => ({
  explorer: oneOf<"mappings" | "resources">(link.get("explorer"), ["mappings", "resources"], "mappings"),
  version: link.get("version") ?? undefined,
  sourceNamespace: oneOf<SourceNamespace>(link.get("ns"), ["yarn", "mojmap"], "mojmap"),
  mode: oneOf<Mode>(link.get("mode"), ["search", "browse", "compare"], "search"),
  searchNamespace: oneOf<SearchNamespace>(link.get("in"), ["all", "yarn", "mojmap", "intermediary"], "all"),
  type: oneOf<SearchTarget>(link.get("type"), ["all", "class", "method", "field", "source"], "all"),
  query: link.get("q") ?? "",
});

export default function App() {
  const [versions, setVersions] = useState<VersionInfo[] | null>(null);
  const [versionsError, setVersionsError] = useState<string | null>(null);
  const [start] = useState(() => ({ ...stateOf(readLink()), ...initialTabs(readLink()) }));
  const [selectedVersion, setSelectedVersion] = useState(start.version);
  const [showSnapshots, setShowSnapshots] = useState(false);
  // The preference. A version with names in the other namespace alone is shown in that one.
  const [sourceNamespace, setSourceNamespace] = useState(start.sourceNamespace);
  const [mode, setMode] = useState(start.mode);
  // The mappings of the game and the resources of the game share nothing but the header, so the switch
  // replaces the whole layout instead of a pane inside it.
  const [explorer, setExplorer] = useState(start.explorer);

  const [searchNamespace, setSearchNamespace] = useState(start.searchNamespace);
  const [type, setType] = useState(start.type);
  const [query, setQuery] = useState(start.query);
  const [searchLoading, setSearchLoading] = useState(false);
  const [searchError, setSearchError] = useState<string | undefined>(undefined);
  const [response, setResponse] = useState<SearchResponse | undefined>(undefined);

  const [tabs, setTabs] = useState(start.tabs);
  const [activeKey, setActiveKey] = useState(start.key);

  // A tab loads when it first comes to the front, so a refresh does not load all of them.
  const [opened] = useState(() => new Set<string>());
  if (activeKey) opened.add(activeKey);

  const [debouncedQuery, setDebouncedQuery] = useDebounced(query, 150);

  // An address holds the state of its own page alone. The rest stays as it is.
  useRestore((link) => {
    const state = stateOf(link);
    setExplorer(state.explorer);
    if (state.explorer === "resources") return;
    if (state.version) setSelectedVersion(state.version);
    setSourceNamespace(state.sourceNamespace);
    setMode(state.mode);
    if (state.mode === "compare") return;
    if (state.mode === "search") {
      setSearchNamespace(state.searchNamespace);
      setType(state.type);
      setQuery(state.query);
      setDebouncedQuery(state.query);
    }
    setTabs((prev) => {
      const { tabs, key } = withLink(prev, link, true);
      setActiveKey(key);
      return tabs;
    });
  });

  // The header has one switch for the three pages. Compare is a mode in the address, as it was before.
  const page = explorer === "resources" ? "resources" : mode === "compare" ? "compare" : "mappings";
  const openPage = (next: string) => {
    startStep();
    setExplorer(next === "resources" ? "resources" : "mappings");
    if (next !== "resources") setMode(next === "compare" ? "compare" : "search");
  };

  // "/" and Ctrl+K go to the search from everywhere. "/" stays a character inside a text field, except in
  // the empty search field, which has the focus at the start.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const field = (e.target as Element).closest?.("input, textarea, [contenteditable]");
      const typing = field && !(field.matches(".search-input") && !(field as HTMLInputElement).value);
      const isSearch = (e.key === "/" && !typing) || ((e.ctrlKey || e.metaKey) && e.code === "KeyK");
      if (!isSearch) return;
      e.preventDefault();
      e.stopPropagation();
      startStep();
      setExplorer("mappings");
      setMode("search");
      window.setTimeout(() => document.querySelector<HTMLInputElement>(".search-input")?.select());
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, []);

  // Load versions once.
  useEffect(() => {
    const controller = new AbortController();
    fetchVersions(controller.signal)
      .then((vs) => {
        setVersions(vs);
        setSelectedVersion((cur) => cur ?? pickDefaultVersion(vs));
        // Loads the editor before the first class opens.
        void loadCodeView().catch(() => {});
      })
      .catch((err: unknown) => {
        if (isAbort(err)) return;
        setVersionsError(messageOf(err));
      });
    return () => controller.abort();
  }, []);

  // Search on query/filter change.
  useEffect(() => {
    const q = debouncedQuery.trim();
    // The source search asks for itself, see SourceResults.
    if (!q || !selectedVersion || type === "source") {
      setResponse(undefined);
      setSearchError(undefined);
      setSearchLoading(false);
      return;
    }
    const controller = new AbortController();
    setSearchLoading(true);
    setSearchError(undefined);
    search({ q, version: selectedVersion, type, namespace: searchNamespace }, controller.signal)
      .then((res) => {
        setResponse(res);
        setSearchLoading(false);
      })
      .catch((err: unknown) => {
        if (isAbort(err)) return;
        setSearchError(messageOf(err));
        setResponse(undefined);
        setSearchLoading(false);
      });
    return () => controller.abort();
  }, [debouncedQuery, selectedVersion, type, searchNamespace]);

  // Keep the address and the session on what is shown.
  const active = tabs.find((t) => t.key === activeKey);
  useEffect(() => {
    const mappings = explorer === "mappings";
    updateLink({
      explorer: mappings ? undefined : explorer,
      version: mappings ? selectedVersion : undefined,
      ns: mappings && sourceNamespace !== "mojmap" ? sourceNamespace : undefined,
      mode: mappings && mode !== "search" ? mode : undefined,
      q: mappings && mode === "search" ? debouncedQuery.trim() : undefined,
      in: mappings && mode === "search" && searchNamespace !== "all" ? searchNamespace : undefined,
      type: mappings && mode === "search" && type !== "all" ? type : undefined,
      ...tabLink(mappings && mode !== "compare" ? active : undefined, selectedVersion, sourceNamespace),
    });
  }, [explorer, selectedVersion, sourceNamespace, mode, debouncedQuery, searchNamespace, type, active]);

  useEffect(() => {
    // The position was for the moment the tab opened, so a refresh does not repeat it.
    const kept = tabs.map((t) => (t.kind === "code" ? { ...t, reveal: undefined } : t));
    try {
      sessionStorage.setItem(TABS_KEY, JSON.stringify(kept));
    } catch {
      // Storage is blocked. The tabs then last until the refresh.
    }
  }, [tabs]);

  const namespaceOf = useCallback(
    (version: string | undefined) => availableNamespace(versions?.find((v) => v.id === version), sourceNamespace),
    [versions, sourceNamespace],
  );

  const openClass = useCallback(
    (req: OpenClassRequest) => {
      const version = req.version ?? selectedVersion;
      if (!version) return;
      const next = { ...req, version, namespace: req.namespace ?? namespaceOf(version) };
      startStep();
      setTabs((prev) => {
        const { tabs, key } = withClass(prev, next);
        setActiveKey(key);
        return tabs;
      });
    },
    [selectedVersion, namespaceOf],
  );

  const openView = useCallback((req: OpenViewRequest) => {
    startStep();
    setTabs((prev) => {
      const { tabs, key } = withView(prev, req);
      setActiveKey(key);
      return tabs;
    });
  }, []);

  const changeTab = useCallback((key: string, patch: Partial<CodeTab>) => {
    setTabs((prev) => prev.map((t) => (t.key === key && t.kind === "code" ? { ...t, ...patch } : t)));
  }, []);

  // Compare reads its state out of the address when it opens.
  const openCompare = useCallback(({ namespace, ...pair }: OpenCompareRequest) => {
    startStep();
    updateLink({ ...pair, as: "source" });
    setSourceNamespace(namespace);
    setMode("compare");
  }, []);

  const tabActions = useMemo(() => ({ openClass, openView, openCompare }), [openClass, openView, openCompare]);

  const closeTab = useCallback((key: string) => {
    setTabs((prev) => {
      const idx = prev.findIndex((t) => t.key === key);
      const next = prev.filter((t) => t.key !== key);
      setActiveKey((cur) => {
        if (cur !== key) return cur;
        const neighbour = next[idx] ?? next[idx - 1];
        return neighbour?.key;
      });
      return next;
    });
  }, []);

  const viewOf = (tab: ViewTab) => {
    if (tab.kind === "hierarchy") return <InheritanceView tab={tab} />;
    if (tab.kind === "references") return <ReferencesView tab={tab} />;
    if (tab.kind === "history") return <HistoryView tab={tab} />;
    return versions && <ValidateView tab={tab} versions={versions} />;
  };

  const startPage = (
    <StartPage
      onSearch={(q) => {
        startStep();
        setMode("search");
        setQuery(q);
      }}
      onPage={openPage}
    />
  );

  const main = (() => {
    if (versionsError) {
      return (
        <p className="hint error" style={{ padding: "1rem" }}>
          Could not reach the MappingLens API: {versionsError}. Is <code>mappinglens serve</code> running on port 8080?
        </p>
      );
    }
    if (tabs.length === 0) return startPage;
    return (
      <div className="editor-area">
        <Tabs
          type="editable-card"
          hideAdd
          size="small"
          // Without a key, antd would mark the first tab.
          activeKey={activeKey ?? ""}
          onChange={(key) => {
            startStep();
            setActiveKey(key);
          }}
          onEdit={(key, action) => {
            if (action !== "remove") return;
            if (key === activeKey) startStep();
            closeTab(key as string);
          }}
          items={tabs.map((t) => ({
            key: t.key,
            label: t.kind === "code" ? tabLabel(t) : `${VIEW_ICON[t.kind]} ${targetTitle(t.target)}`,
          }))}
        />
        <div className="editor-content">
          {!active && startPage}
          {/* Keep every opened tab mounted (hide inactive ones) so switching tabs preserves each
              view's scroll position and its local toggles instead of remounting from scratch. */}
          {tabs.filter((t) => opened.has(t.key)).map((t) => (
            <div key={t.key} className="tab-pane" style={{ display: t.key === activeKey ? undefined : "none" }}>
              <Suspense fallback={<Spin />}>
                {t.kind === "code" ? (
                  <CodeView tab={t} active={t.key === activeKey} onChange={changeTab} />
                ) : (
                  viewOf(t)
                )}
              </Suspense>
            </div>
          ))}
        </div>
      </div>
    );
  })();

  return (
    <ConfigProvider theme={THEME}>
      <AntApp>
        <OpenClassProvider value={tabActions}>
          <div className="app">
          <header className="topbar">
            <h1>MappingLens</h1>
            <Segmented
              value={page}
              options={[
                { value: "mappings", label: "Mappings" },
                { value: "compare", label: "Compare versions" },
                { value: "resources", label: "Resources" },
              ]}
              onChange={openPage}
            />
            <span className="tagline">
              <kbd>/</kbd> to search
            </span>
          </header>
          {explorer === "resources" ? (
            <div className="layout">
              <Suspense fallback={<Spin />}>
                <ResourcesView />
              </Suspense>
            </div>
          ) : page === "compare" && versions ? (
            <div className="layout">
              <Suspense fallback={<Spin />}>
                <CompareView
                  versions={versions}
                  initialTo={selectedVersion}
                  namespace={sourceNamespace}
                  onNamespace={setSourceNamespace}
                />
              </Suspense>
            </div>
          ) : (
          <div className="layout">
            <Splitter>
              <Splitter.Panel defaultSize="340" min="220" max="65%">
                {versions ? (
                  <Sidebar
                    versions={versions}
                    selectedVersion={selectedVersion}
                    onVersion={(version) => {
                      startStep();
                      setSelectedVersion(version);
                    }}
                    showSnapshots={showSnapshots}
                    onShowSnapshots={setShowSnapshots}
                    sourceNamespace={namespaceOf(selectedVersion)}
                    onSourceNamespace={setSourceNamespace}
                    mode={mode}
                    onMode={(next) => {
                      startStep();
                      setMode(next);
                    }}
                    query={query}
                    onQuery={setQuery}
                    settledQuery={debouncedQuery}
                    searchNamespace={searchNamespace}
                    onSearchNamespace={setSearchNamespace}
                    type={type}
                    onType={setType}
                    searchLoading={searchLoading}
                    searchError={searchError}
                    results={response?.results as SearchResultEntry[] | undefined}
                  />
                ) : (
                  <div className="sidebar">
                    <p className="hint">{versionsError ?? "Loading versions…"}</p>
                  </div>
                )}
              </Splitter.Panel>
              <Splitter.Panel>
                <main className="content">{main}</main>
              </Splitter.Panel>
            </Splitter>
          </div>
          )}
          </div>
        </OpenClassProvider>
      </AntApp>
    </ConfigProvider>
  );
}
