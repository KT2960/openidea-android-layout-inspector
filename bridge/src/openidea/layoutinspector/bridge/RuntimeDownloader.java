package openidea.layoutinspector.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Fetches only the Layout Inspector host jars and device agent binaries needed by the plugin,
 * using HTTP Range requests against Google's official Android Studio zip plus Guava from Maven Central.
 * Never downloads the full multi-GB Studio archive and never requires Android Studio to be installed.
 */
public final class RuntimeDownloader {
    public static final String BUNDLE_VERSION = "2025.2.1.8";
    public static final String BUNDLE_BUILD = "252.25557.131.2521.14432022";
    public static final String BUNDLE_LABEL = "Official v2 runtime 2025.2.1.8 (252.25557.131)";
    private static final long ZIP_SIZE = 1445188162L;
    private static final String[] ZIP_URLS = {
        "https://dl.google.com/dl/android/studio/ide-zips/2025.2.1.8/android-studio-2025.2.1.8-windows.zip",
        "https://edgedl.me.gvt1.com/edgedl/android/studio/ide-zips/2025.2.1.8/android-studio-2025.2.1.8-windows.zip"
    };
    private static final String[] MAVEN_MIRRORS = {
        "https://maven-central.storage-download.googleapis.com/maven2/",
        "https://repo.maven.apache.org/maven2/"
    };
    private static final Set<String> SUPPORTED_ABIS = Set.of("arm64-v8a", "armeabi-v7a", "x86", "x86_64");
    private static final Object LOCK = new Object();
    private static volatile CentralDir cachedDir;
    private static volatile String activeZipUrl;

    public interface Progress {
        void onProgress(String message, long doneBytes, long totalBytes);
    }

    private record ExpectedFile(String destRel, String sha256) {}

    private record ZipEntry(String name, int method, long crc, long comp, long uncomp, long lho) {}

    private static final class CentralDir {
        final String prefix;
        final Map<String, ZipEntry> byName = new HashMap<>();
        CentralDir(String prefix) { this.prefix = prefix; }
    }

    private static final Map<String, String> LIB_HASHES = new LinkedHashMap<>();
    static {
        LIB_HASHES.put("transport_java_proto.jar", "88561c7320680e2a415ae39b4e53a2c8ad900a3683b48c8cea9e109f72428761");
        LIB_HASHES.put("studio-proto.jar", "88f5f7ac3b5bdfffbcedd9de6158740249ad4b71cb61d0d42b12b70949434f12");
        LIB_HASHES.put("studio-grpc.jar", "43bd0cc53a33cdb81edc5c99a442d1db6b072e5bfd2c15112919481e7d8f8012");
        LIB_HASHES.put("layout_inspector_view_java_proto.jar", "37402a495db639d96c8d7431c34a7975ef049a11a8b0b23355cbb827c534b308");
        LIB_HASHES.put("perfetto-protos.jar", "a0c35585c22fcb7aeaccf780ea37dc16bd56aa858ba221d2b27fce6d64020f11");
        LIB_HASHES.put("protobuf-kotlin-3.24.4.jar", "508ca13d97b50f5404eaa37eb4493cb07884162eb7971bf924d8f803d4c21bb4");
    }
    private static final Map<String, String> RES_HASHES = new LinkedHashMap<>();
    static {
        RES_HASHES.put("perfa.jar", "22b9199322c4142929c4e7dbaced1b7d76a6536f9443988b57c48ee9ae2e5455");
        RES_HASHES.put("app-inspection/layoutinspector-view-inspection.jar", "b136a047c6871c57f5a431a2a8237a25f459ee353fd1f6a4f3db89e770fdb91d");
    }
    private static final Map<String, String[]> ABI_HASHES = new HashMap<>();
    static {
        ABI_HASHES.put("arm64-v8a", new String[]{"92506471aaa0b8fd7a7fb79e3471fc38e00021db94ae527df54ce934408cc094", "c242afd9b3cb038dbb530bb47c6bc3b904d23ea2f7176c9911d8ab52f3c2945f"});
        ABI_HASHES.put("armeabi-v7a", new String[]{"d0f7d42e6a8228e479c202b099a9c7e1ca98f7ae9b9ed8d327cab31c97c0e67d", "56b7700e3aca0c7e38e53e4114db3ae2e68537c117e9eb4c9a95f6aa0b710b63"});
        ABI_HASHES.put("x86", new String[]{"c71e6a86e9e991a0e11747ea655529a5da984c8301426328c1c28bfcf77c6bad", "15e76d355b43e07c9d113f60a54027ef7bc3fa2080643cc6a369579ad6345041"});
        ABI_HASHES.put("x86_64", new String[]{"a295c47a1b774487283a6b8bd17c546aef8c904af09af6022cc042b519e67548", "223f228da39a79b55201878c643acea184cc6de14d88a77826aaa0b6ad24484a"});
    }
    private static final Map<String, String> GUAVA_HASHES = new LinkedHashMap<>();
    static {
        GUAVA_HASHES.put("guava-33.2.1-jre.jar", "452b2d9787b7d366fa8cf5ed9a1c40404542d05effa7a598da03bbbbb76d9f31");
        GUAVA_HASHES.put("failureaccess-1.0.2.jar", "8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064");
    }

