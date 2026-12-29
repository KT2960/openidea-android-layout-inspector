import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { bridge, openideaApi } from "./bridge.ts";
import type { DeviceInfo, NodeInfo, ProcessInfo, PropsResult, Snapshot } from "./types.ts";
import { parseSnapshotBytes, serializeSnapshotFile, SNAPSHOT_FILTERS } from "./snapshotFile.ts";
import { SnapshotView } from "./SnapshotView.tsx";
import { ancestorChain, initialExpanded } from "./model.ts";
import { ComponentTree } from "./ComponentTree.tsx";
import { PreviewCanvas } from "./PreviewCanvas.tsx";
import { PropertiesPanel } from "./PropertiesPanel.tsx";

type StatusKind = "info" | "error" | "busy" | "live";

export function App() {
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [devices, setDevices] = useState<DeviceInfo[]>([]);
  const [serial, setSerial] = useState("");
  const [procs, setProcs] = useState<ProcessInfo[]>([]);
  const [selectedPid, setSelectedPid] = useState<number | null>(null);
  const [selectedPkg, setSelectedPkg] = useState("");

  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [expandedIds, setExpandedIds] = useState<Set<string>>(new Set());
  const [selectedViewId, setSelectedViewId] = useState<string | null>(null);
  const [hoverViewId, setHoverViewId] = useState<string | null>(null);
  const [propsData, setPropsData] = useState<PropsResult | null>(null);
  const [propsBusy, setPropsBusy] = useState(false);

  const [treeQuery, setTreeQuery] = useState("");
  const [rootFilter, setRootFilter] = useState<string | null>(null);
  const [live, setLive] = useState(false);
  const [busy, setBusy] = useState(true);
  const [progressMsg, setProgressMsg] = useState("Starting Layout Inspector bridge...");
  const [statusText, setStatusText] = useState("");
  const [statusKind, setStatusKind] = useState<StatusKind>("busy");
  const [studioVersion, setStudioVersion] = useState("");
  const [needJavaApproval, setNeedJavaApproval] = useState(false);
  const [runtimeNeeded, setRuntimeNeeded] = useState(false);
  const [runtimeDownloadMb, setRuntimeDownloadMb] = useState(0);
  const [downloadingRuntime, setDownloadingRuntime] = useState(false);
  const [offlineView, setOfflineView] = useState<{ fileName: string; snapshot: Snapshot; properties: Record<string, PropsResult> } | null>(null);
  const [leftW, setLeftW] = useState(290);
  const [rightW, setRightW] = useState(330);

  const serialRef = useRef(serial); serialRef.current = serial;
  const pidRef = useRef(selectedPid); pidRef.current = selectedPid;
  const pkgRef = useRef(selectedPkg); pkgRef.current = selectedPkg;
  const liveRef = useRef(live); liveRef.current = live;
  const snapshotRef = useRef(snapshot); snapshotRef.current = snapshot;
  const selectedViewRef = useRef(selectedViewId); selectedViewRef.current = selectedViewId;
  const procsRef = useRef(procs); procsRef.current = procs;
  const genRef = useRef(0);
  const propsGenRef = useRef(0);
  const captureBusyRef = useRef(false);
  const captureQueuedRef = useRef(false);
  const initializedRef = useRef(false);
  const autoLivePropsAt = useRef(0);
  const loadProcsGen = useRef(0);

  const nodeIndexByViewId = useMemo(() => {
    const m = new Map<string, number>();
    snapshot?.nodes.forEach((n, i) => { if (!m.has(n.viewId)) m.set(n.viewId, i); });
    return m;
  }, [snapshot]);
  const nodeIndexRef = useRef(nodeIndexByViewId); nodeIndexRef.current = nodeIndexByViewId;

  const selectedIndex = selectedViewId ? (nodeIndexByViewId.get(selectedViewId) ?? -1) : -1;
  const selectedNode: NodeInfo | null = selectedIndex >= 0 && snapshot ? snapshot.nodes[selectedIndex] : null;
  const hoverIndex = useMemo(() => {
    if (!hoverViewId || !snapshot) return -1;
    return nodeIndexByViewId.get(hoverViewId) ?? -1;
  }, [hoverViewId, nodeIndexByViewId, snapshot]);

  const loadProperties = useCallback(async (viewId: string, rootId: string, refresh: boolean, targetSerial?: string, targetPid?: number) => {
    const s = targetSerial ?? serialRef.current;
    const p = targetPid ?? pidRef.current;
    if (!s || !p) return;
    const g = ++propsGenRef.current;
    if (refresh) setPropsBusy(true);
    try {
      const res = await bridge.rpc<PropsResult>("getProperties", { serial: s, pid: p, viewId, rootViewId: rootId, refresh }, 30000);
      if (g !== propsGenRef.current) return;
      if (selectedViewRef.current !== viewId) return;
      setPropsData(res);
    } catch (e) {
      console.warn("getProperties failed", e);
    } finally {
      if (g === propsGenRef.current) setPropsBusy(false);
    }
  }, []);

  const applySnapshot = useCallback((snap: Snapshot, resetExpanded: boolean) => {
    const prev = snapshotRef.current;
    if (!snap.screenshotPngBase64 && prev && prev.serial === snap.serial && prev.pid === snap.pid) {
      snap.screenshotPngBase64 = prev.screenshotPngBase64;
      snap.screenshotWidth = prev.screenshotWidth;
      snap.screenshotHeight = prev.screenshotHeight;
      snap.screenshotSource = prev.screenshotSource;
    }
    setSnapshot(snap);
    if (resetExpanded) {
      const idxSet = initialExpanded(snap.nodes, 4);
      const ids = new Set<string>();
      idxSet.forEach((i) => { const n = snap.nodes[i]; if (n) ids.add(n.viewId); });
      setExpandedIds(ids);
      setRootFilter(null);
      setSelectedViewId(null);
      setPropsData(null);
    } else {
      setSelectedViewId((cur) => {
        if (!cur) return cur;
        const stillThere = snap.nodes.some((n) => n.viewId === cur);
        if (!stillThere) setPropsData(null);
        return stillThere ? cur : null;
      });
    }
  }, []);

  const doCapture = useCallback(async (target?: { serial: string; pid: number | null; packageName: string }, resetExpanded = true) => {
    const tSerial = target?.serial ?? serialRef.current;
    const tPid = target?.pid ?? pidRef.current;
    const tPkg = target?.packageName ?? pkgRef.current;
    if (!tSerial || (!tPid && !tPkg)) {
      setStatusText("Select a debuggable process on the device first.");
      return;
    }
    if (captureBusyRef.current) {
      captureQueuedRef.current = true;
      return;
    }
    captureBusyRef.current = true;
    const myGen = ++genRef.current;
    setBusy(true);
    setStatusKind("busy");
    setProgressMsg("Capturing view hierarchy from " + (tPkg || tPid) + "...");
    setErrorBanner(null);
    try {
      const snap = await bridge.rpc<Snapshot>("capture", {
        serial: tSerial,
        packageName: tPkg,
        pid: tPid ?? 0,
        includeScreenshot: true,
      }, 120000);
      if (myGen !== genRef.current) return;
      applySnapshot(snap, resetExpanded);
      setStatusKind(liveRef.current ? "live" : "info");
      setStatusText("Connected · " + snap.nodeCount + " views · " + snap.windows.length + " window(s)");
      if (tPid !== pidRef.current && snap.pid) {
        setSelectedPid(Number(snap.pid));
        pidRef.current = Number(snap.pid);
      }
    } catch (e) {
      if (myGen !== genRef.current) return;
      const msg = e instanceof Error ? e.message : String(e);
      setErrorBanner(msg);
      setStatusKind("error");
      setStatusText(msg.slice(0, 140));
    } finally {
      captureBusyRef.current = false;
      if (myGen === genRef.current) {
        setBusy(false);
        setProgressMsg("");
      }
      if (captureQueuedRef.current && myGen === genRef.current) {
        captureQueuedRef.current = false;
        setTimeout(() => { void doCapture(undefined, false); }, 50);
      }
    }
  }, [applySnapshot]);

  const loadProcesses = useCallback(async (devSerial: string, preferredPkg?: string, captureAfter = true) => {
    if (!devSerial) return;
    const g = ++loadProcsGen.current;
    setBusy(true);
    setStatusKind("busy");
    setProgressMsg("Loading debuggable processes on " + devSerial + "...");
    try {
      const res = await bridge.rpc<{ processes: ProcessInfo[]; foregroundPackage: string }>("listProcesses", { serial: devSerial }, 45000);
      if (g !== loadProcsGen.current || serialRef.current !== devSerial) return;
      const list = res.processes || [];
      setProcs(list);
      let chosen: ProcessInfo | undefined;
      if (preferredPkg) chosen = list.find((p) => p.packageName === preferredPkg);
      if (!chosen && res.foregroundPackage) chosen = list.find((p) => p.packageName === res.foregroundPackage);
      if (!chosen && pkgRef.current) chosen = list.find((p) => p.packageName === pkgRef.current);
      if (!chosen && list.length > 0) chosen = list[0];

      if (chosen) {
        setSelectedPid(chosen.pid);
        setSelectedPkg(chosen.packageName);
        pidRef.current = chosen.pid;
        pkgRef.current = chosen.packageName;
        if (captureAfter) {
          await doCapture({ serial: devSerial, pid: chosen.pid, packageName: chosen.packageName }, true);
        } else {
          setBusy(false); setProgressMsg(""); setStatusKind("info"); setStatusText("Process selected: " + chosen.packageName);
        }
      } else {
        setSelectedPid(null); setSelectedPkg(""); pidRef.current = null; pkgRef.current = "";
        setBusy(false); setProgressMsg("");
        setStatusKind("info");
        setStatusText("No debuggable processes running. Launch a debuggable app on this device.");
        setErrorBanner("No debuggable processes found on " + devSerial + ". Layout Inspector v2 requires a debuggable app (debuggable=true).");
      }
    } catch (e) {
      if (g !== loadProcsGen.current) return;
      setBusy(false); setProgressMsg(""); setStatusKind("error");
      setErrorBanner(e instanceof Error ? e.message : String(e));
    }
  }, [doCapture]);

  const refreshDevices = useCallback(async (captureIfReady = true) => {
    setBusy(true);
    setStatusKind("busy");
    setProgressMsg("Querying connected Android devices...");
    try {
      const res = await bridge.rpc<{ devices: DeviceInfo[]; studioVersion?: string; adb?: string }>("listDevices", {}, 45000);
      const list = res.devices || [];
      setDevices(list);
      if (res.studioVersion) setStudioVersion(res.studioVersion);
      const online = list.filter((d) => d.state === "device");
      let nextSerial = serialRef.current;
      if (!online.some((d) => d.serial === nextSerial)) nextSerial = online[0]?.serial ?? "";
      setSerial(nextSerial);
      serialRef.current = nextSerial;
      if (nextSerial) {
        await loadProcesses(nextSerial, undefined, captureIfReady);
      } else {
        setProcs([]); setSelectedPid(null); setSelectedPkg(""); pidRef.current = null; pkgRef.current = "";
        setBusy(false); setProgressMsg(""); setStatusKind("info");
        setStatusText("No Android device connected");
        setErrorBanner(list.some((d) => d.state === "unauthorized")
          ? "Device is connected but unauthorized — accept the USB debugging prompt on the phone."
          : "No online Android device found. Connect a device with USB debugging enabled, or start an emulator.");
      }
    } catch (e) {
      setBusy(false); setProgressMsg(""); setStatusKind("error");
      const msg = e instanceof Error ? e.message : String(e);
      setErrorBanner(msg);
      setNeedJavaApproval(/process:java|approve|Java bridge|java executable/i.test(msg));
    }
  }, [loadProcesses]);

  const ensureAndInit = useCallback(async () => {
    setBusy(true);
    setProgressMsg("Starting Java bridge...");
    setNeedJavaApproval(false);
    setErrorBanner(null);
    try {
      await bridge.wasmCall("ensure", {}, 60000);
      const hello = await bridge.rpc<{ studioVersion?: string; runtimeRequired?: boolean; downloadBytes?: number }>("hello", {}, 30000);
      if (hello.studioVersion) setStudioVersion(hello.studioVersion);
      if (hello.runtimeRequired) {
        setRuntimeNeeded(true);
        setRuntimeDownloadMb(Number(hello.downloadBytes || 0) / 1048576);
        setBusy(false);
        setProgressMsg("");
        setStatusKind("info");
        setStatusText("Agent runtime not downloaded yet (Android Studio not required)");
        return;
      }
      setRuntimeNeeded(false);
      await refreshDevices(true);
    } catch (e) {
      setBusy(false); setProgressMsg(""); setStatusKind("error");
      const msg = e instanceof Error ? e.message : String(e);
      setErrorBanner(msg);
      setNeedJavaApproval(/process:java|java|approval|Approved/i.test(msg));
      setStatusText("Bridge startup needs attention");
    }
  }, [refreshDevices]);

  const downloadRuntime = useCallback(async () => {
    setDownloadingRuntime(true);
    setBusy(true);
    setProgressMsg("Preparing official agent runtime download...");
    setErrorBanner(null);
    setStatusKind("busy");
    try {
      await bridge.rpc("downloadRuntime", {}, 900000);
      await ensureAndInit();
    } catch (e) {
      setBusy(false); setProgressMsg(""); setStatusKind("error");
      const msg = e instanceof Error ? e.message : String(e);
      setErrorBanner("Runtime download failed: " + msg);
      setStatusText("Click Download Runtime to retry (already verified files are kept)");
    } finally {
      setDownloadingRuntime(false);
    }
  }, [ensureAndInit]);

  const saveSnapshotAs = useCallback(async () => {
    if (!snapshotRef.current) { setStatusText("Capture a hierarchy before saving a snapshot"); return; }
    try {
      setStatusKind("info");
      setStatusText("Preparing .oialayout snapshot file...");
      const res = await bridge.rpc<{ fileName: string; json: string; cachedPropertyNodes: number }>("exportSnapshot", { serial: serialRef.current, pid: pidRef.current ?? 0, packageName: pkgRef.current }, 120000);
      const api = openideaApi();
      if (!api?.saveFile) throw new Error("Native save dialog is unavailable in this environment");
      const chosen = await api.saveFile({ name: res.fileName, data: res.json, filters: SNAPSHOT_FILTERS });
      if (chosen) {
        setStatusKind("info");
        setStatusText("Saved .oialayout to " + chosen + " — open via Project view or Ctrl+Shift+O to view in an editor tab");
      } else {
        setStatusText(snapshotRef.current ? "Connected · snapshot export cancelled" : "Ready");
      }
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e);
      setStatusKind("error");
      setErrorBanner("Save snapshot failed: " + msg);
    }
  }, []);

  const openSnapshotDialog = useCallback(async () => {
    try {
      const api = openideaApi();
      if (!api?.openFile) throw new Error("Native open dialog is unavailable in this environment");
      const f = await api.openFile({ filters: [{ name: "Layout Inspector Snapshot", extensions: ["oialayout"] }, { name: "JSON", extensions: ["json"] }] });
      if (!f) return;
      const parsed = parseSnapshotBytes(f.data);
      if (liveRef.current) {
        setLive(false);
        bridge.liveActive = false;
        void bridge.rpc("setLive", { serial: serialRef.current, pid: pidRef.current, enabled: false }, 30000).catch(() => {});
      }
      setOfflineView({ fileName: f.name, snapshot: parsed.snapshot, properties: parsed.properties });
      setErrorBanner(null);
      setStatusKind("info");
      setStatusText("Viewing offline snapshot " + f.name);
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e);
      setStatusKind("error");
      setErrorBanner("Open snapshot failed: " + msg);
    }
  }, []);

  const saveOfflineCopy = useCallback(async () => {
    if (!offlineView) return;
    try {
      const api = openideaApi();
      if (!api?.saveFile) return;
      const chosen = await api.saveFile({ name: offlineView.fileName, data: serializeSnapshotFile(offlineView.snapshot, offlineView.properties), filters: SNAPSHOT_FILTERS });
      setStatusKind("info");
      setStatusText(chosen ? "Saved copy to " + chosen : "Save cancelled");
    } catch (e) {
      setStatusText(e instanceof Error ? e.message : String(e));
    }
  }, [offlineView]);

  const reconnectBridge = useCallback(async () => {
    setLive(false);
    bridge.liveActive = false;
    setErrorBanner(null);
    try { await bridge.wasmCall("kill", {}, 20000); } catch { /* ignore */ }
    await ensureAndInit();
  }, [ensureAndInit]);

  const stopLive = useCallback(async (silent = false) => {
    const s = serialRef.current, p = pidRef.current;
    setLive(false);
    bridge.liveActive = false;
    setStatusKind("info");
    if (s && p) {
      try {
        await bridge.rpc("setLive", { serial: s, pid: p, enabled: false }, 30000);
      } catch (e) {
        if (!silent) setStatusText(e instanceof Error ? e.message : String(e));
      }
    }
  }, []);

  const startLive = useCallback(async () => {
    const s = serialRef.current, p = pidRef.current, pkg = pkgRef.current;
    if (!s || (!p && !pkg)) { setStatusText("Select a device and process first"); return; }
    setBusy(true);
    setProgressMsg("Starting live inspection...");
    setErrorBanner(null);
    try {
      const res = await bridge.rpc<{ live: boolean }>("setLive", { serial: s, pid: p ?? 0, packageName: pkg, enabled: true }, 90000);
      if (res.live) {
        setLive(true);
        bridge.liveActive = true;
        bridge.touchDrain(5000);
        setStatusKind("live");
        setStatusText("LIVE · streaming layout updates from " + pkg);
        if (!snapshotRef.current) void doCapture(undefined, true);
      }
    } catch (e) {
      setStatusKind("error");
      setErrorBanner(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false); setProgressMsg("");
    }
  }, [doCapture]);

  const toggleLive = useCallback(async () => {
    if (liveRef.current) await stopLive();
    else await startLive();
  }, [startLive, stopLive]);

  const handlersRef = useRef({ doCapture, toggleLive, reconnectBridge });
  handlersRef.current = { doCapture, toggleLive, reconnectBridge };

  const refreshDevicesQuietly = useCallback(async () => {
    try {
      const res = await bridge.rpc<{ devices: DeviceInfo[] }>("listDevices", {}, 20000);
      setDevices(res.devices || []);
      if (serialRef.current) {
        const r = await bridge.rpc<{ processes: ProcessInfo[] }>("listProcesses", { serial: serialRef.current }, 30000);
        setProcs(r.processes || []);
        if (pkgRef.current) {
          const match = (r.processes || []).find((p) => p.packageName === pkgRef.current && p.pid === pidRef.current)
            ?? (r.processes || []).find((p) => p.packageName === pkgRef.current);
          if (match && match.pid !== pidRef.current) {
            setSelectedPid(match.pid);
            pidRef.current = match.pid;
          }
        }
      }
    } catch { /* best-effort background refresh */ }
  }, []);

  useEffect(() => {
    if (!initializedRef.current) {
      initializedRef.current = true;
      void ensureAndInit();
    }
    const off = bridge.on((event, data) => {
      if (event === "progress" && data && typeof data.message === "string") {
        setProgressMsg(data.message);
      } else if (event === "liveFrame" && data) {
        if (data.serial !== serialRef.current || Number(data.pid) !== Number(pidRef.current)) return;
        const prev = snapshotRef.current;
        const merged = { ...(prev || {}), ...data } as Snapshot;
        if (!data.screenshotPngBase64 && prev) {
          merged.screenshotPngBase64 = prev.screenshotPngBase64;
          merged.screenshotWidth = prev.screenshotWidth;
          merged.screenshotHeight = prev.screenshotHeight;
          merged.screenshotSource = prev.screenshotSource;
        }
        snapshotRef.current = merged;
        setSnapshot(merged);
        setStatusKind("live");
        setStatusText("LIVE · " + merged.nodeCount + " views · " + new Date().toLocaleTimeString());
        const now = Date.now();
        const sel = selectedViewRef.current;
        if (sel && now - autoLivePropsAt.current > 350) {
          autoLivePropsAt.current = now;
          const idx = nodeIndexRef.current.get(sel);
          if (idx !== undefined && merged.nodes[idx]) {
            const n = merged.nodes[idx];
            void loadProperties(n.viewId, n.rootId, false, String(data.serial), Number(data.pid));
          }
        }
      } else if (event === "disposed") {
        if (Number(data?.pid) === Number(pidRef.current)) {
          setLive(false); bridge.liveActive = false;
          setStatusKind("error"); setStatusText("Inspector session closed on device");
        }
      } else if (event === "inspectorError") {
        if (Number(data?.pid) === Number(pidRef.current) && data?.message) setStatusText(String(data.message));
      } else if (event === "bridge-exited" || event === "bridge-stopped") {
        setLive(false); bridge.liveActive = false;
        setStatusKind("error");
        setErrorBanner("Java bridge process stopped" + (data?.status !== undefined ? " (exit code " + data.status + ")" : "") + ". Click Reconnect to restart it.");
        setStatusText("Bridge stopped");
      } else if (event === "command") {
        if (data === "capture") void handlersRef.current.doCapture(undefined, false);
        else if (data === "toggle-live") void handlersRef.current.toggleLive();
        else if (data === "reconnect") void handlersRef.current.reconnectBridge();
      }
    });
    return off;
  }, [ensureAndInit, loadProperties]);

  useEffect(() => {
    const t = setInterval(() => {
      if (captureBusyRef.current || liveRef.current || document.visibilityState === "hidden") return;
      const tag = document.activeElement?.tagName;
      if (tag === "SELECT" || tag === "INPUT") return;
      void refreshDevicesQuietly();
    }, 8000);
    return () => clearInterval(t);
  }, [refreshDevicesQuietly]);

  const onToggleNode = useCallback((index: number) => {
    if (!snapshot) return;
    const vid = snapshot.nodes[index]?.viewId;
    if (!vid) return;
    setExpandedIds((prev) => {
      const next = new Set(prev);
      if (next.has(vid)) next.delete(vid); else next.add(vid);
      return next;
    });
  }, [snapshot]);

  const onSelectTreeIndex = useCallback((index: number) => {
    if (!snapshot) return;
    const n = snapshot.nodes[index];
    if (!n) return;
    setSelectedViewId(n.viewId);
    setExpandedIds((prev) => {
      const next = new Set(prev);
      for (const a of ancestorChain(snapshot.nodes, index)) next.add(snapshot.nodes[a].viewId);
      return next;
    });
    void loadProperties(n.viewId, n.rootId, false);
  }, [snapshot, loadProperties]);

  const onHoverCanvasIndex = useCallback((idx: number) => {
    if (!snapshotRef.current || idx < 0) setHoverViewId(null);
    else setHoverViewId(snapshotRef.current.nodes[idx]?.viewId ?? null);
  }, []);

  const onOpenSourceIndex = useCallback(async (index: number) => {
    const n = snapshot?.nodes[index];
    if (!n) return;
    try {
      await bridge.wasmCall("open-source", {
        resourceId: n.resourceId ?? "",
        layoutResource: propsData && propsData.viewId === n.viewId ? (propsData.layoutResource ?? n.layoutResource ?? "") : (n.layoutResource ?? ""),
      }, 30000);
      setStatusKind("info");
      setStatusText("Opened layout source in editor");
    } catch (e) {
      setStatusKind("error");
      setStatusText(e instanceof Error ? e.message : String(e));
    }
  }, [snapshot, propsData]);

  const onSerialChange = (next: string) => {
    if (liveRef.current) void stopLive(true);
    genRef.current++;
    setSerial(next); serialRef.current = next;
    setSnapshot(null); setSelectedViewId(null); setPropsData(null); setErrorBanner(null);
    void loadProcesses(next, undefined, true);
  };

  const onProcessChange = (pidStr: string) => {
    const pid = Number(pidStr);
    const p = procsRef.current.find((x) => x.pid === pid);
    if (!p) return;
    if (liveRef.current) void stopLive(true);
    setSelectedPid(p.pid); setSelectedPkg(p.packageName);
    pidRef.current = p.pid; pkgRef.current = p.packageName;
    setErrorBanner(null);
    void doCapture({ serial: serialRef.current, pid: p.pid, packageName: p.packageName }, true);
  };

  const onRefreshSelectedProps = useCallback(() => {
    if (selectedNode) void loadProperties(selectedNode.viewId, selectedNode.rootId, true);
  }, [selectedNode, loadProperties]);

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

  const onlineDevices = devices.filter((d) => d.state === "device" || d.serial === serial);
  const treeNodes = snapshot?.nodes ?? [];

  if (offlineView) {
    return (
      <div className="li-root">
        {errorBanner ? (
          <div className="banner error-banner" role="alert">
            <div className="banner-text">{errorBanner}</div>
            <div className="banner-actions">
              <button type="button" className="icon-btn" aria-label="Dismiss error" title="Dismiss" onClick={() => setErrorBanner(null)}>×</button>
            </div>
          </div>
        ) : null}
        <SnapshotView
          snapshot={offlineView.snapshot}
          properties={offlineView.properties}
          fileName={offlineView.fileName}
          onBack={() => { setOfflineView(null); setStatusKind("info"); setStatusText(snapshotRef.current ? "Back to device preview" : "Ready"); }}
          onSaveAs={() => void saveOfflineCopy()}
          onOpenFile={() => void openSnapshotDialog()}
        />
      </div>
    );
  }

  return (
    <div className="li-root">
      <div className="toolbar" role="toolbar" aria-label="Layout Inspector controls">
        <div className="toolbar-group">
          <span className="device-dot" data-state={onlineDevices.find((d) => d.serial === serial)?.state ?? "none"} title="Device state" />
          <select className="select device-select" aria-label="Android device" title="Target Android device" disabled={runtimeNeeded} value={serial} onChange={(e) => onSerialChange(e.target.value)}>
            {onlineDevices.length === 0 ? <option value="">No devices</option> : null}
            {onlineDevices.map((d) => (
              <option key={d.serial} value={d.serial}>{(d.model || d.serial) + " (" + d.serial + ")" + (d.apiLevel ? " · API " + d.apiLevel : "")}</option>
            ))}
          </select>
          <select className="select process-select" aria-label="Target process" title="Debuggable process on the selected device" disabled={runtimeNeeded} value={selectedPid ?? ""} onChange={(e) => onProcessChange(e.target.value)}>
            {procs.length === 0 ? <option value="">No debuggable processes</option> : null}
            {procs.map((p) => (
              <option key={p.packageName + ":" + p.pid} value={p.pid}>{p.packageName + " (" + p.pid + ")"}</option>
            ))}
          </select>
        </div>

        <div className="toolbar-sep" />

        <div className="toolbar-group">
          <button type="button" className="toolbar-btn" onClick={() => void doCapture(undefined, false)} disabled={busy || !serial || runtimeNeeded} title="Capture current hierarchy and screenshot">
            <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><path d="M13.2 8a5.2 5.2 0 1 1-1.5-3.7M13.5 2v3h-3" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" /></svg>
            Refresh
          </button>
          <button type="button" className={"toolbar-btn" + (live ? " active" : "")} onClick={() => void toggleLive()} disabled={(busy && !live) || runtimeNeeded} title={live ? "Stop live updates" : "Start live inspection of view changes"} aria-pressed={live}>
            <span className={"live-dot" + (live ? " pulsing" : "")} aria-hidden="true" />
            {live ? "Live On" : "Live"}
          </button>
          <button type="button" className="toolbar-btn secondary" onClick={() => void refreshDevices(true)} disabled={busy || runtimeNeeded} title="Reload devices and debuggable processes">Devices</button>
        </div>

        <div className="toolbar-sep" />

        <div className="toolbar-group">
          <button type="button" className="toolbar-btn" onClick={() => void saveSnapshotAs()} disabled={busy || !snapshot || runtimeNeeded} title="Save current snapshot (tree, screenshot and cached attributes) to a .oialayout file">
            <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><path d="M3 2.5h8L13 5v8.5H3zM5 2.5V6h5V2.5M5 13.5V9h6v4.5" fill="none" stroke="currentColor" strokeWidth="1.3" strokeLinejoin="round" /></svg>
            Save
          </button>
          <button type="button" className="toolbar-btn" onClick={() => void openSnapshotDialog()} disabled={busy || runtimeNeeded} title="Open a saved .oialayout snapshot file offline">
            <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><path d="M2 4h4l1.5 1.5H14v7.5H2z" fill="none" stroke="currentColor" strokeWidth="1.3" strokeLinejoin="round" /></svg>
            Open…
          </button>
        </div>

        {snapshot && snapshot.windows.length > 1 ? (
          <div className="toolbar-group">
            <select className="select window-select" aria-label="Window" value={rootFilter ?? ""} onChange={(e) => setRootFilter(e.target.value || null)}>
              <option value="">All windows ({snapshot.windows.length})</option>
              {snapshot.windows.map((w) => (
                <option key={w.rootId} value={w.rootId}>{"Window " + w.rootId + " · display " + w.displayId + " (" + w.nodeCount + " views)"}</option>
              ))}
            </select>
          </div>
        ) : null}

        <div className="toolbar-spacer" />

        <div className="toolbar-group">
          <button type="button" className="icon-btn" title="Reconnect bridge (restart Java bridge process)" aria-label="Reconnect bridge" onClick={() => void reconnectBridge()}>
            <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><path d="M8 2.5a5.5 5.5 0 0 1 5.2 7.3M8 13.5a5.5 5.5 0 0 1-5.2-7.3M13 6V2.5h-3.5M3 10v3.5h3.5" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" /></svg>
          </button>
          <button type="button" className="icon-btn" title="Plugin settings (Android Studio path, adb path)" aria-label="Open plugin settings" onClick={() => { bridge.wasmCall("open-settings").catch((e) => setStatusText(String(e))); }}>
            <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="2.3" fill="none" stroke="currentColor" strokeWidth="1.4" /><path d="M8 1.8v2M8 12.2v2M1.8 8h2M12.2 8h2M3.6 3.6 5 5M11 11l1.4 1.4M12.4 3.6 11 5M5 11l-1.4 1.4" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" /></svg>
          </button>
        </div>
      </div>

      {errorBanner ? (
        <div className="banner error-banner" role="alert">
          <div className="banner-text">{errorBanner}</div>
          <div className="banner-actions">
            {needJavaApproval ? (
              <button type="button" className="text-btn compact" onClick={() => { bridge.wasmCall("open-permissions").catch((e) => setStatusText(String(e))); }}>Open Permissions</button>
            ) : null}
            {needJavaApproval ? <span className="hint-inline">Or run palette command: Layout Inspector: Approve Java Executable</span> : null}
            <button type="button" className="text-btn compact" onClick={() => void reconnectBridge()}>Reconnect</button>
            <button type="button" className="icon-btn" aria-label="Dismiss error" title="Dismiss" onClick={() => setErrorBanner(null)}>×</button>
          </div>
        </div>
      ) : null}

      {runtimeNeeded ? (
        <div className="runtime-setup">
          <div className="runtime-card">
            <div className="runtime-title">Android Studio is not required</div>
            <p className="runtime-desc">
              Download the official Layout Inspector v2 agent runtime once from Google&apos;s servers into this plugin&apos;s private cache. Only the jars and device agent files needed are fetched (about {Math.max(1, Math.round(runtimeDownloadMb))} MB for the runtime plus ~5 MB for your phone&apos;s CPU architecture), and every file is verified by SHA-256.
            </p>
            <p className="runtime-desc muted">
              Already have Android Studio installed in a custom location? Use Settings below to point studioHome to it and skip this download entirely.
            </p>
            <div className="runtime-actions">
              <button type="button" className="toolbar-btn primary" disabled={downloadingRuntime} onClick={() => void downloadRuntime()}>
                {downloadingRuntime ? "Downloading..." : "Download Runtime"}
              </button>
              <button type="button" className="toolbar-btn secondary" onClick={() => { bridge.wasmCall("open-settings").catch((e) => setStatusText(String(e))); }}>Open Settings</button>
            </div>
            {downloadingRuntime ? (
              <div className="runtime-progress" role="status">
                <span className="spinner" aria-hidden="true" />
                <span>{progressMsg || "Downloading agent runtime..."}</span>
              </div>
            ) : null}
          </div>
        </div>
      ) : (
      <div className="workspace">
        <div className="col-wrap" style={{ width: leftW, maxWidth: "36%" }}>
          <ComponentTree
            nodes={treeNodes}
            expandedIds={expandedIds}
            selectedViewId={selectedViewId}
            hoverViewId={hoverViewId}
            query={treeQuery}
            rootFilter={rootFilter}
            onToggle={onToggleNode}
            onSelect={onSelectTreeIndex}
            onHover={setHoverViewId}
            onOpenSource={(idx: number) => void onOpenSourceIndex(idx)}
            onQueryChange={setTreeQuery}
          />
        </div>
        <div className="splitter" role="separator" aria-orientation="vertical" onPointerDown={(e) => startResize("left", e)} />
        <div className="center-col">
          <PreviewCanvas
            nodesList={treeNodes}
            snapshot={snapshot}
            selectedIndex={selectedIndex}
            hoverIndex={hoverIndex}
            rootFilter={rootFilter}
            onSelect={onSelectTreeIndex}
            onHoverIndex={onHoverCanvasIndex}
          />
        </div>
        <div className="splitter" role="separator" aria-orientation="vertical" onPointerDown={(e) => startResize("right", e)} />
        <div className="col-wrap" style={{ width: rightW, maxWidth: "40%" }}>
          <PropertiesPanel
            node={selectedNode}
            propsData={propsData}
            loading={propsBusy}
            onRefresh={onRefreshSelectedProps}
            onOpenSource={() => { if (selectedIndex >= 0) void onOpenSourceIndex(selectedIndex); }}
          />
        </div>
      </div>
      )}

      <div className="status-bar" role="status" aria-live="polite">
        <div className="status-left">
          {busy ? <span className="spinner" aria-hidden="true" /> : null}
          {live && !busy ? <span className="live-dot pulsing" aria-hidden="true" /> : null}
          <span className={"status-msg " + statusKind}>{busy && progressMsg ? progressMsg : statusText || "Ready"}</span>
        </div>
        <div className="status-right">
          {snapshot ? <span>{snapshot.nodeCount} views</span> : null}
          {snapshot?.screenshotWidth ? <span>{snapshot.screenshotWidth}×{snapshot.screenshotHeight}</span> : null}
          <span title={studioVersion || "Android Studio official Layout Inspector v2 agent"}>Official v2 agent</span>
        </div>
      </div>
    </div>
  );
}