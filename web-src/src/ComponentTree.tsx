import React, { useEffect, useMemo, useRef, useState } from "react";
import type { NodeInfo, VisibleRow } from "./types.ts";
import { computeVisibleRows, formatNodeSubtitle, ROW_HEIGHT } from "./model.ts";

interface Props {
  nodes: NodeInfo[];
  expandedIds: Set<string>;
  selectedViewId: string | null;
  hoverViewId: string | null;
  query: string;
  rootFilter: string | null;
  onToggle: (index: number) => void;
  onSelect: (index: number) => void;
  onHover: (viewId: string | null) => void;
  onOpenSource: (index: number) => void;
  onQueryChange: (q: string) => void;
}

function kindClass(n: NodeInfo): string {
  const s = n.shortName;
  if (s.includes("Compose")) return "kind kind-compose";
  if (s.includes("EditText")) return "kind kind-input";
  if (s.includes("Button")) return "kind kind-button";
  if (s.includes("Text")) return "kind kind-text";
  if (s.includes("Image")) return "kind kind-image";
  if (s.includes("Layout") || s === "View" || s === "DecorView" || s.includes("ViewGroup")) return "kind kind-container";
  return "kind kind-view";
}

function Chevron({ open }: { open: boolean }) {
  return (
    <svg width="12" height="12" viewBox="0 0 12 12" style={{ transform: open ? "rotate(90deg)" : "none" }} aria-hidden="true">
      <path d="M4 2.5 8 6l-4 3.5" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

export function ComponentTree(props: Props) {
  const { nodes, expandedIds, query, rootFilter } = props;
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const [scrollTop, setScrollTop] = useState(0);
  const [viewH, setViewH] = useState(400);

  const indexByViewId = useMemo(() => {
    const m = new Map<string, number>();
    nodes.forEach((n, i) => { if (!m.has(n.viewId)) m.set(n.viewId, i); });
    return m;
  }, [nodes]);

  const expandedIndexSet = useMemo(() => {
    const s = new Set<number>();
    for (const id of expandedIds) {
      const idx = indexByViewId.get(id);
      if (idx !== undefined) s.add(idx);
    }
    return s;
  }, [expandedIds, indexByViewId]);

  const rows: VisibleRow[] = useMemo(() => {
    const all = computeVisibleRows(nodes, expandedIndexSet, query);
    if (!rootFilter) return all;
    return all.filter((r) => nodes[r.index]?.rootId === rootFilter);
  }, [nodes, expandedIndexSet, query, rootFilter]);

  const selectedRowPos = useMemo(() => {
    if (!props.selectedViewId) return -1;
    return rows.findIndex((r) => nodes[r.index]?.viewId === props.selectedViewId);
  }, [rows, nodes, props.selectedViewId]);

  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const ro = new ResizeObserver((entries) => {
      for (const e of entries) setViewH(e.contentRect.height);
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  useEffect(() => {
    const el = scrollRef.current;
    if (!el || selectedRowPos < 0) return;
    const top = selectedRowPos * ROW_HEIGHT;
    const bottom = top + ROW_HEIGHT;
    if (top < el.scrollTop) el.scrollTop = top;
    else if (bottom > el.scrollTop + viewH) el.scrollTop = bottom - viewH;
  }, [selectedRowPos, viewH]);

  const start = Math.max(0, Math.floor(scrollTop / ROW_HEIGHT) - 10);
  const end = Math.min(rows.length, Math.ceil((scrollTop + viewH) / ROW_HEIGHT) + 10);

  const moveSelection = (nextPos: number) => {
    if (nextPos < 0 || nextPos >= rows.length) return;
    props.onSelect(rows[nextPos].index);
  };

  const onKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      moveSelection(selectedRowPos < 0 ? 0 : Math.min(rows.length - 1, selectedRowPos + 1));
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      moveSelection(selectedRowPos <= 0 ? 0 : selectedRowPos - 1);
    } else if (e.key === "ArrowRight" && selectedRowPos >= 0) {
      e.preventDefault();
      const r = rows[selectedRowPos];
      if (!r.expanded && r.hasChildren) props.onToggle(r.index);
      else moveSelection(selectedRowPos + 1);
    } else if (e.key === "ArrowLeft" && selectedRowPos >= 0) {
      e.preventDefault();
      const r = rows[selectedRowPos];
      if (r.expanded && r.hasChildren && !query) props.onToggle(r.index);
      else {
        const n = nodes[r.index];
        if (n.parent >= 0) {
          const parentRow = rows.findIndex((x) => x.index === n.parent);
          if (parentRow >= 0) moveSelection(parentRow);
        }
      }
    } else if (e.key === "Enter" && selectedRowPos >= 0) {
      e.preventDefault();
      const r = rows[selectedRowPos];
      if (r.hasChildren) props.onToggle(r.index);
      else if (nodes[r.index]?.layoutResource) props.onOpenSource(r.index);
    }
  };

  return (
    <div className="panel tree-panel">
      <div className="panel-header">
        <span className="panel-title">Component Tree</span>
        <span className="count-badge">{rows.length}/{nodes.length}</span>
      </div>
      <div className="filter-bar">
        <input
          type="text"
          className="input filter-input"
          placeholder="Filter class, text or id..."
          aria-label="Filter component tree"
          value={query}
          onChange={(e) => props.onQueryChange(e.target.value)}
          onKeyDown={(e) => { if (e.key === "Escape") props.onQueryChange(""); }}
        />
      </div>
      <div
        ref={scrollRef}
        className="tree-scroll"
        role="tree"
        aria-label="Component hierarchy"
        tabIndex={0}
        onKeyDown={onKeyDown}
        onScroll={(e) => setScrollTop(e.currentTarget.scrollTop)}
        onMouseLeave={() => props.onHover(null)}
      >
        {rows.length === 0 ? (
          <div className="empty-hint small">{nodes.length === 0 ? "No views captured" : "No matching views"}</div>
        ) : (
          <div className="tree-spacer" style={{ height: rows.length * ROW_HEIGHT }}>
            {rows.slice(start, end).map((r, k) => {
              const i = start + k;
              const n = nodes[r.index];
              if (!n) return null;
              const isSelected = props.selectedViewId === n.viewId;
              const isHover = props.hoverViewId === n.viewId;
              const sub = formatNodeSubtitle(n);
              return (
                <div
                  key={r.index + ":" + n.viewId}
                  role="treeitem"
                  aria-selected={isSelected}
                  aria-expanded={r.hasChildren ? r.expanded : undefined}
                  className={"tree-row" + (isSelected ? " selected" : "") + (isHover && !isSelected ? " hovered" : "")}
                  style={{ top: i * ROW_HEIGHT, height: ROW_HEIGHT, paddingLeft: 6 + r.depth * 14 }}
                  onClick={() => props.onSelect(r.index)}
                  onDoubleClick={() => { if (n.layoutResource || n.resourceId) props.onOpenSource(r.index); }}
                  onMouseEnter={() => props.onHover(n.viewId)}
                >
                  <button
                    type="button"
                    className={"twistie" + (r.hasChildren ? "" : " invisible")}
                    aria-label={r.expanded ? "Collapse " + n.shortName : "Expand " + n.shortName}
                    tabIndex={-1}
                    onClick={(e) => { e.stopPropagation(); if (r.hasChildren) props.onToggle(r.index); }}
                  >
                    <Chevron open={r.expanded} />
                  </button>
                  <span className={kindClass(n)} aria-hidden="true" />
                  <span className="row-label" title={n.className}>{n.shortName}</span>
                  {sub ? <span className="row-sub" title={sub}>{sub}</span> : null}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
}