    private RuntimeDownloader() {}

    public static Path bundleDir(Path runtimeCacheRoot) {
        return runtimeCacheRoot.resolve("studio-" + BUNDLE_VERSION);
    }

    public static List<Path> classpathJars(Path bundleDir) throws IOException {
        Path lib = bundleDir.resolve("lib");
        List<Path> jars = new ArrayList<>();
        try (var s = Files.list(lib)) {
            s.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().forEach(jars::add);
        }
        return jars;
    }

    public static boolean coreReady(Path bundleDir) {
        for (Map.Entry<String, String> e : LIB_HASHES.entrySet()) {
            if (!hashMatches(bundleDir.resolve("lib").resolve(e.getKey()), e.getValue())) return false;
        }
        for (Map.Entry<String, String> e : GUAVA_HASHES.entrySet()) {
            if (!hashMatches(bundleDir.resolve("lib").resolve(e.getKey()), e.getValue())) return false;
        }
        for (Map.Entry<String, String> e : RES_HASHES.entrySet()) {
            if (!hashMatches(bundleDir.resolve("resources").resolve(e.getKey()), e.getValue())) return false;
        }
        return true;
    }

    private static final Map<String, Long> COMP_SIZES = new HashMap<>();
    static {
        COMP_SIZES.put("transport_java_proto.jar", 3234227L);
        COMP_SIZES.put("studio-proto.jar", 1668975L);
        COMP_SIZES.put("studio-grpc.jar", 17332283L);
        COMP_SIZES.put("layout_inspector_view_java_proto.jar", 577897L);
        COMP_SIZES.put("perfetto-protos.jar", 11491398L);
        COMP_SIZES.put("protobuf-kotlin-3.24.4.jar", 368967L);
        COMP_SIZES.put("perfa.jar", 33007L);
        COMP_SIZES.put("app-inspection/layoutinspector-view-inspection.jar", 2056279L);
    }

    public static long estimateRemainingBytes(Path bundleDir) {
        long zipBytes = 0;
        for (String k : LIB_HASHES.keySet()) {
            if (!hashMatches(bundleDir.resolve("lib").resolve(k), LIB_HASHES.get(k))) zipBytes += COMP_SIZES.getOrDefault(k, 1_000_000L);
        }
        for (String k : RES_HASHES.keySet()) {
            if (!hashMatches(bundleDir.resolve("resources").resolve(k), RES_HASHES.get(k))) zipBytes += COMP_SIZES.getOrDefault(k, 1_000_000L);
        }
        long guavaBytes = 0;
        for (Map.Entry<String, String> e : GUAVA_HASHES.entrySet()) {
            if (!hashMatches(bundleDir.resolve("lib").resolve(e.getKey()), e.getValue())) {
                guavaBytes += e.getKey().startsWith("guava-") ? 2_950_000L : 5_000L;
            }
        }
        return zipBytes + guavaBytes;
    }

