package local.phoneassist;

import local.phoneassist.voice.VoiceManager;
import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public final class MainActivity extends Activity {
    private static final int RECORD = 12;
    private static final int NOTIFY = 13;
    private AssistUi ui;
    private VoicePanel voicePanel;
    private VoiceManager permissionOwner;
    private String permissionCall;
    private boolean grantedMic;
    private static final int MIC = 14;
    private final Runnable observer = this::render;
    private String origin = "";
    private String inviteText = "";
    private String pendingProjection;
    private int operation;
    private boolean busy;
    private boolean visible;
    private Viewer viewer;
    private Preview preview;
    private TextView homeNotice;
    private Button createButton, joinButton;
    private TextView viewerStatus, viewerMeter, viewerEmpty;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new AssistUi(this);
        getWindow().setDecorFitsSystemWindows(false);
        origin = getPreferences(MODE_PRIVATE).getString("relay", "");
        CaptureService.prepareChannel(this);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        HostSession.observer = observer;
        render();
    }

    @Override protected void onStop() {
        visible = false;
        detachVoice();
        if (HostSession.observer == observer) HostSession.observer = null;
        if (busy) {
            busy = false;
            operation++;
            HostSession.notice = "连接已取消";
        }
        if (viewer != null) viewer.end("你已退出观看");
        super.onStop();
    }

    private void render() {
        if (!visible) return;
        detachVoice();
        boolean watching = viewer != null;
        int barMode = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        LinearLayout root = ui.column();
        root.setBackgroundColor(watching ? AssistUi.VIEWER : AssistUi.PAPER);
        int side = ui.dp(watching ? 12 : 20);
        root.setFocusableInTouchMode(true); // keep the IME closed until a field is tapped
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var controller = view.getWindowInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(watching ? 0 : barMode, barMode);
            var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int bottom = Math.max(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom);
            view.setPadding(side + safe.left, ui.dp(watching ? 6 : 12) + safe.top,
                    side + safe.right, ui.dp(8) + bottom);
            return insets;
        });
        homeNotice = null;
        createButton = null;
        joinButton = null;
        if (watching) {
            renderViewer(root);
        } else {
            preview = null;
            viewerStatus = null;
            viewerMeter = null;
            viewerEmpty = null;
            ScrollView scroll = new ScrollView(this);
            scroll.setClipToPadding(false);
            scroll.setVerticalScrollBarEnabled(false);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            LinearLayout body = pageColumn();
            scroll.addView(body, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
            HostSession host = HostSession.active;
            if (host == null) {
                renderHome(body);
            } else {
                renderHost(body, host);
                LinearLayout footer = pageColumn();
                LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(-1, -2);
                footerParams.gravity = Gravity.CENTER_HORIZONTAL;
                root.addView(footer, footerParams);
                ui.space(footer, 8);
                boolean started = host.phase == HostSession.Phase.SHARING;
                if (host.voice != null) attachVoice(footer, host.voice, false);
                ui.button(footer, started ? "结束共享" : "取消协助", AssistUi.Action.STOP,
                        () -> host.end(started ? "你已结束共享" : "你已取消协助"));
            }
        }
        setContentView(root);
        root.requestFocus();
        root.requestApplyInsets();
    }

    private LinearLayout pageColumn() {
        LinearLayout body = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(MeasureSpec.getSize(widthSpec), ui.dp(520));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        body.setOrientation(LinearLayout.VERTICAL);
        return body;
    }

    private void renderHome(LinearLayout body) {
        LinearLayout hero = new LinearLayout(this);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBackground(ui.surface(AssistUi.VIEWER, 24, 0));
        ui.pad(hero, 20, 17);
        body.addView(hero, -1, -2);
        LinearLayout words = ui.column();
        hero.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        ui.caption(words, "PHONE ASSIST", AssistUi.MINT);
        ui.space(words, 3);
        ui.heading(words, "手机协助", 30, AssistUi.CARD);
        ui.space(words, 4);
        ui.text(words, "在另一部手机上看见问题，\n一步步帮对方解决。", 14, 0xffcee0d5);
        var config = getResources().getConfiguration();
        if (config.screenWidthDp >= 340 && config.fontScale <= 1.3f) {
            ImageView art = new ImageView(this);
            art.setImageResource(R.drawable.hero_phones);
            art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            hero.addView(art, ui.dp(104), ui.dp(104));
        }
        ui.space(body, 14);
        homeNotice = ui.text(body, "", 14, AssistUi.INK);
        homeNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.pad(homeNotice, 13, 9);

        LinearLayout relay = ui.card(body);
        TextView fieldLabel = ui.heading(relay, "中继地址", 16, AssistUi.INK);
        ui.text(relay, "两台手机填写同一个 HTTPS 地址。", 14, AssistUi.MUTED);
        ui.space(relay, 8);
        EditText address = ui.field(relay, fieldLabel, "https://relay.example.com", origin,
                InputType.TYPE_TEXT_VARIATION_URI, value -> origin = value);
        ui.space(body, 10);

        LinearLayout ask = ui.card(body);
        ui.section(ask, "01", "我需要帮助", "把这台手机的画面分享给对方。");
        ui.space(ask, 10);
        createButton = ui.button(ask, "生成邀请码", AssistUi.Action.PRIMARY, () -> begin(address, null));
        ui.space(body, 10);

        LinearLayout join = ui.card(body);
        ui.section(join, "02", "我来帮忙", "填写对方的邀请码，等待对方确认。");
        ui.space(join, 10);
        EditText invite = ui.field(join, null, "粘贴 32 字符邀请码", inviteText,
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                value -> inviteText = value);
        ui.space(join, 8);
        joinButton = ui.button(join, "加入协助", AssistUi.Action.SECONDARY,
                () -> begin(address, invite.getText().toString().trim()));
        ui.space(body, 12);
        TextView help = ui.text(body, "共享前由你确认，也能随时结束。", 13, AssistUi.MUTED);
        help.setGravity(Gravity.CENTER);
        ui.space(body, 4);
        updateHome(false);
    }

    private void updateHome(boolean reveal) {
        if (homeNotice == null) return;
        String notice = HostSession.notice;
        homeNotice.setText(notice);
        homeNotice.setVisibility(notice.isEmpty() ? View.GONE : View.VISIBLE);
        homeNotice.setBackground(ui.surface(busy ? AssistUi.PALE : 0xfff0ede1, 12, 0));
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) homeNotice.getLayoutParams();
        params.bottomMargin = ui.dp(10);
        homeNotice.setLayoutParams(params);
        createButton.setEnabled(!busy);
        joinButton.setEnabled(!busy);
        if (reveal && !notice.isEmpty()) {
            TextView banner = homeNotice;
            banner.post(() -> banner.requestRectangleOnScreen(new Rect(0, 0, banner.getWidth(), banner.getHeight())));
        }
    }

    private void renderHost(LinearLayout body, HostSession host) {
        ui.heading(body, "手机协助", 16, AssistUi.MUTED);
        ui.space(body, 14);
        switch (host.phase) {
            case INVITE -> {
                ui.tag(body, "1 / 3 · 邀请", false);
                ui.space(body, 8);
                ui.heading(body, "邀请对方加入", 28, AssistUi.INK);
                ui.space(body, 6);
                ui.text(body, "把邀请码发给你认识的协助者。对方加入后，还需要你确认共享。", 16, AssistUi.MUTED);
                ui.space(body, 16);
                LinearLayout card = ui.card(body);
                ui.heading(card, "一次性邀请码", 16, AssistUi.INK);
                ui.space(card, 8);
                String invite = host.grant.invite();
                TextView code = ui.text(card, invite.substring(0, 16) + "\n" + invite.substring(16), 18, AssistUi.INK);
                code.setTypeface(AssistUi.MONO);
                code.setGravity(Gravity.CENTER);
                code.setLetterSpacing(0.06f);
                code.setBackground(ui.surface(AssistUi.PALE, 12, 0));
                ui.pad(code, 8, 12);
                ui.space(card, 8);
                ui.text(card, "仅可加入一次 · 请在 2 分钟内开始共享", 13, AssistUi.MUTED);
                ui.space(card, 12);
                ui.button(card, "分享邀请码", AssistUi.Action.PRIMARY, () -> startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, invite),
                        "发送一次性邀请码")));
                ui.space(card, 8);
                ui.button(card, "复制邀请码", AssistUi.Action.SECONDARY, () -> copyInvite(invite));
            }
            case REQUESTED -> {
                ui.tag(body, "2 / 3 · 确认权限", false);
                ui.space(body, 8);
                ui.heading(body, "有人请求协助", 28, AssistUi.INK);
                ui.space(body, 6);
                ui.text(body, "请确认是你刚邀请的人，再决定对方能做什么。", 16, AssistUi.MUTED);
                ui.space(body, 16);
                LinearLayout card = ui.card(body);
                ui.heading(card, "默认仅观看", 18, AssistUi.INK);
                ui.space(card, 4);
                ui.text(card, "同意共享后，对方只能看见你的屏幕。", 14, AssistUi.MUTED);
                ui.space(card, 8);
                boolean ready = TapAccessibility.ready();
                CheckBox allow = new CheckBox(this);
                allow.setText("本次允许对方点击和滑动");
                allow.setTextSize(16);
                allow.setMinHeight(ui.dp(48));
                allow.setTextColor(AssistUi.INK);
                allow.setButtonTintList(ColorStateList.valueOf(ready ? AssistUi.FOREST : AssistUi.MUTED));
                allow.setEnabled(ready);
                card.addView(allow, -1, -2);
                if (!ready) {
                    ui.text(card, "需要对方代操作时，先在系统无障碍设置中开启「手机协助 · 远程操控」。", 14, AssistUi.MUTED);
                    ui.space(card, 8);
                    ui.button(card, "打开无障碍设置", AssistUi.Action.SECONDARY,
                            () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
                }
                ui.space(body, 14);
                ui.button(body, "同意并选择屏幕共享", AssistUi.Action.PRIMARY,
                        () -> requestProjection(host, allow.isChecked()));
            }
            case CONSENT, STARTING -> {
                ui.tag(body, "2 / 3 · 准备共享", false);
                ui.space(body, 8);
                ui.heading(body, host.canNegotiate() ? "正在连接画面" : "正在准备共享", 28, AssistUi.INK);
                ui.space(body, 6);
                ui.text(body, host.canNegotiate() ? "连接就绪后，对方即可看见画面。" : "请在系统窗口中确认屏幕共享。", 16, AssistUi.MUTED);
            }
            case SHARING -> {
                ui.tag(body, "3 / 3 · 共享中", true);
                ui.space(body, 8);
                ui.heading(body, "正在共享屏幕", 28, AssistUi.INK);
                ui.space(body, 6);
                ui.text(body, "你可以返回需要帮助的页面。", 16, AssistUi.MUTED);
                ui.space(body, 16);
                LinearLayout card = ui.card(body);
                ui.caption(card, "本次权限", AssistUi.MUTED);
                ui.space(card, 4);
                ui.heading(card, host.canTap ? "观看、点击和滑动" : "仅观看", 20, AssistUi.INK);
                if (host.usesHttp()) {
                    ui.space(card, 5);
                    ui.text(card, host.usesParallelHttp() ? "当前通过 HTTPS 并行传输画面。"
                            : "当前使用 HTTPS 兼容模式，画面可能较慢。", 14, AssistUi.MUTED);
                }
                ui.space(body, 12);
                ui.text(body, "也可以从系统通知随时结束共享。", 14, AssistUi.MUTED);
            }
            default -> { }
        }
        ui.space(body, 8);
    }

    private void copyInvite(String invite) {
        ClipData clip = ClipData.newPlainText("手机协助邀请码", invite);
        PersistableBundle labels = new PersistableBundle();
        labels.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(labels);
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "邀请码已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private void renderViewer(LinearLayout root) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, -1, -2);
        LinearLayout copy = ui.column();
        header.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        ui.heading(copy, "远程画面", 20, AssistUi.CARD);
        viewerStatus = ui.text(copy, "等待对方确认", 14, AssistUi.MINT);
        viewerStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        viewerMeter = ui.text("", 12, AssistUi.MINT);
        viewerMeter.setTypeface(AssistUi.MONO);
        viewerMeter.setGravity(Gravity.CENTER);
        ui.pad(viewerMeter, 8, 4);
        viewerMeter.setBackground(ui.surface(0xff244437, 8, 0));
        header.addView(viewerMeter, -2, -2);
        viewerMeter.setVisibility(View.GONE);
        ui.space(root, 7);
        FrameLayout stage = new FrameLayout(this);
        stage.setBackground(ui.surface(AssistUi.STAGE, 16, 0xff30463e));
        ui.pad(stage, 1, 1);
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        preview = new Preview(viewer);
        viewer.target = preview;
        stage.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        viewerEmpty = ui.text("等待画面\n对方开始共享后，画面会显示在这里。", 15, 0xffc9ded0);
        viewerEmpty.setGravity(Gravity.CENTER);
        ui.pad(viewerEmpty, 14, 4);
        stage.addView(viewerEmpty, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        ui.space(root, 8);
        viewer.actions = ui.column();
        root.addView(viewer.actions, -1, -2);
        viewerButtons(viewer);
    }

    private void viewerButtons(Viewer current) {
        current.actions.removeAllViews();
        if (current.voice != null) attachVoice(current.actions, current.voice, true);
        else ui.button(current.actions, "结束观看", AssistUi.Action.STOP_DARK, () -> current.end("你已结束观看"));
    }

    private void attachVoice(LinearLayout parent, VoiceManager voice, boolean dark) {
        detachVoice();
        voicePanel = new VoicePanel(this, ui, parent, voice, dark);
        voicePanel.refresh();
    }

    private void detachVoice() {
        if (voicePanel != null) voicePanel.detach();
        voicePanel = null;
    }

    void stopViewing() { if (viewer != null) viewer.end("你已结束观看"); }

    void requestVoice(VoiceManager voice) {
        if (!visible || !hasWindowFocus() || permissionOwner != null) return;
        permissionOwner = voice;
        permissionCall = voice.callId();
        HostSession h = HostSession.active;
        if (h != null) h.protectingMic = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            grantedMic = true;
            completeMic();
        } else {
            try { requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC); }
            catch (RuntimeException e) { cancelMic(); }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != MIC || permissionOwner == null) return;
        if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) cancelMic();
        else { grantedMic = true; completeMic(); }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) completeMic();
    }

    private void completeMic() {
        if (permissionOwner == null || !grantedMic || !visible || !hasWindowFocus()) return;
        if (voicePanel != null && voicePanel.voice == permissionOwner)
            permissionOwner.begin(this, permissionCall);
        clearMic();
    }
    private void cancelMic() {
        if (permissionOwner.callId().equals(permissionCall)) permissionOwner.denied();
        clearMic();
    }
    private void clearMic() {
        HostSession h = HostSession.active;
        if (h != null && h.voice == permissionOwner) h.protectingMic = false;
        permissionOwner = null;
        grantedMic = false;
    }
    @Override protected void onDestroy() {
        if (permissionOwner != null) clearMic();
        super.onDestroy();
    }

    private void updateViewer(Viewer current) {
        if (viewer != current || preview == null || viewerStatus == null) return;
        boolean hasFrame = preview.drawn != 0;
        String state;
        if (current.recovering) {
            state = "画面连接波动，正在切换";
        } else if (hasFrame) {
            state = (current.canControl ? "可点击和滑动" : "仅观看") +
                    ("http".equals(current.transport) ? current.httpLanes > 1 ? " · HTTPS 并行" : " · HTTPS 兼容" : "");
        } else if (!current.transport.isEmpty()) {
            state = "已连接，等待首帧";
        } else {
            state = current.negotiating ? "正在连接画面" : "等待对方确认";
        }
        if (!state.contentEquals(viewerStatus.getText())) viewerStatus.setText(state);
        viewerEmpty.setVisibility(hasFrame ? View.GONE : View.VISIBLE);
    }
    private void begin(EditText field, String code) {
        if (busy || viewer != null || HostSession.active != null) return;
        origin = field.getText().toString().trim();
        if (code != null) inviteText = code;
        Relay relay;
        try {
            relay = new Relay(origin);
        } catch (IllegalArgumentException e) {
            show("请输入有效的 HTTPS 中继地址");
            return;
        }
        if (code != null && !Relay.KEY.matcher(code).matches()) {
            show("请输入对方提供的 32 字符邀请码");
            return;
        }
        if (code == null && !canNotify()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
            }
            show("请在应用设置中允许屏幕共享通知，然后再生成邀请码");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("relay", origin).apply();
        busy = true;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(), 0);
        if (getCurrentFocus() != null) getCurrentFocus().clearFocus();
        final int generation = ++operation;
        show(code == null ? "正在生成邀请码…" : "正在加入协助…");
        new Thread(() -> {
            try {
                Relay.Grant grant = code == null ? relay.create() : relay.join(code);
                HostSession.MAIN.post(() -> {
                    if (!visible || generation != operation) {
                        HostSession.closeLater(grant);
                        return;
                    }
                    busy = false;
                    HostSession.notice = "";
                    if (code == null) new HostSession(grant);
                    else {
                        inviteText = "";
                        viewer = new Viewer(grant);
                    }
                    render();
                });
            } catch (Exception e) {
                HostSession.MAIN.post(() -> {
                    if (!visible || generation != operation) return;
                    busy = false;
                    show(e instanceof IOException && e.getMessage() != null &&
                            (e.getMessage().startsWith("邀请码") || e.getMessage().startsWith("中继"))
                            ? e.getMessage() : "无法连接中继，请检查地址和中继是否在线");
                });
            }
        }, "relay-connect").start();
    }

    private boolean canNotify() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        return manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CaptureService.CHANNEL).getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    private void requestProjection(HostSession host, boolean canTap) {
        if (host != HostSession.active || host.phase != HostSession.Phase.REQUESTED) return;
        if (!canNotify()) {
            host.end("请先开启屏幕共享通知");
            return;
        }
        host.phase = HostSession.Phase.CONSENT;
        host.canTap = canTap && TapAccessibility.ready();
        pendingProjection = host.grant.id();
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        try {
            Intent consent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(consent, RECORD);
        } catch (RuntimeException e) {
            host.end("当前手机无法打开系统共享窗口");
        }
        render();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != RECORD) return;
        HostSession host = HostSession.active;
        String id = pendingProjection;
        pendingProjection = null;
        if (host == null || host.phase != HostSession.Phase.CONSENT || !host.grant.id().equals(id)) return;
        if (result != RESULT_OK || data == null || !canNotify()) {
            host.end("未获得屏幕共享授权");
            return;
        }
        host.startingCapture(host.canTap && TapAccessibility.ready());
        try {
            startForegroundService(new Intent(this, CaptureService.class)
                    .putExtra(CaptureService.EXTRA_ID, id).putExtra(CaptureService.EXTRA_DATA, data)
                    .putExtra(CaptureService.EXTRA_RESULT, result));
        } catch (RuntimeException e) {
            host.end("无法启动屏幕共享服务");
        }
    }

    private void show(String notice) {
        HostSession.notice = notice;
        updateHome(true);
    }

    private record Frame(int seq, Bitmap bitmap) { }
    private record EncodedFrame(int seq, byte[] bytes) { }
    private record QueuedGesture(String json, long created) { }

    private final class Viewer {
        private final Relay.Grant grant;
        private LinearLayout actions;
        private VoiceManager voice;
        private final Stream.Probe stream;
        private final Relay.Poll poll;
        private final Relay.Latest<QueuedGesture> gestures;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final AtomicReference<EncodedFrame> pending = new AtomicReference<>();
        private final AtomicInteger receivedCount = new AtomicInteger(), decodedCount = new AtomicInteger();
        private volatile Preview target;
        private Relay.Poll[] framePolls;
        private final AtomicReference<Frame> decoded = new AtomicReference<>();
        private final AtomicBoolean decoding = new AtomicBoolean();
        private final Runnable meter = this::report;
        private volatile boolean closed;
        private volatile String transport = "";
        private boolean canControl;
        private boolean negotiating;
        private boolean recovering;
        private volatile int lastReceived;
        private int httpLanes = 1;
        private final long joinedAt = SystemClock.elapsedRealtime();
        private long lastReport = joinedAt, selectedAt;

        Viewer(Relay.Grant grant) {
            this.grant = grant;
            gestures = new Relay.Latest<>(this::sendGesture);
            stream = new Stream.Probe(grant, "view", () -> "ws".equals(transport),
                    () -> {
                        recovering = true;
                        updateViewer(this);
                    }, new WebSocketListener() {
                @Override public void onMessage(WebSocket ws, String text) {
                    try {
                        JSONObject state = new JSONObject(text);
                        if ("state".equals(state.optString("type"))) HostSession.MAIN.post(() -> handleState(state));
                    } catch (JSONException ignored) { /* ignore a malformed relay message */ }
                }

                @Override public void onMessage(WebSocket ws, ByteString bytes) {
                    if (closed || bytes.size() < 8 || bytes.size() > Relay.MAX_FRAME + 4) return;
                    int seq = Stream.sequence(bytes);
                    if (seq <= 0) return;
                    if (!ws.send("{\"type\":\"ack\",\"seq\":" + seq + "}")) {
                        HostSession.MAIN.post(() -> stream.writeFailed(ws));
                        return;
                    }
                    queueFrame(seq, bytes.toByteArray());
                }
            });
            stream.start();
            poll = new Relay.Poll(this::poll, this::end);
            HostSession.MAIN.postDelayed(meter, 1_000);
        }

        private int pull() throws IOException {
            if (closed) return 2_000;
            byte[] data = grant.receive(lastReceived, httpLanes > 1);
            if (data.length >= 8) queueFrame(Stream.sequence(data), data);
            return 0; // server waits for the next frame
        }

        private int poll() throws IOException, JSONException {
            JSONObject state = grant.state();
            HostSession.MAIN.post(() -> handleState(state));
            return switch (state.optString("state")) {
                case "negotiating" -> 150;
                case "sharing" -> 2_000;
                default -> 500;
            };
        }

        private void handleState(JSONObject state) {
            if (closed || viewer != this || "http".equals(transport)) return;
            String remote = state.optString("state");
            if ("negotiating".equals(remote)) {
                negotiating = true;
                updateViewer(this);
            }
            String mode = state.optString("transport");
            if (!"sharing".equals(remote) || (!"http".equals(mode) && !"ws".equals(mode)) ||
                    mode.equals(transport)) return;
            recovering = false;
            if (transport.isEmpty() && state.optBoolean("voice")) {
                voice = new VoiceManager(MainActivity.this, grant.voice());
                viewerButtons(this);
            }
            canControl = state.optBoolean("canControl");
            selectedAt = SystemClock.elapsedRealtime();
            httpLanes = Math.max(1, Math.min(Relay.FRAME_PIPELINE, state.optInt("framePipeline", 1)));
            transport = mode;
            if ("http".equals(mode)) {
                framePolls = new Relay.Poll[httpLanes];
                for (int i = 0; i < httpLanes; i++) framePolls[i] = new Relay.Poll(this::pull, this::end, false);
            }
            stream.selected(mode);
            updateViewer(this);
        }

        private void sendGesture(QueuedGesture gesture) {
            if (closed || SystemClock.elapsedRealtime() - gesture.created() >= 350) return;
            try { grant.gesture(gesture.json()); }
            catch (IOException ignored) { /* no automatic replay of a gesture */ }
        }

        void firstRender() {
            long now = SystemClock.elapsedRealtime();
            Log.i(Relay.LOG, "first_render mode=" + transport + " join_to_render_ms=" + (now - joinedAt) +
                    " selected_to_render_ms=" + (selectedAt == 0 ? "-" : now - selectedAt));
        }

        private synchronized void queueFrame(int seq, byte[] bytes) {
            if (closed || seq <= lastReceived) return;
            lastReceived = seq;
            receivedCount.incrementAndGet();
            pending.set(new EncodedFrame(seq, bytes));
            scheduleDecode();
        }

        private void scheduleDecode() {
            if (closed || !decoding.compareAndSet(false, true)) return;
            try { worker.execute(this::decode); }
            catch (RejectedExecutionException ignored) { decoding.set(false); }
        }

        private void decode() {
            var bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            var options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            try {
                for (EncodedFrame packet; !closed && (packet = pending.getAndSet(null)) != null; ) {
                    byte[] data = packet.bytes();
                    BitmapFactory.decodeByteArray(data, 4, data.length - 4, bounds);
                    if (bounds.outWidth < 1 || bounds.outHeight < 1 ||
                            bounds.outWidth > FrameQuality.VIEW_EDGE || bounds.outHeight > FrameQuality.VIEW_EDGE) continue;
                    Bitmap bitmap = BitmapFactory.decodeByteArray(data, 4, data.length - 4, options);
                    if (bitmap == null) continue;
                    if (closed) { bitmap.recycle(); return; }
                    decodedCount.incrementAndGet();
                    Frame discarded = decoded.getAndSet(new Frame(packet.seq(), bitmap));
                    if (discarded != null) discarded.bitmap().recycle();
                    Preview view = target;
                    if (closed) clearDecoded();
                    else if (view != null) view.postInvalidateOnAnimation();
                }
            } finally {
                decoding.set(false);
                if (pending.get() != null) scheduleDecode();
            }
        }

        private void clearDecoded() {
            Frame unused = decoded.getAndSet(null);
            if (unused != null) unused.bitmap().recycle();
        }

        private void report() {
            if (closed || viewer != this || preview == null) return;
            long now = SystemClock.elapsedRealtime();
            double rate = 1_000.0 / Math.max(1, now - lastReport);
            double fps = preview.drawCount * rate;
            double receivedFps = receivedCount.getAndSet(0) * rate;
            double decodedFps = decodedCount.getAndSet(0) * rate;
            if (preview.drawn != 0) {
                Bitmap shown = preview.next.bitmap();
                viewerMeter.setText(String.format(Locale.ROOT, "%.1f fps\n%d×%d",
                        fps, shown.getWidth(), shown.getHeight()));
                viewerMeter.setVisibility(View.VISIBLE);
                Log.d(Relay.LOG, String.format(Locale.ROOT,
                        "render mode=%s fps=%.1f recv_fps=%.1f decode_fps=%.1f lanes=%d image=%dx%d",
                        transport, fps, receivedFps, decodedFps, "http".equals(transport) ? httpLanes : 1,
                        shown.getWidth(), shown.getHeight()));
            }
            preview.drawCount = 0;
            lastReport = now;
            HostSession.MAIN.postDelayed(meter, 1_000);
        }

        void gesture(boolean swipe, double x, double y, double endX, double endY, long ms, int seq) {
            if (closed || recovering || !canControl) return;
            try {
                JSONObject command = new JSONObject().put("type", swipe ? "swipe" : "tap")
                        .put("x", x).put("y", y).put("frame", seq);
                if (swipe) command.put("endX", endX).put("endY", endY)
                        .put("durationMs", Math.max(100, Math.min(650, ms)));
                if ("http".equals(transport)) {
                    gestures.offer(new QueuedGesture(command.toString(), SystemClock.elapsedRealtime()));
                } else stream.send(command.toString(), 4_096);
            } catch (Exception ignored) { /* no automatic replay of a gesture */ }
        }

        void end(String notice) {
            synchronized (this) {
                if (closed) return;
                closed = true;
                pending.set(null);
            }
            Log.i(Relay.LOG, "end role=view mode=" + transport + " reason=" + notice);
            if (voice != null) voice.close();
            target = null;
            if (framePolls != null) for (Relay.Poll lane : framePolls) lane.close();
            poll.close();
            gestures.close();
            stream.stop();
            HostSession.MAIN.removeCallbacks(meter);
            worker.shutdownNow();
            clearDecoded();
            if (viewer == this) {
                viewer = null;
                preview = null;
                HostSession.notice = notice;
                render();
            }
            HostSession.closeLater(grant);
        }
    }

    private final class Preview extends View {
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF rect = new RectF();
        private final Viewer owner;
        private final int touchSlop = ViewConfiguration.get(MainActivity.this).getScaledTouchSlop();
        private Frame next;
        private int drawn, drawCount;
        private float downX, downY;
        private boolean armed;

        Preview(Viewer owner) {
            super(MainActivity.this);
            this.owner = owner;
            setContentDescription("对方手机画面");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (owner.closed) return;
            Frame incoming = owner.decoded.getAndSet(null);
            if (incoming != null) next = incoming;
            if (next == null) return;
            Bitmap image = next.bitmap();
            float scale = Math.min((float) getWidth() / image.getWidth(), (float) getHeight() / image.getHeight());
            float w = scale * image.getWidth(), h = scale * image.getHeight();
            float x = (getWidth() - w) / 2, y = (getHeight() - h) / 2;
            rect.set(x, y, x + w, y + h);
            canvas.drawBitmap(image, null, rect, paint);
            if (drawn != next.seq()) {
                if (drawn == 0 && viewer != null) {
                    Viewer current = viewer;
                    current.firstRender();
                    post(() -> updateViewer(current));
                }
                drawn = next.seq();
                drawCount++;
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    armed = viewer != null && viewer.canControl && drawn > 0 && rect.contains(x, y);
                    downX = x;
                    downY = y;
                    return armed;
                }
                case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> armed = false;
                case MotionEvent.ACTION_UP -> {
                    boolean swipe = Math.hypot(x - downX, y - downY) > touchSlop;
                    long duration = e.getEventTime() - e.getDownTime();
                    if (armed && viewer != null && rect.contains(downX, downY) &&
                            (swipe || (duration < 350 && rect.contains(x, y)))) {
                        viewer.gesture(swipe, fraction(downX - rect.left, rect.width()),
                                fraction(downY - rect.top, rect.height()), fraction(x - rect.left, rect.width()),
                                fraction(y - rect.top, rect.height()), duration, drawn);
                        if (!swipe) performClick();
                    }
                    armed = false;
                }
            }
            return true;
        }

        private double fraction(float offset, float length) {
            return Math.max(0, Math.min(0.999999, (double) offset / length));
        }

        @Override public boolean performClick() { return super.performClick(); }
    }
}
