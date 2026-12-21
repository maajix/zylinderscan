package dev.zylinderscan;

import dev.zylinderscan.CylinderAnalyzer.Circle3;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Multi-view refinement of a 3D circle against image edges. Each iteration searches the strongest edge along the
 * normal of the projected circle in every frame, then solves for centre, normal and radius by robust Levenberg-Marquardt
 * on the point-to-curve distance in pixels.
 */
final class CircleFit {
    record Result(Circle3 circle, double rmsPx, int used, int frames, double sigmaNormalDeg, double sigmaCenterMm) {}

    private record Obs(ScanFrame frame, double theta, double tu, double tv, double eu, double ev) {}

    private CircleFit() {}

    static double[] point(double[] center, double[] normal, double radius, double theta) {
        double[][] e = circleBasis(normal);
        double c = StrictMath.cos(theta) * radius, s = StrictMath.sin(theta) * radius;
        return new double[]{center[0] + c * e[0][0] + s * e[1][0], center[1] + c * e[0][1] + s * e[1][1],
                center[2] + c * e[0][2] + s * e[1][2]};
    }

    /** In-plane basis that varies smoothly with the normal. */
    static double[][] circleBasis(double[] normal) {
        double[] n = Geo.unit(normal);
        double[] helper = Math.abs(n[2]) < 0.9 ? Geo.v(0, 0, 1) : Geo.v(1, 0, 0);
        double[] e1 = Geo.unit(Geo.cross(helper, n));
        return new double[][]{e1, Geo.cross(n, e1)};
    }

    /**
     * Offset (pixels, along (nx, ny)) of the strongest intensity step within +-window of (u, v); NaN if none above minStep
     * (DN per pixel). Each profile sample averages three points across the search line.
     */
    static double findEdge(ScanFrame f, double u, double v, double nx, double ny, double window, double minStep) {
        return findEdge(f, u, v, nx, ny, window, minStep, 0);
    }

    /**
     * As above; when prefer != 0, among steps of at least half the strongest one, the one farthest in the direction
     * sign(prefer) along the search line wins (used to take the outermost of two close rim edges, e.g. a chamfer).
     */
    static double findEdge(ScanFrame f, double u, double v, double nx, double ny, double window, double minStep, double prefer) {
        int half = (int) Math.ceil(window / 0.5) + 1;
        int len = 2 * half + 1;
        double[] prof = new double[len];
        double tx = -ny, ty = nx;
        for (int i = 0; i < len; i++) {
            double t = (i - half) * 0.5;
            double pu = u + t * nx, pv = v + t * ny;
            double a = f.sample(pu, pv), b = f.sample(pu + tx, pv + ty), c = f.sample(pu - tx, pv - ty);
            if (Double.isNaN(a) || Double.isNaN(b) || Double.isNaN(c)) return Double.NaN;
            prof[i] = (2 * a + b + c) * 0.25;
        }
        int best = -1;
        double bestAbs = 0;
        double[] d = new double[len];
        for (int i = 1; i < len - 1; i++) {
            d[i] = prof[i + 1] - prof[i - 1];
            double t = (i - half) * 0.5;
            if (Math.abs(t) > window) continue;
            if (Math.abs(d[i]) > bestAbs) {
                bestAbs = Math.abs(d[i]);
                best = i;
            }
        }
        if (best < 2 || best > len - 3 || bestAbs < minStep) return Double.NaN;
        if (prefer != 0) {
            for (int i = 2; i < len - 2; i++) {
                double t = (i - half) * 0.5;
                if (Math.abs(t) > window) continue;
                double a = Math.abs(d[i]);
                if (a < 0.5 * bestAbs || a < Math.abs(d[i - 1]) || a < Math.abs(d[i + 1])) continue;
                if (Math.signum(d[i]) != Math.signum(d[best]) && a < 0.8 * bestAbs) continue;
                double tb = (best - half) * 0.5;
                if (prefer > 0 ? t > tb : t < tb) best = i;
            }
            bestAbs = Math.abs(d[best]);
        }
        double y0 = Math.abs(d[best - 1]), y1 = bestAbs, y2 = Math.abs(d[best + 1]);
        double den = y0 - 2 * y1 + y2;
        double delta = den < 0 ? 0.5 * (y0 - y2) / den : 0;
        delta = Math.max(-0.5, Math.min(0.5, delta));
        return (best - half + delta) * 0.5;
    }

