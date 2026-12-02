package com.popclub.driver;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * ForgeDriverManager — manages per-device ForgeDriver instances for parallel test runs.
 *
 * Local mode  (adbHost=null):
 *   adb -s serial forward tcp:&lt;port&gt; tcp:7790   → gRPC on localhost:&lt;port&gt;
 *
 * Remote/STF mode (adbHost set):
 *   adb -H host forward tcp:&lt;adbForwardPort&gt; tcp:7790  (binds 127.0.0.1:&lt;adbForwardPort&gt; on the STF host)
 *   socat relays the externally-visible &lt;hostPort&gt; → 127.0.0.1:&lt;adbForwardPort&gt;  → gRPC on adbHost:&lt;hostPort&gt;
 *
 *   adbForwardPort = hostPort + ADB_LOCAL_PORT_OFFSET — this MUST differ from hostPort.
 *   socat's external listen is a wildcard bind (TCP-LISTEN:&lt;hostPort&gt;, i.e. *:&lt;hostPort&gt;), which
 *   already covers 127.0.0.1:&lt;hostPort&gt; — if adb's forward tried to bind that same port number
 *   locally, the OS would refuse it with "Address already in use" (observed in production: socat
 *   always wins the bind since the LaunchDaemon starts it first with KeepAlive).
 *
 *   Requires socat listening on every port in forge.port.range on the STF server, forwarding to
 *   the offset port. max-children/connect-timeout are required too — without them, failed/hung
 *   relays accumulate child processes until socat's fork() starts failing with EAGAIN:
 *     for p in $(seq 7790 7799); do
 *       socat TCP-LISTEN:$p,fork,reuseaddr,max-children=5 TCP:localhost:$((p+10000)),connect-timeout=5 &amp;
 *     done
 *
 * Ports are drawn from ForgeDriverPortPool (forge.port.range, default 7790-7799).
 * Each device holds one port for the duration of the test; it is released on stop().
 */
public class ForgeDriverManager {

    private static final String APK_PACKAGE       = "com.popclub.forgedriver.test";
    private static final String TARGET_PACKAGE    = "com.popclub.forgedriver"; // app-under-test; instrumentation needs it installed too
    private static final String RUNNER            = "androidx.test.runner.AndroidJUnitRunner";
    private static final int    DEVICE_PORT       = 7790; // ForgeDriver always listens on 7790 on-device
    private static final int    ADB_SERVER_PORT   = 5037;
    private static final int    READY_TIMEOUT_SEC = 60;
    private static final int    PORT_ACQUIRE_TIMEOUT_MS = 60_000;
    // Remote mode only: adb's local forward must bind a DIFFERENT port than socat's external
    // listen, since socat's wildcard bind on hostPort already occupies 127.0.0.1:hostPort.
    private static final int    ADB_LOCAL_PORT_OFFSET = 10_000;

    private static class Instance {
        final Process instrumentProcess;
        final ForgeDriverClient client;
        final int hostPort;
        final int adbForwardPort;
        final String adbHost;
        final Thread forwardKeepAlive;
        final Process logcatProc;

        Instance(Process instrumentProcess, ForgeDriverClient client, int hostPort, int adbForwardPort, String adbHost, Thread forwardKeepAlive, Process logcatProc) {
            this.instrumentProcess = instrumentProcess;
            this.client            = client;
            this.hostPort          = hostPort;
            this.adbForwardPort    = adbForwardPort;
            this.adbHost           = adbHost;
            this.forwardKeepAlive  = forwardKeepAlive;
            this.logcatProc        = logcatProc;
        }
    }

    private static final ConcurrentHashMap<String, Instance> instances = new ConcurrentHashMap<>();

    // ── Public API ────────────────────────────────────────────────────────────

    public static ForgeDriverClient start(String deviceSerial) throws Exception {
        return start(deviceSerial, null);
    }

