package local.phoneassist.voice;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import local.phoneassist.MainActivity;
import local.phoneassist.R;
import org.json.JSONObject;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.*;

/** All call transitions run on the main looper. Never owns or closes a screen session. */
public final class VoiceManager {
    public enum State { IDLE, INCOMING, RINGING, CONNECTING, ACTIVE, INTERRUPTED }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder().followRedirects(false)
            .pingInterval(12, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS).build();
    static VoiceManager current;
    private final Context context;
    private final Request request;
    private WebSocket socket;
    private WebRtcClient rtc;
    private VoiceService service;
    private String id = "";
    String generation;
    private boolean closed, caller, ready, muted;
    private State state = State.IDLE;
    private String notice = "", quality = "";
    private int round, attempts;
    private boolean recover, resuming;
    private final Runnable restart = this::requestRestart;
    private final Runnable sample = this::sampleStats;
    public Runnable statsObserver;
    public String quality() { return quality; }
    public boolean speaker() { return service != null && service.speaker(); }
    public void toggleRoute() {
        if (service == null) return;
        if (!service.toggleRoute()) android.widget.Toast.makeText(context, "当前设备不支持此音频输出", android.widget.Toast.LENGTH_SHORT).show();
        MAIN.postDelayed(this::changed, 350);
    }
    private void sampleStats() {
        if (state != State.ACTIVE || rtc == null) return;
        WebRtcClient source = rtc;
        source.sample(value -> MAIN.post(() -> {
            if (source != rtc || state != State.ACTIVE) return;
            quality = value;
            if (statsObserver != null) statsObserver.run();
        }));
        MAIN.postDelayed(sample, 2000);
    }
    private long connectedAt;
    public Runnable observer;
    private final Runnable timeout = () -> finish("语音连接超时", true);
    private final Runnable retry = this::connect;

