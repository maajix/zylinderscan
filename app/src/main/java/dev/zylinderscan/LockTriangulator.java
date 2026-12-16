package dev.zylinderscan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Places the tapped lock by triangulation instead of ARCore depth. ARCore documents its depth as accurate from
 * 0.5 m and imprecise on surfaces without texture; the lock is aimed at from about 0.3 m and the door around it
 * is often plain. The lock itself has texture: the image patch around the tap in the tap frame is searched along
 * the tap ray in later frames (plane sweep over inverse depth, patch fronto-parallel to the tap camera,
 * normalised cross-correlation). A distance counts once AGREE matches from moved cameras agree within AGREE_M.
 *
 * Frames are ScanFrame (CPU image, ARCore Camera.getPose() conventions) in any common world frame.
 */
final class LockTriangulator {
    static final int GRID = 15;                       // samples per patch side
    // Patch half-sizes tried; the smallest with texture wins. Real frames (WC door, scan 2) matched best at 48 px:
    // smaller patches lost correlation within 2-4 cm of camera movement.
    static final double[] RADII_PX = {48, 96};
    static final boolean PREFILTER = true;            // each sample averages 4 points a quarter step apart
    static final double MIN_STD = 8;                  // grey levels; flatter patches cannot be matched
    static final double MIN_SCORE = 0.85;             // correlation of the match
    static final double MIN_MARGIN = 0.08;            // the best match elsewhere on the ray stays this far below
    static final double MIN_SHIFT_PX = 3;             // the match moves at least this far for +-3 % distance
    static final int STEPS = 480;                     // inverse-depth candidates between MIN_M and MAX_M
    static final int AGREE = 3;
    static final double AGREE_M = 0.015;
    static final int KEEP = 8;                        // latest matches looked at for agreement
    static final double MIN_SPREAD_M = 0.005;         // agreeing matches count only from cameras this far apart

    /** One match: distance along the tap ray, correlation, pixel shift for +-3 % distance, camera centre. */
    record Match(double distance, double score, double shiftPx, double[] camera) {}

    private final int grid;
    private final boolean prefilter;
    private final double minM, maxM;
    private final double[] origin, dir, forward;
    private final double cosDir;
    private final double radius;
    private final double[][] rays;                    // unit world ray per grid sample
    private final double[] cos;                       // ray against the tap camera's viewing direction
    private final double[] template;                  // zero mean, unit norm; null: no texture at the tap
    private final List<Match> matches = new ArrayList<>();
    // Written by next() (one worker thread), read by the GL thread.
    private volatile Match last;
    private volatile int frames;
    private volatile int matchCount;
    private volatile double result = Double.NaN;
    private volatile String reason = "";

    /** ref: the tap frame; ray: {origin, direction} in ref's world frame, origin at ref's camera. */
    LockTriangulator(ScanFrame ref, double[] ray, double minM, double maxM) {
        this(ref, ray, minM, maxM, GRID, RADII_PX, PREFILTER);
    }

    LockTriangulator(ScanFrame ref, double[] ray, double minM, double maxM, int grid, double[] radii, boolean prefilter) {
        this.grid = grid;
        this.prefilter = prefilter;
        this.minM = minM;
        this.maxM = maxM;
        origin = new double[]{ray[0], ray[1], ray[2]};
        dir = Geo.unit(new double[]{ray[3], ray[4], ray[5]});
        forward = ref.forward();
        cosDir = Geo.dot(dir, forward);
        double[] tap = ref.project(Geo.add(origin, dir));
        double chosen = Double.NaN;
        double[] values = null;
        if (tap != null && cosDir > 0.2) {
            for (double r : radii) {
                double[] v = sampleGrid(ref, tap[0], tap[1], r);
                if (v != null && std(v) >= MIN_STD) {
                    chosen = r;
                    values = v;
                    break;
                }
            }
        }
        radius = chosen;
        template = values == null ? null : normalise(values);
        rays = new double[grid * grid][];
        cos = new double[grid * grid];
        if (template != null) {
            for (int j = 0, k = 0; j < grid; j++) {
                for (int i = 0; i < grid; i++, k++) {
                    double u = tap[0] + radius * (2.0 * i / (grid - 1) - 1);
                    double v = tap[1] + radius * (2.0 * j / (grid - 1) - 1);
                    rays[k] = ref.ray(u, v);
                    cos[k] = Geo.dot(rays[k], forward);
                }
            }
        }
    }

