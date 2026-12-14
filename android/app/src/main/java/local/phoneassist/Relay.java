package local.phoneassist;

import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

final class Relay {
    static final int FRAME_PIPELINE = 4;
    static final int MAX_FRAME = 768 * 1024;
    static final String LOG = "PhoneAssist";
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{32}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{22}");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(2_500, TimeUnit.MILLISECONDS)
            .readTimeout(2_500, TimeUnit.MILLISECONDS)
            .callTimeout(3_500, TimeUnit.MILLISECONDS).build();
    private final String origin;
    private final AtomicBoolean dataProtocolLogged = new AtomicBoolean();

    Relay(String text) {
        URI uri = URI.create(text.trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null ||
                (!uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("请输入形如 https://xxx.trycloudflare.com 的地址");
        }
        origin = "https://" + uri.getRawAuthority();
    }

    record Grant(Relay relay, String id, String token, String invite) {
        private String path(String action) { return "/v4/" + id + "/" + action; }

        Request voice() {
            return new Request.Builder().url(relay.origin + "/voice/v1/signal")
                    .header("X-Session", id).header("Authorization", "Bearer " + token).build();
        }

        Request stream(String role) {
            return new Request.Builder().url(relay.origin + path(role))
                    .header("Authorization", "Bearer " + token).build();
        }

        JSONObject state() throws IOException, JSONException {
            return relay.post(path("status"), token).require(200).json();
        }

        JSONObject start(boolean canControl) throws IOException, JSONException {
            return relay.post(path("start"), token, json("{\"canControl\":" + canControl + "}"),
                    "application/json", 0, 2_048).require(200).json();
        }

        void publish(byte[] jpeg, int sequence) throws IOException {
            relay.post(path("host"), token, jpeg, "image/jpeg", 0, 0, sequence, false).require(204);
        }

        byte[] receive(int previous, boolean parallel) throws IOException {
            return relay.post(path("view"), token, EMPTY, null, previous,
                    MAX_FRAME + 4, 0, parallel).require(200, 204).data();
        }

        JSONObject input() throws IOException, JSONException {
            Response result = relay.post(path("input"), token).require(200, 204);
            return result.status() == 200 ? result.json() : null;
        }

        void gesture(String command) throws IOException {
            relay.post(path("gesture"), token, json(command), "application/json", 0, 0).require(204);
        }

        void close() {
            try { relay.post(path("close"), token); } catch (IOException ignored) { /* lease expires */ }
        }
    }

    record Response(int status, byte[] data) {
        JSONObject json() throws JSONException {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        }
        boolean gone() { return status == 404 || status == 410; }
        Response require(int... accepted) throws IOException {
            for (int result : accepted) if (status == result) return this;
            if (gone()) throw new Ended();
            throw new IOException("HTTP " + status);
        }
    }

    private static final class Ended extends IOException { }
    private static final byte[] EMPTY = new byte[0];
    private static byte[] json(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    Grant create() throws IOException, JSONException { return grant("/v4/create", null, 201); }
    Grant join(String code) throws IOException, JSONException { return grant("/v4/join", code, 200); }

    private Grant grant(String path, String code, int expected) throws IOException, JSONException {
        Response result = post(path, code);
        if (result.status != expected) {
            throw new IOException(result.gone()
                    ? code == null ? "中继版本过旧，请更新并重启电脑中继" : "邀请码无效，请确认中继和两台手机均已更新"
                    : "中继返回 HTTP " + result.status);
        }
        JSONObject json = result.json();
        String id = json.getString("id"), key = json.getString("token"), invite = json.optString("invite");
        if (!ID.matcher(id).matches() || !KEY.matcher(key).matches() ||
                (code == null && !KEY.matcher(invite).matches())) throw new IOException("中继回复无效");
        return new Grant(this, id, key, invite);
    }

    private Response post(String path, String token) throws IOException {
        return post(path, token, EMPTY, null, 0, 2_048);
    }

    private Response post(String path, String token, byte[] request, String contentType,
                          int previous, int responseLimit) throws IOException {
        return post(path, token, request, contentType, previous, responseLimit, 0, false);
    }

    private Response post(String path, String token, byte[] request, String contentType, int previous,
                          int responseLimit, int captureSeq, boolean parallel) throws IOException {
        Request.Builder post = new Request.Builder().url(origin + path)
                .post(RequestBody.create(request, contentType == null ? null : MediaType.get(contentType)));
        if (token != null) post.header("Authorization", "Bearer " + token);
        if ("/v4/join".equals(path)) post.header("X-View-Jpeg-Edge", Integer.toString(FrameQuality.VIEW_EDGE));
        if ("/v4/join".equals(path) || "/v4/create".equals(path)) post.header("X-Stream-Recovery", "1").header("X-Voice", "1");
        if (previous > 0) post.header("X-Last-Frame", Integer.toString(previous));
        if (captureSeq > 0) post.header("X-Capture-Seq", Integer.toString(captureSeq));
        if (parallel) post.header("X-Frame-Pipeline", "1");
        try (okhttp3.Response response = HTTP.newCall(post.build()).execute()) {
            int status = response.code();
            if ((path.endsWith("/host") || path.endsWith("/view")) && status >= 200 && status < 300 &&
                    dataProtocolLogged.compareAndSet(false, true)) {
                Log.i(LOG, "https protocol=" + response.protocol());
            }
            byte[] bytes = EMPTY;
            if ((status == 200 || status == 201) && response.body() != null) {
                long length = response.body().contentLength();
                if (length > responseLimit) throw new IOException("中继回复过大");
                if (length >= 0) {
                    bytes = new byte[(int) length];
                    try (InputStream in = response.body().byteStream()) {
                        for (int pos = 0; pos < bytes.length; ) {
                            int count = in.read(bytes, pos, bytes.length - pos);
                            if (count < 0) throw new IOException("中继回复不完整");
                            pos += count;
                        }
                    }
                } else {
                    try (InputStream in = response.body().byteStream();
                         ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                        byte[] chunk = new byte[8_192];
                        for (int count; (count = in.read(chunk)) != -1; ) {
                            if (buffer.size() + count > responseLimit) throw new IOException("中继回复过大");
                            buffer.write(chunk, 0, count);
                        }
                        bytes = buffer.toByteArray();
                    }
                }
            }
            return new Response(status, bytes);
        }
    }

    // One request at a time; short network interruptions do not discard an invitation.
    static final class Poll implements AutoCloseable {
        interface Tick { int run() throws IOException, JSONException; }
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        private final Tick tick;
        private final Consumer<String> end;
        private final boolean decidesSession;
        private long lastSuccess = SystemClock.elapsedRealtime();

        Poll(Tick tick, Consumer<String> end) { this(tick, end, true); }

        Poll(Tick tick, Consumer<String> end, boolean decidesSession) {
            this.tick = tick;
            this.end = end;
            this.decidesSession = decidesSession;
            schedule(0);
        }

        private void schedule(int delay) {
            try { executor.schedule(this::run, delay, TimeUnit.MILLISECONDS); }
            catch (RejectedExecutionException ignored) { /* session ended */ }
        }

        private void run() {
            try {
                int delay = tick.run();
                lastSuccess = SystemClock.elapsedRealtime();
                schedule(delay);
            } catch (Ended expired) {
                if (decidesSession) HostSession.MAIN.post(() -> end.accept("会话已结束或邀请码已过期"));
                else schedule(650);
            } catch (IOException | JSONException temporary) {
                if (decidesSession && SystemClock.elapsedRealtime() - lastSuccess >= 16_000) {
                    Log.i(LOG, "status_timeout cause=" + temporary.getClass().getSimpleName());
                    HostSession.MAIN.post(() -> end.accept("与中继的连接已中断，请检查网络和中继服务"));
                } else schedule(650);
            }
        }

        @Override public void close() { executor.shutdownNow(); }
    }

    // Each worker handles one request; beyond that only the newest unsent item waits.
    static final class Latest<T> implements AutoCloseable {
        private final ExecutorService executor;
        private final int limit;
        private final Consumer<T> send;
        private T slot;
        private int active;

        Latest(Consumer<T> send) { this(1, send); }

        Latest(int limit, Consumer<T> send) {
            this.limit = limit;
            this.send = send;
            executor = Executors.newFixedThreadPool(limit);
        }

        synchronized boolean offer(T value) {
            if (executor.isShutdown()) return false;
            if (active < limit) {
                active++;
                executor.execute(() -> drain(value));
                return false;
            }
            boolean dropped = slot != null;
            slot = value;
            return dropped;
        }

        private void drain(T first) {
            T value = first;
            try {
                while (!executor.isShutdown()) {
                    send.accept(value);
                    synchronized (this) {
                        value = slot;
                        slot = null;
                        if (value == null) return;
                    }
                }
            } finally {
                synchronized (this) {
                    active--;
                    if (slot != null && !executor.isShutdown()) {
                        T waiting = slot;
                        slot = null;
                        offer(waiting);
                    }
                }
            }
        }

        @Override public synchronized void close() {
            executor.shutdownNow();
            slot = null;
        }
    }
}
