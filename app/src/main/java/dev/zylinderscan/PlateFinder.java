package dev.zylinderscan;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds the outer face of a flat fitting with long straight vertical sides on one door side: an escutcheon
 * (Schutzbeschlag, Langschild) or a square rosette. Same idea as RosetteFinder: a plane sweep along the approximate
 * axis n0 back-projects edge points onto each candidate plane; only edges that really lie in that plane land on the
 * same spot from every view. Here the votes go to vertical lines (parallel to up0): a cell (b, c) counts the frames
 * that hit it, and a column c with a long run of cells hit by many frames is a straight vertical rim. The outermost
 * plane with a pair of such rims is the face; a least-squares fit of the plane and both rims then refines it.
 * Plane coordinates as in RosetteFinder: s along n0, b along up0, c along m0, millimetres from the reference screw.
 */
final class PlateFinder {
    /** Coarse result of the sweep: plane offset s, rim columns c1 < c2, common vertical extent [bLo, bHi]. */
    record Lines(double s, double c1, double c2, double bLo, double bHi, double score) {}

    /** Refined face: a point on the face plane (anchor metres), the outward unit normal and fit statistics. */
    record Plate(double[] point, double[] normal, double halfWidthMm, double rmsPx, int used, int frames,
            double sigmaNormalDeg, double sMm, double c1, double c2, double bLo, double bHi) {}

    static final double S_MIN = 6, S_MAX = 100, S_STEP = 1;
    static final double B_MIN = -120, B_MAX = 300, B_CELL = 2;
    static final double C_MIN = -160, C_MAX = -4, C_CELL = 1;
    static final double MIN_RUN = 30, MIN_WIDTH = 18, MAX_WIDTH = 110;

    private PlateFinder() {}

    /** Best rim pair per sweep position (null entries where none), ordered by |s|. */
    static List<Lines> sweep(List<ScanFrame> frames, List<EdgeMap> edges, List<Integer> use,
            double[] screw, double[] n0, double[] up0, double[] m0, int side) {
        List<double[]> rows = new ArrayList<>();
        int bit = 0;
        for (int fi : use) {
            ScanFrame f = frames.get(fi);
            EdgeMap e = edges.get(fi);
            double[] co = Geo.sub(f.center(), screw);
            double on = Geo.dot(co, n0) * 1000, ob = Geo.dot(co, up0) * 1000, oc = Geo.dot(co, m0) * 1000;
            // Vanishing point of up0 (homogeneous) in this frame: image lines of vertical edges pass through it.
            double[] d = f.toCameraDirection(up0);
            double vw = -d[2], vu = f.cx * vw + f.fx * d[0], vv = f.cy * vw - f.fy * d[1];
            for (int i = 0; i < e.count; i++) {
                double lu = vu - e.u[i] * vw, lv = vv - e.v[i] * vw, ll = StrictMath.hypot(lu, lv);
                if (ll < 1e-12) continue;
                if (Math.abs(e.nx[i] * lu + e.ny[i] * lv) / ll > 0.2) continue;
                double[] r = f.ray(e.u[i], e.v[i]);
                double dn = Geo.dot(r, n0);
                if (side * dn >= -1e-3) continue;
                rows.add(new double[]{on, ob, oc, dn, Geo.dot(r, up0), Geo.dot(r, m0), bit});
            }
            bit = (bit + 1) % 64;
        }
        int nb = (int) Math.ceil((B_MAX - B_MIN) / B_CELL), nc = (int) Math.ceil((C_MAX - C_MIN) / C_CELL);
        long[] mask = new long[nb * nc];
        int need = Math.max(3, (int) Math.ceil(0.3 * Math.min(use.size(), 64)));
        List<Lines> out = new ArrayList<>();
        double[] runLen = new double[nc], runLo = new double[nc], runHi = new double[nc];
        for (double sAbs = S_MIN; sAbs <= S_MAX + 1e-9; sAbs += S_STEP) {
            double s = side * sAbs;
            java.util.Arrays.fill(mask, 0L);
            for (double[] p : rows) {
                double t = (s - p[0]) / p[3];
                if (t <= 0) continue;
                int ib = (int) Math.floor((p[1] + t * p[4] - B_MIN) / B_CELL);
                int ic = (int) Math.floor((p[2] + t * p[5] - C_MIN) / C_CELL);
                if (ib < 0 || ic < 0 || ib >= nb || ic >= nc) continue;
                mask[ib * nc + ic] |= 1L << (int) p[6];
            }
            // Longest vertical run of consistent cells per column (column pairs ic, ic+1: 2 mm tolerance).
            for (int ic = 0; ic < nc - 1; ic++) {
                int best = 0, bestStart = 0, start = -1, last = -1;
                for (int ib = 0; ib < nb; ib++) {
                    long m = mask[ib * nc + ic] | mask[ib * nc + ic + 1];
                    if (Long.bitCount(m) < need) continue;
                    if (start < 0 || ib - last > 3) start = ib;
                    last = ib;
                    if (last - start + 1 > best) {
                        best = last - start + 1;
                        bestStart = start;
                    }
                }
                runLen[ic] = best * B_CELL;
                runLo[ic] = B_MIN + bestStart * B_CELL;
                runHi[ic] = runLo[ic] + best * B_CELL;
            }
            runLen[nc - 1] = 0;
            List<Integer> lines = new ArrayList<>();
            for (int ic = 0; ic < nc - 1; ic++) {
                if (runLen[ic] < MIN_RUN) continue;
                boolean max = true;
                for (int k = Math.max(0, ic - 3); k <= Math.min(nc - 2, ic + 3) && max; k++) {
                    if (k != ic && (runLen[k] > runLen[ic] || (runLen[k] == runLen[ic] && k < ic))) max = false;
                }
                if (max) lines.add(ic);
            }
            Lines bestPair = null;
            for (int i = 0; i < lines.size(); i++) {
                for (int j = i + 1; j < lines.size(); j++) {
                    int a = lines.get(i), b = lines.get(j);
                    double width = (b - a) * C_CELL;
                    if (width < MIN_WIDTH || width > MAX_WIDTH) continue;
                    double lo = Math.max(runLo[a], runLo[b]), hi = Math.min(runHi[a], runHi[b]);
                    if (hi - lo < MIN_RUN) continue;
                    double score = runLen[a] + runLen[b];
                    if (bestPair == null || score > bestPair.score()) {
                        bestPair = new Lines(s, C_MIN + (a + 1) * C_CELL, C_MIN + (b + 1) * C_CELL, lo, hi, score);
                    }
                }
            }
            out.add(bestPair);
        }
        return out;
    }

