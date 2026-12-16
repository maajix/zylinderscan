package dev.zylinderscan;

import dev.zylinderscan.CylinderAnalyzer.Circle3;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds round rosettes on one door side. A plane sweep along the approximate cylinder axis back-projects edge points
 * of all frames that see that side onto each candidate plane and votes for circle centres (Hough). Edges of a rim
 * that really lies in the plane agree across views, so the votes peak at the rim's axial position.
 * Plane coordinates relative to the reference screw S: s along the axis n0, b along up0, c along the faceplate
 * normal m0 (negative = behind the faceplate, into the door). All in millimetres here.
 */
final class RosetteFinder {
    record Peak(double s, double b, double c, double r, double score) {}

    /** Votes of one circle (same b, c, r) over the sweep positions. */
    static final class Track {
        double b, c, r, weight, max;
        final List<Peak> peaks = new ArrayList<>();

        void add(Peak p) {
            double w = p.score();
            b = (b * weight + p.b() * w) / (weight + w);
            c = (c * weight + p.c() * w) / (weight + w);
            r = (r * weight + p.r() * w) / (weight + w);
            weight += w;
            max = Math.max(max, w);
            peaks.add(p);
        }
    }

    static final double S_MIN = 10, S_MAX = 96, S_STEP = 2;
    static final double B_MIN = -150, B_MAX = 150, C_MIN = -118, C_MAX = -12, CELL = 1.5;
    static final int R_MIN = 19, R_MAX = 42;

    private RosetteFinder() {}

