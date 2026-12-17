package dev.zylinderscan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Re-measures the tapped screw during the recording: each saved frame snaps the screw head near where the current
 * estimate projects, and the rays through these snaps are intersected (least squares). The point from the screw
 * size in the single tap image is off by 6 to 40 mm in depth; after a few degrees of swing the rays fix it.
 * Anchor coordinates (metres), the same frame as the saved frames. Only guidance (yellow dot, distance hints).
 */
final class LockRefiner {
    static final double SNAP_WINDOW_PX = 60;
    // A snap is a ray; it counts while it passes this close to the estimate (before / after the first move).
    static final double FIRST_GATE_MM = 40, GATE_MM = 6;
    // Rays kept for the solution, and how far the swing must have turned before the point moves.
    static final double INLIER_MM = 4, MIN_SPREAD_DEG = 6;
    static final int MIN_RAYS = 4;
    // The estimate never leaves this distance from the tapped point (another screw or a mis-snap).
    static final double MAX_SHIFT_MM = 80;

    private final double[] start;
    private volatile double[] estimate;
    private final List<double[][]> rays = new ArrayList<>();
    private volatile int movedAt = -1;
    private int snaps, rejected, frames;
    private final ExecutorService worker;
    private final AtomicBoolean busy = new AtomicBoolean();

    /** async: snaps run on an own thread and frames are dropped while it is busy (live); else offer() runs inline. */
    LockRefiner(double[] startInAnchor, boolean async) {
        start = startInAnchor.clone();
        estimate = start.clone();
        worker = async ? Executors.newSingleThreadExecutor() : null;
    }

    /** True when a frame would be taken now (lets the caller skip building it). */
    boolean idle() {
        return worker == null || !busy.get();
    }

    void offer(ScanFrame f) {
        if (worker == null) {
            process(f);
            return;
        }
        if (!busy.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    process(f);
                } catch (RuntimeException ignored) {
                    // Guidance only: a failed snap must not end the recording.
                } finally {
                    busy.set(false);
                }
            });
        } catch (RuntimeException e) {
            busy.set(false);
        }
    }

    void shutdown() {
        if (worker != null) worker.shutdownNow();
    }

    /** The point in anchor coordinates: the tap point until the rays have moved it. */
    double[] estimate() {
        return estimate.clone();
    }

    boolean moved() {
        return movedAt >= 0;
    }

    private synchronized void process(ScanFrame f) {
        frames++;
        double[] est = estimate;
        double[] p = f.project(est);
        if (p == null) return;
        ScrewFinder.Candidate c = ScrewFinder.snap(f, p[0], p[1], SNAP_WINDOW_PX);
        if (c == null) return;
        snaps++;
        double[][] ray = {f.center(), Geo.unit(f.ray(c.u(), c.v()))};
        if (distance(est, ray) * 1000 > (movedAt < 0 ? FIRST_GATE_MM : GATE_MM)) {
            rejected++;
            return;
        }
        rays.add(ray);
        if (rays.size() < MIN_RAYS || spreadDeg(rays) < MIN_SPREAD_DEG) return;
        double[] x = solve(rays);
        if (x == null) return;
        List<double[][]> in = new ArrayList<>();
        for (double[][] r : rays) if (distance(x, r) * 1000 < INLIER_MM) in.add(r);
        if (in.size() < MIN_RAYS || spreadDeg(in) < MIN_SPREAD_DEG) return;
        double[] x2 = solve(in);
        if (x2 == null || !Double.isFinite(x2[0] + x2[1] + x2[2]) || Geo.norm(Geo.sub(x2, start)) * 1000 > MAX_SHIFT_MM) return;
        estimate = x2;
        if (movedAt < 0) movedAt = f.index;
    }

    /** For scan.json: where the rays put the screw and how many frames gave them. */
    synchronized String summary() {
        double[] e = estimate;
        return String.format(Locale.ROOT, "{\"point_in_anchor_m\":[%.6f,%.6f,%.6f],\"shift_mm\":%.1f,\"rays\":%d,"
                        + "\"snaps\":%d,\"rejected\":%d,\"frames\":%d,\"moved_at_frame\":%d}",
                e[0], e[1], e[2], Geo.norm(Geo.sub(e, start)) * 1000, rays.size(), snaps, rejected, frames, movedAt);
    }

    static double[] solve(List<double[][]> rays) {
        double[][] a = new double[3][3];
        double[] b = new double[3];
        for (double[][] r : rays) {
            double[] o = r[0], d = r[1];
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    double m = (i == j ? 1 : 0) - d[i] * d[j];
                    a[i][j] += m;
                    b[i] += m * o[j];
                }
            }
        }
        return Geo.solve(a, b);
    }

    static double distance(double[] x, double[][] ray) {
        double[] v = Geo.sub(x, ray[0]);
        return Geo.norm(Geo.sub(v, Geo.scale(ray[1], Geo.dot(v, ray[1]))));
    }

    static double spreadDeg(List<double[][]> rays) {
        double minDot = 1;
        for (int i = 0; i < rays.size(); i++) {
            for (int j = i + 1; j < rays.size(); j++) minDot = Math.min(minDot, Geo.dot(rays.get(i)[1], rays.get(j)[1]));
        }
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, minDot))));
    }
}