    public static void ensureCore(Path bundleDir, Progress progress) throws Exception {
        synchronized (LOCK) {
            if (coreReady(bundleDir)) {
                if (progress != null) progress.onProgress("Layout Inspector runtime is ready", 1, 1);
                return;
            }
            HttpClient client = client();
            report(progress, "Reading package index from dl.google.com...", 0, 100);
            CentralDir cd = centralDir(client);
            String base = cd.prefix + "plugins/android/lib/";
            String resBase = cd.prefix + "plugins/android/resources/";

            Map<String, ExpectedFile> zipTargets = new TreeMap<>();
            Map<String, ZipEntry> zipEntries = new HashMap<>();
            for (Map.Entry<String, String> e : LIB_HASHES.entrySet()) {
                String key = e.getKey();
                String destRel = "lib/" + key;
                if (hashMatches(bundleDir.resolve(destRel), e.getValue())) continue;
                String entryName = findLibEntry(cd, base, key);
                if (entryName == null) throw new IOException("Entry not found in Android Studio package: " + key);
                ZipEntry ze = cd.byName.get(entryName);
                zipTargets.put(destRel, new ExpectedFile(destRel, e.getValue()));
                zipEntries.put(destRel, ze);
            }
            for (Map.Entry<String, String> e : RES_HASHES.entrySet()) {
                String destRel = "resources/" + e.getKey();
                if (hashMatches(bundleDir.resolve(destRel), e.getValue())) continue;
                ZipEntry ze = cd.byName.get(resBase + e.getKey());
                if (ze == null) throw new IOException("Entry not found in Android Studio package: " + e.getKey());
                zipTargets.put(destRel, new ExpectedFile(destRel, e.getValue()));
                zipEntries.put(destRel, ze);
            }

            List<String> missingGuava = new ArrayList<>();
            for (Map.Entry<String, String> e : GUAVA_HASHES.entrySet()) {
                if (!hashMatches(bundleDir.resolve("lib").resolve(e.getKey()), e.getValue())) missingGuava.add(e.getKey());
            }
            long zipTotal = 0;
            for (ZipEntry ze : zipEntries.values()) zipTotal += ze.comp + 64;
            long total = zipTotal + missingGuava.size() * 3_000_000L;
            long[] done = {0};

            downloadZipTargets(client, bundleDir, zipTargets, zipEntries, progress, done, total);
            for (String g : missingGuava) {
                report(progress, "Downloading " + g + "...", done[0], Math.max(total, done[0] + 1));
                Path dest = bundleDir.resolve("lib").resolve(g);
                downloadWhole(client, g, dest, GUAVA_HASHES.get(g));
                done[0] += 3_000_000L;
                report(progress, "Downloaded " + g, Math.min(done[0], total), Math.max(total, done[0]));
            }
            Files.writeString(bundleDir.resolve("bundle-info.txt"), "version=" + BUNDLE_VERSION + "\nbuild=" + BUNDLE_BUILD + "\nlabel=" + BUNDLE_LABEL + "\n", StandardCharsets.UTF_8);
            if (!coreReady(bundleDir)) throw new IOException("Runtime download finished but verification failed");
            report(progress, "Layout Inspector runtime ready", 1, 1);
        }
    }

