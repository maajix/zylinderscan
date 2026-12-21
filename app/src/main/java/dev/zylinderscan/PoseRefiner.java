package dev.zylinderscan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Makes the ARCore camera poses of one scan consistent with each other before the analysis (bundle adjustment).
 *
 * ARCore poses of real scans are off by a few millimetres and up to a degree against each other (COLMAP on the same
 * images: median 1.7-3.5 mm, early frames 5-30 mm). The analyzer fits circles across frames, so such errors move or
 * hide the rosette faces: twins with exact poses gave 43 of 51 sides within 1 mm, the same images with ARCore-shaped
 * pose errors 7 of 47. Here corners are matched between frames that look at the scene from similar directions (guided
 * by the epipolar line of the ARCore poses), triangulated, and all poses and points are refined together. Every camera
 * centre is tied to its ARCore centre (5 mm), which keeps ARCore's scale and frame.
 *
 * Pure Java, no Android types: runs on the phone and in the host tests.
 */
final class PoseRefiner {
    private static final int HALF = 2;                // corners and descriptors on the half-resolution image
    private static final int GRID_X = 24, GRID_Y = 14;
    static int PER_CELL = 6;
    private static final int BORDER = 18;            // half-res pixels kept free for the descriptor patch
    static int NEIGHBOURS = 6;                       // frames matched with each frame (most similar view)
    static double MAX_VIEW_DEG = 15;
    static double EPI_PX = 14;                       // full-res distance to the ARCore epipolar line
    static int MAX_HAMMING = 64;
    static double RATIO = 0.85;
    static double PRIOR_POS_M = 0.005;
    static double PRIOR_ROT_RAD = Geo.rad(1);
    static int MIN_VIEWS = 3;
    static float MIN_SCORE_REL = 0.002f;
    static double HUBER_PX = 1;
    static int MIN_TRACKS = 80;
    private static final double MAX_RMS_PX = 2.5;
    private static final double MAX_SHIFT_M = 0.04;
    static int ROUNDS = 4;
    static double OUTLIER_PX = 3;
    static double OUTLIER_FINAL_PX = 1.5;   // threshold of the last outlier round
    static double LK_MIN_EIG = 0.1;         // template: smaller/larger eigenvalue of the gradient matrix
    static int[] PER_FRAME;
    static boolean LK = true;
    static boolean EXTEND = true;
    static double EXT_MAX_DEG = 25;          // template view to target view
    static double EXT_NCC = 0.85;
    static int LK_R = 7;
    static double LK_MIN_NCC = 0.8;
    static double LK_MAX_MOVE = 3;

    /** frames: refined (or the input when not applied); note: one-line summary for the diagnostics. */
    record Result(List<ScanFrame> frames, boolean applied, String note, List<double[]> points) {
        Result(List<ScanFrame> frames, boolean applied, String note) {
            this(frames, applied, note, List.of());
        }
    }

    private record Features(float[] u, float[] v, long[] desc) {
        int size() { return u.length; }
    }

    private static final int[][] PAIRS = briefPairs();
    private static final int[] PAIRS_FLAT = java.util.Arrays.stream(PAIRS).flatMapToInt(java.util.Arrays::stream).toArray();

