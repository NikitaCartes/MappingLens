import { useEffect, useState } from "react";
import { searchSource } from "../api";
import { messageOf, simpleClassName } from "../util";
import type { SourceNamespace, SourceSearchResponse } from "../types";
import { useOpenClass } from "../openClass";

interface Props {
  query: string;
  version?: string;
  namespace: SourceNamespace;
}

/** The files whose decompiled source holds the words of the query, in the selected version or in all. */
export function SourceResults({ query, version, namespace }: Props) {
  const openClass = useOpenClass();
  const [everywhere, setEverywhere] = useState(false);
  const [response, setResponse] = useState<SourceSearchResponse | undefined>(undefined);
  const [error, setError] = useState<string | undefined>(undefined);
  const [loading, setLoading] = useState(false);

  const q = query.trim();
  const searched = everywhere ? undefined : version;
  useEffect(() => {
    setResponse(undefined);
    setError(undefined);
    if (!q || !version) return;
    const controller = new AbortController();
    setLoading(true);
    searchSource(q, namespace, searched, controller.signal)
      .then(setResponse)
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(messageOf(err));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [q, namespace, searched, version]);

  return (
    <div className="results">
      <div className="source-head">
        <label className="checkbox">
          <input type="checkbox" checked={everywhere} onChange={(e) => setEverywhere(e.target.checked)} />
          All versions
        </label>
        {q && loading && <span>Searching…</span>}
        {response && (
          <span>
            {response.totalFiles > response.results.length && `the best ${response.results.length} of `}
            {response.totalFiles.toLocaleString()} files
          </span>
        )}
      </div>
      {!q ? (
        <p className="hint">Type words of the source in the order they stand, for example level.getBlockState(pos</p>
      ) : (
        error && <p className="hint error">{error}</p>
      )}
      {response?.results.map((hit) => {
        const open = (line?: number) =>
          openClass({
            names: { [namespace]: hit.class },
            version: searched ?? hit.lastVersion,
            namespace,
            reveal: line ? { line } : undefined,
          });
        return (
          <div key={hit.path} className="result">
            <div className="result-head">
              <button type="button" className="result-name result-open" title={hit.class} onClick={() => open(hit.lines[0]?.line)}>
                {simpleClassName(hit.class)}
              </button>
              <span className="result-desc">
                {hit.matches}× · {hit.firstVersion === hit.lastVersion ? hit.lastVersion : `${hit.firstVersion} – ${hit.lastVersion}`}
              </span>
            </div>
            {hit.lines.map((l) => (
              <button key={l.line} type="button" className="source-line" title={l.text} onClick={() => open(l.line)}>
                <span className="dim">{l.line}</span> {l.text}
              </button>
            ))}
          </div>
        );
      })}
    </div>
  );
}
