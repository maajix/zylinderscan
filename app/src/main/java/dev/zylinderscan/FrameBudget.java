package dev.zylinderscan;

import java.util.HashSet;
import java.util.Set;

/**
 * Which camera frames a scan keeps: one per YAW_BIN_DEG of swing, at least MIN_INTERVAL_NS apart, and only within
 * SIDE_BINS bins on each side of the tap view. Swinging back over a range already filmed adds nothing, and a long
 * swing to one side cannot use up the frames of the other (b13 kept 60 in all: a swing to -72 degrees left frames
 * only up to +48 on the right, and that rosette was fitted from 8 frames).
 */
final class FrameBudget {
    static final double YAW_BIN_DEG = 2;
    /** Bins per side: SweepTracker.SIDE_TARGET_DEG plus 4 degrees of overshoot. */
    static final int SIDE_BINS = (int) Math.ceil((SweepTracker.SIDE_TARGET_DEG + 4) / YAW_BIN_DEG);
    static final int MAX_FRAMES = 2 * SIDE_BINS;
    static final long MIN_INTERVAL_NS = 150_000_000L;

    private final Set<Integer> bins = new HashSet<>();
    private long lastNs;
    private int taken;

    /** Whether a frame at this time (ns, 0 = unknown) and swing angle (SweepTracker yaw) would be kept. */
    boolean wants(long timestampNs, double yawDeg) {
        if (taken >= MAX_FRAMES || timestampNs == 0) return false;
        int bin = bin(yawDeg);
        if (bin < -SIDE_BINS || bin >= SIDE_BINS) return false;
        return taken == 0 || timestampNs - lastNs >= MIN_INTERVAL_NS && !bins.contains(bin);
    }

    /** The frame asked for with wants() was kept. */
    void taken(long timestampNs, double yawDeg) {
        bins.add(bin(yawDeg));
        lastNs = timestampNs;
        taken++;
    }

    int count() {
        return taken;
    }

    private static int bin(double yawDeg) {
        return (int) Math.floor(yawDeg / YAW_BIN_DEG);
    }
}
