package com.popclub.driver;

import com.popclub.forgedriver.proto.*;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;

import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * ForgeDriverClient — talks to the ForgeDriver gRPC server on the Android device.
 *
 * The companion APK exposes a gRPC server on port 7790 (device-side).
 * Port-forward with: adb forward tcp:7790 tcp:7790
 *
 * ForgeDriverManager.start() handles port-forwarding and lifecycle.
 */
public class ForgeDriverClient {

    private static final String HOST      = "localhost";
    private static final int    PORT      = 7790;
    // Per-call deadline for quick operations (tap, type, swipe, isPresent, etc.)
    private static final int    QUICK_S   = 20;

    private final ManagedChannel            channel;
    private final ForgeDriverGrpc.ForgeDriverBlockingStub stub;

    public ForgeDriverClient() {
        this(HOST, PORT);
    }

    public ForgeDriverClient(String host) {
        this(host, PORT);
    }

    public ForgeDriverClient(String host, int port) {
        this.channel = ManagedChannelBuilder
                .forAddress(host, port)
                .usePlaintext()
                // Deliberately NO keepAliveTime/keepAliveTimeout/keepAliveWithoutCalls here.
                // This was added mid-session to proactively detect a half-dead relay hop, but
                // it introduced its own failure mode: the channel started declaring the
                // connection dead ("Keepalive failed. The connection is likely gone") on
                // ordinary, working runs that never had this problem before it was added —
                // confirmed by comparing against the last known-good version of this flow.
                // Every call already has its own explicit per-call deadline (see quick() and
                // waitUntilPresent's withDeadlineAfter), so a truly dead connection still
                // surfaces via DEADLINE_EXCEEDED/UNAVAILABLE on the next real call — it just
                // isn't proactively (and, it turned out, over-eagerly) probed between calls.
                .build();
        this.stub = ForgeDriverGrpc.newBlockingStub(channel);
    }

    /** Returns a stub with a short per-call deadline for quick one-shot operations. */
    private ForgeDriverGrpc.ForgeDriverBlockingStub quick() {
        return stub.withDeadlineAfter(QUICK_S, TimeUnit.SECONDS);
    }

    // Max extra attempts after the first (3 total tries), with increasing backoff — gives a
    // server-side call that's still finishing (client gave up on it at the deadline, but the
    // on-device UiAutomator work keeps running) enough time to actually free up before we
    // give up for good, rather than retrying once straight into the same busy window.
    private static final int    RETRY_ATTEMPTS  = 2;
    private static final long[] RETRY_BACKOFF_MS = {500, 1500};

    /**
     * Retries on UNAVAILABLE (e.g. HTTP/2 REFUSED_STREAM from grpc-okhttp under rapid
     * sequential calls) or DEADLINE_EXCEEDED (e.g. a tap on a continuously-animating screen,
     * where UiAutomator's idle-sync wait can outlast the client deadline even though the
     * action itself landed). Both are explicitly meant to be retried per gRPC status-code
     * semantics — a fresh call on retry gets a new stream, sidestepping a stuck prior one.
     */
    private <T> T retryable(java.util.function.Supplier<T> call) {
        return retryable(call, true);
    }