    /** False when the tap patch has no texture at any size: nothing to triangulate. */
    boolean usable() { return template != null; }

    double radiusPx() { return radius; }

    Match last() { return last; }

    int frames() { return frames; }

    /** Matches found so far (all frames, not only the kept ones). */
    int matches() { return matchCount; }

    /** Why the latest match() found nothing ("" after a match), for the per-try log. */
    String reason() { return reason; }

    /** The agreed distance of the latest next(), NaN while there is none. */
    double result() { return result; }

    /** Looks for the patch in one later frame. The agreed distance along the ray, or NaN while there is none. */
    double next(ScanFrame frame) {
        frames++;
        Match m = match(frame);
        last = m;
        if (m == null) return result;
        matchCount++;
        matches.add(m);
        if (matches.size() > KEEP) matches.remove(0);
        double d = agreed();
        if (!Double.isNaN(d)) result = d;
        return result;
    }

    /**
     * Mean of the latest matches within AGREE_M of their median, when at least AGREE of them come from
     * camera centres MIN_SPREAD_M apart (one hand position seen in several frames confirms nothing); else NaN.
     */
    double agreed() {
        if (matches.size() < AGREE) return Double.NaN;
        double[] sorted = new double[matches.size()];
        for (int i = 0; i < sorted.length; i++) sorted[i] = matches.get(i).distance();
        Arrays.sort(sorted);
        double median = sorted[sorted.length / 2];
        double sum = 0;
        int n = 0;
        List<double[]> counted = new ArrayList<>();
        for (Match m : matches) {
            if (Math.abs(m.distance() - median) > AGREE_M) continue;
            boolean apart = true;
            for (double[] c : counted) apart &= Geo.norm(Geo.sub(c, m.camera())) >= MIN_SPREAD_M;
            if (!apart) continue;
            counted.add(m.camera());
            sum += m.distance();
            n++;
        }
        return n >= AGREE ? sum / n : Double.NaN;
    }

    /** Best plane-sweep match in this frame, or null (no texture, too little parallax, weak or ambiguous). */
    Match match(ScanFrame frame) {
        if (template == null) return null;
        // A point at depth z on a tap-camera ray is origin + z * a (a = ray / cos). In this camera it is
        // b + z * c with b = R^T (origin - t) and c = R^T a, so each candidate costs a few multiplications.
        double[] rot = frame.rotation;
        double[] b = Geo.mulT(rot, Geo.sub(origin, frame.translation));
        int n = grid * grid;
        double h = radius / (grid - 1) / 2;   // quarter of the sample step
        double[] cx = new double[n + 1], cy = new double[n + 1], cz = new double[n + 1];
        for (int k = 0; k <= n; k++) {
            double[] a = k < n ? Geo.scale(rays[k], 1 / cos[k]) : Geo.scale(dir, 1 / cosDir);
            double[] c = Geo.mulT(rot, a);
            cx[k] = c[0];
            cy[k] = c[1];
            cz[k] = c[2];
        }
        double wMin = 1 / maxM, wMax = 1 / minM;
        double[] score = new double[STEPS], cu = new double[STEPS], cv = new double[STEPS];
        double[] values = new double[n];
        int best = -1;
        double lastU = Double.NaN, lastV = Double.NaN, lastScore = Double.NaN;
        for (int s = 0; s < STEPS; s++) {
            score[s] = Double.NaN;
            cu[s] = Double.NaN;
            double z = 1 / (wMin + (wMax - wMin) * s / (STEPS - 1));
            double depth = -(b[2] + z * cz[n]);
            if (depth <= 1e-6) continue;
            double u = frame.cx + frame.fx * (b[0] + z * cx[n]) / depth;
            double v = frame.cy - frame.fy * (b[1] + z * cy[n]) / depth;
            if (!frame.inside(u, v, 2)) continue;
            cu[s] = u;
            cv[s] = v;
            // Neighbouring candidates on the same pixel add nothing.
            if (Math.hypot(u - lastU, v - lastV) < 0.5) {
                score[s] = lastScore;
                continue;
            }
            boolean ok = true;
            for (int k = 0; k < n && ok; k++) {
                double d = -(b[2] + z * cz[k]);
                if (d <= 1e-6) {
                    ok = false;
                } else {
                    double pu = frame.cx + frame.fx * (b[0] + z * cx[k]) / d;
                    double pv = frame.cy - frame.fy * (b[1] + z * cy[k]) / d;
                    values[k] = prefilter ? smooth(frame, pu, pv, h) : frame.sample(pu, pv);
                    ok = !Double.isNaN(values[k]);
                }
            }
            lastU = u;
            lastV = v;
            lastScore = ok ? correlate(template, values) : Double.NaN;
            score[s] = lastScore;
            if (ok && (best < 0 || score[s] > score[best])) best = s;
        }
        if (best < 0) return fail("off_image");
        if (score[best] < MIN_SCORE) return fail(String.format(java.util.Locale.ROOT, "weak %.2f at %.3f m", score[best],
                1 / (wMin + (wMax - wMin) * best / (STEPS - 1)) / cosDir));
        // Ambiguity: the best score away from this match (more than a patch radius on screen) must stay clearly lower.
        double rival = -1;
        for (int s = 0; s < STEPS; s++) {
            if (Double.isNaN(score[s])) continue;
            if (Math.hypot(cu[s] - cu[best], cv[s] - cv[best]) > radius) rival = Math.max(rival, score[s]);
        }
        if (rival > score[best] - MIN_MARGIN) {
            return fail(String.format(java.util.Locale.ROOT, "ambiguous %.2f/%.2f", score[best], rival));
        }
        double w = wMin + (wMax - wMin) * best / (STEPS - 1);
        if (best > 0 && best < STEPS - 1 && !Double.isNaN(score[best - 1]) && !Double.isNaN(score[best + 1])) {
            double a = score[best - 1], m = score[best], c = score[best + 1];
            double den = a - 2 * m + c;
            if (den < 0) w += 0.5 * (a - c) / den * (wMax - wMin) / (STEPS - 1);
        }
        double z = 1 / w;
        double[] near = frame.project(Geo.add(origin, Geo.scale(dir, 0.97 * z / cosDir)));
        double[] far = frame.project(Geo.add(origin, Geo.scale(dir, 1.03 * z / cosDir)));
        if (near == null || far == null) return fail("behind");
        double shift = Math.hypot(near[0] - far[0], near[1] - far[1]);
        if (shift < MIN_SHIFT_PX) return fail(String.format(java.util.Locale.ROOT, "parallax %.1f px", shift));
        double distance = z / cosDir;
        if (distance < minM || distance > maxM) return fail("range");
        reason = "";
        return new Match(distance, score[best], shift, frame.center());
    }

