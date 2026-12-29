import type { NodeInfo, PropertyItem, VisibleRow } from "./types.ts";

export const ROW_HEIGHT = 24;

export function buildChildrenMap(nodes: NodeInfo[]): Map<number, number[]> {
  const map = new Map<number, number[]>();
  for (let i = 0; i < nodes.length; i++) map.set(i, []);
  for (const n of nodes) {
    if (n.parent >= 0 && n.parent < nodes.length) {
      const list = map.get(n.parent);
      if (list) list.push(n.index);
    }
  }
  return map;
}

export function initialExpanded(nodes: NodeInfo[], maxDepth = 4): Set<number> {
  const s = new Set<number>();
  const children = buildChildrenMap(nodes);
  for (let i = 0; i < nodes.length; i++) {
    if (depthOf(nodes, i) < maxDepth && (children.get(i)?.length ?? 0) > 0) s.add(i);
  }
  return s;
}

export function depthOf(nodes: NodeInfo[], index: number): number {
  let d = 0;
  let p = nodes[index]?.parent ?? -1;
  const guard = new Set<number>([index]);
  while (p >= 0 && nodes[p] && !guard.has(p)) {
    d++;
    guard.add(p);
    p = nodes[p].parent;
  }
  return d;
}

export function ancestorChain(nodes: NodeInfo[], index: number): number[] {
  const chain: number[] = [];
  const seen = new Set<number>([index]);
  let p = nodes[index]?.parent ?? -1;
  while (p >= 0 && nodes[p] && !seen.has(p)) {
    chain.push(p);
    seen.add(p);
    p = nodes[p].parent;
  }
  return chain.reverse();
}

export function nodeMatches(n: NodeInfo, q: string): boolean {
  return (
    n.shortName.toLowerCase().includes(q) ||
    n.className.toLowerCase().includes(q) ||
    n.text.toLowerCase().includes(q) ||
    (n.resourceId ?? '').toLowerCase().includes(q)
  );
}

export function computeVisibleRows(nodes: NodeInfo[], expanded: Set<number>, query: string): VisibleRow[] {
  const children = buildChildrenMap(nodes);
  const q = query.trim().toLowerCase();
  const rows: VisibleRow[] = [];

  if (q) {
    const include = new Set<number>();
    for (let i = 0; i < nodes.length; i++) {
      if (nodeMatches(nodes[i], q)) {
        include.add(i);
        for (const a of ancestorChain(nodes, i)) include.add(a);
      }
    }
    const walk = (idx: number, depth: number) => {
      if (!include.has(idx)) return;
      const allKids = children.get(idx) ?? [];
      const kids = allKids.filter((c) => include.has(c));
      rows.push({ index: idx, depth, hasChildren: allKids.length > 0, expanded: true });
      for (const c of kids) walk(c, depth + 1);
    };
    for (let i = 0; i < nodes.length; i++) {
      if (nodes[i].parent === -1) walk(i, 0);
    }
    return rows;
  }

  const walk = (idx: number, depth: number) => {
    const n = nodes[idx];
    if (!n) return;
    const kids = children.get(idx) ?? [];
    const isOpen = expanded.has(idx);
    rows.push({ index: idx, depth, hasChildren: kids.length > 0, expanded: isOpen });
    if (isOpen) {
      for (const c of kids) walk(c, depth + 1);
    }
  };
  for (let i = 0; i < nodes.length; i++) {
    if (nodes[i].parent === -1) walk(i, 0);
  }
  return rows;
}

export function pointInPolygon(x: number, y: number, poly: number[]): boolean {
  if (!poly || poly.length < 6 || poly.length % 2 !== 0) return false;
  let inside = false;
  for (let i = 0, j = poly.length - 2; i < poly.length; i += 2) {
    const xi = poly[i], yi = poly[i + 1];
    const xj = poly[j], yj = poly[j + 1];
    const intersect = ((yi > y) !== (yj > y)) &&
      (x < ((xj - xi) * (y - yi)) / ((yj - yi) || 1e-12) + xi);
    if (intersect) inside = !inside;
    j = i;
  }
  return inside;
}

