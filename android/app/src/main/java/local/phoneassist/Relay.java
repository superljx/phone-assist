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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

final class Relay {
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

        void publish(byte[] jpeg) throws IOException {
            relay.post(path("host"), token, jpeg, "image/jpeg", 0, 0).require(204);
        }

        byte[] receive(int previous) throws IOException {
            return relay.post(path("view"), token, EMPTY,
                    null, previous, MAX_FRAME + 4).require(200, 204).data();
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
        Request.Builder post = new Request.Builder().url(origin + path)
                .post(RequestBody.create(request, contentType == null ? null : MediaType.get(contentType)));
        if (token != null) post.header("Authorization", "Bearer " + token);
        if (previous > 0) post.header("X-Last-Frame", Integer.toString(previous));
        try (okhttp3.Response response = HTTP.newCall(post.build()).execute()) {
            int status = response.code();
            if ((path.endsWith("/host") || path.endsWith("/view")) && status >= 200 && status < 300 &&
                    dataProtocolLogged.compareAndSet(false, true)) {
                Log.i(LOG, "https protocol=" + response.protocol());
            }
            byte[] bytes = EMPTY;
            if ((status == 200 || status == 201) && response.body() != null) {
                try (InputStream in = response.body().byteStream();
                     ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[8_192];
                    for (int count; (count = in.read(chunk)) != -1; ) {
                        if (buffer.size() + count > responseLimit) {
                            throw new IOException("中继回复过大");
                        }
                        buffer.write(chunk, 0, count);
                    }
                    bytes = buffer.toByteArray();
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
        private long lastSuccess = SystemClock.elapsedRealtime();

        Poll(Tick tick, Consumer<String> end) {
            this.tick = tick;
            this.end = end;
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
                HostSession.MAIN.post(() -> end.accept("会话已结束或邀请码已过期"));
            } catch (IOException | JSONException temporary) {
                if (SystemClock.elapsedRealtime() - lastSuccess >= 8_000) {
                    HostSession.MAIN.post(() -> end.accept("与中继的连接已中断，请检查电脑端中继和隧道"));
                } else schedule(650);
            }
        }

        @Override public void close() { executor.shutdownNow(); }
    }

    // A slow upload or input request may retain just one newer item.
    static final class Latest<T> implements AutoCloseable {
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final AtomicReference<T> slot = new AtomicReference<>();
        private final AtomicBoolean running = new AtomicBoolean();
        private final Consumer<T> send;

        Latest(Consumer<T> send) { this.send = send; }

        void offer(T value) {
            if (executor.isShutdown()) return;
            slot.set(value);
            schedule();
        }

        private void schedule() {
            if (executor.isShutdown() || !running.compareAndSet(false, true)) return;
            try { executor.execute(this::drain); }
            catch (RejectedExecutionException ignored) { /* session ended */ }
        }

        private void drain() {
            try {
                for (T value; !executor.isShutdown() && (value = slot.getAndSet(null)) != null; ) send.accept(value);
            } finally {
                running.set(false);
                if (slot.get() != null) schedule();
            }
        }

        @Override public void close() {
            executor.shutdownNow();
            slot.set(null);
        }
    }
}
