package local.phoneassist;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public final class MainActivity extends Activity {
    private static final int RECORD = 12;
    private static final int NOTIFY = 13;
    private static final int INK = 0xff17352f;
    private static final int BACKGROUND = 0xfff1f6f3;
    private final Runnable observer = this::render;
    private String origin = "";
    private String inviteText = "";
    private String pendingProjection;
    private int operation;
    private boolean busy;
    private boolean visible;
    private Viewer viewer;
    private Preview preview;
    private TextView status;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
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
        if (HostSession.observer == observer) HostSession.observer = null;
        if (busy) { busy = false; operation++; }
        if (viewer != null) viewer.end("你已退出观看");
        super.onStop();
    }

    private void render() {
        if (!visible) return;
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(BACKGROUND);
        column.setOnApplyWindowInsetsListener((view, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(dp(20) + safe.left, dp(16) + safe.top, dp(20) + safe.right, dp(16) + safe.bottom);
            return insets;
        });
        TextView title = label(column, "手机协助", 27);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        if (viewer != null) {
            status = label(column, "等待对方确认并开始共享…", 16);
            preview = new Preview();
            column.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
            button(column, "结束观看", () -> viewer.end("你已结束观看"));
            setContentView(column);
            return;
        }

        preview = null;
        status = null;
        ScrollView scroll = new ScrollView(this);
        column.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        String notice = HostSession.notice;
        if (!notice.isEmpty()) label(body, notice, 16);
        HostSession host = HostSession.active;
        if (host != null) {
            renderHost(body, host);
        } else {
            label(body, "两台手机填同一个 HTTPS 中继地址。被协助者先生成一次性邀请码。", 16);
            EditText address = input(body, "https://你的中继地址", origin, InputType.TYPE_TEXT_VARIATION_URI);
            Button create = button(body, "生成邀请码", () -> begin(address, null));
            create.setEnabled(!busy);
            EditText invite = input(body, "粘贴一次性邀请码", inviteText, InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            Button join = button(body, "加入协助", () -> begin(address, invite.getText().toString().trim()));
            join.setEnabled(!busy);
            button(body, "设置操控权限（可选）", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        }
        setContentView(column);
    }

    private void renderHost(LinearLayout body, HostSession host) {
        switch (host.phase) {
            case INVITE -> {
                label(body, "把邀请码发给你认识的协助者。邀请码仅能使用一次，2 分钟内有效。", 16);
                label(body, host.grant.invite(), 19).setTextIsSelectable(true);
                button(body, "分享邀请码", () -> startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, host.grant.invite()),
                        "发送一次性邀请码")));
            }
            case REQUESTED -> {
                label(body, "有人使用邀请码申请协助。请确认是你邀请的人。", 16);
                CheckBox allow = new CheckBox(this);
                allow.setText("本次允许对方点击和滑动");
                allow.setEnabled(TapAccessibility.ready());
                body.addView(allow);
                if (!TapAccessibility.ready()) {
                    label(body, "开启「手机协助 · 远程操控」后才可勾选。只看画面无需开启。", 14);
                    button(body, "去系统设置", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
                }
                button(body, "同意并选择屏幕共享", () -> requestProjection(host, allow.isChecked()));
            }
            case CONSENT -> label(body, "等待系统开始共享…", 16);
            case STARTING -> label(body, host.canNegotiate() ? "正在选择画面连接…" : "等待系统开始共享…", 16);
            case SHARING -> {
                label(body, host.canTap ? "共享中 · 对方可以点击和滑动" : "共享中 · 只允许观看", 18);
                if (host.usesHttp()) label(body, "已使用 HTTPS 兼容模式，画面帧率可能较低。", 14);
            }
            default -> { }
        }
        button(body, "结束协助", () -> host.end("你已结束协助"));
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
                            ? e.getMessage() : "无法连接中继，请检查地址和电脑端隧道");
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

    private void show(String notice) { HostSession.notice = notice; render(); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(LinearLayout column, String text, int size) {
        TextView label = new TextView(this);
        label.setTextColor(INK);
        label.setTextSize(size);
        label.setText(text);
        label.setPadding(0, dp(7), 0, dp(7));
        column.addView(label);
        return label;
    }

    private EditText input(LinearLayout column, String hint, String initial, int type) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | type);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setText(initial);
        column.addView(input, -1, -2);
        return input;
    }

    private Button button(LinearLayout column, String text, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setOnClickListener(v -> action.run());
        column.addView(button, -1, -2);
        return button;
    }

    private record Frame(int seq, Bitmap bitmap) { }
    private record QueuedGesture(String json, long created) { }

    private final class Viewer {
        private final Relay.Grant grant;
        private final Stream.Probe stream;
        private final Relay.Poll poll;
        private final Relay.Latest<QueuedGesture> gestures;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final AtomicReference<ByteString> pending = new AtomicReference<>();
        private final AtomicReference<Frame> decoded = new AtomicReference<>();
        private final AtomicBoolean decoding = new AtomicBoolean();
        private final AtomicBoolean publishing = new AtomicBoolean();
        private final Runnable meter = this::report;
        private volatile boolean closed;
        private volatile String transport = "";
        private boolean canControl;
        private boolean negotiating;
        private int lastReceived; // HTTP poll thread only
        private final long joinedAt = SystemClock.elapsedRealtime();
        private long lastReport = joinedAt, selectedAt;

        Viewer(Relay.Grant grant) {
            this.grant = grant;
            gestures = new Relay.Latest<>(this::sendGesture);
            stream = new Stream.Probe(grant, "view", () -> "ws".equals(transport),
                    () -> end("画面连接已断开，或对方已结束共享"), new WebSocketListener() {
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
                    ws.send("{\"type\":\"ack\",\"seq\":" + seq + "}");
                    queueFrame(bytes);
                }
            });
            stream.start();
            poll = new Relay.Poll(this::poll, this::end);
            HostSession.MAIN.postDelayed(meter, 1_000);
        }

        private int poll() throws IOException, JSONException {
            if ("http".equals(transport)) {
                byte[] data = grant.receive(lastReceived);
                if (data.length >= 8) {
                    ByteString packet = ByteString.of(data);
                    int sequence = Stream.sequence(packet);
                    if (sequence > lastReceived) {
                        lastReceived = sequence;
                        queueFrame(packet);
                    }
                }
                return 0; // server waits for the next frame
            }
            JSONObject state = grant.state();
            HostSession.MAIN.post(() -> handleState(state));
            return switch (state.optString("state")) {
                case "negotiating" -> 150;
                case "sharing" -> "http".equals(state.optString("transport")) ? 0 : 2_000;
                default -> 500;
            };
        }

        private void handleState(JSONObject state) {
            if (closed || viewer != this || !transport.isEmpty()) return;
            String remote = state.optString("state");
            if ("negotiating".equals(remote)) negotiating = true;
            String mode = state.optString("transport");
            if (!"sharing".equals(remote) || (!"http".equals(mode) && !"ws".equals(mode))) return;
            canControl = state.optBoolean("canControl");
            selectedAt = SystemClock.elapsedRealtime();
            transport = mode;
            stream.selected(mode);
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

        private void queueFrame(ByteString bytes) {
            if (closed) return;
            pending.set(bytes);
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
                for (ByteString packet; !closed && (packet = pending.getAndSet(null)) != null; ) {
                    byte[] data = packet.toByteArray();
                    BitmapFactory.decodeByteArray(data, 4, data.length - 4, bounds);
                    if (bounds.outWidth < 1 || bounds.outHeight < 1 ||
                            bounds.outWidth > Stream.LONG_EDGE || bounds.outHeight > Stream.LONG_EDGE) continue;
                    Bitmap bitmap = BitmapFactory.decodeByteArray(data, 4, data.length - 4, options);
                    if (bitmap == null) continue;
                    if (closed) { bitmap.recycle(); return; }
                    Frame discarded = decoded.getAndSet(new Frame(Stream.sequence(packet), bitmap));
                    if (discarded != null) discarded.bitmap().recycle();
                    schedulePublish();
                }
            } finally {
                decoding.set(false);
                if (pending.get() != null) scheduleDecode();
            }
        }

        private void schedulePublish() {
            if (publishing.compareAndSet(false, true)) HostSession.MAIN.post(this::publish);
        }

        private void publish() {
            Frame frame = decoded.getAndSet(null);
            if (frame != null) {
                if (!closed && viewer == this && preview != null) {
                    preview.next = frame;
                    preview.postInvalidateOnAnimation();
                } else frame.bitmap().recycle();
            }
            publishing.set(false);
            if (decoded.get() != null) schedulePublish();
        }

        private void report() {
            if (closed || viewer != this || preview == null) return;
            long now = SystemClock.elapsedRealtime();
            double fps = preview.drawCount * 1_000.0 / Math.max(1, now - lastReport);
            if (status != null) {
                if (transport.isEmpty()) status.setText(negotiating ? "正在选择画面连接…" : "等待对方确认并开始共享…");
                else if (preview.drawn == 0) status.setText("等待第一张画面…");
                else status.setText(String.format(Locale.ROOT, "%s%s · %.1f fps",
                        "http".equals(transport) ? "HTTPS 兼容模式 · " : "",
                        canControl ? "点击或滑动画面" : "仅观看", fps));
            }
            if (preview.drawn != 0) Log.d(Relay.LOG, String.format(Locale.ROOT, "render mode=%s fps=%.1f", transport, fps));
            preview.drawCount = 0;
            lastReport = now;
            HostSession.MAIN.postDelayed(meter, 1_000);
        }

        void gesture(boolean swipe, double x, double y, double endX, double endY, long ms, int seq) {
            if (closed || !canControl) return;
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
            if (closed) return;
            closed = true;
            poll.close();
            gestures.close();
            stream.stop();
            HostSession.MAIN.removeCallbacks(meter);
            worker.shutdownNow();
            pending.set(null);
            Frame leftover = decoded.getAndSet(null);
            if (leftover != null) leftover.bitmap().recycle();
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
        private final int touchSlop = ViewConfiguration.get(MainActivity.this).getScaledTouchSlop();
        private Frame next;
        private int drawn, drawCount;
        private float downX, downY;
        private boolean armed;

        Preview() {
            super(MainActivity.this);
            setContentDescription("对方手机画面");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(INK);
            if (next == null) return;
            Bitmap image = next.bitmap();
            float scale = Math.min((float) getWidth() / image.getWidth(), (float) getHeight() / image.getHeight());
            float w = scale * image.getWidth(), h = scale * image.getHeight();
            float x = (getWidth() - w) / 2, y = (getHeight() - h) / 2;
            rect.set(x, y, x + w, y + h);
            canvas.drawBitmap(image, null, rect, paint);
            if (drawn != next.seq()) {
                if (drawn == 0 && viewer != null) viewer.firstRender();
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
