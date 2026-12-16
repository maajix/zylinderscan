package dev.zylinderscan;

import dev.zylinderscan.CylinderAnalyzer.Circle3;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Finds countersunk screw heads: per-frame circle candidates, grouped across frames by triangulation. */
final class ScrewFinder {
    /** A circular edge in one frame (full-resolution pixels). */
    record Candidate(int frame, double u, double v, double r, double coverage) {}

    /** One physical screw seen in several frames. */
    record Track(double[] point, double radiusM, List<Candidate> observations) {}

    private static final int MIN_DOWN_RADIUS = 6, MAX_DOWN_RADIUS = 32;
    private static final int RAYS = 72;
    private static final double NOISE_PEAK_FACTOR = 3.5;

    private ScrewFinder() {}

    static List<Candidate> detect(ScanFrame f, int frameIndex, EdgeMap e) {
        int w = f.width / 2, h = f.height / 2;
        int[] acc = new int[w * h];
        for (int k = 0; k < e.count; k++) {
            if (e.mag[k] < 6f) continue;
            float xd = (e.u[k] - 0.5f) * 0.5f, yd = (e.v[k] - 0.5f) * 0.5f;
            for (int r = MIN_DOWN_RADIUS; r <= MAX_DOWN_RADIUS; r++) {
                for (int s = -1; s <= 1; s += 2) {
                    int x = Math.round(xd + s * r * e.nx[k]), y = Math.round(yd + s * r * e.ny[k]);
                    if (x >= 0 && y >= 0 && x < w && y < h) acc[y * w + x]++;
                }
            }
        }
        int[] box = new int[w * h];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x, s = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) s += acc[i + dy * w + dx];
                box[i] = s;
            }
        }
        List<int[]> peaks = new ArrayList<>();
        for (int y = 4; y < h - 4; y++) {
            for (int x = 4; x < w - 4; x++) {
                int i = y * w + x, b = box[i];
                if (b < 45) continue;
                boolean max = true;
                for (int dy = -4; dy <= 4 && max; dy++) {
                    for (int dx = -4; dx <= 4; dx++) {
                        int j = i + dy * w + dx;
                        if (j != i && (box[j] > b || (box[j] == b && j < i))) {
                            max = false;
                            break;
                        }
                    }
                }
                if (max) peaks.add(new int[]{x, y, b});
            }
        }
        peaks.sort((a, b) -> Integer.compare(b[2], a[2]));
        List<Candidate> out = new ArrayList<>();
        for (int k = 0; k < Math.min(24, peaks.size()); k++) {
            int[] p = peaks.get(k);
            Candidate c = refine(f, frameIndex, 2 * p[0] + 0.5, 2 * p[1] + 0.5);
            if (c == null) continue;
            boolean duplicate = false;
            for (Candidate o : out) {
                if (Math.hypot(o.u - c.u, o.v - c.v) < 0.5 * Math.min(o.r, c.r)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) out.add(c);
        }
        return out;
    }

    /** Edge radii along each ray from (u, v); the outermost circular edge wins. */
    static Candidate refine(ScanFrame f, int frameIndex, double u, double v) {
        double rMin = 2 * MIN_DOWN_RADIUS - 2, rMax = 2 * MAX_DOWN_RADIUS + 6;
        double radius = Double.NaN;
        double cu = u, cv = v;
        double coverage = 0;
        for (int iter = 0; iter < 4; iter++) {
            List<double[]> peaksPerRay = new ArrayList<>();
            int steps = (int) ((rMax - rMin) / 0.5);
            int[] hist = new int[steps + 2];
            List<double[]> rays = new ArrayList<>();
            double[][] diffs = new double[RAYS][];
            double[] all = new double[RAYS * (steps + 3)];
            int nAll = 0;
            for (int k = 0; k < RAYS; k++) {
                double a = 2 * Math.PI * k / RAYS, ca = Math.cos(a), sa = Math.sin(a);
                double[] prof = new double[steps + 3];
                boolean ok = true;
                for (int i = 0; i < prof.length; i++) {
                    double r = rMin - 0.5 + i * 0.5;
                    // Mean of three samples 1 px apart along the tangent: lowers pixel noise by about sqrt(3)
                    // and leaves a circular edge in place (the radial offset at r = 12 px is 0.04 px).
                    double px = cu + r * ca, py = cv + r * sa;
                    prof[i] = (f.sample(px, py) + f.sample(px - sa, py + ca) + f.sample(px + sa, py - ca)) / 3;
                    if (Double.isNaN(prof[i])) {
                        ok = false;
                        break;
                    }
                }
                if (!ok) continue;
                double[] d = new double[prof.length];
                for (int i = 1; i < prof.length - 1; i++) {
                    d[i] = Math.abs(prof[i + 1] - prof[i - 1]);
                    all[nAll++] = d[i];
                }
                diffs[k] = d;
            }
            // Peak threshold above the image noise: most ray samples are not on an edge, so the median
            // derivative measures noise. 4.5 x median is about 3 sigma of the derivative noise.
            double peakMin = 6;
            if (nAll > 0) {
                double[] sorted = java.util.Arrays.copyOf(all, nAll);
                java.util.Arrays.sort(sorted);
                peakMin = Math.max(6, NOISE_PEAK_FACTOR * sorted[nAll / 2]);
            }
            for (int k = 0; k < RAYS; k++) {
                double[] d = diffs[k];
                if (d == null) {
                    rays.add(null);
                    continue;
                }
                List<Double> list = new ArrayList<>();
                for (int i = 2; i < d.length - 2; i++) {
                    if (d[i] >= peakMin && d[i] >= d[i - 1] && d[i] > d[i + 1]) {
                        double den = d[i - 1] - 2 * d[i] + d[i + 1];
                        double delta = den < 0 ? 0.5 * (d[i - 1] - d[i + 1]) / den : 0;
                        double r = rMin - 0.5 + (i + delta) * 0.5;
                        list.add(r);
                        if (Double.isNaN(radius)) hist[Math.max(0, Math.min(steps + 1, (int) Math.round((r - rMin) / 0.5)))]++;
                    }
                }
                double[] arr = new double[list.size()];
                for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
                rays.add(arr);
            }
            if (Double.isNaN(radius)) {
                double best = -1;
                for (int i = 2; i < hist.length - 2; i++) {
                    double s = hist[i - 2] + hist[i - 1] + hist[i] + hist[i + 1] + hist[i + 2];
                    if (s >= 0.45 * RAYS) best = rMin + i * 0.5;
                }
                if (best < 0) return null;
                radius = best;
            }
            double tol = iter == 0 ? Math.max(3, 0.2 * radius) : Math.max(2, 0.12 * radius);
            List<double[]> pts = new ArrayList<>();
            for (int k = 0; k < RAYS; k++) {
                double[] arr = rays.get(k);
                if (arr == null) continue;
                double a = 2 * Math.PI * k / RAYS;
                double pick = Double.NaN, bestErr = tol;
                for (double r : arr) {
                    double err = Math.abs(r - radius);
                    if (err <= bestErr) {
                        bestErr = err;
                        pick = r;
                    }
                }
                if (!Double.isNaN(pick)) pts.add(new double[]{cu + pick * Math.cos(a), cv + pick * Math.sin(a)});
            }
            coverage = (double) pts.size() / RAYS;
            if (coverage < 0.55) return null;
            double[] fit = fitCircle(pts);
            if (fit == null) return null;
            double shift = Math.hypot(fit[0] - cu, fit[1] - cv);
            cu = fit[0];
            cv = fit[1];
            radius = fit[2];
            if (fit[3] > Math.max(1.5, 0.08 * radius)) return null;
            if (shift < 0.05) break;
        }
        if (radius < rMin || radius > rMax) return null;
        return new Candidate(frameIndex, cu, cv, radius, coverage);
    }

    /** Algebraic circle fit; returns {u, v, r, rms} or null. */
    static double[] fitCircle(List<double[]> pts) {
        int n = pts.size();
        if (n < 6) return null;
        double mx = 0, my = 0;
        for (double[] p : pts) {
            mx += p[0];
            my += p[1];
        }
        mx /= n;
        my /= n;
        double suu = 0, svv = 0, suv = 0, suuu = 0, svvv = 0, suvv = 0, svuu = 0;
        for (double[] p : pts) {
            double x = p[0] - mx, y = p[1] - my;
            suu += x * x;
            svv += y * y;
            suv += x * y;
            suuu += x * x * x;
            svvv += y * y * y;
            suvv += x * y * y;
            svuu += y * x * x;
        }
        double[] sol = Geo.solve(new double[][]{{suu, suv}, {suv, svv}},
                new double[]{0.5 * (suuu + suvv), 0.5 * (svvv + svuu)});
        if (sol == null) return null;
        double r = Math.sqrt(sol[0] * sol[0] + sol[1] * sol[1] + (suu + svv) / n);
        double cu = sol[0] + mx, cv = sol[1] + my, ss = 0;
        for (double[] p : pts) {
            double e = Math.hypot(p[0] - cu, p[1] - cv) - r;
            ss += e * e;
        }
        return new double[]{cu, cv, r, Math.sqrt(ss / n)};
    }

    /** Groups candidates of different frames that triangulate to one small circle; tracks seen in fewer than minFrames are dropped. */
    static List<Track> track(List<ScanFrame> frames, List<List<Candidate>> perFrame, int minFrames) {
        List<double[]> hyps = new ArrayList<>();
        int n = frames.size();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                ScanFrame a = frames.get(i), b = frames.get(j);
                if (Geo.angleDeg(a.forward(), b.forward()) < 3 && Geo.norm(Geo.sub(a.center(), b.center())) < 0.02) continue;
                for (Candidate ca : perFrame.get(i)) {
                    double[] ra = a.ray(ca.u, ca.v);
                    for (Candidate cb : perFrame.get(j)) {
                        double[] rb = b.ray(cb.u, cb.v);
                        if (Geo.angleDeg(ra, rb) < 2.5) continue;
                        double[] x = Geo.closestRays(a.center(), ra, b.center(), rb);
                        if (x == null || x[4] <= 0.05 || x[5] <= 0.05 || x[4] > 1.2 || x[5] > 1.2 || x[3] > 0.0015) continue;
                        double[] p = {x[0], x[1], x[2]};
                        double radA = ca.r * x[4] / a.fx, radB = cb.r * x[5] / b.fx;
                        if (Math.abs(radA - radB) > 0.2 * Math.max(radA, radB)) continue;
                        double rad = 0.5 * (radA + radB);
                        if (rad < 0.0025 || rad > 0.0075) continue;
                        hyps.add(new double[]{p[0], p[1], p[2], rad});
                    }
                }
            }
        }
        List<Track> tracks = new ArrayList<>();
        boolean[][] used = new boolean[n][];
        for (int i = 0; i < n; i++) used[i] = new boolean[perFrame.get(i).size()];
        while (true) {
            Track best = null;
            int[] bestPicks = null;
            for (double[] h : hyps) {
                int[] picks = new int[n];
                Arrays.fill(picks, -1);
                List<Candidate> obs = new ArrayList<>();
                double[] point = {h[0], h[1], h[2]};
                for (int i = 0; i < n; i++) {
                    ScanFrame f = frames.get(i);
                    double[] q = f.project(point);
                    if (q == null) continue;
                    double expect = h[3] * f.fx / q[2];
                    double bestD = Math.max(3, 0.15 * expect);
                    List<Candidate> cs = perFrame.get(i);
                    for (int k = 0; k < cs.size(); k++) {
                        Candidate c = cs.get(k);
                        if (used[i][k]) continue;
                        double d = Math.hypot(c.u - q[0], c.v - q[1]);
                        if (d < bestD && Math.abs(c.r - expect) < 0.25 * expect) {
                            bestD = d;
                            picks[i] = k;
                        }
                    }
                    if (picks[i] >= 0) obs.add(cs.get(picks[i]));
                }
                if (best == null || obs.size() > best.observations().size()) {
                    best = new Track(point, h[3], obs);
                    bestPicks = picks;
                }
            }
            if (best == null || best.observations().size() < minFrames) break;
            for (int i = 0; i < n; i++) if (bestPicks[i] >= 0) used[i][bestPicks[i]] = true;
            tracks.add(retriangulate(frames, best));
            final double[] taken = best.point();
            hyps.removeIf(h -> Geo.norm(Geo.sub(new double[]{h[0], h[1], h[2]}, taken)) < 0.006);
            if (tracks.size() >= 6) break;
        }
        return tracks;
    }

    /** Least-squares intersection of all observation rays. */
    private static Track retriangulate(List<ScanFrame> frames, Track t) {
        double[][] a = new double[3][3];
        double[] b = new double[3];
        double radius = 0;
        for (Candidate c : t.observations()) {
            ScanFrame f = frames.get(c.frame());
            double[] d = f.ray(c.u(), c.v()), o = f.center();
            for (int r = 0; r < 3; r++) {
                for (int s = 0; s < 3; s++) {
                    double m = (r == s ? 1 : 0) - d[r] * d[s];
                    a[r][s] += m;
                    b[r] += m * o[s];
                }
            }
        }
        double[] p = Geo.solve(a, b);
        if (p == null) p = t.point();
        for (Candidate c : t.observations()) {
            ScanFrame f = frames.get(c.frame());
            double[] q = f.project(p);
            radius += q == null ? t.radiusM() : c.r() * q[2] / f.fx;
        }
        return new Track(p, radius / t.observations().size(), t.observations());
    }

    /** Initial 3D circle for a track: normal faces the observing cameras on average. */
    static Circle3 initialCircle(List<ScanFrame> frames, Track t) {
        double[] toward = new double[3];
        for (Candidate c : t.observations()) {
            ScanFrame f = frames.get(c.frame());
            toward = Geo.add(toward, Geo.unit(Geo.sub(f.center(), t.point())));
        }
        return new Circle3(t.point(), Geo.unit(toward), t.radiusM());
    }
}
