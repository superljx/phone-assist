package local.phoneassist;

/** Start small, shed load quickly, and increase detail after sustained headroom. */
final class FrameQuality {
    static final int LEGACY_EDGE = 720;
    static final int VIEW_EDGE = 1_280; // Also decodes existing 0.2.5 hosts.
    static final int CAPTURE_EDGE = 960;
    static final int MAX_FRAME_BYTES = 96 * 1024;

    record Plan(int edge, int quality, int fps, int meanKiB) { }

    private static final Plan[] PLANS = {
            new Plan(480, 45, 15, 20),
            new Plan(560, 53, 24, 25),
            new Plan(640, 57, 30, 32),
            new Plan(720, 64, 30, 42),
            new Plan(960, 72, 30, 68),
    };
    private final int ceiling;
    private int step = 2, stable;

    FrameQuality(int viewerEdge) { ceiling = viewerEdge >= CAPTURE_EDGE ? 4 : 3; }

    int captureEdge() { return PLANS[ceiling].edge(); }

    Plan current() { return PLANS[step]; }

    void oversized() { downgrade(1); }

    void sample(int frames, int pressure, double encodeNanos, double meanKiB) {
        Plan current = current();
        double interval = 1_000_000_000.0 / current.fps();
        if (pressure >= Math.max(3, frames / 3)) {
            downgrade(pressure >= Math.max(6, frames) ? 2 : 1);
        } else if (meanKiB > current.meanKiB() || encodeNanos > interval * .72) {
            downgrade(1);
        } else if (pressure == 0 && frames >= current.fps() * .54 && encodeNanos < interval * .58 &&
                   meanKiB < current.meanKiB() * .85) {
            // Samples are 750 ms apart. Don't ramp up on an idle screen or during a short lull.
            if (++stable >= 7) {
                step = Math.min(ceiling, step + 1);
                stable = 0;
            }
        } else stable = 0;
    }

    private void downgrade(int steps) {
        step = Math.max(0, step - steps);
        stable = 0;
    }
}