    static Result refine(List<ScanFrame> frames) {
        long t0 = System.nanoTime();
        int n = frames.size();
        if (n < 6) return new Result(frames, false, "poses: too few frames");
        Features[] feats = new Features[n];
        // Corners of one frame depend on its image only: all frames at once.
        java.util.stream.IntStream.range(0, n).parallel().forEach(i -> feats[i] = detect(frames.get(i)));
        int featTotal = 0;
        for (int i = 0; i < n; i++) featTotal += feats[i].size();
        long t1 = System.nanoTime();
        // Union-find over (frame, feature) nodes.
        int[] offset = new int[n + 1];
        for (int i = 0; i < n; i++) offset[i + 1] = offset[i] + feats[i].size();
        int[] parent = new int[offset[n]];
        for (int k = 0; k < parent.length; k++) parent[k] = k;
        int pairs = 0, matches = 0;
        List<int[]> pairList = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j : neighbours(frames, i)) {
                if (j <= i && neighbours(frames, j).contains(i)) continue;   // each pair once
                pairList.add(new int[]{i, j});
            }
        }
        // Matching a pair reads only its two frames: all pairs at once, then the unions in the same order as before.
        List<List<int[]>> pairMatches = java.util.stream.IntStream.range(0, pairList.size()).parallel()
                .mapToObj(p -> match(frames.get(pairList.get(p)[0]), feats[pairList.get(p)[0]], frames.get(pairList.get(p)[1]),
                        feats[pairList.get(p)[1]]))
                .collect(java.util.stream.Collectors.toList());
        for (int p = 0; p < pairList.size(); p++) {
            int i = pairList.get(p)[0], j = pairList.get(p)[1];
            pairs++;
            for (int[] m : pairMatches.get(p)) {
                union(parent, offset[i] + m[0], offset[j] + m[1]);
                matches++;
            }
        }
        // Tracks: one observation per frame, at least three frames.
        Map<Integer, List<int[]>> groups = new HashMap<>();
        for (int i = 0; i < n; i++) {
            for (int a = 0; a < feats[i].size(); a++) {
                int root = find(parent, offset[i] + a);
                groups.computeIfAbsent(root, r -> new ArrayList<>()).add(new int[]{i, a});
            }
        }
        // A frame seen twice in one group means a wrong match was chained in: both of its observations go, the rest stays.
        List<int[][]> tracks = new ArrayList<>();
        int clashes = 0;
        for (List<int[]> g : groups.values()) {
            if (g.size() < MIN_VIEWS) continue;
            int[] count = new int[n];
            for (int[] o : g) count[o[0]]++;
            List<int[]> keep = new ArrayList<>();
            for (int[] o : g) if (count[o[0]] == 1) keep.add(o);
            if (keep.size() < g.size()) clashes++;
            if (keep.size() >= MIN_VIEWS) tracks.add(keep.toArray(new int[0][]));
        }
        long t2 = System.nanoTime();
        // Problem: camera i has rotation R_i * Exp(w_i) and centre c_i; point k has X_k.
        double[][] rot = new double[n][], cen = new double[n][], prior = new double[n][];
        for (int i = 0; i < n; i++) {
            rot[i] = frames.get(i).rotation.clone();
            cen[i] = frames.get(i).translation.clone();
            prior[i] = cen[i].clone();
        }
        double[][] rot0 = new double[n][];
        for (int i = 0; i < n; i++) rot0[i] = rot[i].clone();
        List<double[]> points = new ArrayList<>();
        List<int[][]> kept = new ArrayList<>();
        List<double[][]> obsPx = new ArrayList<>();
        int lkFail = 0;
        // Each track's alignment reads only the images: all tracks at once, used below in track order.
        double[][][] pxAll = new double[tracks.size()][][];
        boolean[][] okAll = new boolean[tracks.size()][];
        java.util.stream.IntStream.range(0, tracks.size()).parallel().forEach(t -> {
            int[][] tr = tracks.get(t);
            double[][] px = new double[tr.length][];
            for (int q = 0; q < tr.length; q++) {
                Features f = feats[tr[q][0]];
                px[q] = new double[]{(f.u()[tr[q][1]] + 0.5) * HALF - 0.5, (f.v()[tr[q][1]] + 0.5) * HALF - 0.5};
            }
            pxAll[t] = px;
            if (LK) okAll[t] = align(frames, tr, px);
        });
        for (int t = 0; t < tracks.size(); t++) {
            int[][] tr = tracks.get(t);
            double[][] px = pxAll[t];
            if (LK) {
                boolean[] ok = okAll[t];
                int good = 0;
                for (boolean b : ok) if (b) good++;
                lkFail += tr.length - good;
                if (good < MIN_VIEWS) continue;
                if (good < tr.length) {
                    int[][] nt = new int[good][];
                    double[][] np = new double[good][];
                    for (int q = 0, z = 0; q < tr.length; q++) if (ok[q]) { nt[z] = tr[q]; np[z++] = px[q]; }
                    tr = nt;
                    px = np;
                }
            }
            double[] x = triangulate(frames, tr, px);
            if (x == null) continue;
            int good = 0;
            for (int q = 0; q < tr.length; q++) {
                double[] uv = frames.get(tr[q][0]).project(x);
                if (uv != null && uv[2] > 0.04 && uv[2] < 2.5 && StrictMath.hypot(uv[0] - px[q][0], uv[1] - px[q][1]) < 30) good++;
            }
            if (good < tr.length) continue;
            points.add(x);
            kept.add(tr);
            obsPx.add(px);
        }
        if (kept.size() < MIN_TRACKS) {
            return new Result(frames, false, fmt("poses: kept ARCore, %d tracks (features %d, pairs %d, matches %d)",
                    kept.size(), featTotal, pairs, matches));
        }
        int obsTotal = 0;
        for (int[][] tr : kept) obsTotal += tr.length;
        double rms0 = rms(frames, rot, cen, points, kept, obsPx);
        double[] status = null;
        int dropped = 0;
        int extended = 0;
        for (int round = 0; round < ROUNDS; round++) {
            status = adjust(frames, rot, cen, prior, rot0, points, kept, obsPx, false);
            if (EXTEND && round == 0) {
                extended = extend(frames, rot, cen, points, kept, obsPx);
                status = adjust(frames, rot, cen, prior, rot0, points, kept, obsPx, false);
            }
            if (round == ROUNDS - 1) break;
            double thr = ROUNDS <= 2 ? OUTLIER_FINAL_PX : OUTLIER_PX + (OUTLIER_FINAL_PX - OUTLIER_PX) * round / (ROUNDS - 2.0);
            dropped += dropOutliers(frames, rot, cen, points, kept, obsPx, thr);
        }
        double rms1 = rms(frames, rot, cen, points, kept, obsPx);
        String inl = fmt("inliers %.3f, dropped %d, lk rejected %d, extended %d", inlierShare(frames, rot, cen, points, kept, obsPx), dropped, lkFail, extended);
        long t3 = System.nanoTime();
        double maxShift = 0, sumShift = 0, maxRot = 0;
        int[] perFrame = new int[n];
        for (int[][] tr : kept) for (int[] o : tr) perFrame[o[0]]++;
        for (int i = 0; i < n; i++) {
            double s = Geo.norm(Geo.sub(cen[i], prior[i]));
            maxShift = Math.max(maxShift, s);
            sumShift += s;
            maxRot = Math.max(maxRot, rotationDeg(rot0[i], rot[i]));
        }
        int weak = 0;
        for (int c : perFrame) if (c < 15) weak++;
        PER_FRAME = perFrame;
        String note = fmt("poses: features %d, pairs %d, matches %d, clashes %d, tracks %d, obs %d, rms %.2f->%.2f px (robust %.2f), "
                        + "shift mean %.1f max %.1f mm, rot max %.2f deg, weak frames %d, iters %.0f, ms %d/%d/%d, %s",
                featTotal, pairs, matches, clashes, kept.size(), obsTotal, rms0, rms1, status[1], sumShift / n * 1000, maxShift * 1000,
                maxRot, weak, status[0], (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, (t3 - t2) / 1_000_000, inl);
        if (!(status[1] <= MAX_RMS_PX) || maxShift > MAX_SHIFT_M) return new Result(frames, false, note + ", kept ARCore");
        List<ScanFrame> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ScanFrame f = frames.get(i);
            out.add(new ScanFrame(f.index, f.timestampNs, f.width, f.height, f.gray, f.fx, f.fy, f.cx, f.cy, rot[i], cen[i], f.up));
        }
        return new Result(out, true, note, points);
    }

    // ---------------------------------------------------------------- features

    private static Features detect(ScanFrame f) {
        if (Native.AVAILABLE && HALF == 2) {
            int cap = GRID_X * GRID_Y * PER_CELL;
            float[] us = new float[cap], vs = new float[cap];
            long[] desc = new long[4 * cap];
            int m = Native.detect(f.gray, f.width, f.height, new int[]{GRID_X, GRID_Y, PER_CELL, BORDER}, MIN_SCORE_REL,
                    PAIRS_FLAT, us, vs, desc);
            if (m >= 0) return new Features(Arrays.copyOf(us, m), Arrays.copyOf(vs, m), Arrays.copyOf(desc, 4 * m));
        }
        int w = f.width / HALF, h = f.height / HALF;
        float[] img = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = (y * HALF) * f.width + x * HALF;
                img[y * w + x] = ((f.gray[i] & 0xff) + (f.gray[i + 1] & 0xff) + (f.gray[i + f.width] & 0xff)
                        + (f.gray[i + f.width + 1] & 0xff)) * 0.25f;
            }
        }
        // Box filters run in place with one scratch row buffer (same sums as a fresh array per pass).
        float[] tmp = new float[w * h];
        float[] smooth = box(box(img, w, h, tmp), w, h, tmp);
        // Shi-Tomasi score: smaller eigenvalue of the structure tensor over 5 x 5.
        float[] gxx = new float[w * h], gyy = new float[w * h], gxy = new float[w * h];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                float gx = (smooth[i + 1] - smooth[i - 1]) * 0.5f, gy = (smooth[i + w] - smooth[i - w]) * 0.5f;
                gxx[i] = gx * gx;
                gyy[i] = gy * gy;
                gxy[i] = gx * gy;
            }
        }
        gxx = box(box(gxx, w, h, tmp), w, h, tmp);
        gyy = box(box(gyy, w, h, tmp), w, h, tmp);
        gxy = box(box(gxy, w, h, tmp), w, h, tmp);
        float[] score = tmp;
        float max = 0;
        for (int i = 0; i < score.length; i++) {
            float a = gxx[i], c = gyy[i], b = gxy[i];
            float s = (a + c) * 0.5f - (float) Math.sqrt((a - c) * (a - c) * 0.25f + b * b);
            score[i] = s;
            if (s > max) max = s;
        }
        float min = Math.max(0.5f, max * MIN_SCORE_REL);
        int cw = (w - 2 * BORDER + GRID_X - 1) / GRID_X, ch = (h - 2 * BORDER + GRID_Y - 1) / GRID_Y;
        List<float[]> picked = new ArrayList<>();
        for (int gy = 0; gy < GRID_Y; gy++) {
            for (int gx = 0; gx < GRID_X; gx++) {
                List<float[]> cell = new ArrayList<>();
                int x0 = BORDER + gx * cw, y0 = BORDER + gy * ch;
                for (int y = y0; y < Math.min(y0 + ch, h - BORDER); y++) {
                    for (int x = x0; x < Math.min(x0 + cw, w - BORDER); x++) {
                        int i = y * w + x;
                        float s = score[i];
                        if (s < min) continue;
                        if (s < score[i - 1] || s < score[i + 1] || s < score[i - w] || s < score[i + w]
                                || s < score[i - w - 1] || s < score[i - w + 1] || s < score[i + w - 1] || s < score[i + w + 1]) continue;
                        cell.add(new float[]{x, y, s});
                    }
                }
                cell.sort((p, q) -> Float.compare(q[2], p[2]));
                for (int k = 0; k < Math.min(PER_CELL, cell.size()); k++) picked.add(cell.get(k));
            }
        }
        int m = picked.size();
        float[] us = new float[m], vs = new float[m];
        long[] desc = new long[m * 4];
        for (int k = 0; k < m; k++) {
            float[] p = picked.get(k);
            // Sub-pixel peak (parabola in x and y).
            int x = (int) p[0], y = (int) p[1], i = y * w + x;
            double dx = parabola(score[i - 1], score[i], score[i + 1]), dy = parabola(score[i - w], score[i], score[i + w]);
            us[k] = (float) (x + dx);
            vs[k] = (float) (y + dy);
            for (int b = 0; b < 256; b++) {
                int[] pr = PAIRS[b];
                float a = smooth[(y + pr[1]) * w + x + pr[0]], c = smooth[(y + pr[3]) * w + x + pr[2]];
                if (a < c) desc[k * 4 + (b >> 6)] |= 1L << (b & 63);
            }
        }
        return new Features(us, vs, desc);
    }

    private static double parabola(float l, float c, float r) {
        double d = l - 2.0 * c + r;
        return Math.abs(d) < 1e-9 ? 0 : Math.max(-0.5, Math.min(0.5, 0.5 * (l - r) / d));
    }

    /** 3 x 3 box filter (separable), edges clamped; in place in src, tmp is scratch of the same size. */
    private static float[] box(float[] src, int w, int h, float[] tmp) {
        float[] out = src;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int l = Math.max(0, x - 1), r = Math.min(w - 1, x + 1);
                tmp[y * w + x] = (src[y * w + l] + src[y * w + x] + src[y * w + r]) / 3f;
            }
        }
        for (int y = 0; y < h; y++) {
            int u = Math.max(0, y - 1), d = Math.min(h - 1, y + 1);
            for (int x = 0; x < w; x++) out[y * w + x] = (tmp[u * w + x] + tmp[y * w + x] + tmp[d * w + x]) / 3f;
        }
        return out;
    }

    private static int[][] briefPairs() {
        Random r = new Random(20261218L);
        int[][] p = new int[256][4];
        for (int[] q : p) {
            for (int k = 0; k < 4; k++) q[k] = (int) Math.max(-15, Math.min(15, Math.round(r.nextGaussian() * 6)));
        }
        return p;
    }

    /**
     * Aligns every observation of a track to the patch of its middle observation at full resolution (Lucas-Kanade,
     * translation, gain and offset normalised), so all views of a point agree to a fraction of a pixel. Returns which
     * observations converged; px is updated in place.
     */
    private static boolean[] align(List<ScanFrame> frames, int[][] tr, double[][] px) {
        int m = tr.length, ref = m / 2, r = LK_R, side = 2 * r + 1, cnt = side * side;
        boolean[] ok = new boolean[m];
        ScanFrame fr = frames.get(tr[ref][0]);
        double[] t = new double[cnt], tx = new double[cnt], ty = new double[cnt];
        if (!patch(fr, px[ref][0], px[ref][1], r, t, tx, ty)) return ok;
        if (!normalise(t, tx, ty)) return ok;
        double h00 = 0, h01 = 0, h11 = 0;
        for (int k = 0; k < cnt; k++) { h00 += tx[k] * tx[k]; h01 += tx[k] * ty[k]; h11 += ty[k] * ty[k]; }
        double det = h00 * h11 - h01 * h01;
        double tr2 = (h00 + h11) * 0.5, disc = Math.sqrt(Math.max(0, tr2 * tr2 - det));
        if (det <= 1e-9 * (h00 + h11) * (h00 + h11) || (tr2 - disc) < LK_MIN_EIG * (tr2 + disc)) return ok;
        ok[ref] = true;
        double[] im = new double[cnt];
        for (int q = 0; q < m; q++) {
            if (q == ref) continue;
            ScanFrame f = frames.get(tr[q][0]);
            double u = px[q][0], v = px[q][1], u0 = u, v0 = v;
            boolean conv = false;
            for (int it = 0; it < 20; it++) {
                if (!patch(f, u, v, r, im, null, null)) break;
                double mean = 0, sq = 0;
                for (double a : im) mean += a;
                mean /= cnt;
                for (double a : im) sq += (a - mean) * (a - mean);
                double sd = Math.sqrt(sq / cnt);
                if (sd < 1e-3) break;
                double b0 = 0, b1 = 0;
                for (int k = 0; k < cnt; k++) {
                    double e = (im[k] - mean) / sd - t[k];
                    b0 += tx[k] * e;
                    b1 += ty[k] * e;
                }
                double du = (h11 * b0 - h01 * b1) / det, dv = (h00 * b1 - h01 * b0) / det;
                u -= du;
                v -= dv;
                if (StrictMath.hypot(u - u0, v - v0) > LK_MAX_MOVE) break;
                if (Math.abs(du) < 0.01 && Math.abs(dv) < 0.01) { conv = true; break; }
            }
            if (!conv || !patch(f, u, v, r, im, null, null)) continue;
            double mean = 0, sq = 0, c = 0;
            for (double a : im) mean += a;
            mean /= cnt;
            for (double a : im) sq += (a - mean) * (a - mean);
            double sd = Math.sqrt(sq / cnt);
            if (sd < 1e-3) continue;
            for (int k = 0; k < cnt; k++) c += (im[k] - mean) / sd * t[k];
            if (c / cnt < LK_MIN_NCC) continue;
            px[q][0] = u;
            px[q][1] = v;
            ok[q] = true;
        }
        return ok;
    }

    /**
     * Adds observations of the triangulated points in frames outside their track: the point is projected with the
     * current poses and aligned there (Lucas-Kanade) to the patch of its observation seen from the most similar
     * direction. Links frames far apart in the sweep, which neighbour matching does not. Returns added observations.
     */
    private static int extend(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs) {
        // Tracks are independent here (poses and points stay fixed): all at once, applied in track order.
        int m = tracks.size();
        Object[][] grown = new Object[m][];
        java.util.stream.IntStream.range(0, m).parallel()
                .forEach(k -> grown[k] = extendTrack(frames, rot, cen, tracks.get(k), obs.get(k), pts.get(k)));
        int added = 0;
        for (int k = 0; k < m; k++) {
            if (grown[k] == null) continue;
            int[][] nt = (int[][]) grown[k][0];
            tracks.set(k, nt);
            obs.set(k, (double[][]) grown[k][1]);
            added += nt.length - (int) grown[k][2];
        }
        return added;
    }

    /** The new observations of one track for extend: {tracks, observations, old length}, or null when none. */
    private static Object[] extendTrack(List<ScanFrame> frames, double[][] rot, double[][] cen, int[][] tr, double[][] px,
            double[] x) {
        int n = frames.size(), r = LK_R, side = 2 * r + 1, cnt = side * side;
        double[] t = new double[cnt], tx = new double[cnt], ty = new double[cnt], im = new double[cnt];
        boolean[] in = new boolean[n];
        for (int[] o : tr) in[o[0]] = true;
        List<int[]> newObs = new ArrayList<>();
        List<double[]> newPx = new ArrayList<>();
        for (int j = 0; j < n; j++) {
            if (in[j]) continue;
            ScanFrame f = frames.get(j);
            double[] p = camPoint(rot[j], cen[j], x);
            if (p[2] >= -0.03) continue;
            double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
            if (u < r + 4 || v < r + 4 || u > f.width - r - 5 || v > f.height - r - 5) continue;
            double[] dj = Geo.unit(Geo.sub(x, cen[j]));
            int bestQ = -1;
            double bestAng = EXT_MAX_DEG;
            for (int q = 0; q < tr.length; q++) {
                double a = Geo.angleDeg(dj, Geo.unit(Geo.sub(x, cen[tr[q][0]])));
                if (a < bestAng) { bestAng = a; bestQ = q; }
            }
            if (bestQ < 0) continue;
            ScanFrame fr = frames.get(tr[bestQ][0]);
            if (!patch(fr, px[bestQ][0], px[bestQ][1], r, t, tx, ty) || !normalise(t, tx, ty)) continue;
            double h00 = 0, h01 = 0, h11 = 0;
            for (int z = 0; z < cnt; z++) { h00 += tx[z] * tx[z]; h01 += tx[z] * ty[z]; h11 += ty[z] * ty[z]; }
            double det = h00 * h11 - h01 * h01, tr2 = (h00 + h11) * 0.5, disc = Math.sqrt(Math.max(0, tr2 * tr2 - det));
            if (det <= 0 || (tr2 - disc) < LK_MIN_EIG * (tr2 + disc)) continue;
            double u0 = u, v0 = v;
            boolean conv = false;
            for (int it = 0; it < 20; it++) {
                if (!patch(f, u, v, r, im, null, null)) break;
                double mean = 0, sq = 0;
                for (double a : im) mean += a;
                mean /= cnt;
                for (double a : im) sq += (a - mean) * (a - mean);
                double sd = Math.sqrt(sq / cnt);
                if (sd < 1e-3) break;
                double b0 = 0, b1 = 0;
                for (int z = 0; z < cnt; z++) {
                    double e = (im[z] - mean) / sd - t[z];
                    b0 += tx[z] * e;
                    b1 += ty[z] * e;
                }
                double du = (h11 * b0 - h01 * b1) / det, dv = (h00 * b1 - h01 * b0) / det;
                u -= du;
                v -= dv;
                if (StrictMath.hypot(u - u0, v - v0) > LK_MAX_MOVE) break;
                if (Math.abs(du) < 0.01 && Math.abs(dv) < 0.01) { conv = true; break; }
            }
            if (!conv || !patch(f, u, v, r, im, null, null)) continue;
            double mean = 0, sq = 0, c = 0;
            for (double a : im) mean += a;
            mean /= cnt;
            for (double a : im) sq += (a - mean) * (a - mean);
            double sd = Math.sqrt(sq / cnt);
            if (sd < 1e-3) continue;
            for (int z = 0; z < cnt; z++) c += (im[z] - mean) / sd * t[z];
            if (c / cnt < EXT_NCC) continue;
            newObs.add(new int[]{j, -1});
            newPx.add(new double[]{u, v});
        }
        if (newObs.isEmpty()) return null;
        int[][] nt = Arrays.copyOf(tr, tr.length + newObs.size());
        double[][] np = Arrays.copyOf(px, px.length + newObs.size());
        for (int z = 0; z < newObs.size(); z++) { nt[tr.length + z] = newObs.get(z); np[px.length + z] = newPx.get(z); }
        return new Object[]{nt, np, tr.length};
    }

    /** Bilinear patch of radius r around (u, v); gradients of the patch when gx/gy are given. False near the border. */
    private static boolean patch(ScanFrame f, double u, double v, int r, double[] out, double[] gx, double[] gy) {
        if (u - r - 2 < 0 || v - r - 2 < 0 || u + r + 2 >= f.width - 1 || v + r + 2 >= f.height - 1) return false;
        int k = 0;
        for (int dy = -r; dy <= r; dy++) {
            for (int dx = -r; dx <= r; dx++) {
                double x = u + dx, y = v + dy;
                out[k] = bilinear(f, x, y);
                if (gx != null) {
                    gx[k] = (bilinear(f, x + 1, y) - bilinear(f, x - 1, y)) * 0.5;
                    gy[k] = (bilinear(f, x, y + 1) - bilinear(f, x, y - 1)) * 0.5;
                }
                k++;
            }
        }
        return true;
    }

    private static double bilinear(ScanFrame f, double x, double y) {
        int x0 = (int) x, y0 = (int) y;
        double ax = x - x0, ay = y - y0;
        int i = y0 * f.width + x0;
        double a = f.gray[i] & 0xff, b = f.gray[i + 1] & 0xff, c = f.gray[i + f.width] & 0xff, d = f.gray[i + f.width + 1] & 0xff;
        return (a * (1 - ax) + b * ax) * (1 - ay) + (c * (1 - ax) + d * ax) * ay;
    }

    /** Zero mean, unit standard deviation; gradients scaled alike. False for a flat patch. */
    private static boolean normalise(double[] t, double[] tx, double[] ty) {
        int n = t.length;
        double mean = 0, sq = 0;
        for (double a : t) mean += a;
        mean /= n;
        for (double a : t) sq += (a - mean) * (a - mean);
        double sd = Math.sqrt(sq / n);
        if (sd < 2) return false;
        for (int k = 0; k < n; k++) {
            t[k] = (t[k] - mean) / sd;
            tx[k] /= sd;
            ty[k] /= sd;
        }
        return true;
    }

    // ---------------------------------------------------------------- matching

    /** The frames whose view is closest to frame i (angle of the viewing directions, then centre distance). */
    private static List<Integer> neighbours(List<ScanFrame> frames, int i) {
        ScanFrame a = frames.get(i);
        List<double[]> c = new ArrayList<>();
        for (int j = 0; j < frames.size(); j++) {
            if (j == i) continue;
            ScanFrame b = frames.get(j);
            double ang = Geo.angleDeg(a.forward(), b.forward());
            if (ang > MAX_VIEW_DEG) continue;
            c.add(new double[]{ang + 100 * Geo.norm(Geo.sub(a.translation, b.translation)), j});
        }
        c.sort((p, q) -> Double.compare(p[0], q[0]));
        List<Integer> out = new ArrayList<>();
        for (int k = 0; k < Math.min(NEIGHBOURS, c.size()); k++) out.add((int) c.get(k)[1]);
        return out;
    }

    /** Mutual best matches under the epipolar line of the ARCore poses: {feature in a, feature in b}. */
    private static List<int[]> match(ScanFrame fa, Features a, ScanFrame fb, Features b) {
        // E maps a's normalised ray to b's epipolar line: p_b = R p_a + t.
        double[] r = Geo.matMul(Geo.transpose(fb.rotation), fa.rotation);
        double[] t = Geo.mulT(fb.rotation, Geo.sub(fa.translation, fb.translation));
        if (Geo.norm(t) < 0.002) return List.of();
        double[] tx = {0, -t[2], t[1], t[2], 0, -t[0], -t[1], t[0], 0};
        double[] e = Geo.matMul(tx, r);
        int na = a.size(), nb = b.size();
        double[] bx = new double[nb], by = new double[nb];
        for (int k = 0; k < nb; k++) {
            bx[k] = (((b.u()[k] + 0.5) * HALF - 0.5) - fb.cx) / fb.fx;
            by[k] = -(((b.v()[k] + 0.5) * HALF - 0.5) - fb.cy) / fb.fy;
        }
        int[] bestAB = new int[na], distAB = new int[na];
        int[] bestBA = new int[nb], distBA = new int[nb];
        Arrays.fill(bestBA, -1);
        Arrays.fill(distBA, Integer.MAX_VALUE);
        double tol = EPI_PX / fb.fx;
        for (int i = 0; i < na; i++) {
            double ax = (((a.u()[i] + 0.5) * HALF - 0.5) - fa.cx) / fa.fx, ay = -(((a.v()[i] + 0.5) * HALF - 0.5) - fa.cy) / fa.fy;
            double[] l = Geo.mul(e, new double[]{ax, ay, -1});
            double norm = StrictMath.hypot(l[0], l[1]);
            bestAB[i] = -1;
            if (norm < 1e-12) continue;
            int best = Integer.MAX_VALUE, second = Integer.MAX_VALUE, bi = -1;
            for (int k = 0; k < nb; k++) {
                if (Math.abs(l[0] * bx[k] + l[1] * by[k] - l[2]) > tol * norm) continue;
                int d = hamming(a.desc(), i, b.desc(), k);
                if (d < best) { second = best; best = d; bi = k; } else if (d < second) second = d;
                if (d < distBA[k]) { distBA[k] = d; bestBA[k] = i; }
            }
            if (bi >= 0 && best <= MAX_HAMMING && best < RATIO * second) { bestAB[i] = bi; distAB[i] = best; }
        }
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < na; i++) if (bestAB[i] >= 0 && bestBA[bestAB[i]] == i) out.add(new int[]{i, bestAB[i]});
        return out;
    }

    private static int hamming(long[] a, int i, long[] b, int k) {
        return Long.bitCount(a[i * 4] ^ b[k * 4]) + Long.bitCount(a[i * 4 + 1] ^ b[k * 4 + 1])
                + Long.bitCount(a[i * 4 + 2] ^ b[k * 4 + 2]) + Long.bitCount(a[i * 4 + 3] ^ b[k * 4 + 3]);
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra != rb) p[Math.max(ra, rb)] = Math.min(ra, rb);
    }

    // ---------------------------------------------------------------- geometry

    /** Point closest to all rays (least squares), null when the rays are nearly parallel. */
    private static double[] triangulate(List<ScanFrame> frames, int[][] tr, double[][] px) {
        double[][] a = new double[3][3];
        double[] b = new double[3];
        for (int q = 0; q < tr.length; q++) {
            ScanFrame f = frames.get(tr[q][0]);
            double[] d = f.ray(px[q][0], px[q][1]), o = f.translation;
            for (int r = 0; r < 3; r++) {
                for (int c = 0; c < 3; c++) {
                    double m = (r == c ? 1 : 0) - d[r] * d[c];
                    a[r][c] += m;
                    b[r] += m * o[c];
                }
            }
        }
        double det = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0])
                + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0]);
        if (Math.abs(det) < 1e-6) return null;
        return Geo.solve(a, b);
    }

    private static double rotationDeg(double[] r0, double[] r1) {
        double[] d = Geo.matMul(Geo.transpose(r0), r1);
        double c = Math.max(-1, Math.min(1, (d[0] + d[4] + d[8] - 1) / 2));
        return Geo.deg(StrictMath.acos(c));
    }

    /** Projection with rotation r and centre c: {u, v, z} (z < 0 in front), or null. */
    private static double[] camPoint(double[] r, double[] c, double[] x) {
        return Geo.mulT(r, Geo.sub(x, c));
    }

    private static double rms(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs) {
        double s = 0;
        int n = 0;
        for (int k = 0; k < tracks.size(); k++) {
            for (int q = 0; q < tracks.get(k).length; q++) {
                int i = tracks.get(k)[q][0];
                ScanFrame f = frames.get(i);
                double[] p = camPoint(rot[i], cen[i], pts.get(k));
                if (p[2] >= -1e-6) continue;
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                double du = u - obs.get(k)[q][0], dv = v - obs.get(k)[q][1];
                s += du * du + dv * dv;
                n++;
            }
        }
        return n == 0 ? Double.NaN : Math.sqrt(s / n);
    }

    /**
     * Levenberg-Marquardt over all camera poses (rotation update on the right, centre) and points with Huber weights;
     * points are eliminated by the Schur complement, so the solve is 6n x 6n. Returns {iterations, robust rms}.
     * Work arrays are reused per observation and the camera-point blocks live in arrays instead of maps; every sum keeps
     * its terms and their order, so the result is the same as with a fresh array per step.
     */
    private static double[] adjust(List<ScanFrame> frames, double[][] rot, double[][] cen, double[][] prior,
            double[][] rot0, List<double[]> pts, List<int[][]> tracks, List<double[][]> obs, boolean fixPoses) {
        int n = rot.length, m = pts.size(), dim = 6 * n;
        double lambda = 1e-3;
        double cost = cost(frames, rot, cen, prior, rot0, pts, tracks, obs);
        double[][] dp = new double[2][3], jw = new double[2][3], jc = new double[2][3], jx = new double[2][3];
        double[][] px = new double[3][3], jcam = new double[2][6];
        double[] p = new double[3], r = new double[2];
        double[][] rts = new double[n][];
        NativeTracks nt = Native.AVAILABLE ? NativeTracks.of(frames, tracks, obs) : null;
        int it;
        for (it = 0; it < 30; it++) {
            double[][] vInv = new double[m][];   // 3x3, row-major
            double[][] gp = new double[m][];
            // Per point: the frames of its blocks in first-seen order and the 6x3 blocks W (camera x point), 18 each.
            int[][] wFrames = new int[m][], wSeq = new int[m][];
            double[][] wVals = new double[m][];
            double[] dx = null;
            int nat = nt == null ? -1 : nativeStep(nt, rot, cen, prior, rot0, pts, lambda, fixPoses, vInv, gp, wFrames, wSeq, wVals);
            if (nat == 0) dx = nt.dx;
            if (nat < 0) {
            double[][] s = new double[dim][dim];
            double[] g = new double[dim];
            for (int i = 0; i < n; i++) rts[i] = Geo.transpose(rot[i]);
            for (int k = 0; k < m; k++) {
                double[][] v = new double[3][3];
                double[] gpk = new double[3];
                int[][] trk = tracks.get(k);
                int[] wf = new int[trk.length], seq = new int[trk.length];
                double[] wb = new double[18 * trk.length];
                int cnt = 0, nseq = 0;
                double[] xk = pts.get(k);
                for (int q = 0; q < trk.length; q++) {
                    int i = trk[q][0];
                    ScanFrame f = frames.get(i);
                    camPoint(rot[i], cen[i], xk, p);
                    if (p[2] >= -1e-4) continue;
                    double iz = 1 / p[2];
                    double u = f.cx - f.fx * p[0] * iz, vv = f.cy + f.fy * p[1] * iz;
                    r[0] = u - obs.get(k)[q][0];
                    r[1] = vv - obs.get(k)[q][1];
                    double norm = StrictMath.hypot(r[0], r[1]);
                    double w = norm <= HUBER_PX ? 1 : HUBER_PX / norm;
                    // d(u,v)/dp
                    dp[0][0] = -f.fx * iz;
                    dp[0][1] = 0;
                    dp[0][2] = f.fx * p[0] * iz * iz;
                    dp[1][0] = 0;
                    dp[1][1] = f.fy * iz;
                    dp[1][2] = -f.fy * p[1] * iz * iz;
                    // dp/dw = [p]x, dp/dc = -R^T, dp/dX = R^T
                    double[] rt = rts[i];
                    px[0][0] = 0;
                    px[0][1] = -p[2];
                    px[0][2] = p[1];
                    px[1][0] = p[2];
                    px[1][1] = 0;
                    px[1][2] = -p[0];
                    px[2][0] = -p[1];
                    px[2][1] = p[0];
                    px[2][2] = 0;
                    for (int a = 0; a < 2; a++) {
                        for (int c = 0; c < 3; c++) {
                            double sw = 0, sx = 0;
                            for (int b = 0; b < 3; b++) {
                                sw += dp[a][b] * px[b][c];
                                sx += dp[a][b] * rt[b * 3 + c];
                            }
                            jw[a][c] = sw;
                            jx[a][c] = sx;
                            jc[a][c] = -sx;
                        }
                    }
                    for (int a = 0; a < 2; a++) {
                        System.arraycopy(jw[a], 0, jcam[a], 0, 3);
                        System.arraycopy(jc[a], 0, jcam[a], 3, 3);
                    }
                    int o = 6 * i;
                    for (int a = 0; a < 6; a++) {
                        double[] sRow = s[o + a];
                        for (int b = 0; b < 6; b++) sRow[o + b] += w * (jcam[0][a] * jcam[0][b] + jcam[1][a] * jcam[1][b]);
                        g[o + a] += w * (jcam[0][a] * r[0] + jcam[1][a] * r[1]);
                    }
                    for (int a = 0; a < 3; a++) {
                        for (int b = 0; b < 3; b++) v[a][b] += w * (jx[0][a] * jx[0][b] + jx[1][a] * jx[1][b]);
                        gpk[a] += w * (jx[0][a] * r[0] + jx[1][a] * r[1]);
                    }
                    seq[nseq++] = i;
                    int slot = -1;
                    for (int z = 0; z < cnt; z++) if (wf[z] == i) { slot = z; break; }
                    if (slot < 0) wf[slot = cnt++] = i;
                    int base = 18 * slot;
                    for (int a = 0; a < 6; a++) {
                        for (int b = 0; b < 3; b++) wb[base + 3 * a + b] += w * (jcam[0][a] * jx[0][b] + jcam[1][a] * jx[1][b]);
                    }
                }
                for (int a = 0; a < 3; a++) v[a][a] += 1e-9 + lambda * v[a][a];
                vInv[k] = flat(inv3(v));
                gp[k] = gpk;
                wFrames[k] = cnt == wf.length ? wf : Arrays.copyOf(wf, cnt);
                wSeq[k] = nseq == seq.length ? seq : Arrays.copyOf(seq, nseq);
                wVals[k] = wb;
            }
            // Priors: centre to ARCore (PRIOR_POS_M), rotation to ARCore (PRIOR_ROT_RAD), in pixel-equivalent units.
            for (int i = 0; i < n; i++) {
                double wp = 1 / (PRIOR_POS_M * PRIOR_POS_M), wr = 1 / (PRIOR_ROT_RAD * PRIOR_ROT_RAD);
                double[] dc = Geo.sub(cen[i], prior[i]);
                double[] dr = logRot(Geo.matMul(Geo.transpose(rot0[i]), rot[i]));
                for (int a = 0; a < 3; a++) {
                    s[6 * i + a][6 * i + a] += wr;
                    g[6 * i + a] += wr * dr[a];
                    s[6 * i + 3 + a][6 * i + 3 + a] += wp;
                    g[6 * i + 3 + a] += wp * dc[a];
                }
            }
            for (int d = 0; d < dim; d++) s[d][d] += lambda * s[d][d] + 1e-12;
            if (fixPoses) {
                for (double[] row : s) Arrays.fill(row, 0);
                for (int d = 0; d < dim; d++) s[d][d] = 1;
                Arrays.fill(g, 0);
                for (int k = 0; k < m; k++) wFrames[k] = wSeq[k] = new int[0];
            }
            // Schur complement: S -= W V^-1 W^T, g -= W V^-1 gp. Within one point every block of S and every entry of
            // g gets one term, so the order of its frames does not matter; the points keep their order.
            double[] wvk = new double[18 * 8];
            for (int k = 0; k < m; k++) {
                int[] wf = wFrames[k];
                int cnt = wf.length;
                double[] wb = wVals[k], vi = vInv[k], gpk = gp[k];
                if (wvk.length < 18 * cnt) wvk = new double[18 * cnt];
                for (int z = 0; z < cnt; z++) {
                    int o = 18 * z;
                    for (int rr = 0; rr < 6; rr++) {
                        for (int c = 0; c < 3; c++) {
                            wvk[o + 3 * rr + c] = wb[o + 3 * rr] * vi[c] + wb[o + 3 * rr + 1] * vi[3 + c] + wb[o + 3 * rr + 2] * vi[6 + c];
                        }
                    }
                }
                for (int za = 0; za < cnt; za++) {
                    int oa = 6 * wf[za], ao = 18 * za;
                    for (int rr = 0; rr < 6; rr++) {
                        double acc = 0;
                        for (int c = 0; c < 3; c++) acc += wvk[ao + 3 * rr + c] * gpk[c];
                        g[oa + rr] -= acc;
                    }
                    for (int zb = 0; zb < cnt; zb++) {
                        int ob = 6 * wf[zb], bo = 18 * zb;
                        for (int rr = 0; rr < 6; rr++) {
                            double[] sRow = s[oa + rr];
                            int ar = ao + 3 * rr;
                            for (int c = 0; c < 6; c++) {
                                int bc = bo + 3 * c;
                                double acc = 0;
                                for (int z = 0; z < 3; z++) acc += wvk[ar + z] * wb[bc + z];
                                sRow[ob + c] -= acc;
                            }
                        }
                    }
                }
            }
            dx = cholSolve(s, g);
            }
            if (dx == null) { lambda *= 10; continue; }
            // Back-substitute points: dX = V^-1 (gp - W^T dcam), all with the sign of a Gauss-Newton step (-).
            double[][] rotN = new double[n][], cenN = new double[n][];
            for (int i = 0; i < n; i++) {
                double[] w = {-dx[6 * i], -dx[6 * i + 1], -dx[6 * i + 2]};
                rotN[i] = Geo.matMul(rot[i], expRot(w));
                cenN[i] = Geo.sub(cen[i], new double[]{dx[6 * i + 3], dx[6 * i + 4], dx[6 * i + 5]});
            }
            List<double[]> ptsN = new ArrayList<>(m);
            for (int k = 0; k < m; k++) {
                double[] rhs = gp[k].clone();
                int[] wf = wFrames[k];
                double[] wb = wVals[k];
                // Several frames add to one entry here: in the order a HashMap<Integer, ...> filled in frame order
                // iterates them, as before.
                for (int z : hashOrder(wSeq[k], wf)) {
                    int o = 6 * wf[z], base = 18 * z;
                    for (int b = 0; b < 3; b++) {
                        double acc = 0;
                        for (int a = 0; a < 6; a++) acc += wb[base + 3 * a + b] * dx[o + a];
                        rhs[b] -= acc;
                    }
                }
                double[] d = Geo.mul(vInv[k], rhs);
                ptsN.add(Geo.sub(pts.get(k), d));
            }
            double costN = cost(frames, rotN, cenN, prior, rot0, ptsN, tracks, obs);
            if (costN < cost) {
                double gain = (cost - costN) / Math.max(cost, 1e-12);
                for (int i = 0; i < n; i++) { rot[i] = orthonormal(rotN[i]); cen[i] = cenN[i]; }
                for (int k = 0; k < m; k++) pts.set(k, ptsN.get(k));
                cost = costN;
                lambda = Math.max(1e-7, lambda / 3);
                if (gain < 1e-6) break;
            } else {
                lambda *= 8;
                if (lambda > 1e6) break;
            }
        }
        return new double[]{it, robustRms(frames, rot, cen, pts, tracks, obs)};
    }

    /** Tracks and observations of one adjust call, flat for Native.adjustStep; dx is the step's output. */
    private record NativeTracks(int n, int m, double[] intr, int[] start, int[] frame, double[] px, double[] dx) {
        static NativeTracks of(List<ScanFrame> frames, List<int[][]> tracks, List<double[][]> obs) {
            int n = frames.size(), m = tracks.size();
            int[] start = new int[m + 1];
            for (int k = 0; k < m; k++) start[k + 1] = start[k] + tracks.get(k).length;
            int[] frame = new int[start[m]];
            double[] px = new double[2 * start[m]];
            for (int k = 0; k < m; k++) {
                int[][] tr = tracks.get(k);
                double[][] ob = obs.get(k);
                for (int q = 0; q < tr.length; q++) {
                    frame[start[k] + q] = tr[q][0];
                    px[2 * (start[k] + q)] = ob[q][0];
                    px[2 * (start[k] + q) + 1] = ob[q][1];
                }
            }
            double[] intr = new double[4 * n];
            for (int i = 0; i < n; i++) {
                ScanFrame f = frames.get(i);
                intr[4 * i] = f.fx;
                intr[4 * i + 1] = f.fy;
                intr[4 * i + 2] = f.cx;
                intr[4 * i + 3] = f.cy;
            }
            return new NativeTracks(n, m, intr, start, frame, px, new double[6 * n]);
        }
    }

    /**
     * The normal equations, priors, damping, Schur complement and Cholesky solve of one adjust step in C (the same
     * operations in the same order as the Java code in adjust). Fills the per-point outputs; returns 0 (step in
     * nt.dx), 1 (not positive definite) or -1 (not run: use the Java code).
     */
    private static int nativeStep(NativeTracks nt, double[][] rot, double[][] cen, double[][] prior, double[][] rot0,
            List<double[]> pts, double lambda, boolean fixPoses, double[][] vInv, double[][] gp, int[][] wFrames,
            int[][] wSeq, double[][] wVals) {
        int n = nt.n, m = nt.m, tot = nt.start[m];
        double[] rotF = new double[9 * n], cenF = new double[3 * n], ptsF = new double[3 * m], dcs = new double[3 * n],
                drs = new double[3 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(rot[i], 0, rotF, 9 * i, 9);
            System.arraycopy(cen[i], 0, cenF, 3 * i, 3);
            System.arraycopy(Geo.sub(cen[i], prior[i]), 0, dcs, 3 * i, 3);
            System.arraycopy(logRot(Geo.matMul(Geo.transpose(rot0[i]), rot[i])), 0, drs, 3 * i, 3);
        }
        for (int k = 0; k < m; k++) System.arraycopy(pts.get(k), 0, ptsF, 3 * k, 3);
        double wp = 1 / (PRIOR_POS_M * PRIOR_POS_M), wr = 1 / (PRIOR_ROT_RAD * PRIOR_ROT_RAD);
        double[] vInvF = new double[9 * m], gpF = new double[3 * m], wValsF = new double[18 * tot];
        int[] wfF = new int[tot], wCnt = new int[m], wSeqF = new int[tot], wSeqCnt = new int[m];
        int r = Native.adjustStep(n, m, nt.intr, rotF, cenF, ptsF, nt.start, nt.frame, nt.px, dcs, drs,
                new double[]{lambda, HUBER_PX, wr, wp}, fixPoses, nt.dx, vInvF, gpF, wfF, wCnt, wSeqF, wSeqCnt, wValsF);
        if (r < 0) return -1;
        for (int k = 0; k < m; k++) {
            int st = nt.start[k];
            vInv[k] = Arrays.copyOfRange(vInvF, 9 * k, 9 * k + 9);
            gp[k] = Arrays.copyOfRange(gpF, 3 * k, 3 * k + 3);
            wFrames[k] = Arrays.copyOfRange(wfF, st, st + wCnt[k]);
            wSeq[k] = Arrays.copyOfRange(wSeqF, st, st + wSeqCnt[k]);
            wVals[k] = Arrays.copyOfRange(wValsF, 18 * st, 18 * nt.start[k + 1]);
        }
        return r;
    }

    /**
     * Slots (indices into frames) in the order a java.util.HashMap<Integer, ...> iterates its keys after
     * computeIfAbsent was called with seq in order, as the blocks were collected before.
     */
    static int[] hashOrder(int[] seq, int[] frames) {
        java.util.HashMap<Integer, Integer> map = new java.util.HashMap<>();
        for (int key : seq) {
            map.computeIfAbsent(key, kk -> {
                for (int z = 0; z < frames.length; z++) if (frames[z] == kk) return z;
                throw new IllegalStateException("frame without block");
            });
        }
        int[] out = new int[map.size()];
        int i = 0;
        for (int slot : map.values()) out[i++] = slot;
        return out;
    }

    /** camPoint without a temporary: out = R^T (x - c), the same operations as Geo.mulT(r, Geo.sub(x, c)). */
    private static void camPoint(double[] r, double[] c, double[] x, double[] out) {
        double d0 = x[0] - c[0], d1 = x[1] - c[1], d2 = x[2] - c[2];
        out[0] = r[0] * d0 + r[3] * d1 + r[6] * d2;
        out[1] = r[1] * d0 + r[4] * d1 + r[7] * d2;
        out[2] = r[2] * d0 + r[5] * d1 + r[8] * d2;
    }

    /** Huber cost of all observations plus the priors. */
    private static double cost(List<ScanFrame> frames, double[][] rot, double[][] cen, double[][] prior, double[][] rot0,
            List<double[]> pts, List<int[][]> tracks, List<double[][]> obs) {
        double s = 0;
        for (int k = 0; k < tracks.size(); k++) {
            for (int q = 0; q < tracks.get(k).length; q++) {
                int i = tracks.get(k)[q][0];
                ScanFrame f = frames.get(i);
                double[] p = camPoint(rot[i], cen[i], pts.get(k));
                if (p[2] >= -1e-4) { s += 100 * HUBER_PX * HUBER_PX; continue; }
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                double r = StrictMath.hypot(u - obs.get(k)[q][0], v - obs.get(k)[q][1]);
                s += r <= HUBER_PX ? r * r : HUBER_PX * (2 * r - HUBER_PX);
            }
        }
        for (int i = 0; i < rot.length; i++) {
            double[] dc = Geo.sub(cen[i], prior[i]);
            double[] dr = logRot(Geo.matMul(Geo.transpose(rot0[i]), rot[i]));
            s += Geo.dot(dc, dc) / (PRIOR_POS_M * PRIOR_POS_M) + Geo.dot(dr, dr) / (PRIOR_ROT_RAD * PRIOR_ROT_RAD);
        }
        return s;
    }

    /** Removes observations off by more than OUTLIER_PX and tracks left with fewer than MIN_VIEWS; returns removed observations. */
    private static int dropOutliers(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs, double limit) {
        int removed = 0;
        for (int k = tracks.size() - 1; k >= 0; k--) {
            int[][] tr = tracks.get(k);
            double[][] px = obs.get(k);
            List<Integer> keep = new ArrayList<>();
            for (int q = 0; q < tr.length; q++) {
                ScanFrame f = frames.get(tr[q][0]);
                double[] p = camPoint(rot[tr[q][0]], cen[tr[q][0]], pts.get(k));
                if (p[2] >= -1e-4) continue;
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                if (StrictMath.hypot(u - px[q][0], v - px[q][1]) <= limit) keep.add(q);
            }
            removed += tr.length - keep.size();
            if (keep.size() < MIN_VIEWS) {
                tracks.remove(k);
                obs.remove(k);
                pts.remove(k);
            } else if (keep.size() < tr.length) {
                int[][] nt = new int[keep.size()][];
                double[][] no = new double[keep.size()][];
                for (int z = 0; z < keep.size(); z++) { nt[z] = tr[keep.get(z)]; no[z] = px[keep.get(z)]; }
                tracks.set(k, nt);
                obs.set(k, no);
            }
        }
        return removed;
    }

    /** Host diagnostics: residual median/p25/p75, mean (du, dv) of the inliers and the slope of du over u and dv over v. */
    static String residualStats(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs) {
        List<Double> r = new ArrayList<>();
        double su = 0, sv = 0, n = 0, cuu = 0, cu = 0, cuu2 = 0, cvv = 0, cv = 0, cvv2 = 0;
        for (int k = 0; k < tracks.size(); k++) {
            for (int q = 0; q < tracks.get(k).length; q++) {
                int i = tracks.get(k)[q][0];
                ScanFrame f = frames.get(i);
                double[] p = camPoint(rot[i], cen[i], pts.get(k));
                if (p[2] >= -1e-4) continue;
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                double du = obs.get(k)[q][0] - u, dv = obs.get(k)[q][1] - v;
                r.add(StrictMath.hypot(du, dv));
                if (StrictMath.hypot(du, dv) > 3) continue;
                su += du; sv += dv; n++;
                double x = u - f.cx, y = v - f.cy;
                cuu += x * du; cu += x * x; cvv += y * dv; cv += y * y;
            }
        }
        java.util.Collections.sort(r);
        int m = r.size();
        return fmt("res p25 %.2f med %.2f p75 %.2f, mean du %.3f dv %.3f, slope u %.5f v %.5f", r.get(m / 4), r.get(m / 2), r.get(3 * m / 4), su / n, sv / n, cuu / cu, cvv / cv);
    }

    private static double inlierShare(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs) {
        int in = 0, all = 0;
        for (int k = 0; k < tracks.size(); k++) {
            for (int q = 0; q < tracks.get(k).length; q++) {
                int i = tracks.get(k)[q][0];
                ScanFrame f = frames.get(i);
                double[] p = camPoint(rot[i], cen[i], pts.get(k));
                all++;
                if (p[2] >= -1e-4) continue;
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                if (StrictMath.hypot(u - obs.get(k)[q][0], v - obs.get(k)[q][1]) <= OUTLIER_PX) in++;
            }
        }
        return all == 0 ? 0 : (double) in / all;
    }

    /** RMS of the observations within 3 Huber widths (the inliers). */
    private static double robustRms(List<ScanFrame> frames, double[][] rot, double[][] cen, List<double[]> pts,
            List<int[][]> tracks, List<double[][]> obs) {
        double s = 0;
        int n = 0;
        for (int k = 0; k < tracks.size(); k++) {
            for (int q = 0; q < tracks.get(k).length; q++) {
                int i = tracks.get(k)[q][0];
                ScanFrame f = frames.get(i);
                double[] p = camPoint(rot[i], cen[i], pts.get(k));
                if (p[2] >= -1e-6) continue;
                double u = f.cx - f.fx * p[0] / p[2], v = f.cy + f.fy * p[1] / p[2];
                double r = StrictMath.hypot(u - obs.get(k)[q][0], v - obs.get(k)[q][1]);
                if (r > 3 * HUBER_PX) continue;
                s += r * r;
                n++;
            }
        }
        return n == 0 ? Double.NaN : Math.sqrt(s / n);
    }

    private static double[] expRot(double[] w) {
        double a = Geo.norm(w);
        if (a < 1e-12) return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        return Geo.axisAngle(Geo.scale(w, 1 / a), a);
    }

    private static double[] logRot(double[] r) {
        double c = Math.max(-1, Math.min(1, (r[0] + r[4] + r[8] - 1) / 2));
        double a = StrictMath.acos(c);
        double[] v = {r[7] - r[5], r[2] - r[6], r[3] - r[1]};
        if (a < 1e-9) return Geo.scale(v, 0.5);
        return Geo.scale(v, a / (2 * StrictMath.sin(a)));
    }

    private static double[] orthonormal(double[] r) {
        double[] x = Geo.unit(new double[]{r[0], r[3], r[6]}), y = new double[]{r[1], r[4], r[7]};
        y = Geo.unit(Geo.sub(y, Geo.scale(x, Geo.dot(x, y))));
        double[] z = Geo.cross(x, y);
        return new double[]{x[0], y[0], z[0], x[1], y[1], z[1], x[2], y[2], z[2]};
    }

    private static double[] flat(double[][] m) {
        return new double[]{m[0][0], m[0][1], m[0][2], m[1][0], m[1][1], m[1][2], m[2][0], m[2][1], m[2][2]};
    }

    private static double[][] mul63x33(double[][] a, double[][] b) {
        double[][] o = new double[6][3];
        for (int r = 0; r < 6; r++) for (int c = 0; c < 3; c++) o[r][c] = a[r][0] * b[0][c] + a[r][1] * b[1][c] + a[r][2] * b[2][c];
        return o;
    }

    private static double[][] inv3(double[][] m) {
        double a = m[0][0], b = m[0][1], c = m[0][2], d = m[1][0], e = m[1][1], f = m[1][2], g = m[2][0], h = m[2][1], i = m[2][2];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-30) det = 1e-30;
        double id = 1 / det;
        return new double[][]{
                {(e * i - f * h) * id, (c * h - b * i) * id, (b * f - c * e) * id},
                {(f * g - d * i) * id, (a * i - c * g) * id, (c * d - a * f) * id},
                {(d * h - e * g) * id, (b * g - a * h) * id, (a * e - b * d) * id}};
    }

    /**
     * Cholesky solve of a symmetric positive definite system; null when it is not.
     * Row i of L is zero left of the first non-zero of row or column i of A (no fill-in there), so those products are
     * skipped; four entries of a row are summed side by side. Every entry still gets its terms in ascending k, so the
     * values are those of the plain triple loop (up to the sign of an exact zero).
     */
    private static double[] cholSolve(double[][] a, double[] b) {
        int n = b.length;
        double[][] l = new double[n][n];
        int[] first = new int[n];
        for (int i = 0; i < n; i++) {
            int f = i;
            for (int k = 0; k < i; k++) {
                if (a[i][k] != 0 || a[k][i] != 0) {
                    f = k;
                    break;
                }
            }
            first[i] = f;
        }
        for (int i = 0; i < n; i++) {
            double[] li = l[i];
            int fi = first[i];
            int j = fi;
            for (; j + 3 < i; j += 4) {
                double[] l0 = l[j], l1 = l[j + 1], l2 = l[j + 2], l3 = l[j + 3];
                double s0 = 0.5 * (a[i][j] + a[j][i]), s1 = 0.5 * (a[i][j + 1] + a[j + 1][i]);
                double s2 = 0.5 * (a[i][j + 2] + a[j + 2][i]), s3 = 0.5 * (a[i][j + 3] + a[j + 3][i]);
                int k0 = Math.max(fi, Math.min(Math.min(first[j], first[j + 1]), Math.min(first[j + 2], first[j + 3])));
                for (int k = k0; k < j; k++) {
                    double x = li[k];
                    s0 -= x * l0[k];
                    s1 -= x * l1[k];
                    s2 -= x * l2[k];
                    s3 -= x * l3[k];
                }
                double v0 = s0 / l0[j];
                li[j] = v0;
                s1 -= v0 * l1[j];
                double v1 = s1 / l1[j + 1];
                li[j + 1] = v1;
                s2 -= v0 * l2[j];
                s2 -= v1 * l2[j + 1];
                double v2 = s2 / l2[j + 2];
                li[j + 2] = v2;
                s3 -= v0 * l3[j];
                s3 -= v1 * l3[j + 1];
                s3 -= v2 * l3[j + 2];
                li[j + 3] = s3 / l3[j + 3];
            }
            for (; j <= i; j++) {
                double[] lj = l[j];
                double s = 0.5 * (a[i][j] + a[j][i]);
                for (int k = Math.max(fi, first[j]); k < j; k++) s -= li[k] * lj[k];
                if (i == j) {
                    if (s <= 0) return null;
                    li[i] = Math.sqrt(s);
                } else {
                    li[j] = s / lj[j];
                }
            }
        }
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            double s = b[i];
            double[] li = l[i];
            for (int k = first[i]; k < i; k++) s -= li[k] * y[k];
            y[i] = s / li[i];
        }
        double[] x = new double[n];
        for (int i = n - 1; i >= 0; i--) {
            double s = y[i];
            for (int k = i + 1; k < n; k++) s -= l[k][i] * x[k];
            x[i] = s / l[i][i];
        }
        return x;
    }

    private static String fmt(String f, Object... a) {
        return String.format(Locale.ROOT, f, a);
    }
}
