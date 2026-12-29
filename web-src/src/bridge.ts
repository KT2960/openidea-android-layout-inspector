export interface FileFilter {
  name: string;
  extensions?: string[];
}

export interface OpenIdeaBridge {
  postMessage(text: string): void;
  onMessage(fn: (text: string) => void): (() => void) | void;
  theme?: { dark: boolean; vars: Record<string, string> };
  onThemeChange?(fn: () => void): void;
  document?: {
    get(): Promise<{ version: number; text: string; readOnly?: boolean; name?: string }>;
    onChange?(fn: (d: { version: number; text: string }) => void): void;
  };
  saveFile?(opts: { name: string; data: string | Uint8Array | Blob; filters?: FileFilter[] }): Promise<string | null>;
  openFile?(opts?: { filters?: FileFilter[] }): Promise<{ name: string; data: Uint8Array } | null>;
}

declare global {
  interface Window {
    openidea?: OpenIdeaBridge;
    __liMockOpenIdea?: OpenIdeaBridge;
  }
}

export function openideaApi(): OpenIdeaBridge | undefined {
  return window.openidea ?? window.__liMockOpenIdea;
}

type Listener = (event: string, data: any) => void;

interface Pending {
  resolve: (v: any) => void;
  reject: (e: Error) => void;
  timer: ReturnType<typeof setTimeout>;
}

class BridgeClient {
  private seq = 0;
  private wasmSeq = 0;
  private wasmPending = new Map<string, Pending>();
  private bridgePending = new Map<string, Pending>();
  private listeners = new Set<Listener>();
  private pollTimer: ReturnType<typeof setInterval> | null = null;
  private lastTrafficAt = 0;
  private lastPollSentAt = 0;
  private parts: string[] = [];
  private partsTotal = 0;
  private subscribed = false;
  liveActive = false;

  constructor() {
    queueMicrotask(() => this.ensureSubscribed());
  }

  private ensureSubscribed() {
    if (this.subscribed) return;
    const api = openideaApi();
    if (!api) return;
    this.subscribed = true;
    api.onMessage((text: string) => this.onRawMessage(text));
  }

  on(fn: Listener): () => void {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }

  private emit(event: string, data: any) {
    for (const l of this.listeners) l(event, data);
  }

  private sendRaw(obj: unknown) {
    this.ensureSubscribed();
    const api = openideaApi();
    if (!api) {
      throw new Error("Plugin bridge (window.openidea) is unavailable in this context.");
    }
    api.postMessage(JSON.stringify(obj));
  }

  wasmCall(op: string, extra: Record<string, unknown> = {}, timeoutMs = 90000): Promise<any> {
    const reqId = "w" + ++this.wasmSeq;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.wasmPending.delete(reqId);
        reject(new Error("Plugin op " + op + " timed out after " + Math.round(timeoutMs / 1000) + "s"));
      }, timeoutMs);
      this.wasmPending.set(reqId, { resolve, reject, timer });
      try {
        this.sendRaw({ op, reqId, ...extra });
      } catch (e) {
        clearTimeout(timer);
        this.wasmPending.delete(reqId);
        reject(e);
      }
    });
  }

  private ensurePollTimer() {
    if (this.pollTimer !== null) return;
    this.pollTimer = setInterval(() => {
      const now = Date.now();
      const active = this.bridgePending.size > 0 || this.liveActive || now - this.lastTrafficAt < 1500;
      if (!active) {
        if (this.pollTimer !== null) clearInterval(this.pollTimer);
        this.pollTimer = null;
        return;
      }
      if (now - this.lastPollSentAt >= 60) {
        this.lastPollSentAt = now;
        try {
          this.sendRaw({ op: "poll" });
        } catch {
          // surfaced by rpc rejection
        }
      }
    }, 80);
  }

  touchDrain(ms = 1500) {
    this.lastTrafficAt = Date.now() + Math.max(0, ms - 1500);
    this.ensurePollTimer();
  }

  rpc<T = any>(op: string, args: Record<string, unknown> = {}, timeoutMs = 90000): Promise<T> {
    const id = "b" + ++this.seq;
    this.lastTrafficAt = Date.now();
    this.ensurePollTimer();
    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.bridgePending.delete(id);
        reject(new Error("Bridge op " + op + " timed out after " + Math.round(timeoutMs / 1000) + "s"));
      }, timeoutMs);
      this.bridgePending.set(id, {
        resolve: (v) => { this.lastTrafficAt = Date.now(); this.ensurePollTimer(); resolve(v); },
        reject: (e) => { clearTimeout(timer); reject(e); },
        timer,
      });
      const payload = JSON.stringify({ id, op, args });
      this.wasmCall("send", { payload }, 45000).catch((err: Error) => {
        const p = this.bridgePending.get(id);
        if (p) {
          clearTimeout(p.timer);
          this.bridgePending.delete(id);
          p.reject(err);
        }
      });
    });
  }

  private onRawMessage(text: string) {
    let m: any;
    try { m = JSON.parse(text); } catch { return; }
    if (!m || typeof m !== "object") return;

    if (m.type === "bridge-raw") {
      this.handleBridgeLine(String(m.text ?? ""));
    } else if (m.type === "bridge-raw-part") {
      if (m.index === 0 || this.partsTotal === 0) {
        this.partsTotal = Number(m.total) || 1;
        this.parts = new Array(this.partsTotal).fill("");
      }
      this.parts[Number(m.index)] = String(m.text ?? "");
      if (this.parts.length === this.partsTotal && this.parts.every((s) => s.length > 0)) {
        const joined = this.parts.join("");
        this.parts = [];
        this.partsTotal = 0;
        this.handleBridgeLine(joined);
      }
    } else if (m.type === "wasm-reply") {
      const p = this.wasmPending.get(String(m.reqId));
      if (p) {
        clearTimeout(p.timer);
        this.wasmPending.delete(String(m.reqId));
        if (m.ok) p.resolve(m.result);
        else p.reject(new Error(m.error || "Plugin operation failed"));
      }
    } else if (m.type === "wasm-event") {
      this.emit(m.event, m);
    } else if (m.type === "command") {
      this.emit("command", m.command);
    }
  }

  private handleBridgeLine(line: string) {
    let m: any;
    try { m = JSON.parse(line); } catch { return; }
    if (!m || typeof m !== "object") return;
    if (m.type === "response") {
      const id = String(m.id);
      const p = this.bridgePending.get(id);
      if (p) {
        clearTimeout(p.timer);
        this.bridgePending.delete(id);
        if (m.ok) p.resolve(m.result);
        else p.reject(new Error(m.error || "Bridge command failed"));
      }
    } else if (m.type === "event") {
      this.emit(m.event || "event", m.data);
    } else if (m.type === "ready") {
      this.emit("bridgeReady", m);
    }
  }
}

export const bridge = new BridgeClient();
