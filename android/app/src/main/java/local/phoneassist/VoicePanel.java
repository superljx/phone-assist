package local.phoneassist;

import android.os.SystemClock;
import android.widget.Button;
import android.widget.Chronometer;
import android.widget.LinearLayout;
import local.phoneassist.voice.VoiceManager;
import static local.phoneassist.AssistUi.Action.*;

/** Updates only the call controls; keep the same preview and decoder throughout a call. */
final class VoicePanel {
    final VoiceManager voice;
    private final MainActivity activity;
    private final AssistUi ui;
    private final LinearLayout panel;
    private final boolean dark;
    private final long safeAfter;

    VoicePanel(MainActivity activity, AssistUi ui, LinearLayout parent, VoiceManager voice, boolean dark) {
        this.voice = voice;
        this.activity = activity;
        this.ui = ui;
        this.dark = dark;
        panel = ui.column();
        parent.addView(panel, -1, -2);
        voice.observer = this::refresh;
        // A previously dispatched remote swipe may still be finishing as the host returns.
        safeAfter = SystemClock.elapsedRealtime() + (dark ? 0 : 850);
    }
    void detach() { voice.observer = voice.statsObserver = null; }
    private void action(LinearLayout row, String text, AssistUi.Action style, Runnable task) {
        Button button = ui.button(row, text, style, task);
        var params = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 1) params.setMarginStart(ui.dp(8));
        button.setLayoutParams(params);
        button.setTextSize(14);
        button.setFilterTouchesWhenObscured(true);
        ui.pad(button, 4, 6);
    }
    private void start() {
        if (SystemClock.elapsedRealtime() >= safeAfter) activity.requestVoice(voice);
    }
    void refresh() {
        voice.statsObserver = null;
        panel.removeAllViews();
        int color = dark ? AssistUi.MINT : AssistUi.FOREST;
        var stop = dark ? STOP_DARK : STOP;
        String label = switch (voice.state()) {
            case IDLE -> voice.notice();
            case INCOMING -> "对方邀请你语音通话 · 接听后双方可通过麦克风交流";
            case RINGING -> "等待对方接听…";
            case CONNECTING -> "正在连接语音…";
            case INTERRUPTED -> "语音连接中断，正在恢复…";
            case ACTIVE -> "";
        };
        if (!label.isEmpty()) ui.text(panel, label, 14, color);
        if (voice.state() == VoiceManager.State.ACTIVE) {
            var clock = new Chronometer(activity);
            clock.setBase(voice.connectedAt());
            clock.setFormat(voice.muted() ? "麦克风已静音   %s" : "语音通话中   %s");
            clock.setTextColor(color);
            panel.addView(clock);
            clock.start();
            var stats = ui.text(panel, voice.quality(), 12, color);
            voice.statsObserver = () -> stats.setText(voice.quality());
        }
        var row = new LinearLayout(activity);
        panel.addView(row, -1, -2);
        switch (voice.state()) {
            case IDLE -> { if (voice.available()) action(row, "发起语音", SECONDARY, this::start); }
            case INCOMING -> {
                action(row, "拒绝", stop, voice::hangup);
                action(row, "接听", PRIMARY, this::start);
            }
            case RINGING, CONNECTING -> action(row, "取消语音", stop, voice::hangup);
            case ACTIVE, INTERRUPTED -> {
                action(row, voice.muted() ? "取消静音" : "静音", SECONDARY, voice::toggleMute);
                action(row, voice.speaker() ? "听筒" : "外放", SECONDARY, voice::toggleRoute);
                action(row, "挂断", stop, voice::hangup);
            }
        }
        if (dark) action(row, "结束观看", STOP_DARK, activity::stopViewing);
        else if (row.getChildCount() > 0) ui.space(panel, 8);
    }
}
