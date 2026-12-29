package openidea.layoutinspector.bridge;

import com.android.tools.app.inspection.AppInspection.*;
import com.android.tools.idea.layoutinspector.view.inspection.LayoutInspectorViewProtocol;
import com.android.tools.idea.layoutinspector.view.inspection.LayoutInspectorViewProtocol.*;
import com.android.tools.idea.protobuf.ByteString;
import com.android.tools.profiler.proto.Commands;
import com.android.tools.profiler.proto.Common;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** One Layout Inspector session for a target process on a device. */
public final class InspectorSession {
    public static final String INSPECTOR_ID = "layoutinspector.view.inspection";

    private static final AtomicInteger CMD_IDS = new AtomicInteger(200);
    private static int nextId() { return CMD_IDS.getAndIncrement(); }

    private final DeviceTransport dt;
    public final int pid;
    public final String packageName;
    private final BlockingQueue<Common.Event> queue;

    private final Map<Integer, CompletableFuture<AppInspectionResponse>> pending = new ConcurrentHashMap<>();
    private volatile Common.AgentData.Status agentStatus = Common.AgentData.Status.UNSPECIFIED;
    private final Object agentLock = new Object();

    private final Object stateLock = new Object();
    private List<Long> rootIds = new ArrayList<>();
    private Map<Long, LayoutEvent> layouts = new LinkedHashMap<>();
    private final Map<Long, Long> layoutAt = new HashMap<>();
    private final Map<Long, Long> propsAt = new HashMap<>();
    private long rootsSeq = 0;
    private long seq = 0;
    private long lastStateChangeAt = 0;

    private static final class CachedProps {
        final List<Map<String, Object>> props;
        final String layoutResource;
        CachedProps(List<Map<String, Object>> props, String layoutResource) {
            this.props = props; this.layoutResource = layoutResource;
        }
    }
    private final Map<Long, CachedProps> propsCache = new ConcurrentHashMap<>();

    private volatile boolean running = true;
    private volatile Map<String, Object> lastSnapshot;
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private volatile boolean created = false;
    private volatile boolean disposed = false;
    private volatile boolean live = false;
    private volatile String lastError = "";