    /** support for each circle, in C when available. */
    static double[] supportAll(List<Circle3> circles, List<ScanFrame> frames, int samples) {
        double[] out = new double[circles.size()];
        if (Native.AVAILABLE) {
            Native.Frames nf = Native.Frames.of(frames);
            double[] c = new double[7 * circles.size()];
            for (int i = 0; i < circles.size(); i++) {
                Circle3 ci = circles.get(i);
                System.arraycopy(ci.center(), 0, c, 7 * i, 3);
                System.arraycopy(ci.normal(), 0, c, 7 * i + 3, 3);
                c[7 * i + 6] = ci.radius();
            }
            // Circles are independent: chunks in parallel.
            int nc = circles.size(), chunk = Math.max(1, (nc + 7) / 8);
            int[] status = new int[(nc + chunk - 1) / chunk];
            java.util.stream.IntStream.range(0, status.length).parallel().forEach(q -> {
                int from = q * chunk, to = Math.min(nc, from + chunk);
                double[] part = new double[to - from];
                status[q] = Native.support(nf.geo(), nf.wh(), nf.gray(), nf.n(), Arrays.copyOfRange(c, 7 * from, 7 * to),
                        to - from, Native.trig(samples), samples, part);
                if (status[q] == 0) System.arraycopy(part, 0, out, from, to - from);
            });
            boolean ok = true;
            for (int st : status) ok &= st == 0;
            if (ok) return out;
        }
        for (int i = 0; i < out.length; i++) out[i] = support(circles.get(i), frames, samples);
        return out;
    }

    /** Sum of the gradient component along the projected circle normal, over frames and samples (edge evidence). */
    static double support(Circle3 circle, List<ScanFrame> frames, int samples) {
        double sum = 0;
        for (ScanFrame f : frames) {
            for (int k = 0; k < samples; k++) {
                double th = 2 * Math.PI * k / samples;
                double[] p = f.project(point(circle.center(), circle.normal(), circle.radius(), th));
                double[] q = f.project(point(circle.center(), circle.normal(), circle.radius(), th + 1e-3));
                if (p == null || q == null || !f.inside(p[0], p[1], 3)) continue;
                double tu = q[0] - p[0], tv = q[1] - p[1], tl = StrictMath.hypot(tu, tv);
                if (tl < 1e-9) continue;
                double nu = tv / tl, nv = -tu / tl;
                double g = f.sample(p[0] + nu, p[1] + nv) - f.sample(p[0] - nu, p[1] - nv);
                if (!Double.isNaN(g)) sum += Math.abs(g);
            }
        }
        return sum;
    }

    static Result refine(Circle3 init, List<ScanFrame> frames, int samples, double[] windows, double minStep) {
        return refine(init, frames, samples, windows, minStep, 0);
    }

    /**
     * preferOutwardM > 0: where two rim edges compete (flat face rim and chamfer), take the one displaced along
     * (+normal - radial), i.e. the rim of the outermost flat face. The normal must point out of the face.
     */
    static Result refine(Circle3 init, List<ScanFrame> frames, int samples, double[] windows, double minStep, double preferOutwardM) {
        return refine(init, frames, samples, windows, minStep, preferOutwardM, false);
    }