    public static ForgeDriverClient start(String deviceSerial, String adbHost) throws Exception {
        // Reuse if already alive for this device
        Instance existing = instances.get(deviceSerial);
        if (existing != null && existing.client.isAlive()) {
            System.out.println("[ForgeDriverManager] Reusing existing instance for " + deviceSerial);
            return existing.client;
        }

        boolean remote = adbHost != null && !adbHost.isBlank();
        System.out.println("[ForgeDriverManager] Starting ForgeDriver on " + deviceSerial
                + (remote ? " via " + adbHost : " (local)"));

        // 0. Force-stop any stale ForgeDriver process from a previous killed run so the
        //    device port (7790) is freed. Self-instrumenting tests run INSIDE the target
        //    app's process — force-stopping only APK_PACKAGE (.test) misses the actual live
        //    gRPC server process, leaving a stale instance squatting on device port 7790
        //    across runs. Stop both.
        try {
            adb(deviceSerial, adbHost, "shell", "am", "force-stop", TARGET_PACKAGE);
            adb(deviceSerial, adbHost, "shell", "am", "force-stop", APK_PACKAGE);
            Thread.sleep(800);
        } catch (Exception ignored) {}

        // 0b. Ensure APK is installed
        ensureInstalled(deviceSerial, adbHost);

        // 1. Acquire a free port from the pool
        int hostPort = ForgeDriverPortPool.acquire(PORT_ACQUIRE_TIMEOUT_MS);
        // Remote mode: adb's local forward must use a different port than hostPort —
        // socat's wildcard listen on hostPort already occupies 127.0.0.1:hostPort.
        int adbForwardPort = remote ? hostPort + ADB_LOCAL_PORT_OFFSET : hostPort;

        // Remove any stale forward left on THIS port from a previous crashed/killed run
        // before reusing it. The old cleanup here removed "tcp:" + DEVICE_PORT (7790) — the
        // on-device port, not the local forward port — which is adbForwardPort (e.g. 17790)
        // in remote mode. That mismatch meant this cleanup was silently a no-op ever since
        // the port-offset fix was added, letting stale forwards (and the zombie CLOSE_WAIT/
        // FIN_WAIT2 sockets behind them, confirmed via on-device netstat) accumulate run over
        // run instead of being cleared.
        try {
            adb(deviceSerial, adbHost, "forward", "--remove", "tcp:" + adbForwardPort);
        } catch (Exception ignored) {}

        try {
            // 2. Forward adbForwardPort on the ADB server host → device port 7790.
            //    In remote mode, socat (started separately on the STF host) relays the
            //    externally-visible hostPort to 127.0.0.1:adbForwardPort.
            adb(deviceSerial, adbHost, "forward", "tcp:" + adbForwardPort, "tcp:" + DEVICE_PORT);
            System.out.println("[ForgeDriverManager] Forwarded "
                    + (remote ? adbHost + ":" + adbForwardPort + " (external " + adbHost + ":" + hostPort + ")"
                              : "localhost:" + hostPort)
                    + " → device:" + DEVICE_PORT);

            // 3. Start ForgeDriver instrumentation on the device
            String[] instrCmd = buildAdbCmd(deviceSerial, adbHost,
                    "shell", "am", "instrument", "-w", "-r",
                    "-e", "class", "com.popclub.forgedriver.ForgeDriverService",
                    APK_PACKAGE + "/" + RUNNER);
            Process instrProc = new ProcessBuilder(instrCmd)
                    .redirectErrorStream(true).start();

            Thread logger = new Thread(() -> {
                try (var reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(instrProc.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        System.out.println("[ForgeDriver/" + deviceSerial + "] " + line);
                    }
                } catch (IOException ignored) {}
            });
            logger.setDaemon(true);
            logger.start();

            // 3b. Mirror device-side logcat scoped to the ForgeDriver test process's own PID.
            //     A tag filter (AndroidRuntime:E) is system-wide and drowns in unrelated app
            //     crashes on a shared STF device — --pid isolates exactly this process's output,
            //     including a silent hang before it ever logs anything.
            //     Self-instrumenting tests run INSIDE the target app's process (TARGET_PACKAGE),
            //     not under the .test package name — pidof APK_PACKAGE never finds anything.
            String testPid = findProcessPid(deviceSerial, adbHost, TARGET_PACKAGE);
            Process logcatProc;
            if (testPid != null) {
                logcatProc = new ProcessBuilder(
                        buildAdbCmd(deviceSerial, adbHost, "logcat", "-v", "brief", "--pid=" + testPid))
                        .redirectErrorStream(true).start();
                System.out.println("[ForgeDriverManager] Mirroring logcat for pid " + testPid
                        + " (" + TARGET_PACKAGE + ")");
            } else {
                // Fallback: couldn't resolve a PID in time — use the old tag filter so we still
                // see ForgeDriver's own tag plus crash traces, accepting some unrelated noise.
                logcatProc = new ProcessBuilder(
                        buildAdbCmd(deviceSerial, adbHost, "logcat", "-v", "brief",
                                "ForgeDriver:V", "AndroidRuntime:E", "*:S"))
                        .redirectErrorStream(true).start();
                System.out.println("[ForgeDriverManager] Could not resolve PID for " + TARGET_PACKAGE
                        + " — falling back to tag-filtered logcat");
            }
            Thread logcatThread = new Thread(() -> {
                try (var reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(logcatProc.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        System.out.println("[logcat/" + deviceSerial + "] " + line);
                    }
                } catch (IOException ignored) {}
            });
            logcatThread.setDaemon(true);
            logcatThread.start();

            // 4. Wait until gRPC server is ready.
            //    Remote: connect to adbHost:hostPort (socat relays to 127.0.0.1:adbForwardPort → device:7790)
            //    Local:  connect to localhost:hostPort
            String grpcHost = remote ? adbHost : "localhost";
            ForgeDriverClient client = new ForgeDriverClient(grpcHost, hostPort);

            long deadline = System.currentTimeMillis() + READY_TIMEOUT_SEC * 1000L;
            long lastForwardMs = System.currentTimeMillis();
            while (System.currentTimeMillis() < deadline) {
                if (client.isAlive()) {
                    System.out.println("[ForgeDriverManager] ✅ ForgeDriver ready on "
                            + grpcHost + ":" + hostPort + " (device " + deviceSerial + ")");
                    // Previously killed here as a "one-shot startup diagnostic" — but that
                    // meant a crash LATER in the test (confirmed via `INSTRUMENTATION_RESULT:
                    // shortMsg=Process crashed`) never got its actual exception/stack trace
                    // captured, since nothing was mirroring logcat by that point. Keep it
                    // running for the whole test; stop() tears it down.
                    // The 5s re-issue above only runs during this startup wait — once this
                    // method returns, nothing kept the forward alive for the rest of the test.
                    // If the forward entry ever gets silently dropped mid-run (adb server
                    // restart, another process clearing forwards, USB re-enumeration), the
                    // connection stays dead for the remainder of the test with no recovery —
                    // "Keepalive failed. The connection is likely gone" and nothing fixes it.
                    // Keep re-issuing it for the instance's whole lifetime, not just at startup.
                    Thread forwardKeepAlive = new Thread(() -> {
                        while (!Thread.currentThread().isInterrupted()) {
                            try {
                                Thread.sleep(5_000);
                                // Only re-issue the forward when there's actual evidence it's
                                // needed (isAlive() failing). Re-issuing an *already-working*
                                // mapping unconditionally on a timer risks briefly tearing down
                                // and recreating the local listening socket for no reason,
                                // which can itself produce a transient "Connection refused" —
                                // the exact failure this was meant to prevent, not cause.
                                if (!client.isAlive()) {
                                    // Previously this swallowed the forward command's own
                                    // result, so if it silently failed (e.g. because the
                                    // device had dropped from adb's device list at that exact
                                    // moment) we'd never know — "re-issued" would print even
                                    // though nothing was actually fixed. Capture and log both
                                    // the device's adb visibility and the forward command's
                                    // actual output so a real device drop shows up here
                                    // instead of looking identical to "forward just worked."
                                    boolean deviceListed = isDeviceListed(deviceSerial, adbHost);
                                    String forwardResult = adbCaptured(deviceSerial, adbHost,
                                            "forward", "tcp:" + adbForwardPort, "tcp:" + DEVICE_PORT);
                                    System.out.println("[ForgeDriverManager] isAlive failed — device listed in `adb devices`: "
                                            + deviceListed + "; forward re-issue output: "
                                            + (forwardResult.isBlank() ? "(empty — likely succeeded)" : forwardResult.trim()));
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            } catch (Exception e) {
                                System.out.println("[ForgeDriverManager] forward keepalive check threw: " + e.getMessage());
                            }
                        }
                    }, "forge-forward-keepalive-" + deviceSerial);
                    forwardKeepAlive.setDaemon(true);
                    forwardKeepAlive.start();
                    instances.put(deviceSerial, new Instance(instrProc, client, hostPort, adbForwardPort, adbHost, forwardKeepAlive, logcatProc));
                    return client;
                }
                // Re-issue adb forward every 5s — in cloud mode the forward can drop if the
                // ADB server on the STF host restarts, causing "connection refused" in the relay.
                if (System.currentTimeMillis() - lastForwardMs >= 5_000) {
                    try {
                        adb(deviceSerial, adbHost, "forward", "tcp:" + adbForwardPort, "tcp:" + DEVICE_PORT);
                        System.out.println("[ForgeDriverManager] Re-issued forward tcp:"
                                + adbForwardPort + " → device:" + DEVICE_PORT);
                        lastForwardMs = System.currentTimeMillis();
                    } catch (Exception ignored) {}
                }
                Thread.sleep(500);
            }

            // Timed out — clean up the port we acquired
            instrProc.destroyForcibly();
            logcatProc.destroyForcibly();
            adb(deviceSerial, adbHost, "forward", "--remove", "tcp:" + adbForwardPort);
            ForgeDriverPortPool.release(hostPort);
            throw new RuntimeException("[ForgeDriverManager] Timed out waiting for ForgeDriver on "
                    + deviceSerial + ". Is the APK installed? Run: ./forge-driver/install.sh");

        } catch (Exception e) {
            // Release port on any startup failure
            if (!e.getMessage().contains("Timed out")) { // already released above on timeout
                ForgeDriverPortPool.release(hostPort);
            }
            throw e;
        }
    }

    public static void stop(String deviceSerial) {
        Instance inst = instances.remove(deviceSerial);
        if (inst == null) return;
        if (inst.forwardKeepAlive != null) {
            inst.forwardKeepAlive.interrupt();
        }
        if (inst.instrumentProcess != null) {
            inst.instrumentProcess.destroyForcibly();
        }
        if (inst.logcatProc != null) {
            inst.logcatProc.destroyForcibly();
        }
        try {
            adb(deviceSerial, inst.adbHost, "forward", "--remove", "tcp:" + inst.adbForwardPort);
        } catch (Exception ignored) {}
        ForgeDriverPortPool.release(inst.hostPort);
        System.out.println("[ForgeDriverManager] Stopped device " + deviceSerial
                + ", released port " + inst.hostPort);
    }

    /** Returns the active client for a device, or null if not started. */
    public static ForgeDriverClient getClient(String deviceSerial) {
        Instance inst = instances.get(deviceSerial);
        return inst != null ? inst.client : null;
    }

    // ── APK installation ──────────────────────────────────────────────────────

    private static void ensureInstalled(String deviceSerial, String adbHost) throws Exception {
        String root = System.getProperty("user.dir");

        // The test APK instruments TARGET_PACKAGE — am instrument fails with
        // INSTRUMENTATION_FAILED if the app-under-test isn't installed too.
        installIfMissing(deviceSerial, adbHost, TARGET_PACKAGE,
                java.nio.file.Paths.get(root, "..", "forge-driver", "app", "build", "outputs",
                        "apk", "debug", "app-debug.apk"));

        installIfMissing(deviceSerial, adbHost, APK_PACKAGE,
                java.nio.file.Paths.get(root, "..", "forge-driver", "app", "build", "outputs",
                        "apk", "androidTest", "debug", "app-debug-androidTest.apk"));
    }

    /**
     * -Dforge.reinstall=true forces a reinstall of both ForgeDriver APKs on every run —
     * use after rebuilding forge-driver locally, instead of manually adb-installing onto
     * every device the suite might pick. Applies per mvn invocation, so it covers a single
     * -DtestFile=... run and a full suite run the same way.
     */
    private static boolean forceReinstall() {
        return "true".equalsIgnoreCase(System.getProperty("forge.reinstall"));
    }

    private static void installIfMissing(String deviceSerial, String adbHost,
                                           String packageName, java.nio.file.Path apk) throws Exception {
        if (forceReinstall()) {
            System.out.println("[ForgeDriverManager] -Dforge.reinstall=true — forcing reinstall of " + packageName);
        } else {
            Process check = new ProcessBuilder(
                    buildAdbCmd(deviceSerial, adbHost, "shell", "pm", "path", packageName))
                    .redirectErrorStream(true).start();
            check.waitFor(10, TimeUnit.SECONDS);
            String out = new String(check.getInputStream().readAllBytes()).trim();
            if (out.startsWith("package:")) {
                System.out.println("[ForgeDriverManager] " + packageName + " already installed on " + deviceSerial);
                return;
            }
        }

        if (!java.nio.file.Files.exists(apk)) {
            throw new RuntimeException(
                    "[ForgeDriverManager] " + packageName + " not installed and pre-built APK not found at "
                    + apk.toAbsolutePath() + ". Run: cd forge-driver && ./install.sh");
        }

        System.out.println("[ForgeDriverManager] Installing " + packageName + " on " + deviceSerial);
        new ProcessBuilder(buildAdbCmd(deviceSerial, adbHost,
                "shell", "settings", "put", "global", "package_verifier_enable", "0"))
                .start().waitFor(5, TimeUnit.SECONDS);
        Process install = new ProcessBuilder(
                buildAdbCmd(deviceSerial, adbHost, "install", "-r", "-t", apk.toAbsolutePath().toString()))
                .redirectErrorStream(true).start();
        install.waitFor(60, TimeUnit.SECONDS);
        String installOut = new String(install.getInputStream().readAllBytes()).trim();
        if (!installOut.contains("Success")) {
            throw new RuntimeException("[ForgeDriverManager] " + packageName + " install failed: " + installOut);
        }
        System.out.println("[ForgeDriverManager] ✅ " + packageName + " installed on " + deviceSerial);
    }

    // ── Process lookup ────────────────────────────────────────────────────────

    /**
     * Resolves the on-device PID of {@code packageName}, retrying briefly since the
     * process may not have spawned yet immediately after {@code am instrument} starts.
     */
    private static String findProcessPid(String serial, String adbHost, String packageName) {
        for (int attempt = 0; attempt < 6; attempt++) {
            try {
                Process p = new ProcessBuilder(
                        buildAdbCmd(serial, adbHost, "shell", "pidof", packageName))
                        .redirectErrorStream(true).start();
                p.waitFor(5, TimeUnit.SECONDS);
                String out = new String(p.getInputStream().readAllBytes()).trim();
                if (!out.isEmpty() && out.matches("\\d+(\\s+\\d+)*")) {
                    return out.split("\\s+")[0];
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        }
        return null;
    }

    // ── ADB helpers ───────────────────────────────────────────────────────────

    private static void adb(String serial, String adbHost, String... args) throws Exception {
        Process p = new ProcessBuilder(buildAdbCmd(serial, adbHost, args))
                .redirectErrorStream(true).start();
        p.waitFor(10, TimeUnit.SECONDS);
    }

    /** Like adb(), but returns combined stdout/stderr instead of discarding it. */
    private static String adbCaptured(String serial, String adbHost, String... args) throws Exception {
        Process p = new ProcessBuilder(buildAdbCmd(serial, adbHost, args))
                .redirectErrorStream(true).start();
        p.waitFor(10, TimeUnit.SECONDS);
        return new String(p.getInputStream().readAllBytes());
    }

    /** True if `adb devices` currently lists this serial at all (any state, including "offline"). */
    private static boolean isDeviceListed(String serial, String adbHost) {
        try {
            boolean remote = adbHost != null && !adbHost.isBlank();
            String[] cmd = remote
                    ? new String[]{"adb", "-H", adbHost, "-P", String.valueOf(ADB_SERVER_PORT), "devices"}
                    : new String[]{"adb", "devices"};
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.waitFor(10, TimeUnit.SECONDS);
            String out = new String(p.getInputStream().readAllBytes());
            return out.lines().anyMatch(line -> line.startsWith(serial));
        } catch (Exception e) {
            return false;
        }
    }

    private static String[] buildAdbCmd(String serial, String adbHost, String... args) {
        boolean remote = adbHost != null && !adbHost.isBlank();
        int prefixLen = remote ? 7 : 3;
        String[] cmd = new String[prefixLen + args.length];
        int i = 0;
        cmd[i++] = "adb";
        if (remote) {
            cmd[i++] = "-H"; cmd[i++] = adbHost;
            cmd[i++] = "-P"; cmd[i++] = String.valueOf(ADB_SERVER_PORT);
        }
        cmd[i++] = "-s"; cmd[i++] = serial;
        System.arraycopy(args, 0, cmd, i, args.length);
        return cmd;
    }
}
