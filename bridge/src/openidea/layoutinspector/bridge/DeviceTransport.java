package openidea.layoutinspector.bridge;

import com.android.tools.app.inspection.AppInspection;
import com.android.tools.idea.io.grpc.ManagedChannel;
import com.android.tools.idea.io.grpc.netty.NettyChannelBuilder;
import com.android.tools.idea.protobuf.ByteString;
import com.android.tools.profiler.proto.Agent;
import com.android.tools.profiler.proto.Commands;
import com.android.tools.profiler.proto.Common;
import com.android.tools.profiler.proto.Transport;
import com.android.tools.profiler.proto.TransportServiceGrpc;

import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns the on-device transport daemon and gRPC event pump for one Android device. */
public final class DeviceTransport {
    public final String adb;
    public final String serial;
    public final String resourceBase;
    public final Path runtimeBundleDir;
    public final String remoteDir;
    public final String socketName;

    private String abi = "";
    public String cpuArch = "arm64";
    private String agentLibName = "libjvmtiagent_arm64.so";

    private Process daemonProcess;
    private volatile boolean running = false;
    public boolean isRunning() { return running; }
    private ManagedChannel channel;
    private int localPort = -1;
    private Thread pumpThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public final Map<Integer, BlockingQueue<Common.Event>> queues = new ConcurrentHashMap<>();
    private final Set<Integer> seenHashes = Collections.synchronizedSet(new LinkedHashSet<Integer>() {
        @Override public boolean add(Integer e) {
            boolean added = super.add(e);
            if (size() > 150000) {
                Iterator<Integer> it = iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
            return added;
        }
    });

    private static final class PayloadBuf {
        volatile int count;
        final Map<Integer, byte[]> parts = new ConcurrentHashMap<>();
        boolean complete() {
            int c = count;
            if (c <= 0 || parts.size() < c) return false;
            for (int i = 0; i < c; i++) if (!parts.containsKey(i)) return false;
            return true;
        }
        byte[] concat() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < count; i++) out.write(parts.get(i));
            return out.toByteArray();
        }
    }

    private final Map<Long, PayloadBuf> payloadBufs = new ConcurrentHashMap<>();

    public DeviceTransport(String adb, String serial, String resourceBase) {
        this(adb, serial, resourceBase, null);
    }

    public DeviceTransport(String adb, String serial, String resourceBase, Path runtimeBundleDir) {
        this.adb = adb;
        this.serial = serial;
        this.resourceBase = resourceBase;
        this.runtimeBundleDir = runtimeBundleDir;
        int h = (resourceBase + "|" + serial).hashCode();
        String suffix = String.format("%08x", h);
        this.remoteDir = "/data/local/tmp/openidea_li_" + suffix;
        this.socketName = "OpenIdeaTransport" + suffix;
    }

    private TransportServiceGrpc.TransportServiceBlockingStub stub(long timeoutSec) {
        return TransportServiceGrpc.newBlockingStub(channel).withDeadlineAfter(timeoutSec, TimeUnit.SECONDS);
    }

    public synchronized void ensureStarted() throws Exception {
        if (running && channel != null && !channel.isShutdown()) return;
        if (closed.get()) throw new IllegalStateException("Device transport is closed");
        abi = Adb.shell(adb, serial, 8000, "getprop ro.product.cpu.abi");
        cpuArch = switch (abi) {
            case "arm64-v8a" -> "arm64";
            case "armeabi-v7a", "armeabi" -> "arm";
            case "x86_64" -> "x86_64";
            default -> "x86";
        };
        agentLibName = "libjvmtiagent_" + cpuArch + ".so";

        killOwnProcesses();
        Adb.shell(adb, serial, 10000, "rm -rf " + remoteDir + " && mkdir -p " + remoteDir);

        if (runtimeBundleDir != null) {
            RuntimeDownloader.ensureAbi(runtimeBundleDir, abi, (msg, done, total) -> BridgeMain.emitRuntimeProgress(msg, done, total));
        }
        String resBase = resourceBase;
        Path trBin = Paths.get(resBase, "transport", abi, "transport");
        Path agentLib = Paths.get(resBase, "transport", "native", "agent", abi, "libjvmtiagent.so");
        Path perfa = Paths.get(resBase, "perfa.jar");
        Path viewJar = Paths.get(resBase, "app-inspection", "layoutinspector-view-inspection.jar");
        for (Path p : new Path[]{trBin, agentLib, perfa, viewJar}) {
            if (!Files.isRegularFile(p)) throw new IllegalStateException("Missing Android Studio agent resource: " + p);
        }

        Path tmp = Files.createTempDirectory("openidea-transport-cfg");
        try {
            Common.CommonConfig common = Common.CommonConfig.newBuilder()
                    .setSocketType(Common.CommonConfig.SocketType.ABSTRACT_SOCKET)
                    .setServiceAddress("127.0.0.1:12389")
                    .setServiceSocketName(socketName)
                    .build();
            byte[] dc = Transport.DaemonConfig.newBuilder().setCommon(common).build().toByteArray();
            byte[] ac = Agent.AgentConfig.newBuilder()
                    .setCommon(common)
                    .setAttachMethod(Agent.AgentConfig.AttachAgentMethod.INSTANT)
                    .build().toByteArray();
            Path dcLocal = tmp.resolve("daemon.config");
            Path acLocal = tmp.resolve("agent.config");
            Files.write(dcLocal, dc);
            Files.write(acLocal, ac);

            Adb.push(adb, serial, trBin, remoteDir + "/transport");
            Adb.push(adb, serial, agentLib, remoteDir + "/" + agentLibName);
            Adb.push(adb, serial, perfa, remoteDir + "/perfa.jar");
            Adb.push(adb, serial, viewJar, remoteDir + "/layoutinspector-view-inspection.jar");
            Adb.push(adb, serial, dcLocal, remoteDir + "/daemon.config");
            Adb.push(adb, serial, acLocal, remoteDir + "/agent.config");
        } finally {
            try (var stream = Files.list(tmp)) {
                stream.forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
            Files.deleteIfExists(tmp);
        }

        Adb.shell(adb, serial, 15000, "chmod 755 " + remoteDir + " " + remoteDir + "/transport " + remoteDir + "/" + agentLibName
                + " && chmod 644 " + remoteDir + "/perfa.jar " + remoteDir + "/layoutinspector-view-inspection.jar "
                + remoteDir + "/daemon.config " + remoteDir + "/agent.config");

        daemonProcess = new ProcessBuilder(adb, "-s", serial, "shell",
                "exec " + remoteDir + "/transport -config_file=" + remoteDir + "/daemon.config").redirectErrorStream(true).start();

        List<String> logs = Collections.synchronizedList(new ArrayList<>());
        Thread logReader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(daemonProcess.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (logs) {
                        if (logs.size() > 200) logs.remove(0);
                        logs.add(line);
                    }
                }
            } catch (IOException ignored) {}
        });
        logReader.setDaemon(true);
        logReader.start();

        long deadline = System.currentTimeMillis() + 20000;
        boolean listening = false;
        while (System.currentTimeMillis() < deadline) {
            synchronized (logs) {
                for (String l : logs) if (l.contains("Server listening on")) listening = true;
            }
            if (listening) break;
            if (!daemonProcess.isAlive()) break;
            Thread.sleep(100);
        }
        if (!listening) {
            String tail;
            synchronized (logs) { tail = String.join("\n", logs); }
            throw new RuntimeException("Transport daemon did not start on " + serial + ". Output:\n" + Adb.abbrev(tail, 800));
        }

        try (ServerSocket ss = new ServerSocket(0)) {
            localPort = ss.getLocalPort();
        }
        Adb.run(adb, serial, 10000, "forward", "tcp:" + localPort, "localabstract:" + socketName);

        channel = NettyChannelBuilder.forAddress("127.0.0.1", localPort)
                .usePlaintext()
                .maxInboundMessageSize(256 * 1024 * 1024)
                .build();
        // Verify gRPC connectivity
        stub(10).getCurrentTime(Transport.TimeRequest.getDefaultInstance());

        running = true;
        startPump();
    }

    public String viewAgentDexPath() {
        return remoteDir + "/layoutinspector-view-inspection.jar";
    }

    public String agentLibFileName() {
        return agentLibName;
    }

    public String agentConfigPath() {
        return remoteDir + "/agent.config";
    }

    private void startPump() {
        final Common.Event.Kind[] pumpKinds = {
            Common.Event.Kind.AGENT,
            Common.Event.Kind.APP_INSPECTION_RESPONSE,
            Common.Event.Kind.APP_INSPECTION_EVENT,
            Common.Event.Kind.APP_INSPECTION_PAYLOAD,
        };
        pumpThread = new Thread(() -> {
            int failures = 0;
            while (running && !closed.get()) {
                try {
                    for (Common.Event.Kind kind : pumpKinds) {
                        if (!running) break;
                        Transport.GetEventGroupsResponse resp = stub(5).getEventGroups(
                                Transport.GetEventGroupsRequest.newBuilder()
                                        .setKind(kind)
                                        .setToTimestamp(Long.MAX_VALUE)
                                        .build());
                        List<Common.Event> batch = new ArrayList<>();
                        for (Transport.EventGroup g : resp.getGroupsList()) {
                            for (Common.Event e : g.getEventsList()) {
                                if (e.getKind() != kind) continue;
                                if (!seenHashes.add(e.hashCode())) continue;
                                batch.add(e);
                            }
                        }
                        batch.sort(Comparator.comparingLong(Common.Event::getTimestamp));
                        for (Common.Event e : batch) {
                            if (kind == Common.Event.Kind.APP_INSPECTION_PAYLOAD) {
                                AppInspection.AppInspectionPayload p = e.getAppInspectionPayload();
                                if (p.getChunkCount() > 0) {
                                    PayloadBuf pb = payloadBufs.computeIfAbsent(e.getGroupId(), k -> new PayloadBuf());
                                    pb.count = p.getChunkCount();
                                    pb.parts.put(p.getChunkIndex(), p.getChunk().toByteArray());
                                }
                            } else if (e.getPid() > 0) {
                                BlockingQueue<Common.Event> q = queues.get(e.getPid());
                                if (q != null) q.offer(e);
                            }
                        }
                    }
                    failures = 0;
                    Thread.sleep(25);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception ex) {
                    failures++;
                    if (failures % 10 == 1) System.err.println("[transport " + serial + "] pump retry (" + failures + "): " + ex.getMessage());
                    try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
                }
            }
        }, "openidea-transport-pump-" + serial);
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    public byte[] rawBytes(AppInspection.RawResponse r) throws Exception {
        if (r.hasContent()) return r.getContent().toByteArray();
        return awaitPayload(r.getPayloadId());
    }

    public byte[] rawBytes(AppInspection.RawEvent r) throws Exception {
        if (r.hasContent()) return r.getContent().toByteArray();
        return awaitPayload(r.getPayloadId());
    }

    private byte[] awaitPayload(long payloadId) throws Exception {
        if (payloadId == 0) return new byte[0];
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end && running) {
            PayloadBuf pb = payloadBufs.get(payloadId);
            if (pb != null && pb.complete()) {
                byte[] out = pb.concat();
                payloadBufs.remove(payloadId, pb);
                return out;
            }
            if (payloadBufs.size() > 1024) {
                Iterator<Long> it = payloadBufs.keySet().iterator();
                if (it.hasNext()) { Long k = it.next(); payloadBufs.remove(k); }
            }
            Thread.sleep(25);
        }
        throw new RuntimeException("Timed out reassembling payload " + payloadId);
    }

    public Transport.ExecuteResponse execute(Commands.Command cmd) {
        return stub(15).execute(Transport.ExecuteRequest.newBuilder().setCommand(cmd).build());
    }

    public Common.AgentData agentStatus(int pid, String packageName) {
        try {
            return stub(8).getAgentStatus(Transport.AgentStatusRequest.newBuilder()
                    .setPid(pid).setPackageName(packageName).build());
        } catch (Exception e) {
            return null;
        }
    }

    private String ownProcessKillScript(boolean removeDir) {
        return "for p in $(pidof transport); do " +
            "if [ -r /proc/$p/cmdline ]; then " +
            "cl=$(cat /proc/$p/cmdline 2>/dev/null | tr '\\000' ' '); " +
            "case \"$cl\" in *\"" + remoteDir + "/transport\"*) kill -9 $p 2>/dev/null ;; esac; " +
            "fi; done\n" +
            (removeDir ? "rm -rf " + remoteDir + "\n" : "");
    }

    public void killOwnProcesses() {
        try { Adb.shellScript(adb, serial, 8000, ownProcessKillScript(false)); } catch (Exception ignored) {}
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        running = false;
        if (pumpThread != null) pumpThread.interrupt();
        if (daemonProcess != null) daemonProcess.destroy();
        if (channel != null) {
            channel.shutdownNow();
            try { channel.awaitTermination(150, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        Thread fwd = new Thread(() -> {
            if (localPort > 0) {
                try { Adb.run(adb, serial, 5000, "forward", "--remove", "tcp:" + localPort); } catch (Exception ignored) {}
            }
        });
        fwd.setDaemon(true);
        fwd.start();
        try { Adb.shellScript(adb, serial, 6000, ownProcessKillScript(true)); } catch (Exception ignored) {}
        if (daemonProcess != null) daemonProcess.destroyForcibly();
        try { fwd.join(1500); } catch (InterruptedException ignored) {}
    }
}
