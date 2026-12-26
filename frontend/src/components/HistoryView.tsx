import { useEffect, useState } from "react";
import { Checkbox, Spin, Table, Tag, Typography } from "antd";
import { fetchHistory, fetchSourceChanges } from "../api";
import { useOpenClass, useOpenCompare } from "../openClass";
import type { ViewTab } from "../tabs";
import { targetKey, targetTitle } from "../tokens";
import type { HistorySpan, SourceChange, SourceNamespace } from "../types";
import { messageOf, simpleClassName } from "../util";
import { spanRange } from "./ValidateView";

/** What the class or the member was called in one span, a line for each overload. */
function names(span: HistorySpan, namespace: SourceNamespace): string[] {
  if (!span.members?.length) return [span[namespace] ?? span.intermediary ?? ""];
  return span.members.map(
    (m) => (m[namespace] ?? m.intermediary ?? "") + ((namespace === "mojmap" ? m.mojmapDescriptor : null) ?? m.intermediaryDescriptor ?? ""),
  );
}

const CHANGE_COLOR: Record<SourceChange["change"], string> = { added: "green", modified: "blue", moved: "gold", removed: "red" };

/** The versions with another source file of the class. A row opens the comparison with the version before. */
function SourceChanges({ tab, releasesOnly }: { tab: ViewTab; releasesOnly: boolean }) {
  const openCompare = useOpenCompare();
  const { className } = tab.target;
  const [changes, setChanges] = useState<SourceChange[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | undefined>(undefined);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(undefined);
    fetchSourceChanges(className, tab.namespace, releasesOnly, controller.signal)
      .then((r) => {
        setChanges(r.reverse()); // newest first, as the version lists are
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setLoading(false);
      });
    return () => controller.abort();
  }, [className, tab.namespace, releasesOnly]);

  const open = ({ previous, version, path }: SourceChange) => {
    if (previous) openCompare({ from: previous, to: version, file: path, namespace: tab.namespace });
  };

  return (
    <>
      <div className="viewtab-head viewtab-next">
        <Typography.Text type="secondary">
          Versions that changed the source of <code>{simpleClassName(className).split("$")[0]}</code>
          {!loading && !error && ` (${changes.length})`}
        </Typography.Text>
      </div>
      {error ? (
        <p className="hint error">{error}</p>
      ) : (
        <Table<SourceChange>
          size="small"
          loading={loading}
          pagination={false}
          rowKey="version"
          dataSource={changes}
          onRow={(change) => ({
            onClick: () => open(change),
            className: change.previous ? "viewtab-row" : undefined,
            title: change.previous ? `Compare with ${change.previous}` : undefined,
          })}
          columns={[
            { title: "Version", dataIndex: "version", width: 260 },
            {
              title: "Change",
              key: "change",
              render: (_, { change, path }) => (
                <>
                  <Tag color={CHANGE_COLOR[change]}>{change}</Tag>
                  {change === "moved" && <code>{path}</code>}
                </>
              ),
            },
          ]}
        />
      )}
    </>
  );
}

export function HistoryView({ tab }: { tab: ViewTab }) {
  const openClass = useOpenClass();
  const query = targetKey(tab.target);
  const [releasesOnly, setReleasesOnly] = useState(true);
  const [spans, setSpans] = useState<HistorySpan[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | undefined>(undefined);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(undefined);
    fetchHistory(query, tab.namespace, releasesOnly, controller.signal)
      .then((r) => {
        setSpans(r.reverse()); // newest first, as the version lists are
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setLoading(false);
      });
    return () => controller.abort();
  }, [query, tab.namespace, releasesOnly]);

  const open = (span: HistorySpan) => {
    const className = tab.target.member ? span.owner : span[tab.namespace];
    if (className) openClass({ names: { [tab.namespace]: className }, version: span.to, namespace: tab.namespace });
  };

  return (
    <div className="viewtab">
      <div className="viewtab-head">
        <Typography.Text type="secondary">
          History of <code>{targetTitle(tab.target)}</code>
        </Typography.Text>
        <Checkbox checked={releasesOnly} onChange={(e) => setReleasesOnly(e.target.checked)}>
          Releases only
        </Checkbox>
      </div>
      {error ? (
        <p className="hint error">{error}</p>
      ) : (
        <Spin spinning={loading}>
          <Table<HistorySpan>
            size="small"
            pagination={false}
            rowKey="from"
            dataSource={spans}
            onRow={(span) => ({ onClick: () => open(span), className: span.present ? "viewtab-row" : undefined })}
            columns={[
              { title: "Versions", key: "range", width: 260, render: (_, span) => spanRange(span) },
              {
                title: "Name",
                key: "name",
                render: (_, span) =>
                  span.present || span.reason === "inherited" ? (
                    <>
                      {names(span, tab.namespace).map((name) => (
                        <div key={name}>
                          <code>{name}</code>
                        </div>
                      ))}
                      {span.declaredIn && <span className="hint">declared in {span.declaredIn}</span>}
                    </>
                  ) : (
                    <span className="hint">{span.reason ?? "absent"}</span>
                  ),
              },
            ]}
          />
        </Spin>
      )}
      <SourceChanges tab={tab} releasesOnly={releasesOnly} />
    </div>
  );
}