    public VoiceManager(Context context, Request request) {
        this.context = context.getApplicationContext();
        this.request = request;
        connect();
    }
    public State state() { return state; }
    public boolean available() { return ready; }
    public boolean muted() { return muted; }
    public String notice() { return notice; }
    public String callId() { return id; }
    public long connectedAt() { return connectedAt; }
    private void changed() { if (observer != null) observer.run(); }
    private void deadline(int seconds) {
        MAIN.removeCallbacks(timeout);
        if (seconds > 0) MAIN.postDelayed(timeout, seconds * 1000L);
    }
    private void connect() {
        if (closed) return;
        var builder = request.newBuilder().header("X-Voice-Recovery", "1");
        if (resuming) builder.header("X-Resume-Call", id);
        socket = CLIENT.newWebSocket(builder.build(), new WebSocketListener() {
            public void onMessage(WebSocket ws, String text) {
                MAIN.post(() -> {
                    if (socket != ws || closed) return;
                    try { receive(new JSONObject(text)); } catch (Exception | LinkageError e) { lost(ws); }
                });
            }
            public void onFailure(WebSocket ws, Throwable t, Response r) { MAIN.post(() -> lost(ws)); }
            public void onClosing(WebSocket ws, int code, String reason) { MAIN.post(() -> lost(ws)); }
        });
    }
    private void lost(WebSocket ws) {
        if (closed || socket != ws) return;
        socket = null;
        if (ws != null) ws.cancel();
        ready = false;
        if (recover && connectedAt != 0 && attempts < 2 && round < 2) {
            resuming = true;
            interrupted();
            MAIN.removeCallbacks(restart);
            MAIN.postDelayed(retry, ++attempts * 700L);
            return;
        }
        finish("语音暂不可用", false);
        MAIN.postDelayed(retry, 5000);
    }
    private void send(JSONObject message) { send(message, id); }
    private void send(JSONObject message, String call) {
        try {
            if (socket == null || !socket.send(message.put("callId", call).put("round", round).toString())) lost(socket);
        } catch (Exception e) { lost(socket); }
    }
    private void send(String type) {
        try { send(new JSONObject().put("type", type)); } catch (Exception e) { lost(socket); }
    }
    private void receive(JSONObject m) throws Exception {
        String type = m.getString("type"), incoming = m.optString("callId");
        switch (type) {
            case "available" -> {
                ready = m.getBoolean("ready");
                if (!ready && resuming) return;
                if (!ready && state != State.IDLE) finish("对方语音已断开", false);
                else { if (ready) notice = ""; changed(); }
            }
            case "incoming" -> {
                if (state != State.IDLE) {
                    // Simultaneous invitations must never be treated as local consent.
                    send(new JSONObject().put("type", "reject").put("callId", incoming), incoming);
                    return;
                }
                state = State.INCOMING;
                id = incoming;
                notice = "";
                deadline(30);
                notifyInvite();
                changed();
            }
            case "busy" -> { if (state == State.RINGING) finish("对方忙，请重试", false); }
            case "ringing" -> { if (state == State.RINGING) id = incoming; }
            default -> {
                if (id.isEmpty() || !id.equals(incoming)) return;
                switch (type) {
                    case "ended" -> finish(switch (m.optString("reason")) {
                        case "rejected" -> "对方已拒绝";
                        case "timeout" -> "无人接听";
                        default -> "语音已结束";
                    }, false);
                    case "accepted" -> {
                        if (service == null || rtc != null || !(state == State.RINGING || state == State.CONNECTING)) return;
                        state = State.CONNECTING;
                        deadline(15);
                        if (!service.focus()) { finish("无法使用通话音频", true); return; }
                        recover = m.optBoolean("recover");
                        startMedia(m);
                    }
                    case "interrupted" -> {
                        if (recover && rtc != null) { interrupted(); MAIN.removeCallbacks(restart); }
                    }
                    case "restart" -> {
                        int next = m.optInt("round");
                        if (recover && rtc != null && next > round && next <= 2) {
                            interrupted();
                            resuming = false;
                            ready = true;
                            round = next;
                            startMedia(m);
                            if (round < 2) MAIN.postDelayed(restart, 3800);
                        }
                    }
                    case "ice", "offer", "answer" -> {
                        if (rtc != null && m.optInt("round") == round) rtc.receive(m);
                    }
                }
            }
        }
    }
    private void startMedia(JSONObject config) {
        MAIN.removeCallbacks(restart);
        if (rtc != null) rtc.close();
        quality = "";
        String key = generation;
        int epoch = round;
        rtc = new WebRtcClient(data -> MAIN.post(() -> {
            if (key.equals(generation) && epoch == round && !resuming) send(data);
        }), event -> MAIN.post(() -> {
            if (key.equals(generation) && epoch == round && !resuming) onRtc(event);
        }));
        rtc.start(context, config, caller, muted);
        changed();
    }
    private void interrupted() {
        if (state == State.INTERRUPTED) return;
        state = State.INTERRUPTED;
        deadline(10);
        MAIN.removeCallbacks(sample);
        changed();
    }
    private void requestRestart() {
        if (state == State.INTERRUPTED && socket != null && !resuming && round < 2) send("restart");
    }
    private void onRtc(String event) {
        switch (event) {
            case "connected" -> {
                MAIN.removeCallbacks(restart);
                MAIN.removeCallbacks(sample);
                deadline(0);
                state = State.ACTIVE;
                MAIN.postDelayed(sample, 1000);
                if (connectedAt == 0) connectedAt = SystemClock.elapsedRealtime();
                service.refresh();
                changed();
            }
            case "disconnected" -> {
                if (state == State.ACTIVE) {
                    interrupted();
                    if (recover) MAIN.postDelayed(restart, 1300);
                }
            }
            default -> finish("语音连接失败", true);
        }
    }
    public void begin(Activity activity, String expected) {
        if (closed || !ready || !id.equals(expected) || !activity.hasWindowFocus() ||
                (state != State.IDLE && state != State.INCOMING) || current != null) return;
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            denied(); return;
        }
        caller = state == State.IDLE;
        state = caller ? State.RINGING : State.CONNECTING;
        generation = UUID.randomUUID().toString();
        current = this;
        notice = "";
        dismissInvite();
        deadline(caller ? 30 : 15);
        changed();
        try { activity.startForegroundService(VoiceService.intent(context, generation, "start")); }
        catch (RuntimeException e) { finish("无法启动麦克风", true); }
    }
    void started(VoiceService value) {
        service = value;
        send(caller ? "invite" : "accept");
    }
    public void denied() { finish("未授权麦克风", true); }
    public void hangup() { finish("语音已结束", true); }
    public void toggleMute() {
        if (rtc == null) return;
        muted = !muted;
        rtc.mute(muted);
        service.refresh();
        changed();
    }
    private void finish(String reason, boolean tellPeer) {
        deadline(0);
        MAIN.removeCallbacks(sample);
        MAIN.removeCallbacks(restart);
        boolean reconnectIdle = resuming && !closed;
        recover = resuming = false;
        quality = "";
        dismissInvite();
        String oldId = id;
        State previous = state;
        state = State.IDLE;
        if (current == this) current = null;
        generation = null;
        if (rtc != null) { rtc.close(); rtc = null; }
        if (service != null) { service.release(); service = null; }
        if (tellPeer && !oldId.isEmpty() && socket != null) send(previous == State.INCOMING ? "reject" : "hangup");
        else if (tellPeer && previous == State.RINGING && !closed && socket != null) lost(socket);
        if (reconnectIdle) {
            MAIN.removeCallbacks(retry);
            if (socket != null) socket.close(1000, null);
            socket = null;
            ready = false;
            MAIN.postDelayed(retry, 1500);
        }
        round = attempts = 0;
        id = "";
        connectedAt = 0;
        muted = false;
        notice = reason;
        changed();
    }
    public void close() {
        closed = true;
        observer = statsObserver = null;
        MAIN.removeCallbacks(retry);
        finish("", false);
        if (socket != null) socket.cancel();
        socket = null;
    }
    private void dismissInvite() { context.getSystemService(NotificationManager.class).cancel(43); }
    private void notifyInvite() {
        try {
            var manager = context.getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel("invite", "语音邀请", NotificationManager.IMPORTANCE_HIGH));
            Intent open = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            manager.notify(43, new Notification.Builder(context, "invite").setSmallIcon(R.drawable.ic_sharing)
                    .setContentTitle("对方邀请你语音通话").setContentText("打开手机协助，在本机确认接听")
                    .setTimeoutAfter(30000).setContentIntent(PendingIntent.getActivity(context, 43, open, PendingIntent.FLAG_IMMUTABLE)).build());
        } catch (RuntimeException ignored) { /* The in-app invitation is still available. */ }
    }
}