    public static void ensureAbi(Path bundleDir, String abi, Progress progress) throws Exception {
        if (!SUPPORTED_ABIS.contains(abi)) throw new IllegalArgumentException("Unsupported device ABI: " + abi);
        String[] hashes = ABI_HASHES.get(abi);
        String trRel = "resources/transport/" + abi + "/transport";
        String agentRel = "resources/transport/native/agent/" + abi + "/libjvmtiagent.so";
        if (hashMatches(bundleDir.resolve(trRel), hashes[0]) && hashMatches(bundleDir.resolve(agentRel), hashes[1])) return;
        synchronized (LOCK) {
            if (hashMatches(bundleDir.resolve(trRel), hashes[0]) && hashMatches(bundleDir.resolve(agentRel), hashes[1])) return;
            HttpClient client = client();
            CentralDir cd = centralDir(client);
            String resBase = cd.prefix + "plugins/android/resources/";
            Map<String, ExpectedFile> targets = new TreeMap<>();
            Map<String, ZipEntry> entries = new HashMap<>();
            if (!hashMatches(bundleDir.resolve(trRel), hashes[0])) {
                String n = resBase + "transport/" + abi + "/transport";
                targets.put(trRel, new ExpectedFile(trRel, hashes[0]));
                entries.put(trRel, cd.byName.get(n));
            }
            if (!hashMatches(bundleDir.resolve(agentRel), hashes[1])) {
                String n = resBase + "transport/native/agent/" + abi + "/libjvmtiagent.so";
                targets.put(agentRel, new ExpectedFile(agentRel, hashes[1]));
                entries.put(agentRel, cd.byName.get(n));
            }
            long total = 0;
            for (ZipEntry ze : entries.values()) if (ze != null) total += ze.comp;
            long[] done = {0};
            downloadZipTargets(client, bundleDir, targets, entries, progress, done, Math.max(1, total));
            if (!hashMatches(bundleDir.resolve(trRel), hashes[0]) || !hashMatches(bundleDir.resolve(agentRel), hashes[1])) {
                throw new IOException("Failed to verify downloaded transport binaries for " + abi);
            }
        }
    }

    private static String findLibEntry(CentralDir cd, String base, String fileName) {
        if (cd.byName.containsKey(base + fileName)) return base + fileName;
        return null;
    }

    private static void downloadZipTargets(HttpClient client, Path bundleDir, Map<String, ExpectedFile> targets,
                                           Map<String, ZipEntry> entries, Progress progress, long[] done, long total) throws Exception {
        List<Map.Entry<String, ExpectedFile>> list = new ArrayList<>(targets.entrySet());
        list.sort(Comparator.comparingLong(en -> entries.get(en.getKey()).lho));
        int i = 0;
        while (i < list.size()) {
            int j = i;
            long batchStart = entries.get(list.get(i).getKey()).lho;
            long lastLho = batchStart;
            long lastComp = entries.get(list.get(i).getKey()).comp;
            while (j + 1 < list.size()) {
                ZipEntry next = entries.get(list.get(j + 1).getKey());
                long prevEndApprox = lastLho + lastComp + 4096;
                long nextStart = next.lho;
                long spanEnd = next.lho + next.comp + 8192;
                if (nextStart - prevEndApprox > 512 * 1024 || spanEnd - batchStart > 48L * 1024 * 1024) break;
                j++;
                lastLho = next.lho;
                lastComp = next.comp;
            }
            ZipEntry lastZe = entries.get(list.get(j).getKey());
            long rangeEnd = Math.min(ZIP_SIZE - 1, lastZe.lho + lastComp + 8192);
            String label = list.get(i).getKey();
            report(progress, "Downloading runtime files from Google (" + label + " batch)...", done[0], Math.max(1, total));
            byte[] data = rangeGet(client, rangeStartUrl(), batchStart, rangeEnd);
            long rangeStart = batchStart;
            for (int k = i; k <= j; k++) {
                ExpectedFile ef = list.get(k).getValue();
                ZipEntry ze = entries.get(ef.destRel());
                Path dest = bundleDir.resolve(ef.destRel());
                extractToFile(data, rangeStart, ze, dest);
                done[0] += ze.comp + 64;
            }
            report(progress, "Verified runtime files (" + (j - i + 1) + " files)", Math.min(done[0], total), Math.max(total, done[0]));
            i = j + 1;
        }
    }

    private static String rangeStartUrl() {
        String u = activeZipUrl;
        return u != null ? u : ZIP_URLS[0];
    }

