package local.phoneassist.voice;

import android.content.Context;
import android.media.MediaRecorder;
import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.*;
import org.webrtc.audio.JavaAudioDeviceModule;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

// Native calls, including teardown, never run on the capture, UI or WebRTC callback threads.
final class WebRtcClient implements PeerConnection.Observer {
    private static final ExecutorService RTC = Executors.newSingleThreadExecutor(r -> new Thread(r, "voice-rtc"));
    private static boolean initialized;
    private final Consumer<JSONObject> signal;
    private final Consumer<String> event;
    private final List<IceCandidate> pending = new ArrayList<>();
    private PeerConnectionFactory factory;
    private JavaAudioDeviceModule module;
    private PeerConnection pc;
    private AudioSource source;
    private AudioTrack track;
    private boolean remoteSet;
    private volatile boolean closed;

    WebRtcClient(Consumer<JSONObject> signal, Consumer<String> event) {
        this.signal = signal;
        this.event = event;
    }
    private interface Task { void run() throws Exception; }
    private void run(Task task) {
        RTC.execute(() -> {
            if (closed) return;
            try { task.run(); } catch (Exception | LinkageError e) { event.accept("failed"); }
        });
    }
    void start(Context context, JSONObject config, boolean caller, boolean muted) {
        run(() -> {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
                        .setEnableInternalTracer(false).createInitializationOptions());
                initialized = true;
            }
            module = JavaAudioDeviceModule.builder(context).setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setUseStereoInput(false).setUseStereoOutput(false)
                    .setAudioRecordErrorCallback(new JavaAudioDeviceModule.AudioRecordErrorCallback() {
                        public void onWebRtcAudioRecordInitError(String s) { event.accept("failed"); }
                        public void onWebRtcAudioRecordStartError(JavaAudioDeviceModule.AudioRecordStartErrorCode c, String s) { event.accept("failed"); }
                        public void onWebRtcAudioRecordError(String s) { event.accept("failed"); }
                    }).createAudioDeviceModule();
            factory = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory();
            List<PeerConnection.IceServer> servers = new ArrayList<>();
            JSONArray ice = config.getJSONArray("ice");
            for (int i = 0; i < ice.length(); i++) {
                JSONObject item = ice.getJSONObject(i);
                servers.add(PeerConnection.IceServer.builder(item.getString("url"))
                        .setUsername(item.optString("username")).setPassword(item.optString("password")).createIceServer());
            }
            var settings = new PeerConnection.RTCConfiguration(servers);
            settings.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            if (config.optBoolean("relayOnly")) settings.iceTransportsType = PeerConnection.IceTransportsType.RELAY;
            pc = factory.createPeerConnection(settings, this);
            if (closed || pc == null) { event.accept("failed"); return; }
            MediaConstraints constraints = new MediaConstraints();
            for (String key : List.of("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl"))
                constraints.optional.add(new MediaConstraints.KeyValuePair(key, "true"));
            source = factory.createAudioSource(constraints);
            track = factory.createAudioTrack("microphone", source);
            module.setMicrophoneMute(muted);
            track.setEnabled(!muted);
            var sender = pc.addTrack(track, List.of("voice"));
            var params = sender.getParameters();
            for (var encoding : params.encodings) encoding.maxBitrateBps = 24000;
            sender.setParameters(params);
            if (caller) pc.createOffer(new Description(), new MediaConstraints());
        });
    }
    void receive(JSONObject msg) {
        run(() -> {
            String type = msg.getString("type");
            if (type.equals("ice")) {
                var candidate = new IceCandidate(msg.getString("mid"), 0, msg.getString("candidate"));
                if (remoteSet) pc.addIceCandidate(candidate);
                else pending.add(candidate);
                return;
            }
            var description = new SessionDescription(SessionDescription.Type.fromCanonicalForm(type), msg.getString("sdp"));
            pc.setRemoteDescription(new Description() {
                @Override public void onSetSuccess() {
                    run(() -> {
                        remoteSet = true;
                        for (var candidate : pending) pc.addIceCandidate(candidate);
                        pending.clear();
                        if (type.equals("offer")) pc.createAnswer(new Description(), new MediaConstraints());
                    });
                }
            }, description);
        });
    }
    private class Description implements SdpObserver {
        public void onCreateSuccess(SessionDescription sdp) {
            run(() -> pc.setLocalDescription(new Description() {
                @Override public void onSetSuccess() {
                    run(() -> signal.accept(new JSONObject().put("type", sdp.type.canonicalForm()).put("sdp", sdp.description)));
                }
            }, sdp));
        }
        public void onSetSuccess() { }
        public void onCreateFailure(String s) { event.accept("failed"); }
        public void onSetFailure(String s) { event.accept("failed"); }
    }
    public void onIceCandidate(IceCandidate c) {
        run(() -> signal.accept(new JSONObject().put("type", "ice").put("mid", c.sdpMid)
                .put("index", c.sdpMLineIndex).put("candidate", c.sdp)));
    }
    public void onConnectionChange(PeerConnection.PeerConnectionState state) {
        switch (state) {
            case CONNECTED -> event.accept("connected");
            case DISCONNECTED -> event.accept("disconnected");
            case FAILED, CLOSED -> event.accept("disconnected");
            default -> { }
        }
    }
    public void onSignalingChange(PeerConnection.SignalingState s) { }
    public void onIceConnectionChange(PeerConnection.IceConnectionState s) { }
    public void onIceConnectionReceivingChange(boolean b) { }
    public void onIceGatheringChange(PeerConnection.IceGatheringState s) { }
    public void onIceCandidatesRemoved(IceCandidate[] c) { }
    public void onAddStream(MediaStream s) { }
    public void onRemoveStream(MediaStream s) { }
    public void onDataChannel(DataChannel c) { }
    public void onRenegotiationNeeded() { }
    private final VoiceStats stats = new VoiceStats();
    void sample(Consumer<String> result) {
        RTC.execute(() -> {
            if (closed || pc == null) return;
            try {
                pc.getStats(report -> {
                    try { if (!closed) result.accept(stats.describe(report.getStatsMap())); }
                    catch (RuntimeException ignored) { /* A missing counter must never terminate voice. */ }
                });
            } catch (RuntimeException ignored) { }
        });
    }
    void mute(boolean muted) { run(() -> { module.setMicrophoneMute(muted); track.setEnabled(!muted); }); }
    private static void release(Runnable action) {
        try { action.run(); } catch (RuntimeException | LinkageError ignored) { }
    }
    void close() {
        closed = true;
        RTC.execute(() -> {
            if (module != null) release(() -> module.setMicrophoneMute(true));
            if (pc != null) release(pc::dispose);
            if (track != null) release(track::dispose);
            if (source != null) release(source::dispose);
            if (factory != null) release(factory::dispose);
            if (module != null) release(module::release);
        });
    }
}