    /**
     * @param retryOnDeadlineExceeded Whether DEADLINE_EXCEEDED is safe to retry for this call.
     *     It's safe for idempotent-ish actions like tap (re-tapping a landed tap is harmless).
     *     It's NOT safe for type/clearAndType: the gRPC server doesn't cancel the in-flight
     *     UiAutomator work just because the client's deadline expired, so a "landed late"
     *     success followed by a client retry starts a SECOND clear+type while the first may
     *     still be mid-keystroke on-device — the two interleave and the field ends up with
     *     the text typed two or three times. UNAVAILABLE (call never reached the server) is
     *     always safe to retry regardless.
     */
    private <T> T retryable(java.util.function.Supplier<T> call, boolean retryOnDeadlineExceeded) {
        for (int attempt = 0; ; attempt++) {
            try {
                return call.get();
            } catch (StatusRuntimeException e) {
                io.grpc.Status.Code code = e.getStatus().getCode();
                boolean transient_ = code == io.grpc.Status.Code.UNAVAILABLE
                        || (retryOnDeadlineExceeded && code == io.grpc.Status.Code.DEADLINE_EXCEEDED);
                if (!transient_ || attempt >= RETRY_ATTEMPTS) throw e;
                long backoff = RETRY_BACKOFF_MS[Math.min(attempt, RETRY_BACKOFF_MS.length - 1)];
                System.out.println("[ForgeDriverClient] Transient gRPC error (" + code + ") — retrying in "
                        + backoff + "ms (attempt " + (attempt + 1) + "/" + RETRY_ATTEMPTS + "): " + e.getMessage());
                // Deliberately NOT forcing channel.enterIdle() here — an earlier version did,
                // but an abrupt client-side disconnect is exactly what leaves the Android-side
                // grpc-okhttp server in CLOSE_WAIT (confirmed via `netstat` on-device after a
                // failed run: 4 leaked CLOSE_WAIT sockets). That's the real cause of repeated
                // REFUSED_STREAM — forcing more reconnects made the leak worse, not better.
                try { Thread.sleep(backoff); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void retryableVoid(Runnable call) {
        retryable(() -> { call.run(); return null; }, true);
    }

    private void retryableVoid(Runnable call, boolean retryOnDeadlineExceeded) {
        retryable(() -> { call.run(); return null; }, retryOnDeadlineExceeded);
    }

    // ── Health check ──────────────────────────────────────────────────────────

    public boolean isAlive() {
        try {
            PingResponse res = stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .ping(PingRequest.newBuilder().build());
            return "ok".equals(res.getStatus());
        } catch (Exception e) {
            return false;
        }
    }

    // ── Element presence ──────────────────────────────────────────────────────

    public int[] waitUntilPresent(String tag, long timeoutMillis) {
        try {
            // NOT wrapped in retryable(): confirmed via live log (buffered_nanos in the
            // thousands, zero response for the full ~38s deadline, on a device whose UI was
            // visibly fine in the mirror at the same moment) that this failure mode is a truly
            // dead/unresponsive connection, not a transient blip or a busy-server timing
            // false-positive. Retrying a genuinely dead connection doesn't reconnect it — it
            // just repeats the same multi-second hang 2-3x, so "not present" ends up taking
            // 40-80+ seconds instead of failing fast. Fail fast here; a dead connection needs
            // a fresh channel/forward, not a same-channel retry.
            WaitPresentResponse res = stub
                    .withDeadlineAfter(timeoutMillis + 8_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .waitPresent(
                            WaitPresentRequest.newBuilder()
                                    .setTag(tag)
                                    .setTimeoutMs(timeoutMillis)
                                    .build());
            if (res.getFound()) {
                return new int[]{res.getLeft(), res.getTop(), res.getRight(), res.getBottom()};
            }
        } catch (StatusRuntimeException e) {
            System.out.println("[ForgeDriver] waitUntilPresent error: " + e.getMessage());
        }
        return null;
    }

    public boolean isPresent(String tag) {
        try {
            // NOT wrapped in retryable() — see waitUntilPresent's comment. On a genuinely
            // dead connection, retrying just repeats the same hang instead of reconnecting.
            return quick().isPresent(IsPresentRequest.newBuilder().setTag(tag).build()).getFound();
        } catch (Exception e) {
            System.out.println("[ForgeDriverClient] isPresent(\"" + tag + "\") threw: " + e.getMessage());
            return false;
        }
    }

    // ── Tap ──────────────────────────────────────────────────────────────────

    public void tap(String tag) {
        retryableVoid(() -> quick().tap(TapRequest.newBuilder().setTag(tag).build()));
    }

    public void tapByText(String text) {
        retryableVoid(() -> quick().tapByText(TapByTextRequest.newBuilder().setText(text).build()));
    }

    public void tapByCoords(int x, int y) {
        retryableVoid(() -> quick().tapByCoords(TapByCoordsRequest.newBuilder().setX(x).setY(y).build()));
    }

    // ── Type ─────────────────────────────────────────────────────────────────

    public void type(String text) {
        retryableVoid(() -> quick().type(TypeRequest.newBuilder().setText(text).build()), false);
    }

    public void clearAndType(String text) {
        retryableVoid(() -> quick().clearAndType(TypeRequest.newBuilder().setText(text).build()), false);
    }

    // ── Swipe ────────────────────────────────────────────────────────────────

    public void swipe(String direction) {
        retryableVoid(() -> quick().swipe(SwipeRequest.newBuilder().setDirection(direction).build()));
    }

    public void swipe(int x1, int y1, int x2, int y2) {
        retryableVoid(() -> quick().swipe(SwipeRequest.newBuilder().setX1(x1).setY1(y1).setX2(x2).setY2(y2).build()));
    }

    // ── Keys ─────────────────────────────────────────────────────────────────

    public void pressBack()   { retryableVoid(() -> quick().pressKey(PressKeyRequest.newBuilder().setKey("back").build())); }
    public void pressHome()   { retryableVoid(() -> quick().pressKey(PressKeyRequest.newBuilder().setKey("home").build())); }
    public void pressEnter()  { retryableVoid(() -> quick().pressKey(PressKeyRequest.newBuilder().setKey("enter").build())); }
    public void pressSearch() { retryableVoid(() -> quick().pressKey(PressKeyRequest.newBuilder().setKey("search").build())); }
    public void pressDelete() { retryableVoid(() -> quick().pressKey(PressKeyRequest.newBuilder().setKey("delete").build())); }

    // ── UI source ─────────────────────────────────────────────────────────────

    public String getSource() {
        return quick().getSource(SourceRequest.newBuilder().build()).getXml();
    }

    // ── Screenshot ────────────────────────────────────────────────────────────

    public byte[] screenshot() {
        return quick().screenshot(ScreenshotRequest.newBuilder().build()).getPng().toByteArray();
    }

    // ── Search ────────────────────────────────────────────────────────────────

    public List<AccessibilityNode> search(String tag) {
        return quick().searchNodes(SearchRequest.newBuilder().setTag(tag).build()).getNodesList();
    }

    public List<AccessibilityNode> searchByText(String text) {
        return quick().searchNodes(SearchRequest.newBuilder().setText(text).build()).getNodesList();
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    public void shutdown() throws InterruptedException {
        channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
    }
}