    /** Outermost clear maximum of the pair score along the sweep (face, not the door contact rim). */
    static Lines outer(List<Lines> profile) {
        int n = profile.size();
        double[] sc = new double[n];
        double max = 0;
        for (int i = 0; i < n; i++) {
            sc[i] = profile.get(i) == null ? 0 : profile.get(i).score();
            max = Math.max(max, sc[i]);
        }
        if (max <= 0) return null;
        for (int i = n - 1; i >= 0; i--) {
            double a = i > 0 ? sc[i - 1] : 0, b = i < n - 1 ? sc[i + 1] : 0;
            if (sc[i] >= 0.5 * max && sc[i] >= a && sc[i] >= b) return profile.get(i);
        }
        return null;
    }

    private record Obs(ScanFrame f, int line, double b, double u, double v, double eu, double ev) {}

    /**
     * Multi-view least squares of the face plane (offset s, two tilts) and both rim lines (c1, c2).
     * fixedNormal != null keeps the plane normal (outward) and fits only s, c1, c2.
     */
    static Plate refine(Lines init, List<ScanFrame> frames, double[] screw, double[] n0, double[] up0, double[] m0,
            int side, double[] fixedNormal) {
        double[] p = {init.s(), init.c1(), init.c2(), 0, 0};
        double[] nBase = n0, upBase = up0, mBase = m0;
        if (fixedNormal != null) {
            nBase = Geo.dot(fixedNormal, n0) < 0 ? Geo.scale(fixedNormal, -1) : fixedNormal;
            upBase = Geo.unit(Geo.sub(up0, Geo.scale(nBase, Geo.dot(up0, nBase))));
            mBase = Geo.cross(nBase, upBase);
        }
        final double[] nB = nBase, uB = upBase, mB = mBase;
        double bLo = init.bLo() + 4, bHi = init.bHi() - 4;
        double rms = Double.NaN, sigmaN = Double.NaN;
        int used = 0, usedFrames = 0;
        int free = fixedNormal == null ? 5 : 3;
        for (double window : new double[]{8, 5, 3, 2.5, 2.5}) {
            double[][] basis = basis(p, nB, uB, mB);
            List<Obs> obs = new ArrayList<>();
            java.util.Set<ScanFrame> seen = new java.util.HashSet<>();
            for (ScanFrame f : frames) {
                double[] toCam = Geo.unit(Geo.sub(f.center(), point(screw, basis, p[0], 0.5 * (bLo + bHi), 0.5 * (p[1] + p[2]))));
                if (Geo.dot(toCam, Geo.scale(basis[0], side)) < StrictMath.cos(Geo.rad(80))) continue;
                for (int line = 0; line < 2; line++) {
                    double c = p[1 + line];
                    for (double b = bLo; b <= bHi; b += 3) {
                        double[] x = point(screw, basis, p[0], b, c);
                        double[] q = f.project(x);
                        double[] q2 = f.project(point(screw, basis, p[0], b + 1, c));
                        if (q == null || q2 == null || !f.inside(q[0], q[1], window + 3)) continue;
                        double tu = q2[0] - q[0], tv = q2[1] - q[1], tl = StrictMath.hypot(tu, tv);
                        if (tl < 1e-9) continue;
                        double eu = tv / tl, ev = -tu / tl;
                        double outC = line == 0 ? -1 : 1;
                        double[] pr = f.project(Geo.add(x, Geo.scale(Geo.sub(Geo.scale(basis[0], side), Geo.scale(basis[2], outC)), 0.0008)));
                        double prefer = 0;
                        if (pr != null) {
                            double along = (pr[0] - q[0]) * eu + (pr[1] - q[1]) * ev;
                            if (Math.abs(along) > 0.15) prefer = along;
                        }
                        double t = CircleFit.findEdge(f, q[0], q[1], eu, ev, window, 3, prefer);
                        if (Double.isNaN(t)) continue;
                        obs.add(new Obs(f, line, b, q[0] + t * eu, q[1] + t * ev, eu, ev));
                        seen.add(f);
                    }
                }
            }
            if (obs.size() < 30) return null;
            usedFrames = seen.size();
            double[] res = residuals(p, obs, screw, nB, uB, mB);
            double sigma = robustSigma(res);
            double lambda = 1e-3;
            for (int iter = 0; iter < 15; iter++) {
                double cut = Math.max(1.0, 4.685 * sigma);
                double[] w = tukey(res, cut);
                double cost = cost(res, w);
                double[][] jac = jacobian(p, obs, screw, nB, uB, mB, res, free);
                double[][] a = new double[free][free];
                double[] g = new double[free];
                for (int j = 0; j < res.length; j++) {
                    if (w[j] == 0) continue;
                    for (int r = 0; r < free; r++) {
                        g[r] += w[j] * jac[j][r] * res[j];
                        for (int s = 0; s < free; s++) a[r][s] += w[j] * jac[j][r] * jac[j][s];
                    }
                }
                boolean improved = false;
                for (int attempt = 0; attempt < 6; attempt++) {
                    double[][] damped = new double[free][];
                    double[] neg = new double[free];
                    for (int r = 0; r < free; r++) {
                        damped[r] = a[r].clone();
                        damped[r][r] += lambda * Math.max(a[r][r], 1e-12);
                        neg[r] = -g[r];
                    }
                    double[] step = Geo.solve(damped, neg);
                    if (step == null) {
                        lambda *= 10;
                        continue;
                    }
                    double[] trial = p.clone();
                    for (int r = 0; r < free; r++) trial[r] += step[r];
                    double[] tr = residuals(trial, obs, screw, nB, uB, mB);
                    if (cost(tr, w) < cost) {
                        boolean tiny = Math.abs(step[0]) < 1e-4;
                        p = trial;
                        res = tr;
                        lambda = Math.max(lambda * 0.3, 1e-7);
                        improved = true;
                        if (tiny) iter = 99;
                        break;
                    }
                    lambda *= 10;
                }
                if (!improved) break;
                sigma = robustSigma(res);
            }
            double cut = Math.max(1.0, 4.685 * robustSigma(res));
            double[] w = tukey(res, cut);
            double sw = 0, sr = 0;
            int inl = 0;
            for (int j = 0; j < res.length; j++) {
                if (w[j] > 0) {
                    inl++;
                    sw += w[j];
                    sr += w[j] * res[j] * res[j];
                }
            }
            rms = Math.sqrt(sr / Math.max(sw, 1e-9));
            used = inl;
            if (free == 5) {
                double[][] jac = jacobian(p, obs, screw, nB, uB, mB, res, free);
                double[][] a = new double[5][5];
                for (int j = 0; j < res.length; j++) {
                    if (w[j] == 0) continue;
                    for (int r = 0; r < 5; r++) for (int s = 0; s < 5; s++) a[r][s] += w[j] * jac[j][r] * jac[j][s];
                }
                double s2 = rms * rms;
                double[] e3 = Geo.solve(a, new double[]{0, 0, 0, 1, 0});
                double[] e4 = Geo.solve(a, new double[]{0, 0, 0, 0, 1});
                if (e3 != null && e4 != null) sigmaN = Geo.deg(Math.sqrt(Math.max(0, s2 * (e3[3] + e4[4]))));
            }
        }
        double[][] basis = basis(p, nB, uB, mB);
        double bMid = 0.5 * (bLo + bHi), cMid = 0.5 * (p[1] + p[2]);
        return new Plate(point(screw, basis, p[0], bMid, cMid), Geo.scale(basis[0], side), 0.5 * Math.abs(p[2] - p[1]),
                rms, used, usedFrames, fixedNormal == null ? sigmaN : 0, p[0], p[1], p[2], bLo, bHi);
    }

