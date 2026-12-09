package local.phoneassist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

public final class TapAccessibility extends AccessibilityService {
    private static TapAccessibility service;
    private long busyUntil;

    static boolean ready() { return service != null; }

    static void gesture(float x, float y, float endX, float endY, int ms, boolean swipe, int displayId) {
        TapAccessibility instance = service;
        long now = SystemClock.elapsedRealtime();
        if (instance == null || now < instance.busyUntil) return;
        Path path = new Path();
        path.moveTo(x, y);
        if (swipe) path.lineTo(endX, endY);
        GestureDescription gesture = new GestureDescription.Builder().setDisplayId(displayId)
                .addStroke(new GestureDescription.StrokeDescription(path, 0, ms)).build();
        if (instance.dispatchGesture(gesture, null, null)) instance.busyUntil = now + ms;
    }

    @Override protected void onServiceConnected() {
        service = this;
        if (HostSession.active != null && HostSession.active.phase == HostSession.Phase.REQUESTED) {
            HostSession.changed();
        }
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { revoke(); }
    @Override public boolean onUnbind(Intent intent) {
        revoke();
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        revoke();
        super.onDestroy();
    }

    private void revoke() {
        if (service != this) return;
        service = null;
        if (HostSession.active != null && HostSession.active.canTap) {
            HostSession.active.end("操控权限已关闭，共享结束");
        }
    }
}