    /** fixNormal: keep init.normal() and fit only centre and radius (faces known to be parallel to a better axis). */
    static Result refine(Circle3 init, List<ScanFrame> frames, int samples, double[] windows, double minStep, double preferOutwardM,
            boolean fixNormal) {
        double[] center = init.center().clone();
        double[] normal = Geo.unit(init.normal());
        double radius = init.radius();
        double rms = Double.NaN;
        int used = 0, usedFrames = 0;
        double sigmaN = Double.NaN, sigmaC = Double.NaN;
        Native.Frames nf = Native.AVAILABLE ? Native.Frames.of(frames) : null;
        for (double window : windows) {
            List<Obs> obs = new ArrayList<>();
            java.util.Set<ScanFrame> seen = new java.util.HashSet<>();
            NObs no = nf == null ? null : NObs.gather(nf, samples, center, normal, radius, window, minStep, preferOutwardM);
            if (no != null) {
                for (int j = 0; j < no.m; j++) {
                    ScanFrame f = frames.get(no.frame[j]);
                    obs.add(new Obs(f, 2 * Math.PI * no.k[j] / samples, no.d[4 * j], no.d[4 * j + 1], no.d[4 * j + 2], no.d[4 * j + 3]));
                    seen.add(f);
                }
            }
            for (ScanFrame f : no != null ? List.<ScanFrame>of() : frames) {
                for (int k = 0; k < samples; k++) {
                    double th = 2 * Math.PI * k / samples;
                    double[] p = f.project(point(center, normal, radius, th));
                    double[] p2 = f.project(point(center, normal, radius, th + 1e-3));
                    if (p == null || p2 == null || !f.inside(p[0], p[1], window + 3)) continue;
                    double tu = p2[0] - p[0], tv = p2[1] - p[1], tl = StrictMath.hypot(tu, tv);
                    if (tl < 1e-9) continue;
                    double eu = tv / tl, ev = -tu / tl;
                    double prefer = 0;
                    if (preferOutwardM > 0) {
                        double[] x = point(center, normal, radius, th);
                        double[] radial = Geo.unit(Geo.sub(x, center));
                        double[] q = f.project(Geo.add(x, Geo.scale(Geo.sub(normal, radial), preferOutwardM)));
                        if (q != null) {
                            double along = (q[0] - p[0]) * eu + (q[1] - p[1]) * ev;
                            if (Math.abs(along) > 0.15) prefer = along;
                        }
                    }
                    double t = findEdge(f, p[0], p[1], eu, ev, window, minStep, prefer);
                    if (Double.isNaN(t)) continue;
                    obs.add(new Obs(f, th, p[0] + t * eu, p[1] + t * ev, eu, ev));
                    seen.add(f);
                }
            }
            if (obs.size() < 24) return null;
            usedFrames = seen.size();
            double[] params = {center[0], center[1], center[2], 0, 0, radius};
            double[] refNormal = normal;
            double[][] refBasis = Geo.basis(refNormal);
            double lambda = 1e-3;
            double[] res = residuals(params, refNormal, refBasis, obs, no);
            double scaleSigma = robustSigma(res);
            for (int iter = 0; iter < 12; iter++) {
                double c = Math.max(1.0, 4.685 * scaleSigma);
                double[] w = tukey(res, c);
                double cost = cost(res, w);
                double[][] a = new double[6][6];
                double[] g = new double[6];
                if (no == null || !no.normal(params, refNormal, refBasis, res, w, a, g)) {
                    double[][] jac = jacobian(params, refNormal, refBasis, obs, res);
                    for (int j = 0; j < res.length; j++) {
                        if (w[j] == 0) continue;
                        for (int r = 0; r < 6; r++) {
                            g[r] += w[j] * jac[j][r] * res[j];
                            for (int s = 0; s < 6; s++) a[r][s] += w[j] * jac[j][r] * jac[j][s];
                        }
                    }
                }
                if (fixNormal) {
                    for (int r = 3; r <= 4; r++) {
                        for (int s = 0; s < 6; s++) {
                            a[r][s] = 0;
                            a[s][r] = 0;
                        }
                        a[r][r] = 1;
                        g[r] = 0;
                    }
                }
                boolean improved = false;
                for (int attempt = 0; attempt < 6; attempt++) {
                    double[][] damped = new double[6][];
                    for (int r = 0; r < 6; r++) {
                        damped[r] = a[r].clone();
                        damped[r][r] += lambda * Math.max(a[r][r], 1e-12);
                    }
                    double[] neg = new double[6];
                    for (int r = 0; r < 6; r++) neg[r] = -g[r];
                    double[] step = Geo.solve(damped, neg);
                    if (step == null) {
                        lambda *= 10;
                        continue;
                    }
                    double[] trial = params.clone();
                    for (int r = 0; r < 6; r++) trial[r] += step[r];
                    double[] trialRes = residuals(trial, refNormal, refBasis, obs, no);
                    if (cost(trialRes, w) < cost) {
                        params = trial;
                        res = trialRes;
                        lambda = Math.max(lambda * 0.3, 1e-7);
                        improved = true;
                        double stepSize = Math.abs(step[0]) + Math.abs(step[1]) + Math.abs(step[2]) + Math.abs(step[5]);
                        if (stepSize < 1e-7 && Math.abs(step[3]) + Math.abs(step[4]) < 1e-6) iter = 99;
                        break;
                    }
                    lambda *= 10;
                }
                if (!improved) break;
                scaleSigma = robustSigma(res);
            }
            center = new double[]{params[0], params[1], params[2]};
            normal = normalOf(params, refNormal, refBasis);
            radius = Math.abs(params[5]);
            double c = Math.max(1.0, 4.685 * robustSigma(res));
            double[] w = tukey(res, c);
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
            double[][] a = new double[6][6];
            if (no == null || !no.normal(params, refNormal, refBasis, res, w, a, new double[6])) {
                double[][] jac = jacobian(params, refNormal, refBasis, obs, res);
                for (int j = 0; j < res.length; j++) {
                    if (w[j] == 0) continue;
                    for (int r = 0; r < 6; r++) for (int s = 0; s < 6; s++) a[r][s] += w[j] * jac[j][r] * jac[j][s];
                }
            }
            double[] cov3 = inverseDiagonal(a, rms * rms);
            sigmaN = cov3 == null ? Double.NaN : Geo.deg(Math.sqrt(Math.max(cov3[3], cov3[4])));
            if (cov3 != null) {
                double[][] inv = inverse(a);
                if (inv != null) {
                    double var = 0;
                    for (int r = 0; r < 3; r++) for (int s = 0; s < 3; s++) var += normal[r] * inv[r][s] * normal[s];
                    sigmaC = Math.sqrt(Math.max(var, 0) * rms * rms) * 1000;
                }
            }
        }
        return new Result(new Circle3(center, normal, radius), rms, used, usedFrames, sigmaN, sigmaC);
    }