    /** Frames whose camera is clearly on the given side of the faceplate and looks towards the lock. */
    static List<Integer> sideFrames(List<ScanFrame> frames, double[] screw, double[] n0, double[] m0, int side) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < frames.size(); i++) {
            ScanFrame f = frames.get(i);
            double[] d = Geo.sub(f.center(), screw);
            if (side * Geo.dot(d, n0) < 0.045) continue;
            double[] target = Geo.add(screw, Geo.add(Geo.scale(n0, side * 0.04), Geo.scale(m0, -0.04)));
            double[] q = f.project(target);
            if (q == null || !f.inside(q[0], q[1], -0.15 * f.width)) continue;
            out.add(i);
        }
        return out;
    }

    static List<Peak> sweep(List<ScanFrame> frames, List<EdgeMap> edges, List<Integer> use,
            double[] screw, double[] n0, double[] up0, double[] m0, int side, int maxEdgesPerFrame) {
        // Per edge: camera offset and ray components in (n, b, c), plus the ray one pixel along the edge tangent.
        List<double[]> rows = new ArrayList<>();
        for (int fi : use) {
            ScanFrame f = frames.get(fi);
            EdgeMap e = edges.get(fi);
            double[] co = Geo.sub(f.center(), screw);
            double on = Geo.dot(co, n0) * 1000, ob = Geo.dot(co, up0) * 1000, oc = Geo.dot(co, m0) * 1000;
            double sMid = side * 0.5 * (S_MIN + S_MAX);
            double margin = R_MAX + 10;
            List<double[]> mine = new ArrayList<>();
            for (int i = 0; i < e.count; i++) {
                double[] d = f.ray(e.u[i], e.v[i]);
                double dn = Geo.dot(d, n0), db = Geo.dot(d, up0), dc = Geo.dot(d, m0);
                if (side * dn >= -1e-3) continue;
                double t = (sMid - on) / dn;
                double b = ob + t * db, c = oc + t * dc;
                if (b < B_MIN - margin || b > B_MAX + margin || c < C_MIN - margin || c > C_MAX + margin) continue;
                double[] d2 = f.ray(e.u[i] - e.ny[i], e.v[i] + e.nx[i]);
                mine.add(new double[]{on, ob, oc, dn, db, dc, Geo.dot(d2, n0), Geo.dot(d2, up0), Geo.dot(d2, m0)});
            }
            int stride = Math.max(1, (int) Math.ceil((double) mine.size() / maxEdgesPerFrame));
            for (int i = 0; i < mine.size(); i += stride) rows.add(mine.get(i));
        }
        int nb = (int) Math.ceil((B_MAX - B_MIN) / CELL), nc = (int) Math.ceil((C_MAX - C_MIN) / CELL);
        int nr = R_MAX - R_MIN + 1;
        int steps = (int) Math.round((S_MAX - S_MIN) / S_STEP) + 1;
        // Sweep positions are independent: run them in parallel, each with its own accumulator.
        List<List<Peak>> perStep = java.util.stream.IntStream.range(0, steps).parallel()
                .mapToObj(k -> votesAt(side * (S_MIN + k * S_STEP), rows, nb, nc, nr))
                .collect(java.util.stream.Collectors.toList());
        List<Peak> peaks = new ArrayList<>();
        for (List<Peak> l : perStep) peaks.addAll(l);
        return peaks;
    }

    /** Circle votes on the plane at axial offset s; up to five strongest peaks. */
    private static List<Peak> votesAt(double s, List<double[]> rows, int nb, int nc, int nr) {
        int[] acc = new int[nr * nb * nc];
        for (double[] p : rows) {
            double t = (s - p[0]) / p[3];
            if (t <= 0) continue;
            double b = p[1] + t * p[4], c = p[2] + t * p[5];
            double t2 = (s - p[0]) / p[6];
            if (t2 <= 0) continue;
            double b2 = p[1] + t2 * p[7], c2 = p[2] + t2 * p[8];
            double tb = b2 - b, tc = c2 - c, tl = Math.hypot(tb, tc);
            if (tl < 1e-9) continue;
            double ub = -tc / tl, uc = tb / tl;
            for (int ri = 0; ri < nr; ri++) {
                double r = R_MIN + ri;
                for (int sg = -1; sg <= 1; sg += 2) {
                    int ib = (int) Math.floor((b + sg * r * ub - B_MIN) / CELL);
                    int ic = (int) Math.floor((c + sg * r * uc - C_MIN) / CELL);
                    if (ib < 0 || ic < 0 || ib >= nb || ic >= nc) continue;
                    acc[(ri * nb + ib) * nc + ic]++;
                }
            }
        }
        // Best radius per cell (radius bins smoothed over +-1), then 3x3 box in (b, c).
        int[] best = new int[nb * nc];
        int[] bestR = new int[nb * nc];
        for (int ib = 0; ib < nb; ib++) {
            for (int ic = 0; ic < nc; ic++) {
                int cell = ib * nc + ic;
                for (int ri = 0; ri < nr; ri++) {
                    int v = acc[ri * nb * nc + cell];
                    if (ri > 0) v += acc[(ri - 1) * nb * nc + cell];
                    if (ri < nr - 1) v += acc[(ri + 1) * nb * nc + cell];
                    if (v > best[cell]) {
                        best[cell] = v;
                        bestR[cell] = ri;
                    }
                }
            }
        }
        int[] box = new int[nb * nc];
        for (int ib = 1; ib < nb - 1; ib++) {
            for (int ic = 1; ic < nc - 1; ic++) {
                int sum = 0;
                for (int db = -1; db <= 1; db++) for (int dc = -1; dc <= 1; dc++) sum += best[(ib + db) * nc + ic + dc];
                box[ib * nc + ic] = sum;
            }
        }
        int nms = (int) Math.round(16 / CELL);
        List<Peak> here = new ArrayList<>();
        for (int ib = 1; ib < nb - 1; ib++) {
            for (int ic = 1; ic < nc - 1; ic++) {
                int v = box[ib * nc + ic];
                if (v < 20) continue;
                // Cheap 3x3 test first; the wide suppression below only runs for local maxima.
                if (v < box[(ib - 1) * nc + ic] || v < box[(ib + 1) * nc + ic] || v < box[ib * nc + ic - 1] || v < box[ib * nc + ic + 1]) continue;
                boolean max = true;
                for (int db = -nms; db <= nms && max; db++) {
                    for (int dc = -nms; dc <= nms; dc++) {
                        int jb = ib + db, jc = ic + dc;
                        if (jb < 0 || jc < 0 || jb >= nb || jc >= nc || (db == 0 && dc == 0)) continue;
                        int o = box[jb * nc + jc];
                        if (o > v || (o == v && (jb * nc + jc) < ib * nc + ic)) {
                            max = false;
                            break;
                        }
                    }
                }
                if (!max) continue;
                // Sub-cell centre by weighted mean of the 3x3 neighbourhood.
                double wb = 0, wc = 0, ws = 0;
                for (int db = -1; db <= 1; db++) {
                    for (int dc = -1; dc <= 1; dc++) {
                        double w = best[(ib + db) * nc + ic + dc];
                        wb += w * db;
                        wc += w * dc;
                        ws += w;
                    }
                }
                double b = B_MIN + (ib + 0.5 + wb / ws) * CELL, c = C_MIN + (ic + 0.5 + wc / ws) * CELL;
                here.add(new Peak(s, b, c, R_MIN + bestR[ib * nc + ic], v));
            }
        }
        here.sort((a, bb) -> Double.compare(bb.score(), a.score()));
        return new ArrayList<>(here.subList(0, Math.min(5, here.size())));
    }

    static List<Track> group(List<Peak> peaks) {
        List<Peak> sorted = new ArrayList<>(peaks);
        sorted.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<Track> tracks = new ArrayList<>();
        for (Peak p : sorted) {
            Track hit = null;
            for (Track t : tracks) {
                if (Math.abs(t.b - p.b()) < 6 && Math.abs(t.c - p.c()) < 6 && Math.abs(t.r - p.r()) < 3.5) {
                    hit = t;
                    break;
                }
            }
            if (hit == null) {
                hit = new Track();
                tracks.add(hit);
            }
            hit.add(p);
        }
        tracks.sort((a, b) -> Double.compare(b.max, a.max));
        return tracks;
    }

    /** Outermost clear local maximum of the track's vote profile along the axis (outer face, not the door contact). */
    static Peak outerPeak(Track t, int side) {
        int n = (int) Math.round((S_MAX - S_MIN) / S_STEP) + 1;
        double[] prof = new double[n];
        Peak[] at = new Peak[n];
        for (Peak p : t.peaks) {
            int i = (int) Math.round((Math.abs(p.s()) - S_MIN) / S_STEP);
            if (i < 0 || i >= n) continue;
            if (p.score() > prof[i]) {
                prof[i] = p.score();
                at[i] = p;
            }
        }
        double[] sm = new double[n];
        double max = 0;
        for (int i = 0; i < n; i++) {
            double a = i > 0 ? prof[i - 1] : 0, b = i < n - 1 ? prof[i + 1] : 0;
            sm[i] = 0.25 * a + 0.5 * prof[i] + 0.25 * b;
            max = Math.max(max, sm[i]);
        }
        for (int i = n - 1; i >= 0; i--) {
            double a = i > 0 ? sm[i - 1] : 0, b = i < n - 1 ? sm[i + 1] : 0;
            if (sm[i] >= 0.35 * max && sm[i] >= a && sm[i] >= b && at[i] != null) return at[i];
        }
        return null;
    }

    /** Circle in anchor coordinates (metres) for plane coordinates in millimetres. */
    static Circle3 toCircle(double s, double b, double c, double r, double[] screw, double[] n0, double[] up0, double[] m0, int side) {
        double[] center = Geo.add(screw, Geo.add(Geo.scale(n0, s / 1000), Geo.add(Geo.scale(up0, b / 1000), Geo.scale(m0, c / 1000))));
        return new Circle3(center, Geo.scale(n0, side), r / 1000);
    }
}