    /** Rotated (n, up, m) for tilt parameters p[3] (towards m) and p[4] (towards up), radians. */
    private static double[][] basis(double[] p, double[] n0, double[] up0, double[] m0) {
        double[] n = Geo.unit(Geo.add(n0, Geo.add(Geo.scale(m0, p[3]), Geo.scale(up0, p[4]))));
        double[] up = Geo.unit(Geo.sub(up0, Geo.scale(n, Geo.dot(up0, n))));
        double[] m = Geo.cross(n, up);
        return new double[][]{n, up, m};
    }

    /** Plane point: the plane is n.(x - screw) = s; b and c are in-plane coordinates. Millimetres in, metres out. */
    private static double[] point(double[] screw, double[][] basis, double s, double b, double c) {
        return Geo.add(screw, Geo.scale(Geo.add(Geo.scale(basis[0], s), Geo.add(Geo.scale(basis[1], b), Geo.scale(basis[2], c))), 0.001));
    }

    private static double[] residuals(double[] p, List<Obs> obs, double[] screw, double[] n0, double[] up0, double[] m0) {
        double[][] basis = basis(p, n0, up0, m0);
        double[] r = new double[obs.size()];
        for (int j = 0; j < r.length; j++) {
            Obs o = obs.get(j);
            double[] q = o.f().project(point(screw, basis, p[0], o.b(), p[1 + o.line()]));
            r[j] = q == null ? 50 : (q[0] - o.u()) * o.eu() + (q[1] - o.v()) * o.ev();
        }
        return r;
    }

