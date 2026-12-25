import { useEffect, useRef, useState } from "react";
import { Editor } from "@monaco-editor/react";
import { KeyCode, type IPosition, type editor as MonacoEditor } from "monaco-editor/esm/vs/editor/editor.api.js";
import { App, Button, Segmented, Spin } from "antd";
import type { CodeTab, Reveal, ViewKind } from "../tabs";
import { nameIn } from "../tabs";
import type { BlameResponse, ClassNames, SourceNamespace, VersionInfo } from "../types";
import { fetchBlame, fetchBytecode, fetchSource, fetchTokens, fetchVersions, search } from "../api";
import { messageOf } from "../util";
import { updateLink } from "../link";
import { useOpenClass, useOpenView } from "../openClass";
import type { SourceToken } from "../types";
import { atEntry, awEntry, findTokenAtPosition, mixinEntry, revealToken, targetTitle, tokenTarget, type Target } from "../tokens";
import { Copyable, copyToClipboard } from "./Copyable";
import "../monaco/setup";

/** Live view state read by Monaco context-menu actions (registered once, but must see current values). */
interface EditorContext {
  active: boolean;
  className: string | null;
  tokens: SourceToken[] | null;
  openDefinition: (target: Target | null) => void;
  openView: (kind: ViewKind, target: Target) => void;
  copy: (text: string, label: string, target: Target) => void;
}

type Mode = "source" | "bytecode";

/** Blame labels each line with a release date, and the version list is the same for every tab. */
let versionsOnce: Promise<VersionInfo[]> | null = null;
const allVersions = () => (versionsOnce ??= fetchVersions());

/**
 * Blame is a view preference rather than a property of one tab: a class opened while blame is on
 * opens with blame on. Only new tabs read this — toggling it leaves the tabs already open alone.
 */
let blameDefault = false;

/** The views of the whole class. The context menu of the editor opens them for one member too. */
const CLASS_VIEWS: { kind: ViewKind; label: string; title: string }[] = [
  { kind: "references", label: "References", title: "Who uses this class" },
  { kind: "hierarchy", label: "Hierarchy", title: "The supertypes and the subtypes" },
  { kind: "history", label: "History", title: "The names of this class in every version" },
];

const EDITOR_OPTIONS = {
  readOnly: true,
  domReadOnly: true,
  minimap: { enabled: true },
  scrollBeyondLastLine: false,
  fontSize: 13,
  tabSize: 3,
  automaticLayout: true,
} as const;

interface Props {
  tab: CodeTab;
  active: boolean;
  onChange: (key: string, patch: Partial<CodeTab>) => void;
}

