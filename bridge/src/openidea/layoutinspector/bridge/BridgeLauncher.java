package openidea.layoutinspector.bridge;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Bootstraps the bridge JVM with Layout Inspector host jars from either an existing Android Studio install
 * or a small cached runtime bundle fetched on demand from Google's official distribution (no Android Studio required).
 */
public final class BridgeLauncher {
    private static final Object OUT_LOCK = new Object();

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        String bridgeJarOpt = opts.get("--bridge-jar");
        Path bridgeJar = bridgeJarOpt != null && !bridgeJarOpt.isEmpty()
                ? Paths.get(bridgeJarOpt)
                : Paths.get(BridgeLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        String runtimeCacheOpt = opts.get("--runtime-cache");
        Path runtimeCache = (runtimeCacheOpt != null && !runtimeCacheOpt.isBlank())
                ? Paths.get(runtimeCacheOpt)
                : bridgeJar.toAbsolutePath().getParent().resolve("runtime-cache");
        Path bundleDir = RuntimeDownloader.bundleDir(runtimeCache);

        String explicitStudio = opts.get("--studio");
        String studioHome = null;
        if (explicitStudio != null && !explicitStudio.isBlank()) {
            studioHome = BridgeMain.findStudioHome(explicitStudio);
        } else if (!Boolean.getBoolean("openidea.li.ignoreLocalStudio")) {
            try { studioHome = BridgeMain.findStudioHome(null); } catch (Exception ignored) { studioHome = null; }
        }

        List<String> cpEntries = new ArrayList<>();
        cpEntries.add(bridgeJar.toString());
        List<String> extraChildArgs = new ArrayList<>();

        if (studioHome != null) {
            String pluginsLib = studioHome + File.separator + "plugins" + File.separator + "android" + File.separator + "lib";
            String[] androidJars = {
                "transport_java_proto.jar", "studio-proto.jar", "studio-grpc.jar",
                "layout_inspector_view_java_proto.jar", "perfetto-protos.jar", "protobuf-kotlin-3.24.4.jar",
                "layout_inspector_compose_java_proto.jar", "layout_inspector_snapshot_java_proto.jar"
            };
            for (String name : androidJars) {
                Path p = Paths.get(pluginsLib, name);
                if (Files.isRegularFile(p)) cpEntries.add(p.toString());
            }
            String libDir = studioHome + File.separator + "lib";
            for (String name : new String[]{"lib.jar", "util-8.jar", "annotations.jar", "util.jar"}) {
                Path p = Paths.get(libDir, name);
                if (Files.isRegularFile(p)) cpEntries.add(p.toString());
            }
            extraChildArgs.add("--studio=" + studioHome);
            extraChildArgs.add("--resources-dir=" + studioHome + File.separator + "plugins" + File.separator + "android" + File.separator + "resources");
        } else {
            if (!RuntimeDownloader.coreReady(bundleDir)) {
                if (!runBootstrapLoop(bundleDir, opts)) {
                    System.exit(0);
                    return;
                }
            }
            for (Path jar : RuntimeDownloader.classpathJars(bundleDir)) cpEntries.add(jar.toString());
            extraChildArgs.add("--runtime-bundle=" + bundleDir.toString());
            extraChildArgs.add("--resources-dir=" + bundleDir.resolve("resources").toString());
        }

        launchChildAndPump(cpEntries, args, extraChildArgs, opts);
    }

