package openidea.layoutinspector.bridge;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class Adb {
    public static final class Result {
        public final int code;
        public final byte[] out;
        public final byte[] err;
        public Result(int code, byte[] out, byte[] err) { this.code = code; this.out = out; this.err = err; }
        public String text() { return new String(out, StandardCharsets.UTF_8); }
        public String errText() { return new String(err, StandardCharsets.UTF_8); }
    }

    private static volatile String cachedAdb;

    public static synchronized String resolve(String explicit) {
        if (explicit != null && !explicit.isBlank()) return explicit;
        if (cachedAdb != null) return cachedAdb;
        String exe = isWindows() ? "adb.exe" : "adb";
        List<String> candidates = new ArrayList<>();
        String envAdb = System.getenv("OPENIDEA_ADB");
        if (envAdb != null && !envAdb.isBlank()) candidates.add(envAdb);
        for (String envKey : new String[]{"ANDROID_HOME", "ANDROID_SDK_ROOT"}) {
            String sdk = System.getenv(envKey);
            if (sdk != null && !sdk.isBlank()) candidates.add(new File(new File(sdk, "platform-tools"), exe).getAbsolutePath());
        }
        String localApp = System.getenv("LOCALAPPDATA");
        if (localApp != null && !localApp.isBlank()) {
            candidates.add(new File(new File(localApp, "Android/Sdk/platform-tools"), exe).getAbsolutePath());
        }
        String home = System.getProperty("user.home", "");
        candidates.add(new File(home, "AppData/Local/Android/Sdk/platform-tools/" + exe).getAbsolutePath());
        candidates.add(new File(home, "Android/Sdk/platform-tools/" + exe).getAbsolutePath());
        candidates.add(new File(home, "Library/Android/sdk/platform-tools/" + exe).getAbsolutePath());

        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
                if (!dir.isBlank()) candidates.add(new File(dir, exe).getAbsolutePath());
            }
        }
        candidates.add("adb");

        for (String c : candidates) {
            try {
                Result r = runRaw(5000, c, "version");
                if (r.code == 0 && r.text().contains("Android Debug Bridge")) {
                    cachedAdb = c;
                    return c;
                }
            } catch (Exception ignored) {}
        }
        throw new IllegalStateException("adb (Android platform-tools) was not found. Set adbPath in the Layout Inspector plugin settings or add platform-tools to PATH.");
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static Result run(String adb, String serial, long timeoutMs, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(adb);
        if (serial != null && !serial.isEmpty()) {
            cmd.add("-s");
            cmd.add(serial);
        }
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        return exec(pb, timeoutMs, cmd.toString());
    }

    private static Result runRaw(long timeoutMs, String... args) throws Exception {
        List<String> cmd = Arrays.asList(args);
        return exec(new ProcessBuilder(cmd), timeoutMs, cmd.toString());
    }

    private static Result exec(ProcessBuilder pb, long timeoutMs, String label) throws Exception {
        pb.redirectErrorStream(false);
        Process p = pb.start();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> drain(p.getInputStream(), out));
        Thread t2 = new Thread(() -> drain(p.getErrorStream(), err));
        t1.setDaemon(true); t2.setDaemon(true);
        t1.start(); t2.start();
        boolean ok = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!ok) {
            p.destroyForcibly();
            throw new RuntimeException("adb command timed out: " + label);
        }
        t1.join(3000);
        t2.join(3000);
        return new Result(p.exitValue(), out.toByteArray(), err.toByteArray());
    }

    private static void drain(InputStream in, ByteArrayOutputStream buf) {
        try (InputStream s = in) {
            byte[] b = new byte[16384];
            int n;
            while ((n = s.read(b)) > 0) {
                synchronized (buf) { buf.write(b, 0, n); }
            }
        } catch (IOException ignored) {}
    }

    public static String shellScript(String adb, String serial, long timeoutMs, String scriptText) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(adb);
        if (serial != null && !serial.isEmpty()) { cmd.add("-s"); cmd.add(serial); }
        cmd.add("shell");
        cmd.add("sh");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process proc = pb.start();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> drain(proc.getInputStream(), out));
        Thread t2 = new Thread(() -> drain(proc.getErrorStream(), err));
        t1.setDaemon(true); t2.setDaemon(true);
        t1.start(); t2.start();
        try (OutputStream w = proc.getOutputStream()) {
            w.write(scriptText.getBytes(StandardCharsets.UTF_8));
        }
        boolean ok = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!ok) { proc.destroyForcibly(); throw new RuntimeException("adb shell script timed out"); }
        t1.join(3000); t2.join(3000);
        Result r = new Result(proc.exitValue(), out.toByteArray(), err.toByteArray());
        if (r.code != 0) throw new RuntimeException("adb shell script failed (" + r.code + "): " + abbrev(r.errText(), 300));
        return r.text().replace("\r\n", "\n").trim();
    }

    public static String shell(String adb, String serial, long timeoutMs, String script) throws Exception {
        Result r = run(adb, serial, timeoutMs, "shell", script);
        if (r.code != 0) {
            String msg = (r.errText() + " " + r.text()).trim();
            throw new RuntimeException("adb shell failed (" + r.code + "): " + abbrev(msg, 300));
        }
        return r.text().replace("\r\n", "\n").trim();
    }

    public static void push(String adb, String serial, Path localFile, String remotePath) throws Exception {
        Result r = run(adb, serial, 120000, "push", localFile.toString(), remotePath);
        if (r.code != 0) throw new RuntimeException("adb push failed for " + localFile + ": " + abbrev(r.errText() + r.text(), 300));
    }

    public static byte[] screencapPng(String adb, String serial) throws Exception {
        Result r = run(adb, serial, 20000, "exec-out", "screencap", "-p");
        if (r.code == 0 && isPng(r.out)) return r.out;
        throw new RuntimeException("adb screencap did not return a valid PNG (code " + r.code + ")");
    }

    public static boolean isPng(byte[] b) {
        return b != null && b.length > 24 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == '\r' && b[5] == '\n' && b[6] == 0x1A && b[7] == '\n';
    }

    public static String abbrev(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "...";
    }

    public static List<Map<String, Object>> devices(String adb) throws Exception {
        Result r = run(adb, null, 15000, "devices", "-l");
        String out = r.text();
        List<Map<String, Object>> list = new ArrayList<>();
        for (String line : out.split("\n")) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("List of devices") || l.startsWith("*")) continue;
            String[] parts = l.split("\\s+");
            if (parts.length < 2) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            String serial = parts[0];
            String state = parts[1];
            d.put("serial", serial);
            d.put("state", state);
            String model = "";
            String product = "";
            for (int i = 2; i < parts.length; i++) {
                if (parts[i].startsWith("model:")) model = parts[i].substring(6).replace('_', ' ');
                if (parts[i].startsWith("product:")) product = parts[i].substring(8);
            }
            d.put("model", model);
            d.put("product", product);
            if ("device".equals(state)) {
                try {
                    String props = shell(adb, serial, 8000, "getprop ro.build.version.sdk; getprop ro.product.cpu.abi");
                    String[] pl = props.split("\n");
                    if (pl.length >= 1) d.put("apiLevel", Integer.parseInt(pl[0].trim()));
                    if (pl.length >= 2) d.put("abi", pl[1].trim());
                } catch (Exception ignored) {}
            }
            list.add(d);
        }
        return list;
    }

    public static Map<String, Object> processes(String adb, String serial) throws Exception {
        String script = "for p in $(ps -A -o NAME 2>/dev/null | grep '\\.' | sort -u); do\n"
                + "  if run-as \"$p\" true 2>/dev/null; then echo \"$p|$(pidof $p)\"; fi\n"
                + "done\n";
        String out = shellScript(adb, serial, 25000, script);
        List<Map<String, Object>> procs = new ArrayList<>();
        for (String line : out.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            String[] kv = l.split("\\|", 2);
            if (kv.length < 2 || kv[1].isBlank()) continue;
            String pidStr = kv[1].trim().split("\\s+")[0];
            try {
                long pid = Long.parseLong(pidStr);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("packageName", kv[0].trim());
                m.put("name", kv[0].trim());
                m.put("pid", pid);
                procs.add(m);
            } catch (NumberFormatException ignored) {}
        }
        procs.sort(Comparator.comparing(m -> String.valueOf(m.get("packageName"))));

        String fg = "";
        try {
            String dump = shell(adb, serial, 10000, "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -2");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/").matcher(dump);
            if (m.find()) fg = m.group(1);
        } catch (Exception ignored) {}

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("processes", procs);
        res.put("foregroundPackage", fg);
        return res;
    }
}
