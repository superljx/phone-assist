package local.phoneassist;

import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLException;

import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

final class Stream {
    static final int WINDOW = 10;
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .followRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS).build();

    static int sequence(ByteString bytes) {
        return ((bytes.getByte(0) & 255) << 24) | ((bytes.getByte(1) & 255) << 16)
                | ((bytes.getByte(2) & 255) << 8) | (bytes.getByte(3) & 255);
    }

    static int sequence(byte[] bytes) {
        return ((bytes[0] & 255) << 24) | ((bytes[1] & 255) << 16)
                | ((bytes[2] & 255) << 8) | (bytes[3] & 255);
    }

    // Lifecycle and retries are serialized on the main thread; payload callbacks stay off it.
    static final class Probe {
        private static final String READY = "{\"type\":\"ready\"}";
        private static final int MAX_ATTEMPTS = 3;
        private final Relay.Grant grant;
        private final String role;
        private final BooleanSupplier selectedWs;
        private final Runnable lost;
        private final WebSocketListener payload;
        private volatile WebSocket current;
        private volatile boolean stopped;
        private int attempts;
        private Attempt activeAttempt;

        Probe(Relay.Grant grant, String role, BooleanSupplier selectedWs, Runnable lost,
              WebSocketListener payload) {
            this.grant = grant;
            this.role = role;
            this.selectedWs = selectedWs;
            this.lost = lost;
            this.payload = payload;
        }

        void start() {
            if (stopped || current != null || attempts >= MAX_ATTEMPTS || selectedWs.getAsBoolean()) return;
            Attempt attempt = new Attempt(++attempts);
            activeAttempt = attempt;
            current = CLIENT.newWebSocket(grant.stream(role), attempt);
            HostSession.MAIN.postDelayed(attempt.timeout, 1_800);
        }

        WebSocket socket() { return current; }

        void writeFailed(WebSocket ws) {
            if (current == ws && activeAttempt != null) activeAttempt.failed(ws, true);
        }

        boolean send(String text, long maxQueue) {
            WebSocket ws = current;
            return ws != null && ws.queueSize() <= maxQueue && ws.send(text);
        }

        void selected(String mode) {
            Log.i(Relay.LOG, "transport role=" + role + " chosen=" + mode + " attempts=" + attempts);
            if ("http".equals(mode)) stop();
        }

        void stop() {
            stopped = true;
            if (activeAttempt != null) HostSession.MAIN.removeCallbacks(activeAttempt.timeout);
            activeAttempt = null;
            WebSocket ws = current;
            current = null;
            if (ws != null) ws.close(1000, null);
        }

        private final class Attempt extends WebSocketListener {
            final int number;
            final long began = SystemClock.elapsedRealtime();
            final Runnable timeout = this::timeout;
            boolean opened;
            boolean acknowledged;

            Attempt(int number) { this.number = number; }

            private void timeout() {
                if (stopped || number != attempts || current == null || opened) return;
                record("handshake_ms", "http=- outcome=deadline ready_sent=false");
                failed(current, true);
            }

            @Override public void onOpen(WebSocket ws, Response response) {
                HostSession.MAIN.post(() -> {
                    if (!live(ws)) return;
                    HostSession.MAIN.removeCallbacks(timeout);
                    opened = true;
                    boolean sent = ws.send(READY);
                    record("handshake_ms", "http=" + response.code() + " ready_sent=" + sent);
                    if (!sent) failed(ws, true);
                });
            }

            @Override public void onMessage(WebSocket ws, String text) {
                if (!live(ws)) return;
                if (READY.equals(text)) {
                    HostSession.MAIN.post(() -> {
                        if (!live(ws) || acknowledged) return;
                        acknowledged = true;
                        record("elapsed_ms", "ready_ack=true");
                    });
                } else payload.onMessage(ws, text);
            }

            @Override public void onMessage(WebSocket ws, ByteString bytes) {
                if (live(ws)) payload.onMessage(ws, bytes);
            }

            @Override public void onFailure(WebSocket ws, Throwable cause, Response response) {
                HostSession.MAIN.post(() -> {
                    if (!live(ws)) return;
                    int code = response == null ? 0 : response.code();
                    boolean transientFailure = code == 408 || code == 409 || code == 502 || code == 503 ||
                            code == 504 || (code == 0 && cause instanceof IOException && !(cause instanceof SSLException));
                    record(opened ? "elapsed_ms" : "handshake_ms", "http=" + (code == 0 ? "-" : code) +
                            " outcome=" + outcome(cause) + " ready_ack=" + acknowledged);
                    failed(ws, transientFailure);
                });
            }

            @Override public void onClosing(WebSocket ws, int code, String reason) {
                HostSession.MAIN.post(() -> {
                    if (!live(ws)) return;
                    record("elapsed_ms", "close_code=" + code + " ready_ack=" + acknowledged);
                    failed(ws, true);
                });
            }

            private String outcome(Throwable cause) {
                if (cause instanceof SocketTimeoutException && cause.getMessage() != null &&
                        cause.getMessage().contains("receive pong")) return "pong_timeout";
                return cause.getClass().getSimpleName();
            }

            private boolean live(WebSocket ws) { return !stopped && current == ws; }

            private void failed(WebSocket ws, boolean retry) {
                HostSession.MAIN.removeCallbacks(timeout);
                current = null;
                activeAttempt = null;
                ws.cancel();
                if (selectedWs.getAsBoolean()) lost.run();
                else if (retry && attempts < MAX_ATTEMPTS) HostSession.MAIN.postDelayed(Probe.this::start, 200L * attempts);
            }

            private void record(String metric, String detail) {
                Log.i(Relay.LOG, "ws role=" + role + " attempt=" + number + " " + metric + "=" +
                        (SystemClock.elapsedRealtime() - began) + " " + detail);
            }
        }
    }

    private Stream() {}
}