    /** Serves a minimal JSON-Lines surface while the cached runtime bundle is downloaded on demand. */
    private static boolean runBootstrapLoop(Path bundleDir, Map<String, String> opts) throws Exception {
        sendOut(mapOf("type", "ready", "bridgeVersion", 1L, "runtimeRequired", true, "runtimeReady", false));
        String line;
        while ((line = readLine(System.in)) != null) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String id = null;
            try {
                Map<String, Object> req = Json.obj(Json.parse(trimmed));
                Object rid = req.get("id");
                id = rid == null ? null : String.valueOf(rid);
                String op = Json.str(req.get("op"), "");
                if ("shutdown".equals(op)) {
                    sendResponse(id, true, mapOf("bye", true), null);
                    return false;
                }
                if ("hello".equals(op)) {
                    sendResponse(id, true, mapOf(
                        "bridgeVersion", 1L,
                        "studioHome", null,
                        "studioVersion", RuntimeDownloader.BUNDLE_LABEL,
                        "runtimeRequired", true,
                        "runtimeReady", false,
                        "downloadBytes", RuntimeDownloader.estimateRemainingBytes(bundleDir)
                    ), null);
                    continue;
                }
                if ("downloadRuntime".equals(op)) {
                    final String reqId = id == null ? "" : id;
                    try {
                        RuntimeDownloader.ensureCore(bundleDir, (msg, done, total) -> {
                            Map<String, Object> data = new LinkedHashMap<>();
                            data.put("requestId", reqId);
                            data.put("message", RuntimeDownloader.progressText(msg, done, total));
                            data.put("bytesDone", done);
                            data.put("bytesTotal", total);
                            sendOut(mapOf("type", "event", "event", "progress", "data", data));
                        });
                        sendResponse(id, true, mapOf("runtimeReady", true, "mode", "bundle"), null);
                        return true;
                    } catch (Throwable t) {
                        sendResponse(id, false, null, t.getMessage() == null ? t.toString() : t.getMessage());
                        continue;
                    }
                }
                sendResponse(id, false, null, "Layout Inspector agent runtime is not downloaded yet. Click 'Download Runtime' in the Layout Inspector window (Android Studio is not required).");
            } catch (Exception e) {
                sendResponse(id, false, null, e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            }
        }
        return false;
    }

    private static void launchChildAndPump(List<String> cpEntries, String[] originalArgs, List<String> extraArgs, Map<String, String> opts) throws Exception {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", Adb.isWindows() ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, cpEntries));
        cmd.add("openidea.layoutinspector.bridge.BridgeMain");
        // Forward only --bridge-jar and --adb from original args; Studio/runtime/resource paths are explicit below.
        for (String a : originalArgs) {
            if (a.startsWith("--bridge-jar=") || a.startsWith("--adb=")) cmd.add(a);
        }
        cmd.addAll(extraArgs);

        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(false);
        Process child = pb.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { child.destroy(); } catch (Exception ignored) {}
        }));

        Thread outPump = new Thread(() -> {
            try {
                InputStream in = child.getInputStream();
                OutputStream out = System.out;
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    synchronized (OUT_LOCK) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                }
            } catch (IOException ignored) {}
        });
        Thread errPump = new Thread(() -> {
            try {
                InputStream in = child.getErrorStream();
                OutputStream err = System.err;
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    err.write(buf, 0, n);
                    err.flush();
                }
            } catch (IOException ignored) {}
        });
        outPump.setDaemon(true);
        errPump.setDaemon(true);
        outPump.start();
        errPump.start();

        Thread inPump = new Thread(() -> {
            try {
                InputStream in = System.in;
                OutputStream childIn = child.getOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    childIn.write(buf, 0, n);
                    childIn.flush();
                }
                childIn.close();
            } catch (IOException ignored) {}
        });
        inPump.setDaemon(true);
        inPump.start();

        int code = child.waitFor();
        outPump.join(3000);
        errPump.join(1000);
        System.exit(code);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                byte[] raw = buf.toByteArray();
                int len = raw.length;
                while (len > 0 && raw[len - 1] == '\r') len--;
                return new String(raw, 0, len, StandardCharsets.UTF_8);
            }
            buf.write(b);
            if (buf.size() > 4 * 1024 * 1024) throw new IOException("Bootstrap line too long");
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private static void sendResponse(String id, boolean ok, Object result, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "response");
        m.put("id", id);
        m.put("ok", ok);
        if (ok) m.put("result", result); else m.put("error", error);
        sendOut(m);
    }

    private static void sendOut(Map<String, Object> m) {
        String s = Json.stringify(m);
        synchronized (OUT_LOCK) {
            System.out.print(s);
            System.out.print("\n");
            System.out.flush();
        }
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (String a : args) {
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 2) m.put(a.substring(0, eq), a.substring(eq + 1));
        }
        return m;
    }
}