    private Match fail(String why) {
        reason = why;
        return null;
    }

    private static double smooth(ScanFrame f, double u, double v, double h) {
        return 0.25 * (f.sample(u - h, v - h) + f.sample(u + h, v - h) + f.sample(u - h, v + h) + f.sample(u + h, v + h));
    }

    private double[] sampleGrid(ScanFrame f, double u0, double v0, double r) {
        double[] v = new double[grid * grid];
        double h = r / (grid - 1) / 2;
        for (int j = 0, k = 0; j < grid; j++) {
            for (int i = 0; i < grid; i++, k++) {
                double u = u0 + r * (2.0 * i / (grid - 1) - 1), w = v0 + r * (2.0 * j / (grid - 1) - 1);
                v[k] = prefilter ? smooth(f, u, w, h) : f.sample(u, w);
                if (Double.isNaN(v[k])) return null;
            }
        }
        return v;
    }

    private static double std(double[] v) {
        double m = 0, q = 0;
        for (double x : v) m += x;
        m /= v.length;
        for (double x : v) q += (x - m) * (x - m);
        return Math.sqrt(q / v.length);
    }

    private static double[] normalise(double[] v) {
        double m = 0;
        for (double x : v) m += x;
        m /= v.length;
        double[] out = new double[v.length];
        double q = 0;
        for (int i = 0; i < v.length; i++) {
            out[i] = v[i] - m;
            q += out[i] * out[i];
        }
        double n = Math.sqrt(q);
        for (int i = 0; i < v.length; i++) out[i] /= n;
        return out;
    }

    /** Normalised cross-correlation of a normalised template with raw values; -1 for a flat patch. */
    private static double correlate(double[] t, double[] v) {
        double m = 0;
        for (double x : v) m += x;
        m /= v.length;
        double dot = 0, q = 0;
        for (int i = 0; i < v.length; i++) {
            double d = v[i] - m;
            dot += t[i] * d;
            q += d * d;
        }
        return q < 1e-9 ? -1 : dot / Math.sqrt(q);
    }
}
