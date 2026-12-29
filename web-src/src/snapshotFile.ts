import type { PropsResult, Snapshot, SnapshotFile } from "./types.ts";

export const SNAPSHOT_FORMAT = "openidea.layout-inspector.snapshot";
export const SNAPSHOT_FILTERS = [{ name: "Layout Inspector Snapshot", extensions: ["oialayout"] }];

export interface ParsedSnapshotFile {
  snapshot: Snapshot;
  properties: Record<string, PropsResult>;
}

export function parseSnapshotText(text: string): ParsedSnapshotFile {
  let obj: unknown;
  try { obj = JSON.parse(text); } catch { throw new Error("File is not valid JSON (.oialayout)."); }
  const o = obj as Record<string, unknown> | null;
  if (!o || typeof o !== "object") throw new Error("File does not contain a JSON object.");
  if (o.snapshot && typeof o.snapshot === "object" && Array.isArray((o.snapshot as Snapshot).nodes)) {
    const props = (o.properties && typeof o.properties === "object" ? o.properties : {}) as Record<string, PropsResult>;
    return { snapshot: o.snapshot as Snapshot, properties: props };
  }
  if (Array.isArray(o.nodes)) {
    return { snapshot: o as unknown as Snapshot, properties: {} };
  }
  throw new Error("Unrecognized snapshot format (expected .oialayout exported by Layout Inspector).");
}

export function parseSnapshotBytes(data: Uint8Array | ArrayBuffer): ParsedSnapshotFile {
  return parseSnapshotText(new TextDecoder("utf-8").decode(data));
}

export function serializeSnapshotFile(snapshot: Snapshot, properties: Record<string, PropsResult>): string {
  const doc: SnapshotFile = {
    format: SNAPSHOT_FORMAT,
    version: 1,
    tool: "OpenIDEA Android Layout Inspector (official v2)",
    exportedAtMs: Date.now(),
    snapshot,
    properties,
  };
  return JSON.stringify(doc);
}
