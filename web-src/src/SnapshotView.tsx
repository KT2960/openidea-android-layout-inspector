import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { NodeInfo, PropsResult, Snapshot } from "./types.ts";
import { ancestorChain, initialExpanded } from "./model.ts";
import { ComponentTree } from "./ComponentTree.tsx";
import { PreviewCanvas } from "./PreviewCanvas.tsx";
import { PropertiesPanel } from "./PropertiesPanel.tsx";
import { bridge } from "./bridge.ts";

interface Props {
  snapshot: Snapshot;
  properties: Record<string, PropsResult>;
  fileName: string;
  subtitle?: string;
  onBack?: () => void;
  onSaveAs?: () => void;
  onOpenFile?: () => void;
}

function initialExpandedIds(nodes: NodeInfo[]): Set<string> {
  const out = new Set<string>();
  for (const idx of initialExpanded(nodes, 4)) { if (nodes[idx]) out.add(nodes[idx].viewId); }
  return out;
}

export function SnapshotView(props: Props) {
  const { snapshot } = props;
  const [expandedIds, setExpandedIds] = useState<Set<string>>(() => initialExpandedIds(snapshot.nodes));
  const [selectedViewId, setSelectedViewId] = useState<string | null>(null);
  const [hoverViewId, setHoverViewId] = useState<string | null>(null);
  const [treeQuery, setTreeQuery] = useState("");
  const [rootFilter, setRootFilter] = useState<string | null>(null);
  const [leftW, setLeftW] = useState(290);
  const [rightW, setRightW] = useState(330);
  const [statusText, setStatusText] = useState("Offline snapshot · attributes from cache");
  const propsRef = useRef(props);
  propsRef.current = props;

  useEffect(() => {
    setExpandedIds(initialExpandedIds(snapshot.nodes));
    setSelectedViewId(null);
    setHoverViewId(null);
    setTreeQuery("");
    setRootFilter(null);
    setStatusText("Offline snapshot · " + snapshot.nodeCount + " views");
  }, [snapshot]);

  const nodeIndexByViewId = useMemo(() => {
    const m = new Map<string, number>();
    snapshot.nodes.forEach((n, i) => { if (!m.has(n.viewId)) m.set(n.viewId, i); });
    return m;
  }, [snapshot]);

  const selectedIndex = selectedViewId ? (nodeIndexByViewId.get(selectedViewId) ?? -1) : -1;
  const selectedNode = selectedIndex >= 0 ? snapshot.nodes[selectedIndex] : null;
  const hoverIndex = hoverViewId ? (nodeIndexByViewId.get(hoverViewId) ?? -1) : -1;
  const propsData: PropsResult | null = selectedNode ? (props.properties[selectedNode.viewId] ?? null) : null;

  const onToggle = useCallback((index: number) => {
    const vid = snapshot.nodes[index]?.viewId;
    if (!vid) return;
    setExpandedIds((prev) => { const next = new Set(prev); if (next.has(vid)) next.delete(vid); else next.add(vid); return next; });
  }, [snapshot]);

  const onSelect = useCallback((index: number) => {
    const n = snapshot.nodes[index];
    if (!n) return;
    setSelectedViewId(n.viewId);
    setExpandedIds((prev) => {
      const next = new Set(prev);
      for (const a of ancestorChain(snapshot.nodes, index)) if (snapshot.nodes[a]) next.add(snapshot.nodes[a].viewId);
      return next;
    });
  }, [snapshot]);

  const onOpenSource = useCallback(async (index: number) => {
    const n = snapshot.nodes[index];
    if (!n) return;
    try {
      await bridge.wasmCall("open-source", { resourceId: n.resourceId ?? "", layoutResource: n.layoutResource ?? "" }, 30000);
      setStatusText("Opened layout XML in editor");
    } catch (e) {
      setStatusText(e instanceof Error ? e.message : String(e));
    }
  }, [snapshot]);

  const startResize = (side: "left" | "right", e: React.PointerEvent<HTMLDivElement>) => {
    e.preventDefault();
    const startX = e.clientX;
    const startW = side === "left" ? leftW : rightW;
    const target = e.currentTarget;
    target.setPointerCapture(e.pointerId);
    const onMove = (ev: PointerEvent) => {
      const dx = ev.clientX - startX;
      if (side === "left") setLeftW(Math.max(200, Math.min(560, startW + dx)));
      else setRightW(Math.max(240, Math.min(560, startW - dx)));
    };
    const onUp = () => {
      target.removeEventListener("pointermove", onMove);
      target.removeEventListener("pointerup", onUp);
      target.removeEventListener("pointercancel", onUp);
    };
    target.addEventListener("pointermove", onMove);
    target.addEventListener("pointerup", onUp);
    target.addEventListener("pointercancel", onUp);
  };

  const when = new Date(snapshot.capturedAtMs || Date.now()).toLocaleString();

  return (
    <div className="snapshot-view-root">
      <div className="snapshot-bar" role="region" aria-label="Offline snapshot bar">
        <span className="snapshot-badge">OFFLINE</span>
        <strong className="snapshot-name" title={props.fileName}>{props.fileName}</strong>
        <span className="snapshot-meta">{props.subtitle || (snapshot.packageName + " · captured " + when + " · " + Object.keys(props.properties).length + " attribute sets cached")}</span>
        <div className="toolbar-spacer" />
        <div className="toolbar-group">
          {props.onSaveAs ? <button type="button" className="toolbar-btn" onClick={props.onSaveAs} title="Save a copy of this snapshot to a .oialayout file">Save As…</button> : null}
          {props.onOpenFile ? <button type="button" className="toolbar-btn" onClick={props.onOpenFile} title="Open another .oialayout snapshot file">Open…</button> : null}
          {props.onBack ? <button type="button" className="toolbar-btn primary" onClick={props.onBack} title="Return to live device inspection">Back to Device</button> : null}
        </div>
      </div>
      <div className="workspace">
        <div className="col-wrap" style={{ width: leftW, maxWidth: "36%" }}>
          <ComponentTree
            nodes={snapshot.nodes}
            expandedIds={expandedIds}
            selectedViewId={selectedViewId}
            hoverViewId={hoverViewId}
            query={treeQuery}
            rootFilter={rootFilter}
            onToggle={onToggle}
            onSelect={onSelect}
            onHover={setHoverViewId}
            onOpenSource={(idx) => void onOpenSource(idx)}
            onQueryChange={setTreeQuery}
          />
        </div>
        <div className="splitter" role="separator" aria-orientation="vertical" onPointerDown={(e) => startResize("left", e)} />
        <div className="center-col">
          <PreviewCanvas
            nodesList={snapshot.nodes}
            snapshot={snapshot}
            selectedIndex={selectedIndex}
            hoverIndex={hoverIndex}
            rootFilter={rootFilter}
            onSelect={onSelect}
            onHoverIndex={(idx) => setHoverViewId(idx >= 0 ? (snapshot.nodes[idx]?.viewId ?? null) : null)}
          />
        </div>
        <div className="splitter" role="separator" aria-orientation="vertical" onPointerDown={(e) => startResize("right", e)} />
        <div className="col-wrap" style={{ width: rightW, maxWidth: "40%" }}>
          <PropertiesPanel
            node={selectedNode}
            propsData={propsData}
            loading={false}
            onRefresh={() => {}}
            onOpenSource={() => { if (selectedIndex >= 0) void onOpenSource(selectedIndex); }}
            readOnly={true}
            emptyText="Attributes were not cached for this view in the snapshot file"
          />
        </div>
      </div>
      <div className="status-bar" role="status" aria-live="polite">
        <div className="status-left"><span className="status-msg info">{statusText}</span></div>
        <div className="status-right">
          <span>{snapshot.nodeCount} views</span>
          {snapshot.screenshotWidth ? <span>{snapshot.screenshotWidth}×{snapshot.screenshotHeight}</span> : null}
          <span>Read-only snapshot</span>
        </div>
      </div>
    </div>
  );
}