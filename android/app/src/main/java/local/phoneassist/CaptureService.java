package local.phoneassist;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import java.io.ByteArrayOutputStream;
import java.util.Locale;

public final class CaptureService extends Service {
    static final String CHANNEL = "active-sharing";
    static final String EXTRA_ID = "session";
    static final String EXTRA_RESULT = "result";
    static final String EXTRA_DATA = "projection";
    private static final String STOP = "local.phoneassist.STOP";

    private HostSession host;
    private MediaProjection projection;
    private VirtualDisplay virtual;
    private Display display;
    private ImageReader reader;
    private HandlerThread imaging;
    private Handler imageHandler;
    private Point size;
    private int rotation;
    private volatile boolean geometryConfirmed;
    private long nextFrame, sampleStart, encodeTime, bytes;
    private int encoded, blocked;
    private FrameQuality quality;
    private boolean retryScheduled;
    private Runnable captureFrame;
    private volatile boolean stopping;
    private Bitmap padded, output;
    private Canvas outputCanvas;
    private final Rect imageRect = new Rect(), outputRect = new Rect();
    private final Paint downscale = new Paint(Paint.FILTER_BITMAP_FLAG);
    private java.nio.ByteBuffer rowBuffer;
    private final ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);
    private boolean displayListening;
    private boolean screenOffListening;

    static void prepareChannel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "屏幕共享",
                NotificationManager.IMPORTANCE_LOW));
    }

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) stop("屏幕已关闭，共享结束");
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {
            if (display != null && id == display.getDisplayId()) stop("显示设备已改变");
        }
        @Override public void onDisplayChanged(int id) {
            if (display != null && id == display.getDisplayId() && !currentGeometry()) stop("屏幕方向或尺寸已改变，请重新配对");
        }
    };

    private final MediaProjection.Callback projectionEvents = new MediaProjection.Callback() {
        @Override public void onStop() { stop("系统已停止共享"); }
        @Override public void onCapturedContentResize(int width, int height) {
            if (!currentGeometry() || width != size.x || height != size.y) {
                stop("共享区域不是完整屏幕，或尺寸已变化");
                return;
            }
            confirmGeometry();
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String id = intent == null ? null : intent.getStringExtra(EXTRA_ID);
        if (intent != null && STOP.equals(intent.getAction())) {
            if (host != null && host.grant.id().equals(id)) stop("你已停止共享");
            else if (host == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        HostSession session = HostSession.active;
        if (session == null || session.phase != HostSession.Phase.STARTING || !session.grant.id().equals(id)) {
            if (host == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        host = session;
        session.capture = this;
        try {
            startForeground(41, notification(session), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null || locked()) throw new IllegalStateException("no active display");
            rotation = display.getRotation();
            size = new Point();
            display.getRealSize(size);
            getSystemService(DisplayManager.class).registerDisplayListener(displayListener, HostSession.MAIN);
            displayListening = true;
            IntentFilter screenOffFilter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOff, screenOffFilter, RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenOff, screenOffFilter);
            }
            screenOffListening = true;
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            Intent data = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? intent.getParcelableExtra(EXTRA_DATA, Intent.class)
                    : intent.getParcelableExtra(EXTRA_DATA);
            projection = manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), data);
            if (projection == null) throw new IllegalStateException("projection rejected");
            imaging = new HandlerThread("jpeg-capture");
            imaging.start();
            imageHandler = new Handler(imaging.getLooper());
            quality = new FrameQuality(session.viewerJpegEdge());
            double scale = Math.min(1.0, (double) quality.captureEdge() / Math.max(size.x, size.y));
            int width = Math.max(1, (int) Math.round(size.x * scale));
            int height = Math.max(1, (int) Math.round(size.y * scale));
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            captureFrame = () -> {
                retryScheduled = false;
                encode(reader, session);
            };
            reader.setOnImageAvailableListener(source -> {
                if (!retryScheduled) encode(source, session);
            }, imageHandler);
            projection.registerCallback(projectionEvents, HostSession.MAIN);
            virtual = projection.createVirtualDisplay("PhoneAssist", width, height,
                    Math.max(1, (int) Math.round(getResources().getDisplayMetrics().densityDpi * scale)),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, null);
            if (virtual == null) throw new IllegalStateException("display not created");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                HostSession.MAIN.postDelayed(() -> {
                    if (HostSession.active == session && !geometryConfirmed) stop("未能确认屏幕共享区域");
                }, 5_000);
            } else if (currentGeometry()) {
                // Android 12/13 capture the full display and do not send the resize callback.
                confirmGeometry();
            } else {
                stop("屏幕方向或尺寸已改变，请重新配对");
            }
        } catch (RuntimeException e) {
            stop("无法启动录屏，请重新配对后授权");
        }
        return START_NOT_STICKY;
    }

    private Notification notification(HostSession session) {
        Intent end = new Intent(this, CaptureService.class).setAction(STOP)
                .setData(Uri.parse("phoneassist://stop/" + session.grant.id()))
                .putExtra(EXTRA_ID, session.grant.id());
        PendingIntent stop = PendingIntent.getService(this, 0, end, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_sharing)
                .setContentTitle("手机协助 · 正在共享屏幕")
                .setContentText(session.canTap ? "本次会话允许对方点击和滑动" : "本次会话仅允许观看")
                .setColor(AssistUi.FOREST).setOngoing(true).setContentIntent(open)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(new Notification.Action.Builder(null, "结束共享", stop).build()).build();
    }

    private void retryFrame(long delay) {
        retryScheduled = true;
        imageHandler.postDelayed(captureFrame, delay);
    }

    private void encode(ImageReader source, HostSession session) {
        if (stopping) return;
        if (!geometryConfirmed || !session.streaming()) {
            retryFrame(20);
            return;
        }
        long now = SystemClock.elapsedRealtimeNanos();
        sample(session, now);
        FrameQuality.Plan plan = quality.current();
        long interval = 1_000_000_000L / plan.fps();
        // Keep the last queued image until its turn, even if the screen stops changing.
        long untilDue = nextFrame - now;
        if (untilDue > 1_000_000L) {
            retryFrame(Math.max(1, untilDue / 1_000_000L));
            return;
        }
        if (!session.canEncode()) {
            blocked++;
            retryFrame(16);
            return;
        }
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
            nextFrame = nextFrame + interval > now ? nextFrame + interval : now + interval;
            Image.Plane plane = image.getPlanes()[0];
            int width = image.getWidth(), height = image.getHeight();
            int paddedWidth = plane.getRowStride() / plane.getPixelStride();
            if (padded == null || padded.getWidth() != paddedWidth || padded.getHeight() != height) {
                if (padded != null) padded.recycle();
                padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
            }
            var pixels = plane.getBuffer();
            int byteCount = padded.getByteCount();
            if (pixels.remaining() < byteCount) {
                // Some devices omit the alignment bytes after the final row.
                if (rowBuffer == null || rowBuffer.capacity() < byteCount) {
                    rowBuffer = java.nio.ByteBuffer.allocate(byteCount);
                }
                rowBuffer.clear();
                rowBuffer.put(pixels).position(0);
                pixels = rowBuffer;
            }
            padded.copyPixelsFromBuffer(pixels);
            Bitmap content = padded;
            float scale = Math.min(1f, (float) plan.edge() / Math.max(width, height));
            if (paddedWidth != width || scale < 1f) {
                int w = Math.max(1, Math.round(width * scale)), h = Math.max(1, Math.round(height * scale));
                if (output == null || output.getWidth() != w || output.getHeight() != h) {
                    if (output != null) output.recycle();
                    output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    outputCanvas = new Canvas(output);
                    outputRect.set(0, 0, w, h);
                }
                imageRect.set(0, 0, width, height);
                outputCanvas.drawBitmap(padded, imageRect, outputRect, downscale);
                content = output;
            }
            jpeg.reset();
            if (!content.compress(Bitmap.CompressFormat.JPEG, plan.quality(), jpeg)) return;
            encodeTime += SystemClock.elapsedRealtimeNanos() - now;
            encoded++;
            bytes += jpeg.size();
            if (jpeg.size() > FrameQuality.MAX_FRAME_BYTES) {
                quality.oversized();
                blocked++;
            } else if (geometryConfirmed) session.frame(jpeg.toByteArray());
        } catch (RuntimeException ignored) { /* image discarded if the system tears down the display */ }
    }

    private void sample(HostSession session, long now) {
        if (sampleStart == 0) sampleStart = now;
        long elapsed = now - sampleStart;
        if (elapsed < 750_000_000L) return;
        int drops = session.takePressure();
        double average = encoded == 0 ? 0 : (double) encodeTime / encoded;
        double meanKiB = encoded == 0 ? 0 : bytes / (encoded * 1024d);
        FrameQuality.Plan plan = quality.current();
        Log.d(Relay.LOG, String.format(Locale.ROOT,
                "capture mode=%s cap=%d encode_fps=%.1f encode_ms=%.1f frame_kib=%.1f edge=%d quality=%d blocked=%d dropped=%d",
                session.usesHttp() ? "http" : "ws", plan.fps(), encoded * 1e9 / elapsed,
                average / 1e6, meanKiB,
                plan.edge(), plan.quality(), blocked, drops));
        quality.sample(encoded, blocked + drops, average, meanKiB);
        sampleStart = now;
        encoded = blocked = 0;
        bytes = encodeTime = 0;
    }

    private boolean currentGeometry() {
        if (size == null || display == null || display.getRotation() != rotation) return false;
        Point actual = new Point();
        display.getRealSize(actual);
        return size.equals(actual);
    }

    private boolean locked() { return getSystemService(KeyguardManager.class).isKeyguardLocked(); }

    private void confirmGeometry() {
        if (host == null || HostSession.active != host) return;
        geometryConfirmed = true;
        host.geometryReady();
    }

    void dispatch(double x, double y, double endX, double endY, int durationMs, boolean swipe) {
        if (host == null || HostSession.active != host || !geometryConfirmed || locked() || !currentGeometry()) return;
        // No remote gestures on the local voice UI, incoming invitation or system permission prompt.
        if (host.protectingMic || (host.voice != null && (HostSession.observer != null ||
                host.voice.state() == local.phoneassist.voice.VoiceManager.State.INCOMING))) return;
        if (!coordinate(x) || !coordinate(y) || !coordinate(endX) || !coordinate(endY) ||
                (swipe && (durationMs < 100 || durationMs > 650))) return;
        TapAccessibility.gesture(pixel(x, size.x), pixel(y, size.y), pixel(endX, size.x), pixel(endY, size.y),
                durationMs, swipe, display.getDisplayId());
    }

    private static boolean coordinate(double value) { return Double.isFinite(value) && value >= 0 && value < 1; }
    private static float pixel(double position, int size) { return (float) Math.min(position * size, size - 1); }

    void endCapture() {
        stopping = true;
        geometryConfirmed = false;
        stopSelf();
    }

    private void stop(String reason) {
        geometryConfirmed = false;
        if (host != null && HostSession.active == host) host.end(reason);
        else stopSelf();
    }

    @Override public void onDestroy() {
        stopping = true;
        stop("录屏服务已结束");
        if (screenOffListening) unregisterReceiver(screenOff);
        if (displayListening) {
            getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        }
        if (virtual != null) virtual.release();
        if (projection != null) {
            projection.unregisterCallback(projectionEvents);
            projection.stop();
        }
        if (reader != null) {
            reader.setOnImageAvailableListener(null, null);
            imageHandler.removeCallbacksAndMessages(null);
            imageHandler.post(() -> {
                reader.close();
                if (padded != null) padded.recycle();
                if (output != null) output.recycle();
            });
        }
        if (imaging != null) imaging.quitSafely();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
