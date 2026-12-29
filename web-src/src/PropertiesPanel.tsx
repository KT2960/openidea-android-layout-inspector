import React, { useMemo, useState } from "react";
import type { NodeInfo, PropertyItem, PropsResult } from "./types.ts";
import { colorValueToCss, groupProperties } from "./model.ts";

interface Props {
  node: NodeInfo | null;
  propsData: PropsResult | null;
  loading: boolean;
  onRefresh: () => void;
  onOpenSource: () => void;
  readOnly?: boolean;
  emptyText?: string;
}

function PropRow({ p }: { p: PropertyItem }) {
  const cssColor = p.type === "COLOR" ? colorValueToCss(p.value, p.colorInt) : null;
  return (
    <div className="prop-row">
      <div className="prop-name" title={(p.namespace ? p.namespace + ":" : "") + p.name + " (" + p.type + ") " + p.section}>
        {p.name}
      </div>
      <div className="prop-value" title={p.value}>
        {cssColor ? <span className="color-swatch" style={{ backgroundColor: cssColor }} aria-hidden="true" /> : null}
        {p.type === "BOOLEAN" ? (
          <span className={"bool-tag" + (p.boolValue ? " on" : "")}>{p.value}</span>
        ) : (
          <span className="prop-value-text">{p.value === "" ? "—" : p.value}</span>
        )}
      </div>
    </div>
  );
}

export function PropertiesPanel(props: Props) {
  const [query, setQuery] = useState("");
  const groups = useMemo(() => groupProperties(props.propsData?.properties ?? [], query), [props.propsData, query]);
  const n = props.node;

  return (
    <div className="panel props-panel">
      <div className="panel-header">
        <span className="panel-title">Attributes</span>
        {!props.readOnly ? (
        <button
          type="button"
          className="icon-btn"
          title="Fetch fresh attributes from the app"
          aria-label="Refresh attributes"
          onClick={props.onRefresh}
          disabled={!n || props.loading}
        >
          <svg width="13" height="13" viewBox="0 0 16 16" aria-hidden="true">
            <path d="M13 8a5 5 0 1 1-1.5-3.5M13 2.5v2.7h-2.7" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" />
          </svg>
        </button>
        ) : null}
      </div>

      {n ? (
        <div className="node-summary">
          <div className="node-title">{n.shortName}</div>
          <div className="node-full" title={n.className}>{n.className}</div>
          <div className="node-meta">
            <span>bounds</span>
            <code>{n.bounds[0]}, {n.bounds[1]} · {n.bounds[2]}×{n.bounds[3]} px</code>
          </div>
          {n.resourceId ? <div className="node-meta"><span>id</span><code title={n.resourceId}>{n.resourceId}</code></div> : null}
          {n.layoutResource ? <div className="node-meta"><span>layout</span><code title={n.layoutResource}>{n.layoutResource}</code></div> : null}
          {n.text ? <div className="node-meta"><span>text</span><code title={n.text}>{n.text.length > 60 ? n.text.slice(0, 60) + "…" : n.text}</code></div> : null}
          <div className="summary-actions">
            <button type="button" className="text-btn" onClick={props.onOpenSource} title="Find matching layout XML or resource id in the project">
              Jump to Source
            </button>
          </div>
        </div>
      ) : (
        <div className="node-summary muted-summary">Select a view in the tree or preview to inspect its attributes.</div>
      )}

      {n ? (
        <>
          <div className="filter-bar">
            <input
              type="text"
              className="input filter-input"
              placeholder="Filter attributes..."
              aria-label="Filter attributes"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              onKeyDown={(e) => { if (e.key === "Escape") setQuery(""); }}
            />
          </div>
          <div className="props-scroll">
            {!props.propsData || props.propsData.viewId !== n.viewId ? (
              <div className="empty-hint small">{props.loading ? "Loading attributes..." : (props.emptyText || "No attributes loaded")}</div>
            ) : groups.length === 0 ? (
              <div className="empty-hint small">No matching attributes</div>
            ) : (
              groups.map((g) => (
                <details className="prop-group" key={g.section} open>
                  <summary>{g.label}<span className="count-badge">{g.items.length}</span></summary>
                  <div className="prop-list">
                    {g.items.map((p, i) => <PropRow key={p.name + ":" + i} p={p} />)}
                  </div>
                </details>
              ))
            )}
          </div>
        </>
      ) : null}
    </div>
  );
}
