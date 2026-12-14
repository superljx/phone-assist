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
    private String notice = "";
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
        socket = CLIENT.newWebSocket(request, new WebSocketListener() {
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
        finish("语音暂不可用", false);
        MAIN.postDelayed(retry, 5000);
    }
    private void send(JSONObject message) { send(message, id); }
    private void send(JSONObject message, String call) {
        try {
            if (socket == null || !socket.send(message.put("callId", call).toString())) lost(socket);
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
                        String key = generation;
                        rtc = new WebRtcClient(data -> MAIN.post(() -> { if (key.equals(generation)) send(data); }),
                                event -> MAIN.post(() -> { if (key.equals(generation)) onRtc(event); }));
                        rtc.start(context, m, caller);
                        changed();
                    }
                    case "ice", "offer", "answer" -> { if (rtc != null) rtc.receive(m); }
                }
            }
        }
    }
    private void onRtc(String event) {
        switch (event) {
            case "connected" -> {
                deadline(0);
                state = State.ACTIVE;
                if (connectedAt == 0) connectedAt = SystemClock.elapsedRealtime();
                service.refresh();
                changed();
            }
            case "disconnected" -> {
                if (state == State.ACTIVE) { state = State.INTERRUPTED; deadline(10); changed(); }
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
        dismissInvite();
        String oldId = id;
        State previous = state;
        state = State.IDLE;
        if (current == this) current = null;
        generation = null;
        if (rtc != null) { rtc.close(); rtc = null; }
        if (service != null) { service.release(); service = null; }
        if (tellPeer && !oldId.isEmpty()) send(previous == State.INCOMING ? "reject" : "hangup");
        else if (tellPeer && previous == State.RINGING && !closed && socket != null) lost(socket);
        id = "";
        connectedAt = 0;
        muted = false;
        notice = reason;
        changed();
    }
    public void close() {
        closed = true;
        observer = null;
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
