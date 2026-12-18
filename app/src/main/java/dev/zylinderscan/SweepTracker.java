package dev.zylinderscan;

import java.util.ArrayDeque;

/**
 * Follows the swing around the door edge from the camera pose only (no image analysis).
 * Yaw is the signed rotation of the viewing direction about gravity, relative to the view at the screw tap (from the
 * front); turning the view to the left (from the left side over the faceplate to the right side) counts positive.
 * Rotations only: ARCore's rotation is drift-free enough (the tap pose drifted 5 cm but under 1 degree in a real scan).
 * The capture needs both sides, in any order: the camera at least SIDE_TARGET_DEG to the left (yaw negative) and to
 * the right.
 */
final class SweepTracker {
    /**
     * Swing to each side of the tap view (degrees). Synthetic 1920 px scans with pose noise (0.03 deg, 0.2 mm, scale
     * 1.03; 6 seeds) were off by up to 1.35 mm at 40 degrees, 0.65 at 50, 0.60 at 60 and 0.55 at 70; real scans that
     * reached only 32 degrees missed the rosette. b19: 70, because the capture ended the second side exactly at the
     * target (a real b17 scan: left 72.4, right 60.1 degrees, right rosette covered 0.26 of its rim, under the 0.4 gate).
     */
    static final double SIDE_TARGET_DEG = 70;
    /** At the time limit each side needs this part of SIDE_TARGET_DEG (50 degrees) for an analysis. */
    static final double ANALYSE_FRACTION = 50.0 / 70;
    private static final long SPEED_WINDOW_NS = 500_000_000L;
    private static final double FAST_DEG_PER_S = 25;
    private static final long SLOW_HINT_NS = 1_000_000_000L;

    private final ArrayDeque<double[]> recent = new ArrayDeque<>();
    private double[] reference;
    private boolean started;
    private double rawYaw;
    private double yaw;
    private double minYaw;
    private double maxYaw;
    private long slowUntilNs;

    /** Yaw zero at the first pose. */
    SweepTracker() {
    }

    /** Yaw zero at this viewing direction (the screw tap), in the frame of the later updates; null: first pose. */
    SweepTracker(double[] referenceForward, double[] up) {
        if (referenceForward != null) reference = horizontal(referenceForward, up);
    }

    /**
     * forward: camera viewing direction, up: gravity up, both in the same (anchor) frame.
     * Returns false when the camera points almost straight up or down and the yaw is undefined.
     */
    boolean update(double[] forward, double[] up, long timestampNs) {
        double[] h = horizontal(forward, up);
        if (h == null) return false;
        if (reference == null) reference = h;
        double[] u = Geo.unit(up);
        double angle = Math.toDegrees(Math.atan2(Geo.dot(u, Geo.cross(reference, h)), Geo.dot(reference, h)));
        if (!started) {
            started = true;
            rawYaw = angle;
            yaw = angle;
            minYaw = angle;
            maxYaw = angle;
            recent.addLast(new double[]{timestampNs, yaw});
            return true;
        }
        double delta = angle - rawYaw;
        delta -= 360 * Math.rint(delta / 360);
        rawYaw = angle;
        yaw += delta;
        minYaw = Math.min(minYaw, yaw);
        maxYaw = Math.max(maxYaw, yaw);
        trackSpeed(timestampNs);
        return true;
    }

    private static double[] horizontal(double[] forward, double[] up) {
        double[] u = Geo.unit(up);
        double[] h = Geo.axpy(forward, -Geo.dot(forward, u), u);
        double length = Geo.norm(h);
        if (length < 0.2 * Geo.norm(forward)) return null;
        return Geo.scale(h, 1 / length);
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

    /** 0..1 of the swing to the left side, never decreasing. */
    double left() {
        return started ? Math.max(0, Math.min(1, -minYaw / SIDE_TARGET_DEG)) : 0;
    }

    /** 0..1 of the swing to the right side, never decreasing. */
    double right() {
        return started ? Math.max(0, Math.min(1, maxYaw / SIDE_TARGET_DEG)) : 0;
    }

    /** Furthest swing to the left side, degrees (0 before the first pose). */
    double leftDeg() {
        return started ? Math.max(0, -minYaw) : 0;
    }

    /** Furthest swing to the right side, degrees. */
    double rightDeg() {
        return started ? Math.max(0, maxYaw) : 0;
    }

    /** 0..1 of both sides together. */
    double progress() {
        return 0.5 * (left() + right());
    }

    /** Current direction on the guide arc: 0 = left target, 0.5 = tap view, 1 = right target. */
    double position() {
        return Math.max(-0.1, Math.min(1.1, 0.5 + yaw / (2 * SIDE_TARGET_DEG)));
    }

    boolean complete() {
        return left() >= 1 && right() >= 1;
    }

    /** Both sides far enough for an analysis when the time is up. */
    boolean enough() {
        return left() >= ANALYSE_FRACTION && right() >= ANALYSE_FRACTION;
    }

    /**
     * Where to swing on: -1 left, +1 right, 0 both sides done. Left first, unless the swing already went a good way
     * to the right and not to the left.
     */
    int next() {
        boolean leftDone = left() >= 1, rightDone = right() >= 1;
        if (leftDone && rightDone) return 0;
        if (leftDone) return 1;
        if (rightDone) return -1;
        return right() >= 0.3 && left() < 0.3 ? 1 : -1;
    }

    boolean tooFast(long timestampNs) {
        return timestampNs < slowUntilNs;
    }
}
