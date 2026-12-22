package dev.zylinderscan;

/**
 * Kernels in C (libzsnative, app/src/main/cpp). Each computes the same double operations in the same order as the Java
 * code it stands in for, so results are bit-identical; without the library the Java code runs. System property
 * zs.native: "off" uses Java, "require" fails when the library is missing (host checks).
 */
final class Native {
    static final boolean AVAILABLE = load();

    private Native() {}

    private static boolean load() {
        String mode = System.getProperty("zs.native", "");
        if (mode.equals("off")) return false;
        try {
            System.loadLibrary("zsnative");
            return true;
        } catch (Throwable t) {
            if (mode.equals("require")) throw new IllegalStateException("libzsnative missing", t);
            return false;
        }
    }

    /**
     * RosetteFinder.votesAt on the plane at s. Writes {b, c, r, score} per peak (at most 5, strongest first) and returns
     * their count; with maxOnly writes the strongest peak's score (0 without one) and returns 1; -1 when out of memory
     * or when a vote count could pass 16 bits. lines, dirs: from votesPrep.
     */
    static native int votes(double s, double[] rows, int nRows, double[] lines, int[] dirs, int nb, int nc, int nr,
            boolean maxOnly, double[] out);

    /** What votes() needs of each row on every plane, once per sweep: 6 lines and 3 dirs per row. -1 when out of memory. */
    static native int votesPrep(double[] rows, int nRows, double[] lines, int[] dirs);

    /**
     * The sweep rows of one frame (RosetteFinder.rows): p = {cx, cy, fx, fy, rotation[9], n0[3], up0[3], m0[3], on, ob,
     * oc, side, sMid, bLo, bHi, cLo, cHi, maxEdges}. Writes rows from row offset on; returns their count, -1 for a zero
     * ray, -2 when capRows is too small, -3 when out of memory.
     */
    static native int rowsFrame(double[] p, float[] u, float[] v, float[] nx, float[] ny, int count, double[] out,
            int offsetRows, int capRows);

    /**
     * Views with an edge per cell on one cap plane (CylinderAnalyzer.capOffsetMm): q = {p[3], n[3], e1[3], e2[3], rMax,
     * cellMm}; rays {x, y, z, dn} per ray, view v from start[v] to start[v + 1]. Returns 0, or -1 when out of memory.
     */
    static native int capCounts(double[] q, int views, double[] origins, double[] rays, int[] start, int cells, int[] count);

    /**
     * One Levenberg-Marquardt step of PoseRefiner.adjust: normal equations, priors, damping, Schur complement and
     * Cholesky solve. Per point k the blocks start at trackStart[k] (wFrames, wSeq: entries; wVals: 18 per entry).
     * Returns 0 (dx set), 1 (not positive definite) or -1 (out of memory).
     */
    static native int adjustStep(int n, int m, double[] intr, double[] rot, double[] cen, double[] pts, int[] trackStart,
            int[] obsFrame, double[] obsPx, double[] dcs, double[] drs, double[] par, boolean fixPoses, double[] dx,
            double[] vInv, double[] gp, int[] wFrames, int[] wCnt, int[] wSeq, int[] wSeqCnt, double[] wVals);

    /**
     * PoseRefiner.detect on one frame: ip = {GRID_X, GRID_Y, PER_CELL, BORDER}; pairs: BRIEF pairs, 4 per bit. Fills
     * the corners (up to us.length) and returns their count, or -1 (out of memory or too many corners).
     */
    static native int detect(byte[] gray, int width, int height, int[] ip, float minScoreRel, int[] pairs, float[] us,
            float[] vs, long[] desc);

    /** Frames for the native kernels: rotation, translation, fx, fy, cx, cy (16 values), width and height, luminance. */
    record Frames(double[] geo, int[] wh, byte[][] gray, int n) {
        static Frames of(java.util.List<ScanFrame> frames) {
            int n = frames.size();
            double[] geo = new double[16 * n];
            int[] wh = new int[2 * n];
            byte[][] gray = new byte[n][];
            for (int i = 0; i < n; i++) {
                ScanFrame f = frames.get(i);
                System.arraycopy(f.rotation, 0, geo, 16 * i, 9);
                System.arraycopy(f.translation, 0, geo, 16 * i + 9, 3);
                geo[16 * i + 12] = f.fx;
                geo[16 * i + 13] = f.fy;
                geo[16 * i + 14] = f.cx;
                geo[16 * i + 15] = f.cy;
                wh[2 * i] = f.width;
                wh[2 * i + 1] = f.height;
                gray[i] = f.gray;
            }
            return new Frames(geo, wh, gray, n);
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<Integer, double[]> TRIG = new java.util.concurrent.ConcurrentHashMap<>();

    /** Per sample k: cos and sin of 2 pi k / samples and of that plus 1e-3 (as CircleFit.point gets them). */
    static double[] trig(int samples) {
        return TRIG.computeIfAbsent(samples, s -> {
            double[] t = new double[4 * s];
            for (int k = 0; k < s; k++) {
                double th = 2 * Math.PI * k / s;
                t[4 * k] = StrictMath.cos(th);
                t[4 * k + 1] = StrictMath.sin(th);
                t[4 * k + 2] = StrictMath.cos(th + 1e-3);
                t[4 * k + 3] = StrictMath.sin(th + 1e-3);
            }
            return t;
        });
    }

    /** CircleFit.support of nc circles {center, normal, radius}; 0, -1 (memory) or -2 (zero vector). */
    static native int support(double[] geo, int[] wh, byte[][] gray, int n, double[] circles, int nc, double[] trig,
            int samples, double[] out);

    /** CylinderAnalyzer.rimContrast of circle {center, normal, radius}; 0, -1 (memory) or -2 (zero vector). */
    static native int rimContrast(double[] geo, int[] wh, byte[][] gray, int n, double[] circle, double[] trig, double[] out);

    /**
     * CircleFit.refine, the observations of one window; par = {center, normal, radius, window, minStep, preferOutwardM}.
     * Returns their count (frame, sample index and {tu, tv, eu, ev} each), -1 (memory) or -2 (zero vector).
     */
    static native int circleGather(double[] geo, int[] wh, byte[][] gray, int n, double[] par, double[] trig, int samples,
            int[] obsFrame, int[] obsK, double[] obsD);

    /**
     * CircleFit.residuals (mode 0, into out) or the jacobian's weighted normal equations (mode 1, into a and g, at
     * residuals base). Returns 0, -1 (memory) or -2 (zero vector).
     */
    static native int circleSolve(int mode, double[] geo, int n, int[] obsFrame, int[] obsK, double[] obsD, int m,
            double[] trig, double[] p, double[] refN, double[] refB, double[] base, double[] w, double[] out, double[] a,
            double[] g);

    /** EdgeMap.detect over a clamped half-resolution box; fills up to u.length points, returns their count or -1. */
    static native int edges(byte[] gray, int fullW, float threshold, int x0, int y0, int x1, int y1, float[] u, float[] v,
            float[] nx, float[] ny, float[] mag);

    /**
     * ScrewFinder.detect: candidates {u, v, r, coverage} (at most 24) into out; rayTrig: cos, sin of 2 pi k / 72.
     * Returns their count or -1.
     */
    static native int screws(byte[] gray, int width, int height, float[] u, float[] v, float[] nx, float[] ny, float[] mag,
            int count, double[] rayTrig, double[] out);

    /** Math.hypot (fdlibm), for checks of the native code. */
    static native double hypot(double x, double y);
}
