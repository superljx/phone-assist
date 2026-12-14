package local.phoneassist;

import local.phoneassist.voice.VoiceManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

// Session transitions and gesture dispatch always run on the main thread.
final class HostSession {
    enum Phase { INVITE, REQUESTED, CONSENT, STARTING, SHARING, ENDED }

    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static HostSession active;
    static Runnable observer;
    static String notice = "";
    static void changed() { if (observer != null) observer.run(); }
    static void closeLater(Relay.Grant g) { new Thread(g::close, "relay-close").start(); }

    final Relay.Grant grant;
    private final Relay.Poll poll;
    private Relay.Poll input;
    private record Upload(int seq, byte[] data) { }
    private volatile Relay.Latest<Upload> upload;
    private final Stream.Probe stream;
    private final AtomicInteger acknowledged = new AtomicInteger();
    private final AtomicInteger pressure = new AtomicInteger();
    private volatile long uploadAfter;
    private int httpLanes = 1;
    private int window = Stream.WINDOW;
    private int jpegEdge = FrameQuality.LEGACY_EDGE;
    private int sent; // image thread only
    private volatile boolean approved;
    private volatile String transport = "";
    private volatile boolean ended;
    Phase phase = Phase.INVITE;
    CaptureService capture;
    VoiceManager voice;
    boolean protectingMic;
    boolean canTap;

    HostSession(Relay.Grant grant) {
        this.grant = grant;
        active = this;
        stream = new Stream.Probe(grant, "host", () -> "ws".equals(transport),
                HostSession::changed, new WebSocketListener() {
            @Override public void onMessage(WebSocket ws, String text) {
                if (ended) return;
                try {
                    JSONObject message = new JSONObject(text);
                    String type = message.getString("type");
                    if ("ack".equals(type)) {
                        acknowledged.accumulateAndGet(message.getInt("seq"), Math::max);
                        if (message.optBoolean("congested")) pressure.incrementAndGet();
                    } else if ("state".equals(type)) MAIN.post(() -> handleState(message));
                    else if ("tap".equals(type) || "swipe".equals(type)) {
                        long arrived = SystemClock.elapsedRealtime();
                        MAIN.post(() -> handleGesture(message, arrived));
                    }
                } catch (JSONException ignored) { /* ignore a malformed relay message */ }
            }
        });
        poll = new Relay.Poll(this::poll, this::end);
    }

    private int poll() throws IOException, JSONException {
        JSONObject state = approved && transport.isEmpty() ? grant.start(canTap) : grant.state();
        MAIN.post(() -> handleState(state));
        return switch (state.optString("state")) {
            case "negotiating" -> 150;
            case "sharing" -> 2_000;
            default -> 500;
        };
    }

    private void publish(Upload frame) {
        if (ended || SystemClock.elapsedRealtime() < uploadAfter) return;
        try { grant.publish(frame.data(), frame.seq()); }
        catch (IOException ignored) {
            uploadAfter = SystemClock.elapsedRealtime() + 250;
            pressure.incrementAndGet();
        }
    }

    private int fetchInput() throws IOException, JSONException {
        JSONObject message = grant.input();
        long arrived = SystemClock.elapsedRealtime();
        if (message != null) MAIN.post(() -> handleGesture(message, arrived));
        return 0; // server waits for input when there is none
    }

    void startingCapture(boolean allowTap) {
        canTap = allowTap;
        phase = Phase.STARTING;
        changed();
    }

    void geometryReady() {
        if (!ended && phase == Phase.STARTING && !approved) {
            approved = true;
            changed();
        }
    }

    boolean canNegotiate() { return approved; }

    private void handleState(JSONObject state) {
        if (active != this || ended) return;
        String remote = state.optString("state");
        if ("requested".equals(remote) && phase == Phase.INVITE) {
            jpegEdge = state.optInt("viewerJpegEdge", FrameQuality.LEGACY_EDGE);
            phase = Phase.REQUESTED;
            stream.start();
            changed();
        } else if ("sharing".equals(remote) && approved) {
            String mode = state.optString("transport");
            boolean fallback = "ws".equals(transport) && "http".equals(mode);
            if ((!fallback && phase != Phase.STARTING) || (!"http".equals(mode) && !"ws".equals(mode))) return;
            phase = Phase.SHARING;
            if (!fallback && state.optBoolean("voice") && capture != null)
                voice = new VoiceManager(capture, grant.voice());
            window = Math.max(1, Math.min(16, state.optInt("streamWindow", Stream.WINDOW)));
            httpLanes = Math.max(1, Math.min(Relay.FRAME_PIPELINE, state.optInt("framePipeline", 1)));
            if ("http".equals(mode)) upload = new Relay.Latest<>(httpLanes, this::publish);
            transport = mode;
            stream.selected(mode);
            if (usesHttp() && canTap) input = new Relay.Poll(this::fetchInput, this::end, false);
            changed();
        }
    }

    private void handleGesture(JSONObject message, long arrived) {
        if (active == this && !ended && phase == Phase.SHARING && canTap && capture != null &&
                SystemClock.elapsedRealtime() - arrived < 350) {
            String type = message.optString("type");
            double x = message.optDouble("x"), y = message.optDouble("y");
            if ("tap".equals(type)) capture.dispatch(x, y, x, y, 60, false);
            else if ("swipe".equals(type)) {
                capture.dispatch(x, y, message.optDouble("endX"), message.optDouble("endY"),
                        message.optInt("durationMs"), true);
            }
        }
    }

    boolean streaming() { return !ended && !transport.isEmpty(); }
    int takePressure() { return pressure.getAndSet(0); }
    int viewerJpegEdge() { return jpegEdge; }

    boolean canEncode() {
        if (ended) return false;
        if (usesHttp()) return SystemClock.elapsedRealtime() >= uploadAfter;
        WebSocket ws = stream.socket();
        return "ws".equals(transport) && ws != null && sent - acknowledged.get() < window
                && ws.queueSize() < FrameQuality.MAX_FRAME_BYTES;
    }

    boolean usesHttp() { return "http".equals(transport); }
    boolean usesParallelHttp() { return usesHttp() && httpLanes > 1; }

    void frame(byte[] jpeg) {
        if (!canEncode()) {
            if (!ended) pressure.incrementAndGet();
            return;
        }
        if (usesHttp()) {
            if (upload.offer(new Upload(httpLanes > 1 ? ++sent : 0, jpeg))) pressure.incrementAndGet();
            return;
        }
        WebSocket ws = stream.socket();
        if (ws == null) return;
        byte[] packet = ByteBuffer.allocate(jpeg.length + 4).putInt(++sent).put(jpeg).array();
        if (!ws.send(ByteString.of(packet))) MAIN.post(() -> stream.writeFailed(ws));
    }

    void end(String reason) {
        if (ended) return;
        ended = true;
        Log.i(Relay.LOG, "end role=host mode=" + transport + " reason=" + reason);
        phase = Phase.ENDED;
        if (active == this) active = null;
        notice = reason;
        if (voice != null) voice.close();
        if (capture != null) capture.endCapture();
        poll.close();
        if (upload != null) upload.close();
        if (input != null) input.close();
        stream.stop();
        changed();
        closeLater(grant);
    }
}
