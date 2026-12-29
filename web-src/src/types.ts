export interface DeviceInfo {
  serial: string;
  state: string;
  model?: string;
  product?: string;
  apiLevel?: number;
  abi?: string;
}

export interface ProcessInfo {
  packageName: string;
  name: string;
  pid: number;
}

export interface WindowInfo {
  rootId: string;
  displayId: number;
  offsetX: number;
  offsetY: number;
  nodeCount: number;
}

export interface NodeInfo {
  index: number;
  parent: number;
  viewId: string;
  rootId: string;
  className: string;
  shortName: string;
  packageName: string;
  text: string;
  resourceId: string | null;
  layoutResource: string | null;
  bounds: [number, number, number, number];
  quad?: number[] | null;
  layoutFlags: number;
  childCount: number;
}

export interface Snapshot {
  serial: string;
  pid: number;
  packageName: string;
  capturedAtMs: number;
  nodeCount: number;
  windows: WindowInfo[];
  nodes: NodeInfo[];
  screenshotPngBase64?: string;
  screenshotWidth?: number;
  screenshotHeight?: number;
  screenshotSource?: string;
  live?: boolean;
}

export type PropertySection = 'layout' | 'declared' | 'default' | string;

export interface PropertyItem {
  name: string;
  type: string;
  namespace: string;
  section: PropertySection;
  value: string;
  colorInt?: number;
  boolValue?: boolean;
}

export interface PropsResult {
  viewId: string;
  rootId: string;
  layoutResource: string | null;
  properties: PropertyItem[];
  cached: boolean;
}

export interface SnapshotFile {
  format?: string;
  version?: number;
  tool?: string;
  exportedAtMs?: number;
  snapshot: Snapshot;
  properties?: Record<string, PropsResult>;
}

export interface VisibleRow {
  index: number;
  depth: number;
  hasChildren: boolean;
  expanded: boolean;
}
