import test from "node:test";
import assert from "node:assert/strict";
import { computeVisibleRows, hitTest, groupProperties, computeFitTransform, ancestorChain, colorValueToCss, pointInPolygon } from "./model.ts";

const mk = (index, parent, shortName, text = '', x = 0, y = 0, w = 100, h = 100, rootId = '1') => ({
  index, parent, viewId: String(index), rootId, className: 'android.widget.' + shortName, shortName,
  packageName: 'android.widget', text, resourceId: null, layoutResource: null,
  bounds: [x, y, w, h], layoutFlags: 0, childCount: 0,
});

const nodes = [
  mk(0, -1, 'FrameLayout', '', 0, 0, 200, 200),
  mk(1, 0, 'LinearLayout', '', 10, 10, 180, 180),
  mk(2, 1, 'TextView', 'Hello World', 20, 20, 80, 30),
  mk(3, 1, 'Button', 'OK', 20, 60, 80, 40),
  mk(4, 0, 'TextView', 'Sibling', 10, 150, 180, 30),
];

test('initialExpanded and computeVisibleRows respect expansion', () => {
  const exp = new Set([0, 1]);
  const rows = computeVisibleRows(nodes, exp, '');
  assert.deepEqual(rows.map(r => r.index), [0, 1, 2, 3, 4]);
  exp.delete(1);
  const rows2 = computeVisibleRows(nodes, exp, '');
  assert.deepEqual(rows2.map(r => r.index), [0, 1, 4]);
});

test('search returns matches plus ancestors expanded', () => {
  const rows = computeVisibleRows(nodes, new Set(), 'ok');
  assert.deepEqual(rows.map(r => r.index), [0, 1, 3]);
  assert.ok(ancestorChain(nodes, 3).includes(1));
});

test('hitTest picks deepest topmost node and skips zero-size', () => {
  assert.equal(hitTest(nodes, 30, 25), 2);
  assert.equal(hitTest(nodes, 30, 70), 3);
  assert.equal(hitTest(nodes, 195, 195), 0);
  assert.equal(hitTest([mk(0, -1, 'Empty', '', 0, 0, 0, 0)], 0, 0), -1);
});

test('groupProperties filters by query and includes known sections', () => {
  const props = [
    { name: 'alpha', type: 'FLOAT', namespace: '', section: 'default', value: '1.0' },
    { name: 'text', type: 'STRING', namespace: 'android', section: 'declared', value: 'Hello' },
    { name: 'layout_width', type: 'INT32', namespace: 'android', section: 'layout', value: '100' },
  ];
  const g = groupProperties(props, 'alpha');
  assert.equal(g.length, 1);
  assert.equal(g[0].items[0].name, 'alpha');
  const all = groupProperties(props, '');
  assert.equal(all.length, 3);
});

test('pointInPolygon and hitTest use rotated quad instead of its bounding box', () => {
  // 45-degree diamond centered at (100,100) with radius 40: corners (100,60),(140,100),(100,140),(60,100)
  const diamond = [100, 60, 140, 100, 100, 140, 60, 100];
  assert.ok(pointInPolygon(100, 100, diamond));
  assert.ok(!pointInPolygon(65, 65, diamond)); // inside AABB [60..140] but outside rotated diamond
  const parent = mk(0, -1, 'FrameLayout', '', 0, 0, 300, 300);
  const rot = { ...mk(1, 0, 'TextView', 'rot', 60, 60, 80, 80), quad: diamond };
  assert.equal(hitTest([parent, rot], 100, 100), 1);
  assert.equal(hitTest([parent, rot], 63, 63), 0); // corner of AABB misses quad, falls through to parent
  assert.equal(hitTest([parent, rot], 63, 63, 'other-root'), -1);
});

test('fit transform fits image inside viewport and colors convert', () => {
  const f = computeFitTransform(1080, 2340, 400, 600, 20);
  assert.ok(f.scale > 0.2 && f.scale < 0.3);
  assert.ok(1080 * f.scale <= 400 - 40 + 1);
  assert.equal(colorValueToCss('#ffffffff'), 'rgba(255, 255, 255, 1.000)');
});
