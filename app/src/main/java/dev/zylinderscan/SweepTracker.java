package dev.zylinderscan;

import java.util.ArrayDeque;

/**
 * Follows the swing around the door edge from the camera pose only (no image analysis).
 * Yaw is the signed rotation of the viewing direction about gravity, relative to the first pose;
 * swinging from the left side over the faceplate to the right side counts positive.
 */
final class SweepTracker {
    static final double TARGET_DEG = 140;
    private static final long SPEED_WINDOW_NS = 500_000_000L;
    private static final double FAST_DEG_PER_S = 25;
    private static final long SLOW_HINT_NS = 1_000_000_000L;

    private final ArrayDeque<double[]> recent = new ArrayDeque<>();
    private double[] reference;
    private double rawYaw;
    private double yaw;
    private double maxYaw;
    private long slowUntilNs;

    /**
     * forward: camera viewing direction, up: gravity up, both in the same (anchor) frame.
     * Returns false when the camera points almost straight up or down and the yaw is undefined.
     */
    boolean update(double[] forward, double[] up, long timestampNs) {
        double[] u = Geo.unit(up);
        double[] h = Geo.axpy(forward, -Geo.dot(forward, u), u);
        double length = Geo.norm(h);
        if (length < 0.2 * Geo.norm(forward)) return false;
        h = Geo.scale(h, 1 / length);
        if (reference == null) {
            reference = h;
            recent.addLast(new double[]{timestampNs, 0});
            return true;
        }
        double angle = Math.toDegrees(Math.atan2(Geo.dot(u, Geo.cross(reference, h)), Geo.dot(reference, h)));
        double delta = angle - rawYaw;
        delta -= 360 * Math.rint(delta / 360);
        rawYaw = angle;
        yaw += delta;
        maxYaw = Math.max(maxYaw, yaw);
        trackSpeed(timestampNs);
        return true;
    }

    /** Net turn over the last 0.5 s above 25 deg/s shows the hint for at least one second. */
    private void trackSpeed(long now) {
        recent.addLast(new double[]{now, yaw});
        // Keep the newest sample that is at least one window old as the reference.
        while (recent.size() > 1) {
            double[] first = recent.pollFirst();
            if (now - (long) recent.peekFirst()[0] < SPEED_WINDOW_NS) {
                recent.addFirst(first);
                break;
            }
        }
        double[] oldest = recent.peekFirst();
        double seconds = (now - (long) oldest[0]) / 1e9;
        if (seconds >= 0.9 * SPEED_WINDOW_NS / 1e9 && Math.abs(yaw - oldest[1]) / seconds > FAST_DEG_PER_S) {
            slowUntilNs = now + SLOW_HINT_NS;
        }
    }

    double yaw() {
        return yaw;
    }

    /** 0..1 of the target swing, never decreasing. */
    double progress() {
        return Math.max(0, Math.min(1, maxYaw / TARGET_DEG));
    }

    /** Current direction on the guide arc, 0 = start, 1 = target; may leave the range slightly. */
    double position() {
        return Math.max(-0.1, Math.min(1.1, yaw / TARGET_DEG));
    }

    /** 0 left side, 1 faceplate, 2 right side; boundaries at a third and two thirds of the swing. */
    int step() {
        double p = progress();
        return p < 1 / 3.0 ? 0 : p < 2 / 3.0 ? 1 : 2;
    }

    boolean complete() {
        return maxYaw >= TARGET_DEG;
    }

    boolean tooFast(long timestampNs) {
        return timestampNs < slowUntilNs;
    }
}