    private Thread loopThread;
    private final Object fetchLock = new Object();
    private final ExecutorService liveExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "openidea-live-emit");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean liveQueued = new AtomicBoolean(false);
    private final AtomicBoolean liveDirty = new AtomicBoolean(false);
    private long lastLiveShotAt = 0;

    public InspectorSession(DeviceTransport dt, int pid, String packageName) {
        this.dt = dt;
        this.pid = pid;
        this.packageName = packageName;
        this.queue = new LinkedBlockingQueue<>();
        dt.queues.put(pid, this.queue);
        this.queue.clear();
        loopThread = new Thread(this::loop, "openidea-inspector-" + pid);
        loopThread.setDaemon(true);
        loopThread.start();
    }

    public boolean isDisposed() { return disposed; }

    public void ensureCreated(BridgeMain.Progress progress) throws Exception {
        if (created && !disposed) return;
        if (disposed) throw new IllegalStateException("Inspector session has been disposed");

        progress.report("Checking inspection agent…");
        Common.AgentData st = dt.agentStatus(pid, packageName);
        boolean attached = st != null && st.getStatus() == Common.AgentData.Status.ATTACHED;
        if (!attached) {
            progress.report("Attaching JVMTI inspection agent…");
            Commands.AttachAgent aa = Commands.AttachAgent.newBuilder()
                    .setPackageName(packageName)
                    .setAgentLibFileName(dt.agentLibFileName())
                    .setAgentConfigPath(dt.agentConfigPath())
                    .build();
            Commands.Command cmd = Commands.Command.newBuilder()
                    .setType(Commands.Command.CommandType.ATTACH_AGENT)
                    .setPid(pid)
                    .setAttachAgent(aa)
                    .build();
            dt.execute(cmd);

            long end = System.currentTimeMillis() + 25000;
            synchronized (agentLock) {
                while (System.currentTimeMillis() < end) {
                    if (agentStatus == Common.AgentData.Status.ATTACHED) { attached = true; break; }
                    if (agentStatus == Common.AgentData.Status.UNATTACHABLE) {
                        throw new RuntimeException("Agent is unattached/unattachable on process " + packageName + " (" + pid + ").");
                    }
                    agentLock.wait(150);
                }
            }
            if (!attached) {
                throw new RuntimeException("Timed out attaching JVMTI agent to " + packageName + " (pid " + pid
                        + "). Make sure the app is debuggable and not frozen. " + recentAgentLogs());
            }
        }

        progress.report("Loading Layout Inspector view agent…");
        int cid = nextId();
        AppInspectionCommand create = AppInspectionCommand.newBuilder()
                .setCommandId(cid)
                .setInspectorId(INSPECTOR_ID)
                .setCreateInspectorCommand(CreateInspectorCommand.newBuilder()
                        .setDexPath(dt.viewAgentDexPath())
                        .setLaunchMetadata(LaunchMetadata.newBuilder().setForce(true).setLaunchedByName("OpenIDEA")))
                .build();
        AppInspectionResponse resp = sendAndAwait(create, 30000);
        if (resp.getStatus() != AppInspectionResponse.Status.SUCCESS) {
            throw new RuntimeException("CreateInspector failed: " + resp.getErrorMessage());
        }
        if (resp.hasCreateInspectorResponse()) {
            CreateInspectorResponse.Status cs = resp.getCreateInspectorResponse().getStatus();
            if (cs != CreateInspectorResponse.Status.SUCCESS) {
                throw new RuntimeException("CreateInspector agent status=" + cs + " " + resp.getErrorMessage()
                        + (" (" + pkgHint(cs) + ")"));
            }
        }
        disposed = false;
        created = true;

    }

    private static String pkgHint(CreateInspectorResponse.Status cs) {
        switch (cs) {
            case VERSION_INCOMPATIBLE: return "Compose/View inspector library version mismatch";
            case VERSION_MISSING: return "App version information missing";
            case LIBRARY_MISSING: return "Inspection library not found in app";
            case APP_PROGUARDED: return "App code is obfuscated (minifyEnabled); View inspection may be limited";
            case GENERIC_SERVICE_ERROR: return "Inspector service error";
            default: return cs.name();
        }
    }

    private String recentAgentLogs() {
        try {
            String logs = Adb.shell(dt.adb, dt.serial, 8000,
                    "logcat -d --pid=" + pid + " -t 120 | grep -i -E 'studio|jvmti|attach' | tail -8");
            return logs.isEmpty() ? "" : ("Device logs: " + Adb.abbrev(logs, 600));
        } catch (Exception e) { return ""; }
    }

    private void loop() {
        while (running) {
            try {
                Common.Event e = queue.poll(60, TimeUnit.MILLISECONDS);
                if (e == null) continue;
                switch (e.getKind()) {
                    case AGENT: {
                        Common.AgentData.Status s = e.getAgentData().getStatus();
                        agentStatus = s;
                        synchronized (agentLock) { agentLock.notifyAll(); }
                        break;
                    }
                    case APP_INSPECTION_RESPONSE: {
                        AppInspectionResponse r = e.getAppInspectionResponse();
                        CompletableFuture<AppInspectionResponse> f = pending.remove(r.getCommandId());
                        if (f != null) f.complete(r);
                        break;
                    }
                    case APP_INSPECTION_EVENT: {
                        AppInspectionEvent ae = e.getAppInspectionEvent();
                        if (!INSPECTOR_ID.equals(ae.getInspectorId())) break;
                        if (ae.hasDisposedEvent()) {
                            if (created) {
                                disposed = true;
                                BridgeMain.emitEvent("disposed", dt.serial, pid, Map.of("reason", "Inspector disposed on device"));
                            }
                            break;
                        }
                        if (!ae.hasRawEvent()) break;
                        byte[] raw;
                        try { raw = dt.rawBytes(ae.getRawEvent()); } catch (Exception ex) { System.err.println("payload err: " + ex.getMessage()); break; }
                        if (raw.length == 0) break;
                        Event ve;
                        try { ve = Event.parseFrom(raw); } catch (Exception parseErr) { break; }
                        handleViewEvent(ve);
                        break;
                    }
                    default: break;
                }
            } catch (InterruptedException ie) {
                if (!running) return;
            } catch (Exception ex) {
                System.err.println("[inspector loop] " + ex);
            }
        }
    }

    private void handleViewEvent(Event ve) {
        switch (ve.getSpecializedCase()) {
            case ROOTS_EVENT: {
                synchronized (stateLock) {
                    rootIds = new ArrayList<>(ve.getRootsEvent().getIdsList());
                    rootsSeq = ++seq;
                    lastStateChangeAt = System.currentTimeMillis();
                    stateLock.notifyAll();
                }
                break;
            }
            case LAYOUT_EVENT: {
                LayoutEvent le = ve.getLayoutEvent();
                long rid = le.getRootView().getNode().getId();
                synchronized (stateLock) {
                    layouts.put(rid, le);
                    layoutAt.put(rid, ++seq);
                    lastStateChangeAt = System.currentTimeMillis();
                    stateLock.notifyAll();
                }
                if (live) requestLiveEmit();
                break;
            }
            case PROPERTIES_EVENT: {
                PropertiesEvent pe = ve.getPropertiesEvent();
                Map<Integer, String> sm = stringsMap(pe.getStringsList());
                for (PropertyGroup pg : pe.getPropertyGroupsList()) {
                    cacheGroup(pg.getViewId(), pg, sm);
                }
                synchronized (stateLock) {
                    propsAt.put(pe.getRootId(), ++seq);
                    lastStateChangeAt = System.currentTimeMillis();
                    stateLock.notifyAll();
                }
                if (live) requestLiveEmit();
                break;
            }
            case ERROR_EVENT: {
                lastError = ve.getErrorEvent().getMessage();
                BridgeMain.emitEvent("inspectorError", dt.serial, pid, Map.of("message", lastError));
                break;
            }
            default: break;
        }
    }

    private Map<Integer, String> stringsMap(List<StringEntry> list) {
        Map<Integer, String> m = new HashMap<>(list.size() * 2);
        for (StringEntry se : list) m.put(se.getId(), se.getStr());
        return m;
    }

    private AppInspectionCommand rawCmd(LayoutInspectorViewProtocol.Command cmd) {
        return AppInspectionCommand.newBuilder()
                .setCommandId(nextId())
                .setInspectorId(INSPECTOR_ID)
                .setRawInspectorCommand(RawCommand.newBuilder().setContent(ByteString.copyFrom(cmd.toByteArray())))
                .build();
    }

    private AppInspectionResponse sendAndAwait(AppInspectionCommand ai, long timeoutMs) throws Exception {
        if (disposed) throw new IllegalStateException("Session disposed");
        int cid = ai.getCommandId();
        CompletableFuture<AppInspectionResponse> fut = new CompletableFuture<>();
        pending.put(cid, fut);
        try {
            dt.execute(Commands.Command.newBuilder()
                    .setType(Commands.Command.CommandType.APP_INSPECTION)
                    .setPid(pid)
                    .setAppInspectionCommand(ai)
                    .build());
        } catch (Exception e) {
            pending.remove(cid);
            throw e;
        }
        try {
            return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            pending.remove(cid);
            throw new RuntimeException("Timed out after " + timeoutMs + "ms waiting for inspector response (" + ai.getUnionCase() + ")");
        } catch (ExecutionException ee) {
            pending.remove(cid);
            Throwable cause = ee.getCause();
            throw new RuntimeException(cause != null ? cause.getMessage() : ee.getMessage());
        }
    }

    private final ExecutorService shotExec = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "openidea-shot"); t.setDaemon(true); return t;
    });

    public Map<String, Object> capture(boolean includeScreenshot, BridgeMain.Progress progress) throws Exception {
        synchronized (fetchLock) {
            ensureCreated(progress);
            if (live) setLiveInternal(false, progress);
            CompletableFuture<byte[]> shotFuture = includeScreenshot
                    ? CompletableFuture.supplyAsync(() -> {
                        try { return Adb.screencapPng(dt.adb, dt.serial); } catch (Exception e) { return null; }
                    }, shotExec)
                    : null;

            long startSeq;
            synchronized (stateLock) { startSeq = seq; }

            progress.report("Capturing view hierarchy…");
            int fid = nextId();
            AppInspectionCommand fetch = AppInspectionCommand.newBuilder()
                    .setCommandId(fid)
                    .setInspectorId(INSPECTOR_ID)
                    .setRawInspectorCommand(RawCommand.newBuilder().setContent(ByteString.copyFrom(
                            LayoutInspectorViewProtocol.Command.newBuilder()
                                    .setStartFetchCommand(StartFetchCommand.newBuilder().setContinuous(false)).build().toByteArray())))
                    .build();
            AppInspectionResponse fr = sendAndAwait(fetch, 20000);
            if (fr.getStatus() != AppInspectionResponse.Status.SUCCESS) {
                throw new RuntimeException("StartFetch failed: " + fr.getErrorMessage());
            }
            if (fr.hasRawResponse()) {
                byte[] rb = dt.rawBytes(fr.getRawResponse());
                if (rb.length > 0) {
                    Response vr = Response.parseFrom(rb);
                    String err = vr.getStartFetchResponse().getError();
                    if (err != null && !err.isEmpty()) throw new RuntimeException("StartFetch error: " + err);
                }
            }
            long responseAt = System.currentTimeMillis();

            List<Long> rootsSnap;
            Map<Long, LayoutEvent> layoutsSnap;
            synchronized (stateLock) {
                long end = System.currentTimeMillis() + 12000;
                while (System.currentTimeMillis() < end) {
                    long now = System.currentTimeMillis();
                    boolean rootsKnown = rootsSeq > startSeq;
                    boolean allLayouts = rootsKnown && !rootIds.isEmpty();
                    boolean allProps = allLayouts;
                    if (allLayouts) {
                        for (Long rid : rootIds) {
                            if (layoutAt.getOrDefault(rid, 0L) <= startSeq || !layouts.containsKey(rid)) allLayouts = false;
                            if (propsAt.getOrDefault(rid, 0L) <= startSeq) allProps = false;
                        }
                    }
                    boolean quiet = (now - lastStateChangeAt) > 90;
                    boolean ready = (rootsKnown && (rootIds.isEmpty() || (allLayouts && (allProps || now - responseAt > 400))) && quiet);
                    if (ready) break;
                    stateLock.wait(50);
                }
                rootsSnap = new ArrayList<>(rootIds);
                layoutsSnap = new LinkedHashMap<>(layouts);
            }

            Map<String, Object> snap = buildSnapshot(rootsSnap, layoutsSnap, false);
            if (includeScreenshot) {
                progress.report("Capturing screenshot…");
                byte[] png = null;
                try { png = shotFuture != null ? shotFuture.get(8, TimeUnit.SECONDS) : null; } catch (Exception ignored) {}
                if (png == null) {
                    try { png = Adb.screencapPng(dt.adb, dt.serial); } catch (Exception ignored) {}
                }
                if (png != null) {
                    snap.put("screenshotPngBase64", Base64.getEncoder().encodeToString(png));
                    snap.put("screenshotWidth", ByteBuffer.wrap(png, 16, 4).getInt());
                    snap.put("screenshotHeight", ByteBuffer.wrap(png, 20, 4).getInt());
                    snap.put("screenshotSource", "screencap");
                }
            }
            recordSnapshot(snap);
            return snap;
        }
    }

    private void recordSnapshot(Map<String, Object> snap) {
        Map<String, Object> copy = new LinkedHashMap<>(snap);
        Map<String, Object> prev = lastSnapshot;
        if (!copy.containsKey("screenshotPngBase64") && prev != null && prev.get("screenshotPngBase64") != null) {
            copy.put("screenshotPngBase64", prev.get("screenshotPngBase64"));
            copy.put("screenshotWidth", prev.get("screenshotWidth"));
            copy.put("screenshotHeight", prev.get("screenshotHeight"));
            copy.put("screenshotSource", prev.get("screenshotSource"));
        }
        lastSnapshot = copy;
    }

    public boolean hasSnapshot() { return lastSnapshot != null; }

    public Map<String, Object> exportSnapshotFile() {
        Map<String, Object> snap = lastSnapshot;
        if (snap == null) throw new IllegalStateException("No snapshot has been captured yet");
        List<Map<String, Object>> nodesList = new ArrayList<>();
        if (snap.get("nodes") instanceof List<?> rawList) {
            for (Object o : rawList) {
                if (o instanceof Map<?, ?> mm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> nm = (Map<String, Object>) mm;
                    nodesList.add(nm);
                }
            }
        }
        Map<String, Map<String, Object>> nodeById = new HashMap<>();
        for (Map<String, Object> n : nodesList) nodeById.put(String.valueOf(n.get("viewId")), n);
        Map<String, Object> propsById = new TreeMap<>();
        for (Map.Entry<Long, CachedProps> e : propsCache.entrySet()) {
            String vid = String.valueOf(e.getKey());
            Map<String, Object> n = nodeById.get(vid);
            if (n == null) continue;
            CachedProps c = e.getValue();
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("viewId", vid);
            pm.put("rootId", String.valueOf(n.get("rootId")));
            pm.put("layoutResource", c.layoutResource);
            pm.put("cached", true);
            pm.put("properties", c.props);
            propsById.put(vid, pm);
        }
        long now = System.currentTimeMillis();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("format", "openidea.layout-inspector.snapshot");
        doc.put("version", 1);
        doc.put("tool", "OpenIDEA Android Layout Inspector (official v2)");
        doc.put("exportedAtMs", now);
        doc.put("snapshot", snap);
        doc.put("properties", propsById);

        String pkg = String.valueOf(snap.getOrDefault("packageName", "app"));
        String safePkg = pkg.replaceAll("[^A-Za-z0-9._-]", "_");
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date(now));
        String fileName = "layout-" + safePkg + "-" + ts + ".oialayout";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fileName", fileName);
        out.put("json", Json.stringify(doc));
        out.put("cachedPropertyNodes", propsById.size());
        out.put("nodeCount", nodesList.size());
        return out;
    }

    public void setLive(boolean enabled, BridgeMain.Progress progress) throws Exception {
        synchronized (fetchLock) {
            ensureCreated(progress);
            setLiveInternal(enabled, progress);
        }
    }

    private void setLiveInternal(boolean enabled, BridgeMain.Progress progress) throws Exception {
        if (live == enabled) return;
        progress.report(enabled ? "Starting live mode…" : "Stopping live mode…");
        if (enabled) {
            int cid = nextId();
            AppInspectionCommand cmd = AppInspectionCommand.newBuilder()
                    .setCommandId(cid)
                    .setInspectorId(INSPECTOR_ID)
                    .setRawInspectorCommand(RawCommand.newBuilder().setContent(ByteString.copyFrom(
                            LayoutInspectorViewProtocol.Command.newBuilder()
                                    .setStartFetchCommand(StartFetchCommand.newBuilder().setContinuous(true)).build().toByteArray())))
                    .build();
            AppInspectionResponse r = sendAndAwait(cmd, 15000);
            if (r.getStatus() != AppInspectionResponse.Status.SUCCESS) throw new RuntimeException("startLive failed: " + r.getErrorMessage());
            lastLiveShotAt = 0;
            live = true;
            requestLiveEmit();
        } else {
            live = false;
            sendAndAwait(rawCmd(LayoutInspectorViewProtocol.Command.newBuilder().setStopFetchCommand(StopFetchCommand.getDefaultInstance()).build()), 10000);
        }
    }

    private void requestLiveEmit() {
        if (!live || !running) return;
        liveDirty.set(true);
        if (!liveQueued.compareAndSet(false, true)) return;
        try {
            liveExec.submit(() -> {
                try {
                    while (live && running && liveDirty.get()) {
                        liveDirty.set(false);
                        Thread.sleep(100);
                        List<Long> roots;
                        Map<Long, LayoutEvent> lmap;
                        synchronized (stateLock) {
                            roots = new ArrayList<>(rootIds);
                            lmap = new LinkedHashMap<>(layouts);
                        }
                        if (roots.isEmpty()) break;
                        boolean shot = System.currentTimeMillis() - lastLiveShotAt > 900;
                        Map<String, Object> snap = buildSnapshot(roots, lmap, shot);
                        if (shot && snap.containsKey("screenshotPngBase64")) lastLiveShotAt = System.currentTimeMillis();
                        snap.put("live", true);
                        recordSnapshot(snap);
                        BridgeMain.emitEvent("liveFrame", dt.serial, pid, snap);
                    }
                } catch (Exception e) {
                    System.err.println("[live emit] " + e.getMessage());
                } finally {
                    liveQueued.set(false);
                    if (live && running && liveDirty.get()) requestLiveEmit();
                }
            });
        } catch (RejectedExecutionException ignored) {
            liveQueued.set(false);
        }
    }

    public Map<String, Object> getProperties(long rootViewId, long viewId, boolean refresh) throws Exception {
        CachedProps c = propsCache.get(viewId);
        if (!refresh && c != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("viewId", String.valueOf(viewId));
            m.put("rootId", String.valueOf(rootViewId));
            m.put("layoutResource", c.layoutResource);
            m.put("properties", c.props);
            m.put("cached", true);
            return m;
        }
        int gid = nextId();
        AppInspectionCommand gp = AppInspectionCommand.newBuilder()
                .setCommandId(gid)
                .setInspectorId(INSPECTOR_ID)
                .setRawInspectorCommand(RawCommand.newBuilder().setContent(ByteString.copyFrom(
                        LayoutInspectorViewProtocol.Command.newBuilder()
                                .setGetPropertiesCommand(GetPropertiesCommand.newBuilder()
                                        .setRootViewId(rootViewId).setViewId(viewId)).build().toByteArray())))
                .build();
        AppInspectionResponse resp = sendAndAwait(gp, 12000);
        if (resp.getStatus() != AppInspectionResponse.Status.SUCCESS) {
            throw new RuntimeException("GetProperties failed: " + resp.getErrorMessage());
        }
        byte[] rb = dt.rawBytes(resp.getRawResponse());
        Response vr = Response.parseFrom(rb);
        GetPropertiesResponse gpr = vr.getGetPropertiesResponse();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("viewId", String.valueOf(viewId));
        out.put("rootId", String.valueOf(rootViewId));
        out.put("cached", false);
        if (gpr.hasPropertyGroup()) {
            Map<Integer, String> sm = stringsMap(gpr.getStringsList());
            PropertyGroup pg = gpr.getPropertyGroup();
            cacheGroup(viewId, pg, sm);
            CachedProps nc = propsCache.get(viewId);
            out.put("layoutResource", nc.layoutResource);
            out.put("properties", nc.props);
        } else {
            out.put("layoutResource", "");
            out.put("properties", new ArrayList<Map<String, Object>>());
        }
        return out;
    }

    private void cacheGroup(long viewId, PropertyGroup pg, Map<Integer, String> sm) {
        String layoutRes = resStr(pg.getLayout(), sm);
        List<Map<String, Object>> list = new ArrayList<>(pg.getPropertyCount());
        for (Property p : pg.getPropertyList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", sm.getOrDefault(p.getName(), "prop_" + p.getName()));
            m.put("type", p.getType().name());
            m.put("namespace", sm.getOrDefault(p.getNamespace(), ""));
            m.put("section", sectionOf(p, pg));
            m.put("value", propValue(p, sm));
            if (p.getType() == Property.Type.COLOR && p.hasInt32Value()) {
                m.put("colorInt", p.getInt32Value() & 0xffffffffL);
            }
            if (p.getType() == Property.Type.BOOLEAN) {
                m.put("boolValue", p.getInt32Value() != 0);
            }
            list.add(m);
        }
        propsCache.put(viewId, new CachedProps(list, layoutRes));
    }

    private static boolean isEmptyResource(Resource r) {
        return r.getNamespace() == 0 && r.getType() == 0 && r.getName() == 0;
    }

    private String sectionOf(Property p, PropertyGroup pg) {
        if (p.getIsLayout()) return "layout";
        Resource s = p.getSource();
        boolean sameAsLayout = s.equals(pg.getLayout()) || (isEmptyResource(s) && isEmptyResource(pg.getLayout()));
        if (!sameAsLayout && !isEmptyResource(s)) return "declared";
        return "default";
    }

    private static String resStr(Resource r, Map<Integer, String> sm) {
        if (r == null || isEmptyResource(r)) return null;
        String ns = sm.getOrDefault(r.getNamespace(), "");
        String t = sm.getOrDefault(r.getType(), "");
        String n = sm.getOrDefault(r.getName(), "");
        if (t.isEmpty() && n.isEmpty()) return null;
        if (ns.isEmpty()) return "@" + t + "/" + n;
        return "@" + ns + ":" + t + "/" + n;
    }

    private static String propValue(Property p, Map<Integer, String> sm) {
        switch (p.getType()) {
            case STRING:
            case OBJECT:
            case INT_ENUM:
                if (p.hasInt32Value()) return sm.getOrDefault(p.getInt32Value(), String.valueOf(p.getInt32Value()));
                return "";
            case DIMENSION:
            case GRAVITY:
            case INT32:
            case INT16:
            case BYTE:
                return p.hasInt32Value() ? String.valueOf(p.getInt32Value()) : "";
            case BOOLEAN:
                return String.valueOf(p.getInt32Value() != 0);
            case CHAR:
                return p.hasInt32Value() ? String.valueOf((char) p.getInt32Value()) : "";
            case COLOR:
                return p.hasInt32Value() ? String.format("#%08x", p.getInt32Value()) : "";
            case INT_FLAG: {
                List<String> parts = new ArrayList<>();
                for (int f : p.getFlagValue().getFlagList()) parts.add(sm.getOrDefault(f, String.valueOf(f)));
                return String.join("|", parts);
            }
            case RESOURCE:
            case DRAWABLE:
            case ANIM:
            case ANIMATOR:
            case INTERPOLATOR:
                if (p.hasResourceValue()) {
                    String s = resStr(p.getResourceValue(), sm);
                    if (s != null) return s;
                }
                return p.hasInt32Value() ? sm.getOrDefault(p.getInt32Value(), String.valueOf(p.getInt32Value())) : "";
            case INT64:
                return p.hasInt64Value() ? String.valueOf(p.getInt64Value()) : "";
            case DOUBLE:
                return p.hasDoubleValue() ? String.valueOf(p.getDoubleValue()) : "";
            case FLOAT:
                return p.hasFloatValue() ? String.valueOf(p.getFloatValue()) : "";
            default:
                if (p.hasInt32Value()) return String.valueOf(p.getInt32Value());
                if (p.hasInt64Value()) return String.valueOf(p.getInt64Value());
                return p.getType().name();
        }
    }

    private Map<String, Object> buildSnapshot(List<Long> roots, Map<Long, LayoutEvent> lmap, boolean includeScreenshot) throws Exception {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> windows = new ArrayList<>();
        int[] counter = {0};

        for (Long rid : roots) {
            LayoutEvent le = lmap.get(rid);
            if (le == null) continue;
            Map<Integer, String> sm = stringsMap(le.getStringsList());
            int startIndex = counter[0];
            addNode(le.getRootView().getNode(), -1, rid, sm, nodes, counter);
            int count = counter[0] - startIndex;
            RootView rv = le.getRootView();
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("rootId", String.valueOf(rid));
            w.put("displayId", rv.hasDisplayId() ? rv.getDisplayId() : 0);
            w.put("offsetX", rv.hasOffset() ? rv.getOffset().getX() : 0);
            w.put("offsetY", rv.hasOffset() ? rv.getOffset().getY() : 0);
            w.put("nodeCount", count);
            windows.add(w);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serial", dt.serial);
        out.put("pid", pid);
        out.put("packageName", packageName);
        out.put("capturedAtMs", System.currentTimeMillis());
        out.put("nodeCount", nodes.size());
        out.put("windows", windows);
        out.put("nodes", nodes);

        byte[] png = null;
        String source = "";
        LayoutEvent first = roots.isEmpty() ? null : lmap.get(roots.get(0));
        if (first != null && first.hasScreenshot() && first.getScreenshot().getType() == Screenshot.Type.BITMAP) {
            byte[] b = first.getScreenshot().getBytes().toByteArray();
            if (Adb.isPng(b)) { png = b; source = "agent-bitmap"; }
        }
        if (png == null && includeScreenshot) {
            png = Adb.screencapPng(dt.adb, dt.serial);
            source = "screencap";
        }
        if (png != null && png.length >= 24) {
            out.put("screenshotPngBase64", Base64.getEncoder().encodeToString(png));
            out.put("screenshotWidth", ByteBuffer.wrap(png, 16, 4).getInt());
            out.put("screenshotHeight", ByteBuffer.wrap(png, 20, 4).getInt());
            out.put("screenshotSource", source);
        }
        return out;
    }

    private void addNode(ViewNode vn, int parentIdx, long rootId, Map<Integer, String> sm,
                         List<Map<String, Object>> out, int[] counter) {
        int myIndex = counter[0]++;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", myIndex);
        m.put("parent", parentIdx);
        m.put("viewId", String.valueOf(vn.getId()));
        m.put("rootId", String.valueOf(rootId));
        String cls = sm.getOrDefault(vn.getClassName(), "");
        String pkg = sm.getOrDefault(vn.getPackageName(), "");
        String full = pkg.isEmpty() || cls.startsWith(pkg + ".") ? cls : (pkg.isEmpty() ? cls : pkg + "." + cls);
        String shortName = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
        m.put("className", full);
        m.put("shortName", shortName);
        m.put("packageName", pkg);
        String text = sm.getOrDefault(vn.getTextValue(), "");
        m.put("text", text);
        m.put("resourceId", resStr(vn.getResource(), sm));
        m.put("layoutResource", resStr(vn.getLayoutResource(), sm));
        var bb = vn.getBounds();
        Rect r = bb.getLayout();
        int bx = r.getX(), by = r.getY(), bw = r.getW(), bh = r.getH();
        List<Integer> quad = null;
        if (bb.hasRender()) {
            var q = bb.getRender();
            int x0 = q.getX0(), y0 = q.getY0(), x1 = q.getX1(), y1 = q.getY1();
            int x2 = q.getX2(), y2 = q.getY2(), x3 = q.getX3(), y3 = q.getY3();
            int minX = Math.min(Math.min(x0, x1), Math.min(x2, x3));
            int maxX = Math.max(Math.max(x0, x1), Math.max(x2, x3));
            int minY = Math.min(Math.min(y0, y1), Math.min(y2, y3));
            int maxY = Math.max(Math.max(y0, y1), Math.max(y2, y3));
            if (maxX > minX && maxY > minY) {
                bx = minX; by = minY; bw = maxX - minX; bh = maxY - minY;
                boolean axisAligned =
                    (y0 == y1 && x1 == x2 && y2 == y3 && x3 == x0) ||
                    (x0 == x1 && y1 == y2 && x2 == x3 && y3 == y0);
                if (!axisAligned) quad = List.of(x0, y0, x1, y1, x2, y2, x3, y3);
            }
        }
        List<Integer> b = new ArrayList<>(4);
        b.add(bx); b.add(by); b.add(bw); b.add(bh);
        m.put("bounds", b);
        m.put("quad", quad);
        m.put("layoutFlags", vn.getLayoutFlags());
        m.put("childCount", vn.getChildrenCount());
        out.add(m);

        for (ViewNode ch : vn.getChildrenList()) addNode(ch, myIndex, rootId, sm, out, counter);
    }

    public boolean isLive() { return live; }

    public void close() {
        if (!closing.compareAndSet(false, true)) return;
        live = false;
        if (created && !disposed && dt.isRunning()) {
            try {
                AppInspectionCommand d = AppInspectionCommand.newBuilder()
                        .setCommandId(nextId())
                        .setInspectorId(INSPECTOR_ID)
                        .setDisposeInspectorCommand(DisposeInspectorCommand.getDefaultInstance())
                        .build();
                AppInspectionResponse resp = sendAndAwait(d, 1200);
                if (resp.getStatus() == AppInspectionResponse.Status.SUCCESS) disposed = true;
            } catch (Exception ignored) {}
        }
        created = false;
        running = false;
        try { loopThread.interrupt(); } catch (Exception ignored) {}
        liveExec.shutdownNow();
        shotExec.shutdownNow();
        dt.queues.remove(pid, queue);
    }
}