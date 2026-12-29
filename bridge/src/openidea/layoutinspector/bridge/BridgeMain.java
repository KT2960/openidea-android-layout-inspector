package openidea.layoutinspector.bridge;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BridgeMain {
    @FunctionalInterface
    public interface Progress {
        void report(String message) throws Exception;
    }

    private static PrintStream protocolOut;
    private static final Object OUT_LOCK = new Object();
    private static volatile String studioHomeOpt = "";
    private static volatile String adbOpt = "";
    private static volatile String runtimeBundleOpt = "";
    private static volatile String resourcesDirOpt = "";
    private static final Map<String, Object> staticInfo = new LinkedHashMap<>();

    private static final Map<String, DeviceTransport> daemons = new ConcurrentHashMap<>();
    private static final Map<String, InspectorSession> sessions = new ConcurrentHashMap<>();
    private static final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "openidea-bridge-cmd");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean shutdown = new AtomicBoolean(false);
    private static final AtomicBoolean cleanupStarted = new AtomicBoolean(false);

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = BridgeLauncher.parseArgs(args);
        studioHomeOpt = opts.getOrDefault("--studio", "");
        adbOpt = opts.getOrDefault("--adb", "");
        runtimeBundleOpt = opts.getOrDefault("--runtime-bundle", "");
        resourcesDirOpt = opts.getOrDefault("--resources-dir", "");

        protocolOut = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        System.err.println("[bridge] starting BridgeMain");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> cleanupAll()));
        sendMap(Map.of("type", "ready", "bridgeVersion", 1));

        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            final String l = line.trim();
            if (l.isEmpty()) continue;
            if (shutdown.get()) break;
            workers.submit(() -> handleLine(l));
        }
        cleanupAll();
        System.exit(0);
    }

    private static void handleLine(String line) {
        String id = null;
        try {
            Map<String, Object> req = Json.obj(Json.parse(line));
            id = req.get("id") == null ? null : String.valueOf(req.get("id"));
            String op = Json.str(req.get("op"), "");
            Map<String, Object> args = Json.obj(req.get("args"));

            if ("shutdown".equals(op)) {
                sendResponse(id, true, Map.of("bye", true), null);
                shutdown.set(true);
                new Thread(() -> {
                    cleanupAll();
                    System.exit(0);
                }).start();
                return;
            }

            Object result = dispatch(op, args, id);
            if (id != null) sendResponse(id, true, result, null);
        } catch (Throwable t) {
            String msg = t.getMessage();
            if (msg == null || msg.isBlank()) msg = t.toString();
            System.err.println("[bridge] command error (" + id + "): " + msg);
            t.printStackTrace(System.err);
            sendResponse(id, false, null, msg);
        }
    }

    private static Object dispatch(String op, Map<String, Object> args, String reqId) throws Exception {
        switch (op) {
            case "hello": {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("ok", true);
                try {
                    String sh = studioHome();
                    info.put("studioHome", sh);
                    info.put("studioVersion", staticInfo.get("studioVersion"));
                } catch (Exception e) {
                    info.put("studioError", e.getMessage());
                }
                return info;
            }
            case "listDevices": {
                String adb = Adb.resolve(strArg(args, "adbPath", adbOpt));
                List<Map<String, Object>> devices = Adb.devices(adb);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("devices", devices);
                m.put("adb", adb);
                try {
                    m.put("studioHome", studioHome());
                    m.put("studioVersion", staticInfo.get("studioVersion"));
                } catch (Exception e) {
                    m.put("studioError", e.getMessage());
                }
                return m;
            }
            case "downloadRuntime": {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("runtimeReady", true);
                m.put("mode", runtimeBundleDir() != null ? "bundle" : "studio");
                return m;
            }
            case "listProcesses": {
                String serial = requireSerial(args);
                return Adb.processes(adbPath(), serial);
            }
            case "capture": {
                String serial = requireSerial(args);
                String pkg = Json.str(args.get("packageName"), "");
                long pidOpt = Json.lng(args.get("pid"), 0);
                long[] target = resolveTarget(serial, pkg, pidOpt);
                long pid = target[0];
                String resolvedPkg = pkg.isEmpty() ? targetPkgForPid(serial, pid) : pkg;

                String key = serial + "/" + pid;
                InspectorSession session;
                synchronized (sessions) {
                    InspectorSession existing = sessions.get(key);
                    if (existing != null && (existing.isDisposed() || !processAlive(serial, pid))) {
                        closeSessionQuietly(existing, key);
                        existing = null;
                    }
                    if (existing == null) {
                        List<String> sameDevice = new ArrayList<>();
                        for (String k : sessions.keySet()) if (k.startsWith(serial + "/")) sameDevice.add(k);
                        if (sameDevice.size() >= 4) {
                            String oldest = sameDevice.get(0);
                            closeSessionQuietly(sessions.get(oldest), oldest);
                        }
                        session = newSession(serial, pid, resolvedPkg);
                        sessions.put(key, session);
                    } else {
                        session = existing;
                    }
                }
                try {
                    final String progressReq = reqId == null ? "" : reqId;
                    return session.capture(Json.bool(args.get("includeScreenshot"), true),
                            msg -> { if (!progressReq.isEmpty()) emitProgress(progressReq, msg); });
                } catch (Exception e) {
                    synchronized (sessions) {
                        if (sessions.get(key) == session) closeSessionQuietly(session, key);
                    }
                    throw e;
                }
            }
            case "getProperties": {
                String serial = requireSerial(args);
                long pid = Json.lng(args.get("pid"), 0);
                long viewId = Json.lng(args.get("viewId"), 0);
                long rootViewId = Json.lng(args.get("rootViewId"), 0);
                String pkg = Json.str(args.get("packageName"), "");
                InspectorSession session = existingSession(serial, pid);
                if (session == null) {
                    long[] t = resolveTarget(serial, pkg, pid);
                    final String pkgF = pkg.isEmpty() ? targetPkgForPid(serial, t[0]) : pkg;
                    final long pidF = t[0];
                    synchronized (sessions) {
                        session = sessions.computeIfAbsent(serial + "/" + pidF,
                                k -> newSession(serial, pidF, pkgF));
                    }
                }
                return session.getProperties(rootViewId, viewId, Json.bool(args.get("refresh"), false));
            }
            case "exportSnapshot": {
                String serial = requireSerial(args);
                long pid = Json.lng(args.get("pid"), 0);
                InspectorSession session = existingSession(serial, pid);
                if (session == null || !session.hasSnapshot()) {
                    session = null;
                    synchronized (sessions) {
                        for (Map.Entry<String, InspectorSession> e : sessions.entrySet()) {
                            if (e.getKey().startsWith(serial + "/") && e.getValue().hasSnapshot() && !e.getValue().isDisposed()) {
                                session = e.getValue();
                                break;
                            }
                        }
                    }
                }
                if (session == null) throw new IllegalArgumentException("No captured snapshot available to export yet");
                return session.exportSnapshotFile();
            }
            case "setLive": {
                String serial = requireSerial(args);
                long pid = Json.lng(args.get("pid"), 0);
                String pkg = Json.str(args.get("packageName"), "");
                InspectorSession session = existingSession(serial, pid);
                if (session == null) {
                    if (pid <= 0) throw new IllegalArgumentException("setLive requires pid of an open session");
                    final String pkgF = pkg.isEmpty() ? targetPkgForPid(serial, pid) : pkg;
                    final long pidF = pid;
                    synchronized (sessions) {
                        session = sessions.computeIfAbsent(serial + "/" + pidF,
                                k -> newSession(serial, pidF, pkgF));
                    }
                }
                final String progressReq = reqId == null ? "" : reqId;
                session.setLive(Json.bool(args.get("enabled"), false),
                        msg -> { if (!progressReq.isEmpty()) emitProgress(progressReq, msg); });
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("live", session.isLive());
                return m;
            }
            case "dispose": {
                String serial = requireSerial(args);
                long pid = Json.lng(args.get("pid"), 0);
                String key = serial + "/" + pid;
                synchronized (sessions) {
                    closeSessionQuietly(sessions.remove(key), key);
                }
                return Map.of("disposed", true);
            }
            case "closeDevice": {
                String serial = requireSerial(args);
                synchronized (sessions) {
                    for (String k : new ArrayList<>(sessions.keySet())) {
                        if (k.startsWith(serial + "/")) closeSessionQuietly(sessions.remove(k), k);
                    }
                }
                DeviceTransport d = daemons.remove(serial);
                if (d != null) d.close();
                return Map.of("closed", true);
            }
            default:
                throw new IllegalArgumentException("Unknown bridge op: " + op);
        }
    }

    private static InspectorSession existingSession(String serial, long pid) {
        for (Map.Entry<String, InspectorSession> e : sessions.entrySet()) {
            InspectorSession s = e.getValue();
            if (s.pid == pid && e.getKey().startsWith(serial + "/") && !s.isDisposed()) return s;
        }
        return null;
    }

    private static void closeSessionQuietly(InspectorSession s, String key) {
        if (s == null) return;
        try { s.close(); } catch (Exception ignored) {}
        sessions.remove(key, s);
    }

    private static String strArg(Map<String, Object> m, String key, String def) {
        String v = Json.str(m.get(key), "");
        return v.isEmpty() ? def : v;
    }

    private static String requireSerial(Map<String, Object> args) {
        String serial = Json.str(args.get("serial"), "");
        if (serial.isEmpty()) throw new IllegalArgumentException("serial is required");
        return serial;
    }

    private static String adbPath() {
        return Adb.resolve(adbOpt);
    }

    private static String studioHome() throws Exception {
        synchronized (BridgeMain.class) {
            if (runtimeBundleDir() != null) {
                staticInfo.put("studioHome", "");
                staticInfo.put("studioVersion", RuntimeDownloader.BUNDLE_LABEL);
                return "";
            }
            String found = findStudioHome(studioHomeOpt);
            staticInfo.put("studioHome", found);
            staticInfo.put("studioVersion", readStudioVersion(found));
            return found;
        }
    }

    private static Path runtimeBundleDir() {
        return runtimeBundleOpt != null && !runtimeBundleOpt.isBlank() ? Paths.get(runtimeBundleOpt) : null;
    }

    private static String resourceBase() throws Exception {
        if (resourcesDirOpt != null && !resourcesDirOpt.isBlank()) return resourcesDirOpt;
        return Paths.get(studioHome(), "plugins", "android", "resources").toString();
    }

    public static void emitRuntimeProgress(String message, long done, long total) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", "");
        data.put("message", RuntimeDownloader.progressText(message, done, total));
        data.put("bytesDone", done);
        data.put("bytesTotal", total);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "event");
        m.put("event", "progress");
        m.put("data", data);
        sendMap(m);
    }

    private static DeviceTransport daemonFor(String serial) throws Exception {
        synchronized (daemons) {
            DeviceTransport d = daemons.get(serial);
            if (d == null) {
                d = new DeviceTransport(adbPath(), serial, resourceBase(), runtimeBundleDir());
                daemons.put(serial, d);
            }
            d.ensureStarted();
            return d;
        }
    }

    private static InspectorSession newSession(String serial, long pid, String pkg) {
        try {
            DeviceTransport d = daemonFor(serial);
            return new InspectorSession(d, (int) pid, pkg);
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static boolean processAlive(String serial, long pid) {
        try {
            String s = Adb.shell(adbPath(), serial, 5000, "cat /proc/" + pid + "/cmdline");
            return !s.isBlank();
        } catch (Exception e) { return false; }
    }

    private static String targetPkgForPid(String serial, long pid) throws Exception {
        String cl = Adb.shell(adbPath(), serial, 5000, "cat /proc/" + pid + "/cmdline").replace('\0', ' ').trim();
        if (cl.isEmpty()) throw new RuntimeException("Process " + pid + " is not running");
        String first = cl.split("\\s+")[0];
        return first.isEmpty() ? String.valueOf(pid) : first;
    }

    private static long[] resolveTarget(String serial, String pkg, long pidOpt) throws Exception {
        if (pkg == null || pkg.isEmpty()) {
            if (pidOpt <= 0) throw new IllegalArgumentException("Provide packageName or pid");
            return new long[]{pidOpt};
        }
        String out;
        try { out = Adb.shell(adbPath(), serial, 8000, "pidof " + shellSafeName(pkg)); }
        catch (Exception e) { out = ""; }
        List<Long> pids = new ArrayList<>();
        for (String t : out.split("\\s+")) {
            if (!t.isBlank()) try { pids.add(Long.parseLong(t.trim())); } catch (Exception ignored) {}
        }
        if (pids.isEmpty()) throw new RuntimeException("Package " + pkg + " is not running on device " + serial);
        if (pidOpt > 0 && pids.contains(pidOpt)) return new long[]{pidOpt};
        for (Long p : pids) {
            try {
                String cl = Adb.shell(adbPath(), serial, 5000, "cat /proc/" + p + "/cmdline").replace('\0', ' ').trim();
                if (pkg.equals(cl)) return new long[]{p};
            } catch (Exception ignored) {}
        }
        return new long[]{pids.get(0)};
    }

    private static String shellSafeName(String s) {
        if (!s.matches("[A-Za-z0-9._:-]+")) throw new IllegalArgumentException("Unsafe package name: " + s);
        return s;
    }

    public static String findStudioHome(String explicit) {
        List<String> candidates = new ArrayList<>();
        if (explicit != null && !explicit.isBlank()) candidates.add(explicit.trim());
        String envHome = System.getenv("OPENIDEA_STUDIO_HOME");
        if (envHome != null && !envHome.isBlank()) candidates.add(envHome.trim());

        String javaHome = System.getProperty("java.home", "");
        Path jh = Paths.get(javaHome);
        if (jh.getFileName() != null && "jbr".equalsIgnoreCase(jh.getFileName().toString()) && jh.getParent() != null) {
            candidates.add(jh.getParent().toString());
        }

        String localApp = System.getenv("LOCALAPPDATA");
        candidates.add("C:/Program Files/Android/Android Studio");
        candidates.add("C:/Program Files (x86)/Android/Android Studio");
        if (localApp != null && !localApp.isBlank()) {
            candidates.add(localApp + "/Programs/Android Studio");
            addToolboxStudios(Paths.get(localApp, "JetBrains", "Toolbox", "apps"), candidates);
        }
        addJetBrainsDirs(Paths.get("C:/Program Files/JetBrains"), candidates);

        String home = System.getProperty("user.home", "");
        candidates.add(home + "/Applications/Android Studio.app/Contents");
        candidates.add("/Applications/Android Studio.app/Contents");
        candidates.add("/opt/android-studio");
        candidates.add("/usr/local/android-studio");
        candidates.add(home + "/android-studio");

        for (String c : candidates) {
            if (c != null && !c.isBlank() && isStudioHome(c)) return canonical(c);
        }
        throw new IllegalStateException("Android Studio installation with Layout Inspector agent resources was not found. "
                + "Set studioHome in the Layout Inspector plugin settings. Tried " + candidates.size() + " locations (first: "
                + (candidates.isEmpty() ? "C:/Program Files/Android/Android Studio" : candidates.get(0)) + ")");
    }

    private static void addJetBrainsDirs(Path dir, List<String> out) {
        try (var s = Files.list(dir)) {
            s.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).limit(5)
                    .forEach(p -> { if (p.getFileName().toString().toLowerCase(Locale.ROOT).contains("android")) out.add(p.toString()); });
        } catch (Exception ignored) {}
    }

    private static void addToolboxStudios(Path appsDir, List<String> out) {
        try (var s = Files.walk(appsDir, 5)) {
            s.filter(Files::isDirectory).limit(200).forEach(p -> {
                if (isStudioHome(p.toString())) out.add(p.toString());
            });
        } catch (Exception ignored) {}
    }

    private static boolean isStudioHome(String dir) {
        try {
            Path p = Paths.get(dir);
            return Files.isRegularFile(p.resolve("plugins/android/resources/app-inspection/layoutinspector-view-inspection.jar"))
                    && Files.isRegularFile(p.resolve("plugins/android/lib/transport_java_proto.jar"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String canonical(String p) {
        try { return Paths.get(p).toRealPath().toString(); } catch (Exception e) { return Paths.get(p).normalize().toString(); }
    }

    private static String readStudioVersion(String home) {
        try {
            Path f = Paths.get(home, "product-info.json");
            if (Files.isRegularFile(f)) {
                String json = Files.readString(f, StandardCharsets.UTF_8);
                Map<String, Object> m = Json.obj(Json.parse(json));
                String v = Json.str(m.get("version"), "");
                String b = Json.str(m.get("buildNumber"), "");
                return v + (b.isEmpty() ? "" : " (" + b + ")");
            }
        } catch (Exception ignored) {}
        return "Android Studio";
    }

    private static void emitProgress(String reqId, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", reqId);
        data.put("message", message);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "event");
        m.put("event", "progress");
        m.put("data", data);
        sendMap(m);
    }

    public static void emitEvent(String event, String serial, long pid, Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>(data);
        payload.put("serial", serial);
        payload.put("pid", pid);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "event");
        m.put("event", event);
        m.put("data", payload);
        sendMap(m);
    }

    private static void sendResponse(String id, boolean ok, Object result, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "response");
        m.put("id", id);
        m.put("ok", ok);
        if (ok) m.put("result", result);
        else m.put("error", error == null ? "Unknown error" : error);
        sendMap(m);
    }

    private static void sendMap(Map<String, Object> m) {
        String s = Json.stringify(m);
        synchronized (OUT_LOCK) {
            protocolOut.print(s);
            protocolOut.print("\n");
            protocolOut.flush();
        }
    }

    private static void cleanupAll() {
        if (!cleanupStarted.compareAndSet(false, true)) return;
        ExecutorService pool = Executors.newFixedThreadPool(6, r -> {
            Thread t = new Thread(r, "openidea-cleanup");
            t.setDaemon(true);
            return t;
        });
        List<Future<?>> fs = new ArrayList<>();
        for (DeviceTransport d : new ArrayList<>(daemons.values())) {
            fs.add(pool.submit(() -> { try { d.close(); } catch (Exception ignored) {} }));
        }
        for (InspectorSession s : new ArrayList<>(sessions.values())) {
            fs.add(pool.submit(() -> { try { s.close(); } catch (Exception ignored) {} }));
        }
        sessions.clear();
        daemons.clear();
        for (Future<?> f : fs) {
            try { f.get(3500, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
        }
        pool.shutdownNow();
    }
}
