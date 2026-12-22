import { useEffect, useState } from "react";
import { Checkbox, Spin, Table, Typography } from "antd";
import { fetchHistory } from "../api";
import { useOpenClass } from "../openClass";
import type { ViewTab } from "../tabs";
import { targetKey, targetTitle } from "../tokens";
import type { HistorySpan, SourceNamespace } from "../types";
import { messageOf } from "../util";
import { spanRange } from "./ValidateView";

/** What the class or the member was called in one span, a line for each overload. */
function names(span: HistorySpan, namespace: SourceNamespace): string[] {
  if (!span.members?.length) return [span[namespace] ?? span.intermediary ?? ""];
  return span.members.map(
    (m) => (m[namespace] ?? m.intermediary ?? "") + ((namespace === "mojmap" ? m.mojmapDescriptor : null) ?? m.intermediaryDescriptor ?? ""),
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
    </div>
  );
}