    private static double[] normalOf(double[] p, double[] refNormal, double[][] refBasis) {
        return Geo.unit(new double[]{refNormal[0] + p[3] * refBasis[0][0] + p[4] * refBasis[1][0],
                refNormal[1] + p[3] * refBasis[0][1] + p[4] * refBasis[1][1],
                refNormal[2] + p[3] * refBasis[0][2] + p[4] * refBasis[1][2]});
    }

    /** The observations of one window for the native kernels (the same values and order as the Java loop). */
    private static final class NObs {
        final Native.Frames f;
        final double[] trig;
        final int[] frame, k;
        final double[] d;
        final int m;

        private NObs(Native.Frames f, double[] trig, int[] frame, int[] k, double[] d, int m) {
            this.f = f;
            this.trig = trig;
            this.frame = frame;
            this.k = k;
            this.d = d;
            this.m = m;
        }

        static NObs gather(Native.Frames f, int samples, double[] center, double[] normal, double radius, double window,
                double minStep, double preferOutwardM) {
            int cap = f.n() * samples;
            int[] frame = new int[cap], k = new int[cap];
            double[] d = new double[4 * cap];
            double[] trig = Native.trig(samples);
            int m = Native.circleGather(f.geo(), f.wh(), f.gray(), f.n(), new double[]{center[0], center[1], center[2],
                    normal[0], normal[1], normal[2], radius, window, minStep, preferOutwardM}, trig, samples, frame, k, d);
            return m < 0 ? null : new NObs(f, trig, frame, k, d, m);
        }

