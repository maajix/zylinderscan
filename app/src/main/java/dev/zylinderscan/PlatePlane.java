package dev.zylinderscan;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Direction of the faceplate from the 3D points of the pose refinement.
 *
 * The analyzer takes the door direction from the normal of the screw head circle. That circle is 9 mm wide, so its
 * normal tilts easily: on real scans it was 14-20 deg off in 2 of 5 scans, and the rosette search then looks along the
 * wrong axis. The faceplate around the screw is a vertical strip of metal 16-24 mm wide and 200+ mm long; the points on
 * it give its plane within a few degrees.
 */
final class PlatePlane {
    static double SWITCH_DEG = 5;          // use the plate when the screw normal differs by more (horizontal angle)
    static double STRIP_M = 0.015;         // horizontal distance from the vertical line through the screw
    static double HEIGHT_M = 0.15;
    static int MIN_INLIERS = 25;
    private static final double TOL_M = 0.001;

    private PlatePlane() {}

    /** Unit normal of the vertical plane through most points near the screw, or null when too few points agree. */
    static double[] normal(List<double[]> points, double[] screw, double[] up) {
        if (points == null || points.size() < MIN_INLIERS) return null;
        double[] g = Geo.unit(up);
        List<double[]> sel = new ArrayList<>();
        for (double[] p : points) {
            double[] d = Geo.sub(p, screw);
            double v = Geo.dot(d, g);
            if (Math.abs(v) <= HEIGHT_M && Geo.norm(Geo.sub(d, Geo.scale(g, v))) <= STRIP_M) sel.add(p);
        }
        if (sel.size() < MIN_INLIERS) return null;
        Random rnd = new Random(7);
        double[] bestN = null, bestP = null;
        int best = -1;
        double maxTilt = Math.sin(Math.toRadians(20));
        for (int it = 0; it < 2000; it++) {
            double[] p0 = sel.get(rnd.nextInt(sel.size())), p1 = sel.get(rnd.nextInt(sel.size())), p2 = sel.get(rnd.nextInt(sel.size()));
            double[] n = Geo.cross(Geo.sub(p1, p0), Geo.sub(p2, p0));
            if (Geo.norm(n) < 1e-9) continue;
            n = Geo.unit(n);
            if (Math.abs(Geo.dot(n, g)) > maxTilt) continue;
            int c = 0;
            for (double[] p : sel) if (Math.abs(Geo.dot(Geo.sub(p, p0), n)) < TOL_M) c++;
            if (c > best) { best = c; bestN = n; bestP = p0; }
        }
        if (best < MIN_INLIERS) return null;
        // Least squares on the inliers: smallest eigenvector of their scatter.
        List<double[]> inl = new ArrayList<>();
        double[] c = new double[3];
        for (double[] p : sel) {
            if (Math.abs(Geo.dot(Geo.sub(p, bestP), bestN)) < TOL_M) { inl.add(p); c = Geo.add(c, p); }
        }
        c = Geo.scale(c, 1.0 / inl.size());
        double[][] s = new double[3][3];
        for (double[] p : inl) {
            double[] q = Geo.sub(p, c);
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) s[i][j] += q[i] * q[j];
        }
        for (int i = 0; i < 3; i++) s[i][i] += 1e-12;
        double[] n = bestN;
        for (int it = 0; it < 40; it++) {
            double[] x = Geo.solve(s, n);
            if (x == null) break;
            n = Geo.unit(x);
        }
        return Math.abs(Geo.dot(n, g)) > maxTilt ? bestN : n;
    }
}
