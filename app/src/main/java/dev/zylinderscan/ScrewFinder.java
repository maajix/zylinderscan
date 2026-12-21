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

    /** cos and sin of the ray angles of refine, for the native detect. */
    private static final double[] RAY_TRIG = rayTrig();

    private static double[] rayTrig() {
        double[] t = new double[2 * RAYS];
        for (int k = 0; k < RAYS; k++) {
            double a = 2 * Math.PI * k / RAYS;
            t[2 * k] = StrictMath.cos(a);
            t[2 * k + 1] = StrictMath.sin(a);
        }
        return t;
    }

    static List<Candidate> detect(ScanFrame f, int frameIndex, EdgeMap e) {
        if (Native.AVAILABLE && MIN_DOWN_RADIUS == 6 && MAX_DOWN_RADIUS == 32 && RAYS == 72) {
            double[] c = new double[4 * 24];
            int n = Native.screws(f.gray, f.width, f.height, e.u, e.v, e.nx, e.ny, e.mag, e.count, RAY_TRIG, c);
            if (n >= 0) {
                List<Candidate> out = new ArrayList<>();
                for (int k = 0; k < n; k++) out.add(new Candidate(frameIndex, c[4 * k], c[4 * k + 1], c[4 * k + 2], c[4 * k + 3]));
                return out;
            }
        }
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
                if (StrictMath.hypot(o.u - c.u, o.v - c.v) < 0.5 * Math.min(o.r, c.r)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) out.add(c);
        }
        return out;
    }

    /**
     * Search window around a tap, full-resolution image pixels. A finger misses by about 3 mm on the screen, about
     * 40 image pixels on a 1080 x 2400 phone; on scans 2 and 4 a 60 px window snapped taps 40-60 px off more often
     * than 30-40 px windows.
     */
    static final double TAP_WINDOW_PX = 60;

    /** Radius range (full-resolution pixels) of a head a user taps: about 4.6 mm at 0.2-0.6 m, inner rims included. */
    static final double NEAR_MIN_R_PX = 10, NEAR_MAX_R_PX = 34;
    private static final int NEAR_MIN_DOWN = 5, NEAR_MAX_DOWN = 17;

    /**
     * Circle candidates whose centre lies within win pixels of (u, v): a Hough vote over the edges around the window
     * only (unlike detect, which keeps the 24 strongest peaks of the whole frame and so misses weaker heads), at most
     * maxPeaks peaks, each refined. Edges are computed for the window alone, so this is cheap enough for one tap.
     */
    static List<Candidate> searchNear(ScanFrame f, int frameIndex, double u, double v, double win, int maxPeaks) {
        List<Candidate> out = new ArrayList<>();
        int w = f.width / 2, h = f.height / 2;
        int x0 = (int) Math.max(4, (u - win) / 2), x1 = (int) Math.min(w - 5, (u + win) / 2);
        int y0 = (int) Math.max(4, (v - win) / 2), y1 = (int) Math.min(h - 5, (v + win) / 2);
        if (x0 >= x1 || y0 >= y1) return out;
        int margin = NEAR_MAX_DOWN + 4;
        EdgeMap e = EdgeMap.detect(f, 3f, x0 - margin, y0 - margin, x1 + margin + 1, y1 + margin + 1);
        int bw = x1 - x0 + 5, bh = y1 - y0 + 5;
        int[] acc = new int[bw * bh];
        for (int k = 0; k < e.count; k++) {
            if (e.mag[k] < 6f) continue;
            float xd = (e.u[k] - 0.5f) * 0.5f, yd = (e.v[k] - 0.5f) * 0.5f;
            for (int r = NEAR_MIN_DOWN; r <= NEAR_MAX_DOWN; r++) {
                for (int s = -1; s <= 1; s += 2) {
                    int x = Math.round(xd + s * r * e.nx[k]) - (x0 - 2), y = Math.round(yd + s * r * e.ny[k]) - (y0 - 2);
                    if (x >= 0 && y >= 0 && x < bw && y < bh) acc[y * bw + x]++;
                }
            }
        }
        List<int[]> peaks = new ArrayList<>();
        for (int y = 1; y < bh - 1; y++) {
            for (int x = 1; x < bw - 1; x++) {
                int i = y * bw + x, b = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) b += acc[i + dy * bw + dx];
                if (b >= 20) peaks.add(new int[]{x + x0 - 2, y + y0 - 2, b});
            }
        }
        peaks.sort((a, b) -> Integer.compare(b[2], a[2]));
        List<int[]> kept = new ArrayList<>();
        for (int[] p : peaks) {
            boolean near = false;
            for (int[] q : kept) {
                if (Math.abs(p[0] - q[0]) <= 3 && Math.abs(p[1] - q[1]) <= 3) {
                    near = true;
                    break;
                }
            }
            if (!near) kept.add(p);
            if (kept.size() >= maxPeaks) break;
        }
        for (int[] p : kept) {
            Candidate c = refine(f, frameIndex, 2 * p[0] + 0.5, 2 * p[1] + 0.5);
            if (c == null || c.r < NEAR_MIN_R_PX || c.r > NEAR_MAX_R_PX) continue;
            if (StrictMath.hypot(c.u - u, c.v - v) > win) continue;
            boolean duplicate = false;
            for (Candidate o : out) {
                if (StrictMath.hypot(o.u - c.u, o.v - c.v) < 3 && Math.abs(o.r - c.r) < 2) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) out.add(c);
        }
        return out;
    }

    /**
     * The screw head a tap at (u, v) means, or null. Circles inside a bigger one (cross recess, inner rims) give way
     * to it; of the rest the one whose disc is nearest the tap wins, then the nearest centre. On scans 2 and 4
     * (taps 20-40 px off) this snapped right about twice as often on scan 2 as the nearest centre.
     */
    static Candidate snap(ScanFrame f, double u, double v, double win) {
        List<Candidate> cs = searchNear(f, 0, u, v, win, 10);
        Candidate best = null;
        double bestEdge = Double.MAX_VALUE, bestCentre = Double.MAX_VALUE;
        for (Candidate c : cs) {
            boolean inner = false;
            for (Candidate o : cs) {
                if (o != c && o.r > c.r && StrictMath.hypot(o.u - c.u, o.v - c.v) + c.r <= o.r + 2) {
                    inner = true;
                    break;
                }
            }
            if (inner) continue;
            double centre = StrictMath.hypot(c.u - u, c.v - v), edge = Math.max(0, centre - c.r);
            if (edge < bestEdge - 1e-9 || (edge < bestEdge + 1e-9 && centre < bestCentre)) {
                bestEdge = edge;
                bestCentre = centre;
                best = c;
            }
        }
        return best;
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
                double a = 2 * Math.PI * k / RAYS, ca = StrictMath.cos(a), sa = StrictMath.sin(a);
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
                if (!Double.isNaN(pick)) pts.add(new double[]{cu + pick * StrictMath.cos(a), cv + pick * StrictMath.sin(a)});
            }
            coverage = (double) pts.size() / RAYS;
            if (coverage < 0.55) return null;
            double[] fit = fitCircle(pts);
            if (fit == null) return null;
            double shift = StrictMath.hypot(fit[0] - cu, fit[1] - cv);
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
            double e = StrictMath.hypot(p[0] - cu, p[1] - cv) - r;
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
                        double d = StrictMath.hypot(c.u - q[0], c.v - q[1]);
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