        private static double[] flat(double[][] b) {
            return new double[]{b[0][0], b[0][1], b[0][2], b[1][0], b[1][1], b[1][2]};
        }

        double[] residuals(double[] p, double[] refNormal, double[][] refBasis) {
            double[] out = new double[m];
            return Native.circleSolve(0, f.geo(), f.n(), frame, k, d, m, trig, p, refNormal, flat(refBasis), null, null,
                    out, null, null) == 0 ? out : null;
        }

        boolean normal(double[] p, double[] refNormal, double[][] refBasis, double[] base, double[] w, double[][] a, double[] g) {
            double[] af = new double[36];
            if (Native.circleSolve(1, f.geo(), f.n(), frame, k, d, m, trig, p, refNormal, flat(refBasis), base, w, null,
                    af, g) != 0) return false;
            for (int r = 0; r < 6; r++) System.arraycopy(af, 6 * r, a[r], 0, 6);
            return true;
        }
    }

    private static double[] residuals(double[] p, double[] refNormal, double[][] refBasis, List<Obs> obs, NObs no) {
        double[] r = no == null ? null : no.residuals(p, refNormal, refBasis);
        return r != null ? r : residuals(p, refNormal, refBasis, obs);
    }

    private static double[] residuals(double[] p, double[] refNormal, double[][] refBasis, List<Obs> obs) {
        double[] center = {p[0], p[1], p[2]};
        double[] n = normalOf(p, refNormal, refBasis);
        double r = p[5];
        double[] out = new double[obs.size()];
        for (int j = 0; j < out.length; j++) {
            Obs o = obs.get(j);
            double[] q = o.frame.project(point(center, n, r, o.theta));
            out[j] = q == null ? 1e3 : (q[0] - o.tu) * o.eu + (q[1] - o.tv) * o.ev;
        }
        return out;
    }

    private static double[][] jacobian(double[] p, double[] refNormal, double[][] refBasis, List<Obs> obs, double[] base) {
        double[][] jac = new double[obs.size()][6];
        double[] steps = {1e-5, 1e-5, 1e-5, 1e-5, 1e-5, 1e-5};
        for (int k = 0; k < 6; k++) {
            double[] q = p.clone();
            q[k] += steps[k];
            double[] r = residuals(q, refNormal, refBasis, obs);
            for (int j = 0; j < r.length; j++) jac[j][k] = (r[j] - base[j]) / steps[k];
        }
        return jac;
    }

    private static double robustSigma(double[] res) {
        double[] a = new double[res.length];
        for (int i = 0; i < a.length; i++) a[i] = Math.abs(res[i]);
        return Math.max(0.25, 1.4826 * Geo.median(a, a.length));
    }

    private static double[] tukey(double[] res, double c) {
        double[] w = new double[res.length];
        for (int i = 0; i < res.length; i++) {
            double x = res[i] / c;
            w[i] = Math.abs(x) < 1 ? (1 - x * x) * (1 - x * x) : 0;
        }
        return w;
    }

    private static double cost(double[] res, double[] w) {
        double s = 0;
        for (int i = 0; i < res.length; i++) s += w[i] * res[i] * res[i];
        return s;
    }

    private static double[] inverseDiagonal(double[][] a, double scale) {
        double[][] inv = inverse(a);
        if (inv == null) return null;
        double[] d = new double[a.length];
        for (int i = 0; i < d.length; i++) d[i] = inv[i][i] * scale;
        return d;
    }

    static double[][] inverse(double[][] a) {
        int n = a.length;
        double[][] inv = new double[n][n];
        for (int c = 0; c < n; c++) {
            double[] e = new double[n];
            e[c] = 1;
            double[] col = Geo.solve(a, e);
            if (col == null) return null;
            for (int r = 0; r < n; r++) inv[r][c] = col[r];
        }
        return inv;
    }
}