export function hitTest(nodes: NodeInfo[], x: number, y: number, rootIdFilter?: string | null): number {
  const depths = new Array<number>(nodes.length).fill(0);
  const state = new Uint8Array(nodes.length);
  const depthOf = (idx: number): number => {
    if (state[idx] === 2) return depths[idx];
    state[idx] = 1;
    const p = nodes[idx]?.parent ?? -1;
    const d = (p >= 0 && p < nodes.length && state[p] !== 1) ? depthOf(p) + 1 : 0;
    depths[idx] = d;
    state[idx] = 2;
    return d;
  };
  let best = -1;
  let bestDepth = -1;
  let bestArea = Infinity;
  for (let i = 0; i < nodes.length; i++) {
    const n = nodes[i];
    if (rootIdFilter && n.rootId !== rootIdFilter) continue;
    const [bx, by, bw, bh] = n.bounds;
    if (bw <= 0 || bh <= 0) continue;
    if (x < bx || x >= bx + bw || y < by || y >= by + bh) continue;
    if (n.quad && n.quad.length === 8 && !pointInPolygon(x, y, n.quad)) continue;
    const depth = depthOf(i);
    const area = bw * bh;
    if (best < 0 || depth > bestDepth || (depth === bestDepth && area < bestArea)) {
      best = n.index;
      bestDepth = depth;
      bestArea = area;
    }
  }
  return best;
}

export function computeFitTransform(imgW: number, imgH: number, viewW: number, viewH: number, pad = 24): { scale: number; tx: number; ty: number } {
  if (imgW <= 0 || imgH <= 0 || viewW <= 0 || viewH <= 0) return { scale: 1, tx: 0, ty: 0 };
  const scale = Math.max(0.05, Math.min((viewW - pad * 2) / imgW, (viewH - pad * 2) / imgH, 4));
  const tx = (viewW - imgW * scale) / 2;
  const ty = (viewH - imgH * scale) / 2;
  return { scale, tx, ty };
}

export const SECTION_LABELS: Record<string, string> = {
  layout: 'Layout Parameters',
  declared: 'Declared Attributes',
  default: 'All Attributes',
};

export function groupProperties(props: PropertyItem[], query: string): Array<{ section: string; label: string; items: PropertyItem[] }> {
  const q = query.trim().toLowerCase();
  const groups: Array<{ section: string; label: string; items: PropertyItem[] }> = [];
  const order = ['layout', 'declared', 'default'];
  for (const sec of order) {
    const items = props.filter((p) => {
      const ps = p.section || 'default';
      const inSec = sec === 'default' ? ps === 'default' : ps === sec;
      const match = !q || p.name.toLowerCase().includes(q) || String(p.value).toLowerCase().includes(q);
      return inSec && match;
    });
    if (items.length > 0) groups.push({ section: sec, label: SECTION_LABELS[sec] ?? sec, items });
  }
  const known = new Set(order);
  const extras = new Map<string, PropertyItem[]>();
  for (const p of props) {
    const ps = p.section || 'default';
    if (!known.has(ps)) {
      if (!q || p.name.toLowerCase().includes(q) || String(p.value).toLowerCase().includes(q)) {
        const arr = extras.get(ps) ?? [];
        arr.push(p);
        extras.set(ps, arr);
      }
    }
  }
  for (const entry of extras) groups.push({ section: entry[0], label: entry[0], items: entry[1] });
  return groups;
}

export function formatNodeSubtitle(n: NodeInfo): string {
  if (n.text) return '"'.concat(n.text.length > 28 ? n.text.slice(0, 28) + "..." : n.text, '"');
  if (n.resourceId) return n.resourceId;
  return '';
}

export function colorValueToCss(value: string, colorInt?: number): string | null {
  if (/^#[0-9a-fA-F]{8}$/.test(value)) {
    const hex = value.slice(1);
    const a = parseInt(hex.slice(0, 2), 16);
    const r = parseInt(hex.slice(2, 4), 16);
    const g = parseInt(hex.slice(4, 6), 16);
    const b = parseInt(hex.slice(6, 8), 16);
    return 'rgba(' + r + ', ' + g + ', ' + b + ', ' + (a / 255).toFixed(3) + ')';
  }
  if (typeof colorInt === 'number') {
    const r = (colorInt >>> 16) & 0xff;
    const g = (colorInt >>> 8) & 0xff;
    const b = colorInt & 0xff;
    const a = ((colorInt >>> 24) & 0xff) / 255;
    return 'rgba(' + r + ', ' + g + ', ' + b + ', ' + a.toFixed(3) + ')';
  }
  return null;
}
