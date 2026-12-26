import { useEffect, useState } from "react";
import { Checkbox, List, Spin, Tag, Typography } from "antd";
import { fetchReferences } from "../api";
import { messageOf, readableDescriptor } from "../util";
import type { ReferenceGroup, ReferenceItem } from "../types";
import type { ViewTab } from "../tabs";
import { targetKey, targetTitle } from "../tokens";
import { useOpenClass } from "../openClass";

const KIND_COLOR: Record<string, string> = { class: "blue", method: "green", field: "gold" };

export function ReferencesView({ tab }: { tab: ViewTab }) {
  const openClass = useOpenClass();
  const query = targetKey(tab.target);
  const { member } = tab.target;
  const [overrides, setOverrides] = useState(false);
  const [data, setData] = useState<ReferenceGroup | undefined>(undefined);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | undefined>(undefined);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(undefined);
    fetchReferences(tab.version, query, tab.namespace, overrides, controller.signal)
      .then((r) => {
        setData(r);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(messageOf(err));
        setLoading(false);
      });
    return () => controller.abort();
  }, [tab.version, query, tab.namespace, overrides]);

  // Opens at the first use inside the method that holds the reference.
  const open = (item: ReferenceItem) => {
    const member =
      item.kind !== "class" && item.member
        ? { type: item.kind as "method" | "field", name: item.member, descriptor: item.descriptor ?? "" }
        : undefined;
    openClass({
      names: { [tab.namespace]: item.owner },
      version: tab.version,
      namespace: tab.namespace,
      reveal: { targets: { [tab.namespace]: { className: item.owner, member } }, use: tab.target },
    });
  };

  if (error) return <p className="hint error codeview-message">{error}</p>;

  return (
    <Spin spinning={loading} classNames={{ root: "codeview-spin" }}>
      <div style={{ padding: "0.5rem 1rem", overflow: "auto", height: "100%" }}>
        <Typography.Text type="secondary">
          {data ? `${data.references.length} reference${data.references.length === 1 ? "" : "s"} to ` : "References to "}
          <code>{targetTitle(tab.target)}</code>
        </Typography.Text>{" "}
        {member?.type === "method" && member.name !== "<init>" && (
          <Checkbox
            checked={overrides}
            onChange={(e) => setOverrides(e.target.checked)}
            title="Also the calls of every method that this one overrides or that overrides it"
          >
            With overrides
          </Checkbox>
        )}
        <List
          size="small"
          dataSource={data?.references ?? []}
          renderItem={(item) => (
            <List.Item
              style={{ cursor: "pointer" }}
              onClick={() => open(item)}
              actions={[<Tag key="k" color={KIND_COLOR[item.kind]}>{item.kind}</Tag>]}
            >
              <span>
                <strong>{item.ownerSimple}</strong>
                {item.member && (
                  <span title={item.descriptor ?? undefined}>
                    .{item.member}
                    {item.descriptor && <span className="dim">{readableDescriptor(item.descriptor)}</span>}
                  </span>
                )}
                {item.via && <span className="hint"> via {item.via.slice(item.via.lastIndexOf("/") + 1)}</span>}
              </span>
            </List.Item>
          )}
        />
      </div>
    </Spin>
  );
}