export function CodeView({ tab, active, onChange }: Props) {
  const mode: Mode = tab.bytecode ? "bytecode" : "source";
  const { namespace } = tab;
  const [content, setContent] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | undefined>(undefined);

  const [codeEditor, setCodeEditor] = useState<MonacoEditor.IStandaloneCodeEditor | null>(null);
  const [blameOn, setBlameOn] = useState(blameDefault);
  const [blame, setBlame] = useState<BlameResponse | null>(null);
  const [blameError, setBlameError] = useState<string | undefined>(undefined);
  const [versions, setVersions] = useState<VersionInfo[] | null>(null);

  const openClass = useOpenClass();
  const openView = useOpenView();
  const { message } = App.useApp();

  const className = nameIn(tab.names, namespace);

  // A tab opened from a link, a reference or a token knows its class in one namespace. The other
  // name is what the namespace switch needs.
  useEffect(() => {
    const known = tab.names[namespace];
    if (!known || (tab.names.yarn && tab.names.mojmap)) return;
    const controller = new AbortController();
    search({ q: known, version: tab.version, type: "class", namespace, exact: true }, controller.signal)
      .then((r) => {
        const entry = r.results.find((e) => e[namespace] === known);
        if (!entry) return;
        const { yarn, mojmap, intermediary, obfuscated } = entry;
        onChange(tab.key, { names: { yarn, mojmap, intermediary, obfuscated } });
      })
      .catch(() => {
        // The tab keeps the one name it has.
      });
    return () => controller.abort();
    // Asked once for each tab: a version without yarn has no second name to wait for.
  }, [tab.key]);

  const copy = async (text: string, label: string, target: Target) => {
    if (await copyToClipboard(text)) message.success(`Copied ${label} for ${targetTitle(target)}`);
    else message.error("Clipboard write failed");
  };

  // The class that declares the target opens at the declaration. A class of the JDK or of a library
  // has no source here, which the request for it tells before a tab opens.
  const openDefinition = (target: Target | null) => {
    if (!target) {
      message.info(tokens ? "No resolved symbol under the cursor" : "The symbols of this class are still loading");
      return;
    }
    const outer = target.className.split("$")[0];
    fetchSource(tab.version, outer, namespace).then(
      () =>
        openClass({
          names: { [namespace]: outer },
          version: tab.version,
          namespace,
          reveal: { targets: { [namespace]: target } },
        }),
      () => message.info(`No source for ${target.className}`),
    );
  };

  // Resolved tokens for the shown source, in the order of the text, or null until they load. They
  // make the context actions member-precise. Best-effort: without them the actions take the class.
  const [tokens, setTokens] = useState<SourceToken[] | null>(null);
  useEffect(() => {
    setTokens(null);
    if (mode !== "source" || !className) return;
    const controller = new AbortController();
    fetchTokens(tab.version, className, namespace, controller.signal)
      .then((r) => setTokens(r.tokens.sort((a, b) => a.startLine - b.startLine || a.startColumn - b.startColumn)))
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setTokens([]);
      });
    return () => controller.abort();
  }, [tab.version, className, namespace, mode]);

  // Monaco actions are registered once on mount; keep the current view state in a ref they can read.
  const ctx: EditorContext = {
    active,
    className,
    tokens,
    openDefinition,
    openView: (kind, target) => openView({ kind, target, version: tab.version, namespace }),
    copy: (text, label, target) => void copy(text, label, target),
  };
  const ctxRef = useRef(ctx);
  ctxRef.current = ctx;

  useEffect(() => {
    if (!className) {
      setError(`No ${namespace} mapping for this class`);
      setContent("");
      setLoading(false);
      return;
    }
    const controller = new AbortController();
    setLoading(true);
    setError(undefined);
    const req =
      mode === "source"
        ? fetchSource(tab.version, className, namespace, controller.signal).then((r) => r.source)
        : fetchBytecode(tab.version, className, namespace, controller.signal).then((r) => r.bytecode);
    req
      .then((text) => {
        setContent(text);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setContent("");
        setLoading(false);
      });
    return () => controller.abort();
  }, [tab.version, className, namespace, mode]);

  // Move the cursor to what the tab was opened for, once for each request.
  const revealed = useRef<Reveal | undefined>(undefined);
  useEffect(() => {
    const reveal = tab.reveal;
    if (!codeEditor || !reveal || revealed.current === reveal || loading || mode !== "source") return;
    const target = reveal.targets?.[namespace];
    const token = target && tokens ? revealToken(tokens, target, reveal.use) : undefined;
    const line = reveal.line ?? token?.startLine;
    if (!line) return;
    revealed.current = reveal;
    // A new editor does not know its height yet. It would then put the line at the top edge, where the
    // sticky lines cover it.
    codeEditor.layout();
    codeEditor.setPosition({ lineNumber: line, column: token?.startColumn ?? 1 });
    codeEditor.revealLineInCenter(line);
    codeEditor.focus();
  }, [codeEditor, tab.reveal, namespace, mode, tokens, loading]);

  // The line belongs to the active tab, so a tab that comes to the front writes its own.
  useEffect(() => {
    if (!active || !codeEditor) return;
    const line = codeEditor.getPosition()?.lineNumber ?? 1;
    if (line > 1) updateLink({ line });
    return () => updateLink({ line: undefined });
  }, [active, codeEditor]);

  // --- blame: which version last changed each line ---

  // The release dates shown in the hover; the annotation itself needs only the blame response.
  useEffect(() => {
    if (!blameOn || versions) return;
    allVersions().then(setVersions, () => setVersions([]));
  }, [blameOn, versions]);

  useEffect(() => {
    setBlame(null);
    setBlameError(undefined);
    if (!blameOn || mode !== "source" || !className) return;
    const controller = new AbortController();
    fetchBlame(tab.version, className, namespace, controller.signal)
      .then(setBlame)
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setBlameError(messageOf(err));
      });
    return () => controller.abort();
  }, [blameOn, tab.version, className, namespace, mode]);

  // The annotation column itself: injected text before each line, so it scrolls with the code and
  // stays out of anything copied from the editor. Clicking a version opens that class as it stood
  // in that version (same resolved class name blame itself follows, so history stays continuous).
  useEffect(() => {
    if (!codeEditor || !blameOn || !blame || mode !== "source") return;
    const byId = new Map(versions?.map((ver) => [ver.id, ver]));
    const collection = codeEditor.createDecorationsCollection(
      blame.lines.map((idx, i) => {
        const version = blame.versions[idx];
        const released = byId.get(version)?.releaseTime?.slice(0, 10);
        const clickable = version !== tab.version;
        return {
          range: { startLineNumber: i + 1, startColumn: 1, endLineNumber: i + 1, endColumn: 1 },
          options: {
            // Monaco drops injected text on an empty range unless showIfCollapsed is set.
            showIfCollapsed: true,
            before: { content: version, inlineClassName: "blame-anno", inlineClassNameAffectsLetterSpacing: true },
            hoverMessage: {
              value: `Last changed in **${version}**${released ? ` (${released})` : ""}${clickable ? " — click to open" : ""}`,
            },
          },
        };
      }),
    );
    const mouseUp = codeEditor.onMouseUp((e) => {
      // Monaco renders the line again when the mouse goes down, which detaches the annotation the
      // press landed on. By the time the button comes up `e.target.element` is the line container,
      // so the class is read from whatever sits under the pointer now.
      const { clientX, clientY } = e.event.browserEvent;
      if (!document.elementFromPoint(clientX, clientY)?.closest(".blame-anno")) return;
      const line = e.target.position?.lineNumber;
      if (!line) return;
      const version = blame.versions[blame.lines[line - 1]];
      if (!version || version === tab.version) return;
      const names: ClassNames = namespace === "mojmap" ? { mojmap: blame.class } : { yarn: blame.class };
      openClass({ names, version, namespace });
    });
    return () => {
      collection.clear();
      mouseUp.dispose();
    };
  }, [codeEditor, blameOn, blame, versions, mode, namespace, tab.version, openClass]);

  const hasYarn = !!tab.names.yarn;
  const hasMojmap = !!tab.names.mojmap;

  return (
    <div className="codeview">
      <div className="codeview-toolbar">
        <div className="codeview-title">
          <span className="codeview-class" title={className ?? undefined}>
            {className ? <Copyable text={className} /> : <span className="hint">unmapped</span>}
          </span>
          <span className="codeview-version">{tab.version}</span>
        </div>
        <div className="codeview-controls">
          {mode === "source" && !tokens && !error && <span className="codeview-version">resolving symbols…</span>}
          <Segmented
            size="small"
            value={namespace}
            onChange={(val) => onChange(tab.key, { namespace: val as SourceNamespace })}
            options={[
              { label: "Mojmap", value: "mojmap", disabled: !hasMojmap },
              { label: "Yarn", value: "yarn", disabled: !hasYarn },
            ]}
          />
          <Segmented
            size="small"
            value={mode}
            onChange={(val) => onChange(tab.key, { bytecode: val === "bytecode" })}
            options={[
              { label: "Source", value: "source" },
              { label: "Bytecode", value: "bytecode" },
            ]}
          />
          <Button
            size="small"
            type={blameOn ? "primary" : "default"}
            disabled={mode !== "source"}
            title="The version that last changed each line"
            loading={blameOn && mode === "source" && !blame && !blameError}
            onClick={() => {
              blameDefault = !blameOn;
              setBlameOn(blameDefault);
            }}
          >
            Blame
          </Button>
          {CLASS_VIEWS.map(({ kind, label, title }) => (
            <Button
              key={kind}
              size="small"
              title={`${title}. Right-click a name in the source for the same about that name.`}
              disabled={!className}
              onClick={() => className && openView({ kind, target: { className }, version: tab.version, namespace })}
            >
              {label}
            </Button>
          ))}
          {blameError && <span className="hint error">{blameError}</span>}
        </div>
      </div>
      <div className="codeview-body">
        {error ? (
          <p className="hint error codeview-message">{error}</p>
        ) : (
          <Spin spinning={loading} classNames={{ root: "codeview-spin" }}>
            <Editor
              theme="ml-dark"
              language={mode === "bytecode" ? "bytecode" : "java"}
              path={`${tab.key}|${namespace}|${mode}`}
              value={content}
              options={EDITOR_OPTIONS}
              onMount={(editor) => {
                setCodeEditor(editor);
                const symbolAt = (pos: IPosition | null): Target | null => {
                  const tok = pos ? findTokenAtPosition(pos, ctxRef.current.tokens ?? []) : null;
                  return tok && tokenTarget(tok);
                };
                // The class/member under the cursor, or the whole class when no token is resolved there.
                const targetAt = (): Target | null => {
                  const { className } = ctxRef.current;
                  return symbolAt(editor.getPosition()) ?? (className ? { className } : null);
                };
                editor.onDidChangeCursorPosition((e) => {
                  const line = e.position.lineNumber;
                  if (ctxRef.current.active) updateLink({ line: line > 1 ? line : undefined });
                });
                editor.onMouseDown((e) => {
                  if ((e.event.ctrlKey || e.event.metaKey) && e.event.leftButton && e.target.position) {
                    ctxRef.current.openDefinition(symbolAt(e.target.position));
                  }
                });
                editor.addAction({
                  id: "go_to_definition",
                  label: "Go to Definition (Ctrl+Click)",
                  keybindings: [KeyCode.F12],
                  contextMenuGroupId: "navigation",
                  contextMenuOrder: 0,
                  run: () => ctxRef.current.openDefinition(symbolAt(editor.getPosition())),
                });
                editor.addAction({
                  id: "find_all_references",
                  label: "Find All References",
                  contextMenuGroupId: "navigation",
                  contextMenuOrder: 1,
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.openView("references", t);
                  },
                });
                editor.addAction({
                  id: "view_inheritance",
                  label: "View Inheritance Hierarchy",
                  contextMenuGroupId: "navigation",
                  contextMenuOrder: 2,
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.openView("hierarchy", { className: t.className });
                  },
                });
                editor.addAction({
                  id: "view_history",
                  label: "View History Across Versions",
                  contextMenuGroupId: "navigation",
                  contextMenuOrder: 3,
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.openView("history", t);
                  },
                });
                editor.addAction({
                  id: "validate_mixin",
                  label: "Validate Mixin Target Across Versions",
                  contextMenuGroupId: "navigation",
                  contextMenuOrder: 4,
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.openView("validate", t);
                  },
                });
                editor.addAction({
                  id: "copy_aw",
                  label: "Copy Class Tweaker / Access Widener",
                  contextMenuGroupId: "9_cutcopypaste",
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.copy(awEntry(t), "Access Widener entry", t);
                  },
                });
                editor.addAction({
                  id: "copy_at",
                  label: "Copy Access Transformer",
                  contextMenuGroupId: "9_cutcopypaste",
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.copy(atEntry(t), "Access Transformer entry", t);
                  },
                });
                editor.addAction({
                  id: "copy_mixin",
                  label: "Copy Mixin Target",
                  contextMenuGroupId: "9_cutcopypaste",
                  run: () => {
                    const t = targetAt();
                    if (t) ctxRef.current.copy(mixinEntry(t), "Mixin target", t);
                  },
                });
              }}
            />
          </Spin>
        )}
      </div>
    </div>
  );
}