    private static void extractToFile(byte[] buf, long rangeStart, ZipEntry ze, Path dest) throws IOException {
        long rel = ze.lho() - rangeStart;
        if (rel < 0 || rel + 30 > buf.length) throw new IOException("Local header outside fetched range for " + ze.name());
        int p = (int) rel;
        if (readU32(buf, p) != 0x04034b50L) throw new IOException("Bad local file header signature for " + ze.name());
        int nlen = readU16(buf, p + 26);
        int elen = readU16(buf, p + 28);
        long dataPosL = rel + 30L + nlen + elen;
        if (dataPosL < 0 || dataPosL + ze.comp() > buf.length) throw new IOException("Entry data outside fetched range for " + ze.name());
        int dataPos = (int) dataPosL;
        byte[] raw;
        if (ze.method() == 0) {
            raw = new byte[(int) ze.uncomp()];
            System.arraycopy(buf, dataPos, raw, 0, (int) ze.uncomp());
        } else if (ze.method() == 8) {
            raw = inflateRaw(buf, dataPos, (int) ze.comp(), ze.uncomp());
        } else {
            throw new IOException("Unsupported zip compression method " + ze.method());
        }
        if (raw.length != ze.uncomp()) throw new IOException("Size mismatch for " + ze.name());
        CRC32 crc = new CRC32();
        crc.update(raw);
        if (crc.getValue() != (ze.crc() & 0xffffffffL)) throw new IOException("CRC32 mismatch for " + ze.name());
        Files.createDirectories(dest.getParent());
        writeAtomic(dest, raw);
    }

