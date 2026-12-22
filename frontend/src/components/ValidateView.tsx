import { useState } from "react";
import { Button, Checkbox, Input, Select, Space, Table, Tag, Typography } from "antd";
import { validateTarget } from "../api";
import type { ViewTab } from "../tabs";
import type { ValidateSpan, VersionInfo } from "../types";
import { messageOf } from "../util";

const STATUS_COLOR: Record<string, string> = {
  ok: "green",
  renamed: "gold",
  inherited: "gold",
  call_moved: "orange",
  missing: "red",
};

/** `1.20 … 1.21.4 (9)`, or the version alone when the span holds one. */
export function spanRange(span: { from: string; to: string; versions: number }) {
  if (span.from === span.to) return span.from;
  return (
    <>
      {span.from} … {span.to} <span className="hint">({span.versions})</span>
    </>
  );
}

/** Releases before the version of the tab that the range starts at, until the user picks another. */
const DEFAULT_DEPTH = 10;

export function ValidateView({ tab, versions }: { tab: ViewTab; versions: VersionInfo[] }) {
  const { member } = tab.target;
  const [owner, setOwner] = useState(tab.target.className);
  const [method, setMethod] = useState(member?.type === "method" ? member.name : "");
  const [descriptor, setDescriptor] = useState(member?.type === "method" ? member.descriptor : "");
  const [atValue, setAtValue] = useState<"INVOKE" | "FIELD">("INVOKE");
  const [atTarget, setAtTarget] = useState("");
  const [releasesOnly, setReleasesOnly] = useState(true);
  const [to, setTo] = useState(tab.version);
  const [from, setFrom] = useState(() => {
    // The API returns the versions newest first.
    const older = versions.slice(versions.findIndex((v) => v.id === tab.version) + 1).filter((v) => v.releaseType === "release");
    return (older[DEFAULT_DEPTH - 1] ?? older[older.length - 1])?.id ?? tab.version;
  });
  const [spans, setSpans] = useState<ValidateSpan[] | undefined>(undefined);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);

  const options = versions.map((v) => ({ value: v.id, label: v.id }));

  const run = () => {
    setLoading(true);
    setError(undefined);
    const at = atTarget.trim() ? { value: atValue, target: atTarget.trim() } : undefined;
    validateTarget(
      { owner: owner.trim(), method: method.trim(), descriptor: descriptor.trim() || undefined, at },
      from,
      to,
      tab.namespace,
      releasesOnly,
    )
      .then((r) => setSpans(r.reverse()))
      .catch((err: unknown) => {
        setSpans(undefined);
        setError(messageOf(err));
      })
      .finally(() => setLoading(false));
  };

  return (
    <div className="viewtab">
      <Typography.Text type="secondary">Does this mixin target still apply in each version? ({tab.namespace} names)</Typography.Text>
      <form
        className="validate-form"
        onSubmit={(e) => {
          e.preventDefault();
          run();
        }}
      >
        <label>
          Class
          <Input size="small" value={owner} onChange={(e) => setOwner(e.target.value)} />
        </label>
        <label>
          Method
          <Input size="small" value={method} placeholder="tick" onChange={(e) => setMethod(e.target.value)} />
        </label>
        <label>
          Descriptor
          <Input
            size="small"
            value={descriptor}
            placeholder="optional: every overload without it"
            onChange={(e) => setDescriptor(e.target.value)}
          />
        </label>
        <label>
          @At target
          <Space.Compact block>
            <Select
              size="small"
              style={{ width: 100 }}
              value={atValue}
              onChange={setAtValue}
              options={[
                { value: "INVOKE", label: "INVOKE" },
                { value: "FIELD", label: "FIELD" },
              ]}
            />
            <Input
              size="small"
              value={atTarget}
              placeholder="optional: owner:name:descriptor"
              onChange={(e) => setAtTarget(e.target.value)}
            />
          </Space.Compact>
        </label>
        <div className="viewtab-head">
          <Select size="small" showSearch style={{ width: 170 }} value={from} options={options} onChange={setFrom} />
          <span className="compare-arrow">→</span>
          <Select size="small" showSearch style={{ width: 170 }} value={to} options={options} onChange={setTo} />
          <Checkbox checked={releasesOnly} onChange={(e) => setReleasesOnly(e.target.checked)}>
            Releases only
          </Checkbox>
          <Button size="small" type="primary" htmlType="submit" loading={loading} disabled={!owner.trim() || !method.trim()}>
            Validate
          </Button>
        </div>
      </form>
      {error && <p className="hint error">{error}</p>}
      {spans && (
        <Table<ValidateSpan>
          size="small"
          pagination={false}
          rowKey="from"
          dataSource={spans}
          columns={[
            { title: "Versions", key: "range", width: 260, render: (_, span) => spanRange(span) },
            {
              title: "Verdict",
              dataIndex: "status",
              width: 120,
              render: (status: string) => <Tag color={STATUS_COLOR[status]}>{status}</Tag>,
            },
            {
              title: "Detail",
              key: "detail",
              render: (_, span) => (
                <>
                  {span.atCount != null && <div>{span.atCount} matching instructions</div>}
                  {span.closest && <code>{span.closest}</code>}
                  {span.movedTo && <code>{span.movedTo}</code>}
                  {span.reason && <div className="hint">{span.reason}</div>}
                </>
              ),
            },
          ]}
        />
      )}
    </div>
  );
}