    private static double[][] jacobian(double[] p, List<Obs> obs, double[] screw, double[] n0, double[] up0, double[] m0,
            double[] base, int free) {
        double[][] jac = new double[obs.size()][free];
        double[] h = {0.01, 0.01, 0.01, 1e-5, 1e-5};
        for (int k = 0; k < free; k++) {
            double[] q = p.clone();
            q[k] += h[k];
            double[] r = residuals(q, obs, screw, n0, up0, m0);
            for (int j = 0; j < r.length; j++) jac[j][k] = (r[j] - base[j]) / h[k];
        }
        return jac;
    }

    private static double robustSigma(double[] r) {
        double[] a = new double[r.length];
        for (int i = 0; i < r.length; i++) a[i] = Math.abs(r[i]);
        java.util.Arrays.sort(a);
        return a.length == 0 ? 1 : Math.max(0.05, 1.4826 * a[a.length / 2]);
    }

    private static double[] tukey(double[] r, double c) {
        double[] w = new double[r.length];
        for (int i = 0; i < r.length; i++) {
            double u = r[i] / c;
            w[i] = Math.abs(u) >= 1 ? 0 : (1 - u * u) * (1 - u * u);
        }
        return w;
    }

    private static double cost(double[] r, double[] w) {
        double c = 0;
        for (int i = 0; i < r.length; i++) c += w[i] * r[i] * r[i];
        return c;
    }
}