    private static byte[] inflateRaw(byte[] in, int off, int len, long expectedSize) throws IOException {
        Inflater inf = new Inflater(true);
        inf.setInput(in, off, len);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(expectedSize + 1024, 64L * 1024 * 1024));
        byte[] tmp = new byte[65536];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(tmp);
                if (n > 0) {
                    out.write(tmp, 0, n);
                    if (out.size() > expectedSize + 1024) throw new IOException("Deflated entry exceeds expected size");
                } else if (inf.needsDictionary() || inf.needsInput()) {
                    throw new IOException("Truncated deflate stream");
                }
            }
        } catch (DataFormatException e) {
            throw new IOException("Deflate error: " + e.getMessage(), e);
        } finally {
            inf.end();
        }
        return out.toByteArray();
    }

    private static CentralDir centralDir(HttpClient client) throws Exception {
        CentralDir cached = cachedDir;
        if (cached != null) return cached;
        Exception last = null;
        for (String url : ZIP_URLS) {
            try {
                long tailLen = 65536;
                byte[] tail = rangeGet(client, url, ZIP_SIZE - tailLen, ZIP_SIZE - 1);
                int eocd = -1;
                for (int i = tail.length - 22; i >= 0; i--) {
                    if (readU32(tail, i) == 0x06054b50L) { eocd = i; break; }
                }
                if (eocd < 0) throw new IOException("ZIP EOCD not found");
                long cdSize = readU32(tail, eocd + 12);
                long cdOffset = readU32(tail, eocd + 16);
                if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL) throw new IOException("Unexpected ZIP64 marker for central directory");
                if (cdSize <= 0 || cdSize > 64 * 1024 * 1024 || cdOffset + cdSize > ZIP_SIZE) throw new IOException("Invalid central directory bounds");
                byte[] cd = rangeGet(client, url, cdOffset, cdOffset + cdSize - 1);
                CentralDir parsed = parseCentralDir(cd);
                activeZipUrl = url;
                cachedDir = parsed;
                return parsed;
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException("Could not read Android Studio package index: " + (last != null ? last.getMessage() : "unknown error"), last);
    }

    private static CentralDir parseCentralDir(byte[] cd) throws IOException {
        String prefix = null;
        List<ZipEntry> entries = new ArrayList<>();
        int p = 0;
        while (p + 46 <= cd.length && readU32(cd, p) == 0x02014b50L) {
            int method = readU16(cd, p + 10);
            long crc = readU32(cd, p + 16);
            long comp = readU32(cd, p + 20);
            long uncomp = readU32(cd, p + 24);
            int nlen = readU16(cd, p + 28);
            int elen = readU16(cd, p + 30);
            int clen = readU16(cd, p + 32);
            long lho = readU32(cd, p + 42);
            if (p + 46L + nlen + elen + clen > cd.length) throw new IOException("Truncated central directory entry");
            String name = new String(cd, p + 46, nlen, StandardCharsets.UTF_8);
            int ep = p + 46 + nlen, eEnd = ep + elen;
            while (ep + 4 <= eEnd) {
                int id = readU16(cd, ep);
                int sz = readU16(cd, ep + 2);
                if (ep + 4 + sz > eEnd) break;
                if (id == 0x0001) {
                    int q = ep + 4;
                    if (uncomp == 0xffffffffL && q + 8 <= ep + 4 + sz) { uncomp = readU64(cd, q); q += 8; }
                    if (comp == 0xffffffffL && q + 8 <= ep + 4 + sz) { comp = readU64(cd, q); q += 8; }
                    if (lho == 0xffffffffL && q + 8 <= ep + 4 + sz) { lho = readU64(cd, q); }
                }
                ep += 4 + sz;
            }
            if (name.endsWith("plugins/android/resources/perfa.jar") && prefix == null) {
                prefix = name.substring(0, name.length() - "plugins/android/resources/perfa.jar".length());
            }
            entries.add(new ZipEntry(name, method, crc, comp, uncomp, lho));
            p += 46 + nlen + elen + clen;
        }
        if (prefix == null) throw new IOException("perfa.jar not found in remote zip");
        CentralDir dir = new CentralDir(prefix);
        for (ZipEntry e : entries) dir.byName.put(e.name(), e);
        return dir;
    }

    private static byte[] rangeGet(HttpClient client, String preferredUrl, long start, long end) throws Exception {
        if (end < start) throw new IOException("Empty range");
        String[] urls = preferredUrl != null && !preferredUrl.equals(ZIP_URLS[0]) ? new String[]{preferredUrl, ZIP_URLS[0]} : new String[]{preferredUrl, ZIP_URLS[1]};
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            for (String url : urls) {
                if (url == null) continue;
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(120))
                            .header("Range", "bytes=" + start + "-" + end)
                            .GET().build();
                    HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
                    if (resp.statusCode() == 206) {
                        activeZipUrl = url;
                        return resp.body();
                    }
                    last = new IOException("Range request returned HTTP " + resp.statusCode() + " (expected 206)");
                } catch (Exception e) {
                    last = e;
                }
            }
        }
        throw last != null ? last : new IOException("Range request failed");
    }

    private static void downloadWhole(HttpClient client, String relativeMavenPathFile, Path dest, String sha256) throws Exception {
        String rel = "com/google/guava/" + (relativeMavenPathFile.startsWith("guava-") ? "guava/33.2.1-jre/" : "failureaccess/1.0.2/") + relativeMavenPathFile;
        Exception last = null;
        for (String mirror : MAVEN_MIRRORS) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(mirror + rel)).timeout(Duration.ofSeconds(90)).GET().build();
                HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200 || resp.body().length > 20 * 1024 * 1024) {
                    last = new IOException("Maven download HTTP " + resp.statusCode());
                    continue;
                }
                byte[] body = resp.body();
                if (!sha256Hex(body).equals(sha256)) { last = new IOException("SHA-256 mismatch for " + relativeMavenPathFile); continue; }
                Files.createDirectories(dest.getParent());
                writeAtomic(dest, body);
                return;
            } catch (Exception e) { last = e; }
        }
        throw new IOException("Could not download " + relativeMavenPathFile + ": " + (last != null ? last.getMessage() : ""), last);
    }

    private static HttpClient client() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public static String progressText(String msg, long done, long total) {
        if (total <= 1 || done >= total) return msg;
        return msg + " (" + String.format("%.1f", done / 1048576.0) + " / " + String.format("%.1f", total / 1048576.0) + " MB)";
    }

    private static void report(Progress p, String msg, long done, long total) {
        if (p != null) p.onProgress(msg, done, Math.max(done, total));
    }

    private static void writeAtomic(Path dest, byte[] bytes) throws IOException {
        Path tmp = dest.resolveSibling(dest.getFileName() + ".part");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean hashMatches(Path file, String expectedHex) {
        try {
            if (!Files.isRegularFile(file)) return false;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder(64);
            for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
            return sb.toString().equalsIgnoreCase(expectedHex);
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static int readU16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    private static long readU32(byte[] b, int o) {
        return ((long) b[o] & 0xff) | (((long) b[o + 1] & 0xff) << 8) | (((long) b[o + 2] & 0xff) << 16) | (((long) b[o + 3] & 0xff) << 24);
    }
    private static long readU64(byte[] b, int o) { return readU32(b, o) | (readU32(b, o + 4) << 32); }
}