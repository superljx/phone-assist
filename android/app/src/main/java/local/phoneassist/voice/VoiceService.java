package local.phoneassist.voice;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.net.Uri;
import android.os.IBinder;
import local.phoneassist.MainActivity;
import local.phoneassist.R;

public final class VoiceService extends Service {
    private VoiceManager owner;
    private AudioFocusRequest request;
    private AudioManager audio;
    private int priorMode;

    static Intent intent(Context context, String key, String action) {
        return new Intent(context, VoiceService.class).setAction(action)
                .setData(Uri.parse("phoneassist://voice/" + key));
    }
    private PendingIntent action(String name) {
        return PendingIntent.getService(this, 42, intent(this, owner.generation, name), PendingIntent.FLAG_IMMUTABLE);
    }
    private Notification notification() {
        var open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        var builder = new Notification.Builder(this, "voice").setSmallIcon(R.drawable.ic_sharing)
                .setContentTitle(owner.connectedAt() == 0 ? "正在连接语音" : owner.muted() ? "语音通话 · 已静音" : "语音通话中")
                .setContentText("点击返回手机协助").setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 42, open, PendingIntent.FLAG_IMMUTABLE))
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        // Only mute from the notification. Unmuting needs the protected local screen.
        if (owner.connectedAt() != 0 && !owner.muted()) builder.addAction(new Notification.Action.Builder(null, "静音", action("mute")).build());
        return builder.addAction(new Notification.Action.Builder(null, "挂断语音", action("end")).build()).build();
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        var session = VoiceManager.current;
        if (session == null || intent == null || intent.getData() == null ||
                !intent.getData().getLastPathSegment().equals(session.generation)) {
            if (owner == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if ("start".equals(intent.getAction())) {
            owner = session;
            try {
                getSystemService(NotificationManager.class).createNotificationChannel(
                        new NotificationChannel("voice", "语音通话", NotificationManager.IMPORTANCE_LOW));
                startForeground(42, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                owner.started(this);
            } catch (RuntimeException e) { session.hangup(); release(); }
        } else if (owner == session) {
            if ("end".equals(intent.getAction())) owner.hangup();
            else if ("mute".equals(intent.getAction()) && !owner.muted()) owner.toggleMute();
        }
        return START_NOT_STICKY;
    }
    void refresh() {
        try { getSystemService(NotificationManager.class).notify(42, notification()); }
        catch (RuntimeException ignored) { }
    }
    boolean focus() {
        audio = getSystemService(AudioManager.class);
        priorMode = audio.getMode();
        var call = owner;
        request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS && owner == call) call.hangup();
                }).build();
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false;
        audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        return true;
    }
    private boolean routed;
    boolean speaker() {
        if (audio == null) return false;
        try {
            var device = audio.getCommunicationDevice();
            return device != null && device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        } catch (RuntimeException ignored) { return false; }
    }
    boolean toggleRoute() {
        if (audio == null) return false;
        try {
            int target = speaker() ? AudioDeviceInfo.TYPE_BUILTIN_EARPIECE : AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
            for (var device : audio.getAvailableCommunicationDevices()) {
                if (device.getType() == target && audio.setCommunicationDevice(device)) {
                    routed = true;
                    return true;
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }
    void release() {
        owner = null;
        if (audio != null) {
            if (routed) {
                try { audio.clearCommunicationDevice(); } catch (RuntimeException ignored) { }
                routed = false;
            }
            try { audio.abandonAudioFocusRequest(request); } catch (RuntimeException ignored) { }
            try { audio.setMode(priorMode); } catch (RuntimeException ignored) { }
            audio = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }
    @Override public void onDestroy() {
        if (owner != null) owner.hangup();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i) { return null; }
}
