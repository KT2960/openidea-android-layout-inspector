import test from "node:test";
import assert from "node:assert/strict";
import { parseSnapshotText, parseSnapshotBytes, serializeSnapshotFile, SNAPSHOT_FORMAT } from "./snapshotFile.ts";

const snapshot = {
  serial: "SERIAL123",
  packageName: "com.example.app",
  pid: 1234,
  capturedAtMs: 1700000000000,
  screenshotWidth: 1080,
  screenshotHeight: 2340,
  screenshotPngBase64: "aGVsbG8=",
  nodeCount: 1,
  windows: [{ rootId: "1", displayId: 0, nodeCount: 1 }],
  nodes: [{
    index: 0, parent: -1, viewId: "v1", rootId: "1",
    className: "android.widget.TextView", shortName: "TextView",
    packageName: "android.widget", text: "标题中文 UTF-8",
    resourceId: "id/title", layoutResource: "layout/main.xml",
    bounds: [10, 20, 300, 60], quad: [10, 20, 310, 15, 315, 75, 5, 80],
    layoutFlags: 0, childCount: 0,
  }],
};
const properties = {
  v1: { viewId: "v1", rootId: "1", layoutResource: "layout/main.xml", cached: true, properties: [{ name: "text", type: "STRING", section: "Text", value: "标题中文 UTF-8" }] },
};

test("serializeSnapshotFile -> parseSnapshotText round-trips snapshot, properties and quads", () => {
  const text = serializeSnapshotFile(snapshot, properties);
  const parsed = JSON.parse(text);
  assert.equal(parsed.format, SNAPSHOT_FORMAT);
  assert.equal(parsed.version, 1);
  const back = parseSnapshotText(text);
  assert.deepEqual(back.snapshot, snapshot);
  assert.deepEqual(back.properties, properties);
  assert.deepEqual(back.snapshot.nodes[0].quad, snapshot.nodes[0].quad);
});

test("parseSnapshotBytes decodes UTF-8 bytes without losing non-ASCII text", () => {
  const bytes = new TextEncoder().encode(serializeSnapshotFile(snapshot, properties));
  const back = parseSnapshotBytes(bytes);
  assert.equal(back.snapshot.nodes[0].text, "标题中文 UTF-8");
  const backFromBuffer = parseSnapshotBytes(bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
  assert.equal(backFromBuffer.snapshot.nodes[0].text, "标题中文 UTF-8");
});

test("parseSnapshotText also accepts a bare Snapshot JSON without cached properties", () => {
  const back = parseSnapshotText(JSON.stringify(snapshot));
  assert.equal(back.snapshot.nodeCount, 1);
  assert.deepEqual(back.properties, {});
});

test("parseSnapshotText rejects invalid or foreign files with clear messages", () => {
  assert.throws(() => parseSnapshotText("{not json"), /not valid JSON/);
  assert.throws(() => parseSnapshotText("null"), /JSON object/);
  assert.throws(() => parseSnapshotText('{"foo":1}'), /Unrecognized snapshot format/);
  assert.throws(() => parseSnapshotText('{"snapshot":{"nodes":"bad"}}'), /Unrecognized snapshot format/);
});
