import React, { useCallback, useEffect, useRef, useState } from "react";
import type { NodeInfo, Snapshot } from "./types.ts";
import { computeFitTransform, hitTest } from "./model.ts";

interface Props {
  nodesList: NodeInfo[];
  snapshot: Snapshot | null;
  selectedIndex: number;
  hoverIndex: number;
  rootFilter: string | null;
  onSelect: (index: number) => void;
  onHoverIndex: (index: number) => void;
}

interface Transform { scale: number; tx: number; ty: number }

function appendNodePath(ctx: CanvasRenderingContext2D, n: NodeInfo) {
  if (n.quad && n.quad.length === 8) {
    ctx.moveTo(n.quad[0], n.quad[1]);
    ctx.lineTo(n.quad[2], n.quad[3]);
    ctx.lineTo(n.quad[4], n.quad[5]);
    ctx.lineTo(n.quad[6], n.quad[7]);
    ctx.closePath();
  } else {
    ctx.rect(n.bounds[0], n.bounds[1], n.bounds[2], n.bounds[3]);
  }
}

export function PreviewCanvas(props: Props) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const [size, setSize] = useState({ w: 400, h: 500 });
  const [showShot, setShowShot] = useState(true);
  const [showBorders, setShowBorders] = useState(true);
  const [showAllBounds, setShowAllBounds] = useState(false);
  const [transform, setTransform] = useState<Transform | null>(null);
  const [fitToken, setFitToken] = useState(0);

  const snap = props.snapshot;
  const imgRef = useRef<HTMLImageElement | null>(null);
  const [imgVersion, setImgVersion] = useState(0);

  useEffect(() => {
    const b64 = snap?.screenshotPngBase64;
    if (!b64) {
      imgRef.current = null;
      setImgVersion((v) => v + 1);
      return;
    }
    const img = new Image();
    img.onload = () => { imgRef.current = img; setImgVersion((v) => v + 1); };
    img.src = "data:image/png;base64," + b64;
  }, [snap?.screenshotPngBase64]);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const ro = new ResizeObserver((entries) => {
      for (const e of entries) {
        const w = Math.max(50, e.contentRect.width);
        const h = Math.max(50, e.contentRect.height);
        setSize({ w, h });
      }
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  useEffect(() => {
    setTransform(null);
  }, [snap?.serial, snap?.pid, snap?.screenshotWidth, snap?.screenshotHeight, fitToken]);

  const getTransform = useCallback((): Transform => {
    if (transform) return transform;
    const iw = snap?.screenshotWidth || 1080;
    const ih = snap?.screenshotHeight || 2340;
    return computeFitTransform(iw, ih, size.w, size.h, 28);
  }, [transform, snap?.screenshotWidth, snap?.screenshotHeight, size.w, size.h]);

  const draw = useCallback(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    const dpr = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(size.w * dpr) || canvas.height !== Math.round(size.h * dpr)) {
      canvas.width = Math.round(size.w * dpr);
      canvas.height = Math.round(size.h * dpr);
    }
    const styles = getComputedStyle(canvas);
    const bg = styles.getPropertyValue("--openidea-bg-elevated").trim() || styles.getPropertyValue("--openidea-bg").trim() || "#f5f5f5";
    const accent = styles.getPropertyValue("--openidea-accent").trim() || "#2f6fed";
    const info = styles.getPropertyValue("--openidea-info").trim() || accent;
    const fg = styles.getPropertyValue("--openidea-fg").trim() || "#222";
    const elevated = styles.getPropertyValue("--openidea-bg-elevated").trim() || "#fff";

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, size.w, size.h);

    const t = getTransform();
    ctx.save();
    ctx.translate(t.tx, t.ty);
    ctx.scale(t.scale, t.scale);

    const iw = snap?.screenshotWidth || imgRef.current?.naturalWidth || 0;
    const ih = snap?.screenshotHeight || imgRef.current?.naturalHeight || 0;
    const img = imgRef.current;
    if (showShot && img && img.complete && iw > 0 && ih > 0) {
      ctx.drawImage(img, 0, 0, iw, ih);
    } else if (!showShot && iw > 0 && ih > 0) {
      ctx.fillStyle = elevated;
      ctx.fillRect(0, 0, iw, ih);
    }

    const nodes = props.nodesList;
    const rf = props.rootFilter;

    if (showBorders && showAllBounds) {
      ctx.strokeStyle = accent;
      ctx.globalAlpha = 0.22;
      ctx.lineWidth = 1 / t.scale;
      ctx.beginPath();
      for (let i = 0; i < nodes.length; i++) {
        const n = nodes[i];
        if (rf && n.rootId !== rf) continue;
        const [bx, by, bw, bh] = n.bounds;
        if (bw <= 0 || bh <= 0) continue;
        appendNodePath(ctx, n);
      }
      ctx.stroke();
      ctx.globalAlpha = 1;
    }

    const drawBox = (idx: number, color: string, selected: boolean) => {
      if (idx < 0 || idx >= nodes.length) return;
      const n = nodes[idx];
      if (rf && n.rootId !== rf) return;
      const [bx, by, bw, bh] = n.bounds;
      if (bw <= 0 || bh <= 0) return;
      ctx.save();
      ctx.globalAlpha = selected ? 0.14 : 0.08;
      ctx.fillStyle = color;
      ctx.beginPath();
      appendNodePath(ctx, n);
      ctx.fill();
      ctx.globalAlpha = 1;
      ctx.strokeStyle = color;
      ctx.lineWidth = (selected ? 2.2 : 1.6) / t.scale;
      ctx.stroke();
      ctx.restore();
    };

    if (props.hoverIndex !== props.selectedIndex) drawBox(props.hoverIndex, info, false);
    drawBox(props.selectedIndex, accent, true);
    ctx.restore();

    const drawLabel = (idx: number, color: string, dyOffset = 0) => {
      if (idx < 0 || idx >= nodes.length) return;
      const n: NodeInfo = nodes[idx];
      if (rf && n.rootId !== rf) return;
      const [bx, by, bw, bh] = n.bounds;
      if (bw <= 0 || bh <= 0) return;
      const sx = bx * t.scale + t.tx;
      const sy = by * t.scale + t.ty + bh * t.scale;
      const text = n.shortName + " (" + bw + "×" + bh + ")";
      ctx.font = "11px " + (styles.getPropertyValue("--openidea-font-mono").trim() || "monospace");
      const tw = ctx.measureText(text).width + 12;
      let lx = Math.max(4, Math.min(sx, size.w - tw - 4));
      let ly = sy + 6 + dyOffset;
      if (ly + 20 > size.h) ly = by * t.scale + t.ty - 24 + dyOffset;
      ly = Math.max(4, ly);
      ctx.fillStyle = elevated;
      ctx.strokeStyle = color;
      ctx.lineWidth = 1;
      ctx.beginPath();
      if (typeof ctx.roundRect === "function") ctx.roundRect(lx, ly, tw, 20, 4);
      else ctx.rect(lx, ly, tw, 20);
      ctx.fill();
      ctx.stroke();
      ctx.fillStyle = fg;
      ctx.textBaseline = "middle";
      ctx.fillText(text, lx + 6, ly + 10);
    };
    drawLabel(props.selectedIndex, accent, 0);
  }, [size.w, size.h, snap?.screenshotWidth, snap?.screenshotHeight, props.nodesList, props.selectedIndex, props.hoverIndex, props.rootFilter, showShot, showBorders, showAllBounds, getTransform, imgVersion]);

  useEffect(() => { draw(); }, [draw]);

  const dragRef = useRef<{ sx: number; sy: number; otx: number; oty: number; moved: boolean } | null>(null);
  const [cursor, setCursor] = useState("default");

  const screenPoint = (clientX: number, clientY: number) => {
    const rect = canvasRef.current?.getBoundingClientRect();
    if (!rect) return { x: 0, y: 0 };
    const t = getTransform();
    return { x: (clientX - rect.left - t.tx) / t.scale, y: (clientY - rect.top - t.ty) / t.scale };
  };

  useEffect(() => {
    const c = canvasRef.current;
    if (!c) return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const rect = c.getBoundingClientRect();
      const cx = e.clientX - rect.left;
      const cy = e.clientY - rect.top;
      const t = getTransform();
      const factor = e.deltaY < 0 ? 1.12 : 1 / 1.12;
      const ns = Math.max(0.04, Math.min(10, t.scale * factor));
      setTransform({ scale: ns, tx: cx - (cx - t.tx) * (ns / t.scale), ty: cy - (cy - t.ty) * (ns / t.scale) });
    };
    c.addEventListener("wheel", onWheel, { passive: false });
    return () => c.removeEventListener("wheel", onWheel);
  }, [getTransform]);

  const zoomBy = (factor: number) => {
    const t = getTransform();
    const ns = Math.max(0.04, Math.min(10, t.scale * factor));
    const cx = size.w / 2, cy = size.h / 2;
    setTransform({ scale: ns, tx: cx - (cx - t.tx) * (ns / t.scale), ty: cy - (cy - t.ty) * (ns / t.scale) });
  };

  const tNow = getTransform();
  const hasImage = Boolean(snap?.screenshotPngBase64);

  return (
    <div className="panel preview-panel">
      <div className="panel-header">
        <span className="panel-title">Preview</span>
        <div className="header-toggles">
          <label className="mini-check" title="Show captured screen screenshot">
            <input type="checkbox" checked={showShot} onChange={(e) => setShowShot(e.target.checked)} disabled={!hasImage} /> Screenshot
          </label>
          <label className="mini-check" title="Highlight hovered and selected view bounds">
            <input type="checkbox" checked={showBorders} onChange={(e) => setShowBorders(e.target.checked)} /> Borders
          </label>
          <label className="mini-check" title="Draw outlines for all views">
            <input type="checkbox" checked={showAllBounds} onChange={(e) => setShowAllBounds(e.target.checked)} disabled={!showBorders} /> All
          </label>
        </div>
      </div>
      <div ref={wrapRef} className="canvas-wrap">
        <canvas
          ref={canvasRef}
          className="preview-canvas"
          style={{ width: size.w, height: size.h, cursor }}
          aria-label="Layout preview canvas"
          onPointerDown={(e) => {
            if (e.button !== 0 && e.button !== 1) return;
            const t = getTransform();
            dragRef.current = { sx: e.clientX, sy: e.clientY, otx: t.tx, oty: t.ty, moved: false };
            e.currentTarget.setPointerCapture(e.pointerId);
            setCursor("grabbing");
          }}
          onPointerMove={(e) => {
            const d = dragRef.current;
            if (d && e.buttons !== 0) {
              const dx = e.clientX - d.sx;
              const dy = e.clientY - d.sy;
              if (Math.hypot(dx, dy) > 3) d.moved = true;
              if (d.moved) {
                const t = getTransform();
                setTransform({ scale: t.scale, tx: d.otx + dx, ty: d.oty + dy });
              }
              return;
            }
            const p = screenPoint(e.clientX, e.clientY);
            const hit = hitTest(props.nodesList, p.x, p.y, props.rootFilter);
            props.onHoverIndex(hit);
            setCursor(hit >= 0 ? "pointer" : "default");
          }}
          onPointerUp={(e) => {
            const d = dragRef.current;
            dragRef.current = null;
            try { e.currentTarget.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
            if (d && !d.moved && e.button === 0) {
              const p = screenPoint(e.clientX, e.clientY);
              const hit = hitTest(props.nodesList, p.x, p.y, props.rootFilter);
              if (hit >= 0) props.onSelect(hit);
            }
            setCursor("default");
          }}
          onPointerCancel={() => { dragRef.current = null; setCursor("default"); }}
        />
        <div className="canvas-zoom-bar">
          <button type="button" className="icon-btn" title="Zoom out" aria-label="Zoom out" onClick={() => zoomBy(0.8)}>−</button>
          <span className="zoom-label">{Math.round(tNow.scale * 100)}%</span>
          <button type="button" className="icon-btn" title="Zoom in" aria-label="Zoom in" onClick={() => zoomBy(1.25)}>+</button>
          <button type="button" className="text-btn compact" onClick={() => setFitToken((v) => v + 1)}>Fit</button>
        </div>
        {!snap ? (
          <div className="canvas-empty">
            <div>Select a debuggable app process above to inspect its view hierarchy.</div>
          </div>
        ) : !hasImage ? (
          <div className="canvas-badge">Screenshot unavailable — showing component tree</div>
        ) : null}
      </div>
    </div>
  );
}
