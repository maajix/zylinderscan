package dev.zylinderscan;

/**
 * Scan guide (panorama style): after the lock was tapped, one hint at a time keeps it centred at about
 * 30 cm and at camera height. Pure Java; the activity feeds it the geometry it measured with ARCore.
 * Matrices are OpenGL style: 4x4, column-major, as ARCore's view and projection matrices.
 */
final class ScanGuide {
    /** Camera height above or below the lock along gravity before a hint, at least (m). */
    static final double HEIGHT_TOLERANCE_M = 0.06;
    /**
     * Camera elevation above or below the lock that still measures well (synthetic sweep: fine up to about
     * 29 degrees, fails at 35): the height tolerance is max(HEIGHT_TOLERANCE_M, distance * tan of this). 15 until
     * b13: a tester held 4 to 9 cm above the lock at 27 cm and got "tiefer" on 9 of 60 frames for nothing.
     */
    static final double MAX_ELEVATION_DEG = 22;
    /** Camera tilt up or down that counts as too high or too low (degrees), if PITCH_RULE_ENABLED. */
    static final double MAX_PITCH_DEG = 25;
    /**
     * Whether a steep tilt alone gives "tiefer"/"höher" (without a height amount). Off: with the lock centred
     * the tilt equals the elevation, which the height tolerance already covers.
     */
    // On since b13: an assumed or size-estimated lock gave no height hint, and real scans were taken from 25 to 37
    // degrees above the lock (the synthetic limit is about 29).
    static final boolean PITCH_RULE_ENABLED = true;
    /** Height hints name the way to go, rounded to this step (cm). */
    static final int HEIGHT_STEP_CM = 5;
    /**
     * Distance window without a hint. Synthetic 1920 px sweeps with pose noise (4 seeds each, max error): 0.22-0.32 m
     * 0.60 mm, 0.34-0.42 m 0.76 mm, 0.17-0.23 m 1.23 mm and no value twice. 0.25-0.35 until b13 gave a tester 10 of 60
     * frames "näher"/"weiter weg" between 0.23 and 0.36 m.
     */
    static final double MIN_DISTANCE_M = 0.23;
    static final double MAX_DISTANCE_M = 0.40;
    static final double TARGET_DISTANCE_M = 0.30;
    /** The lock has to stay inside this middle part of the frame, per axis (0.5 = middle 50 %). */
    static final double CENTER_FRACTION = 0.5;
    /** A hint stays at least this long, so the pill does not flicker. */
    static final long MIN_HINT_MS = 600;
    /** Fallback anchor without any measured depth: this far along the tap ray. */
    static final double ASSUMED_DISTANCE_M = 0.30;
    /** Without a measured hit the tap ray is tried again each frame this long before the fallback (ms). */
    // Triangulating the tapped lock needs a few centimetres of hand movement.
    static final long LOCK_WAIT_MS = 6000;
    /** Depth samples along the tap ray: a sample this far (plus the step) behind the surface is occluded (m). */
    static final double DEPTH_CROSSING_M = 0.03;
    /** Step between the depth samples along the tap ray (m). */
    static final double DEPTH_STEP_M = 0.01;
    /** Point cloud points within this angle around the tap ray count for its depth. */
    static final double CLOUD_RAY_DEG = 2;
    static final int CLOUD_MIN_POINTS = 3;
    /** Anchor candidates outside this range are rejected (m). */
    static final double MIN_ANCHOR_M = 0.08;
    static final double MAX_ANCHOR_M = 1.5;

    /**
     * SEARCH: tapped, waiting for a measured point on the tap ray (pill only, not from evaluate). GO_LEFT, GO_RIGHT:
     * recording, swing on to that side.
     */
    enum Hint { TAP, SEARCH, UPRIGHT, CENTER, LOWER, HIGHER, CLOSER, FARTHER, TOO_FAST, GO_LEFT, GO_RIGHT, MORE_FRAMES, OK }

    /** Where the lock is, seen from the middle of the picture: the way to turn the phone. */
    enum Side { LEFT, RIGHT, UP, DOWN }

    /**
     * Whether the phone is held sideways (landscape). cameraX/cameraY: the image's right and up directions
     * (ARCore Camera.getPose(), in sensor readout order); up: world up. Held upright (portrait, also upside down)
     * the image's long side, its x axis, runs along gravity. Since 0.2-b19 the app records only upright: of 8 real
     * scans of one door, the 4 held upright all measured (left 34.69-35.57 mm), of the 4 held sideways one failed
     * and one stayed uncertain.
     */
    /**
     * The rotation (degrees, clockwise on screen) that sets text upright for someone holding the phone sideways;
     * the screen itself stays portrait (sensorPortrait). displayX: the screen's right direction (ARCore
     * Camera.getDisplayOrientedPose()); up: world up. Turned counter-clockwise, the screen's right points up: +90.
     */
    static int readingTurn(double[] displayX, double[] up) {
        return dot(displayX, up) >= 0 ? 90 : -90;
    }

    static boolean sideways(double[] cameraX, double[] cameraY, double[] up) {
        double x = cameraX[0] * up[0] + cameraX[1] * up[1] + cameraX[2] * up[2];
        double y = cameraY[0] * up[0] + cameraY[1] * up[1] + cameraY[2] * up[2];
        return Math.abs(y) > Math.abs(x);
    }

    /** The side by the larger screen offset; behind the camera the direction is reversed. */
    static Side side(boolean inFront, double ndcX, double ndcY) {
        double x = inFront ? ndcX : -ndcX, y = inFront ? ndcY : -ndcY;
        if (Math.abs(x) >= Math.abs(y)) return x < 0 ? Side.LEFT : Side.RIGHT;
        return y > 0 ? Side.UP : Side.DOWN;
    }

    /**
     * One measurement. ndcX/ndcY: the lock on screen, -1..1 each (x right, y up); inFront: not behind the
     * camera. heightM: camera minus lock along gravity (positive = camera too high). pitchDeg: optical axis
     * above (positive) or below the horizon. distanceKnown: false for the assumed fallback anchor.
     */
    record Input(boolean anchored, boolean inFront, double ndcX, double ndcY, double heightM, double distanceM,
            boolean distanceKnown, double pitchDeg, boolean recording, boolean tooFast, boolean needMoreFrames,
            int sweepNext, boolean sideways) {
        /** Held upright (see ScanGuide.sideways). */
        Input(boolean anchored, boolean inFront, double ndcX, double ndcY, double heightM, double distanceM,
                boolean distanceKnown, double pitchDeg, boolean recording, boolean tooFast, boolean needMoreFrames,
                int sweepNext) {
            this(anchored, inFront, ndcX, ndcY, heightM, distanceM, distanceKnown, pitchDeg, recording, tooFast,
                    needMoreFrames, sweepNext, false);
        }

        /** sweepNext 0: no side left to swing to. */
        Input(boolean anchored, boolean inFront, double ndcX, double ndcY, double heightM, double distanceM,
                boolean distanceKnown, double pitchDeg, boolean recording, boolean tooFast, boolean needMoreFrames) {
            this(anchored, inFront, ndcX, ndcY, heightM, distanceM, distanceKnown, pitchDeg, recording, tooFast,
                    needMoreFrames, 0);
        }

        static Input unanchored() {
            return new Input(false, false, 0, 0, 0, Double.NaN, false, 0, false, false, false);
        }
    }

    private Hint shown;
    private long shownSince;
    private int shownCm;

    /** The hint for this moment, without hysteresis. Exactly one, in this order. */
    static Hint evaluate(Input in) {
        if (!in.anchored()) return Hint.TAP;
        if (in.sideways()) return Hint.UPRIGHT;
        if (!in.inFront() || Math.abs(in.ndcX()) > CENTER_FRACTION || Math.abs(in.ndcY()) > CENTER_FRACTION) {
            return Hint.CENTER;
        }
        // An assumed lock has no reliable height (nor distance): only centring.
        double tolerance = heightTolerance(in);
        if (in.distanceKnown() && in.heightM() > tolerance) return Hint.LOWER;
        if (in.distanceKnown() && in.heightM() < -tolerance) return Hint.HIGHER;
        // Looking down at the lock means the camera is above it (and the other way round).
        if (PITCH_RULE_ENABLED && in.pitchDeg() < -MAX_PITCH_DEG) return Hint.LOWER;
        if (PITCH_RULE_ENABLED && in.pitchDeg() > MAX_PITCH_DEG) return Hint.HIGHER;
        if (in.distanceKnown()) {
            if (in.distanceM() > MAX_DISTANCE_M) return Hint.CLOSER;
            if (in.distanceM() < MIN_DISTANCE_M) return Hint.FARTHER;
        }
        if (in.recording() && in.tooFast()) return Hint.TOO_FAST;
        if (in.recording() && in.sweepNext() < 0) return Hint.GO_LEFT;
        if (in.recording() && in.sweepNext() > 0) return Hint.GO_RIGHT;
        if (in.recording() && in.needMoreFrames()) return Hint.MORE_FRAMES;
        return Hint.OK;
    }

    /**
     * The hint to show: a new one replaces the shown one only after MIN_HINT_MS. Setting or losing the
     * anchor (to or from TAP) switches at once.
     */
    Hint update(Input in, long nowMs) {
        Hint next = evaluate(in);
        if (shown == null || next == Hint.TAP || shown == Hint.TAP
                || (next != shown && nowMs - shownSince >= MIN_HINT_MS)) {
            if (next != shown) {
                shown = next;
                shownSince = nowMs;
                shownCm = 0;
            }
        }
        if (shown == Hint.LOWER || shown == Hint.HIGHER) {
            // The way to go in the shown direction. Within the tolerance it is the tilt rule (no amount),
            // unless the hint is only held for MIN_HINT_MS: then the shown amount stays.
            double toGo = shown == Hint.LOWER ? in.heightM() : -in.heightM();
            if (toGo > heightTolerance(in)) shownCm = stepCm(toGo * 100, shownCm);
            else if (next == shown) shownCm = 0;
        }
        return shown;
    }

    /** Height the camera may be off the lock: max(HEIGHT_TOLERANCE_M, distance * tan(MAX_ELEVATION_DEG)). */
    static double heightTolerance(Input in) {
        double d = in.distanceM();
        if (Double.isNaN(d)) return HEIGHT_TOLERANCE_M;
        return Math.max(HEIGHT_TOLERANCE_M, d * Math.tan(Math.toRadians(MAX_ELEVATION_DEG)));
    }

    /** For LOWER and HIGHER: the height to go (to the lock's height) in cm (a multiple of HEIGHT_STEP_CM), 0 for the tilt rule. */
    int heightCm() {
        return shown == Hint.LOWER || shown == Hint.HIGHER ? shownCm : 0;
    }

    void reset() {
        shown = null;
        shownCm = 0;
    }

    /**
     * cm rounded to HEIGHT_STEP_CM, at least one step. Hysteresis: the shown value stays until cm is more
     * than half a step plus 1 cm away from it, so "10" and "15" do not alternate at 12.5 cm.
     */
    static int stepCm(double cm, int previous) {
        if (previous > 0 && Math.abs(cm - previous) <= HEIGHT_STEP_CM * 0.5 + 1) return previous;
        return Math.max(HEIGHT_STEP_CM, (int) Math.round(cm / HEIGHT_STEP_CM) * HEIGHT_STEP_CM);
    }

    /**
     * Waiting for a measured lock point on the tap ray (fixed in world coordinates): one try per frame,
     * after LOCK_WAIT_MS the assumed point ASSUMED_DISTANCE_M along the ray.
     */
    static final class LockSearch {
        final double[] ray;
        final long startMs;
        private int tries;

        /** ray: {origin, unit direction} from ray(), origin at the camera. */
        LockSearch(double[] ray, long startMs) {
            this.ray = ray.clone();
            this.startMs = startMs;
        }

        /** The lock point, how it was found, the wait and the number of tries; measured false for the fallback. */
        record Lock(double[] point, String method, long waitMs, int tries, boolean measured) {}

        /**
         * One try: distance along the ray a measurement found (NaN: none). A distance outside
         * MIN_ANCHOR_M..MAX_ANCHOR_M does not count. Null: keep waiting.
         */
        Lock next(double distance, String method, long nowMs) {
            tries++;
            long waited = Math.max(0, nowMs - startMs);
            if (!Double.isNaN(distance) && distance >= MIN_ANCHOR_M && distance <= MAX_ANCHOR_M) {
                return new Lock(along(ray, distance), method, waited, tries, true);
            }
            if (waited >= LOCK_WAIT_MS) return new Lock(along(ray, ASSUMED_DISTANCE_M), "assumed", waited, tries, false);
            return null;
        }

        int tries() {
            return tries;
        }
    }

    /**
     * Distance along the ray of a hit point that lies on it: at most CLOUD_RAY_DEG (and 1 cm) off the ray;
     * NaN otherwise.
     */
    static double alongRay(double[] ray, double[] point) {
        double[] d = {point[0] - ray[0], point[1] - ray[1], point[2] - ray[2]};
        double t = d[0] * ray[3] + d[1] * ray[4] + d[2] * ray[5];
        if (t <= 0) return Double.NaN;
        double off = Math.sqrt(Math.max(0, dot(d, d) - t * t));
        return off <= Math.max(0.01, t * Math.tan(Math.toRadians(CLOUD_RAY_DEG))) ? t : Double.NaN;
    }

    /**
     * The first surface along the ray from depth samples: t[i] distance along the ray, gap[i] measured depth
     * minus the sample's own depth (NaN: no depth there), both along the optical axis. The surface is where
     * gap turns from positive to at most 0, unless the sample lies more than DEPTH_CROSSING_M plus one
     * DEPTH_STEP_M behind it (an occluder in front, not the surface; also after a gap without depth).
     * Linear interpolation between the two samples; NaN without such a crossing.
     */
    static double surfaceAlong(double[] t, double[] gap, int n) {
        double prevT = Double.NaN, prevGap = Double.NaN;
        for (int i = 0; i < n; i++) {
            if (Double.isNaN(gap[i])) continue;
            if (gap[i] <= 0 && !Double.isNaN(prevGap) && prevGap > 0 && gap[i] >= -(DEPTH_CROSSING_M + DEPTH_STEP_M)) {
                return prevT + (t[i] - prevT) * prevGap / (prevGap - gap[i]);
            }
            prevT = t[i];
            prevGap = gap[i];
        }
        return Double.NaN;
    }

    /** Pitch of a viewing direction against the plane normal to up (degrees, positive = up). */
    static double pitchDeg(double[] forward, double[] up) {
        double f = norm(forward), u = norm(up);
        double sin = dot(forward, up) / (f * u);
        return Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, sin))));
    }

    /** (camera - lock) along up, in the units of the positions. */
    static double height(double[] camera, double[] lock, double[] up) {
        return dot(sub(camera, lock), up) / norm(up);
    }

    static double distance(double[] a, double[] b) {
        return norm(sub(a, b));
    }

    /** viewProjection = projection * view. Returns {ndcX, ndcY, w}; w <= 0 means behind the camera. */
    static double[] project(double[] viewProjection, double[] point) {
        double[] clip = transform(viewProjection, point[0], point[1], point[2], 1);
        double w = clip[3];
        if (Math.abs(w) < 1e-12) return new double[]{0, 0, w};
        return new double[]{clip[0] / w, clip[1] / w, w};
    }

    /** The ray through a screen point: {originX, originY, originZ, dirX, dirY, dirZ}, direction unit length. */
    static double[] ray(double[] inverseViewProjection, double ndcX, double ndcY) {
        double[] near = transform(inverseViewProjection, ndcX, ndcY, -1, 1);
        double[] far = transform(inverseViewProjection, ndcX, ndcY, 1, 1);
        double[] a = {near[0] / near[3], near[1] / near[3], near[2] / near[3]};
        double[] b = {far[0] / far[3], far[1] / far[3], far[2] / far[3]};
        double[] d = sub(b, a);
        double n = norm(d);
        return new double[]{a[0], a[1], a[2], d[0] / n, d[1] / n, d[2] / n};
    }

    /** Point at distance t along a ray from ray(). */
    /**
     * Distance along the tap ray to a screw head of screwMm diameter that shows radiusPx in a frame of focal length
     * fxPx; cosine: between the ray and the optical axis. NaN outside MIN_ANCHOR_M..MAX_ANCHOR_M. The snapped head
     * gives the distance at once (real scan: 0.191 m against 0.180 m solved from two screws), where triangulating
     * the tap patch on a plain door found no match in 183 tries.
     *
     * levelCosine: cosine of the ray's angle to the horizontal. The faceplate is upright, so seen from above or
     * below the head is an ellipse, its height shortened by that cosine, and the snapped circle lies between width
     * and height. Two real taps against the head triangulated over the scan: 36 deg down snapped 26.5 px for a
     * 28.6 px wide head, the lock 8 % too far (the ring slid off the screw at once); 16 deg down 1.5 % too far.
     * Scaled by (1 + levelCosine) / 2: -2.3 % and -0.4 %.
     */
    static double screwDistance(double fxPx, double radiusPx, double screwMm, double cosine, double levelCosine) {
        if (!(radiusPx > 0) || !(screwMm > 0) || !(cosine > 0.5) || !(levelCosine > 0.5)) return Double.NaN;
        double d = fxPx * screwMm / 2000 / radiusPx / cosine * (1 + Math.min(1, levelCosine)) / 2;
        return d >= MIN_ANCHOR_M && d <= MAX_ANCHOR_M ? d : Double.NaN;
    }

    static double[] along(double[] ray, double t) {
        return new double[]{ray[0] + ray[3] * t, ray[1] + ray[4] * t, ray[2] + ray[5] * t};
    }

    /**
     * Median distance along the ray of the cloud points (x, y, z, confidence per point) within
     * CLOUD_RAY_DEG of it, from origin (the camera); NaN with fewer than CLOUD_MIN_POINTS such points.
     */
    static double cloudDepth(float[] points, int count, double[] origin, double[] direction) {
        double cos = Math.cos(Math.toRadians(CLOUD_RAY_DEG));
        double dn = norm(direction);
        double[] depths = new double[count];
        int m = 0;
        for (int i = 0; i < count; i++) {
            double x = points[4 * i] - origin[0], y = points[4 * i + 1] - origin[1], z = points[4 * i + 2] - origin[2];
            double along = (x * direction[0] + y * direction[1] + z * direction[2]) / dn;
            double length = Math.sqrt(x * x + y * y + z * z);
            if (along <= 0 || along < cos * length) continue;
            if (along < MIN_ANCHOR_M || along > MAX_ANCHOR_M) continue;
            depths[m++] = along;
        }
        if (m < CLOUD_MIN_POINTS) return Double.NaN;
        java.util.Arrays.sort(depths, 0, m);
        return m % 2 == 1 ? depths[m / 2] : (depths[m / 2 - 1] + depths[m / 2]) / 2;
    }

    static double[] multiply(double[] a, double[] b) {
        double[] r = new double[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                double s = 0;
                for (int k = 0; k < 4; k++) s += a[k * 4 + row] * b[c * 4 + k];
                r[c * 4 + row] = s;
            }
        }
        return r;
    }

    /** Inverse of a 4x4 matrix (Gauss-Jordan with partial pivoting); null if singular. */
    static double[] invert(double[] m) {
        double[][] a = new double[4][8];
        for (int row = 0; row < 4; row++) {
            for (int c = 0; c < 4; c++) a[row][c] = m[c * 4 + row];
            a[row][4 + row] = 1;
        }
        for (int c = 0; c < 4; c++) {
            int pivot = c;
            for (int row = c + 1; row < 4; row++) if (Math.abs(a[row][c]) > Math.abs(a[pivot][c])) pivot = row;
            if (Math.abs(a[pivot][c]) < 1e-12) return null;
            double[] t = a[c];
            a[c] = a[pivot];
            a[pivot] = t;
            double p = a[c][c];
            for (int k = 0; k < 8; k++) a[c][k] /= p;
            for (int row = 0; row < 4; row++) {
                if (row == c) continue;
                double f = a[row][c];
                if (f != 0) for (int k = 0; k < 8; k++) a[row][k] -= f * a[c][k];
            }
        }
        double[] r = new double[16];
        for (int row = 0; row < 4; row++) for (int c = 0; c < 4; c++) r[c * 4 + row] = a[row][4 + c];
        return r;
    }

    static double[] toDouble(float[] values) {
        double[] r = new double[values.length];
        for (int i = 0; i < values.length; i++) r[i] = values[i];
        return r;
    }

    private static double[] transform(double[] m, double x, double y, double z, double w) {
        return new double[]{
                m[0] * x + m[4] * y + m[8] * z + m[12] * w,
                m[1] * x + m[5] * y + m[9] * z + m[13] * w,
                m[2] * x + m[6] * y + m[10] * z + m[14] * w,
                m[3] * x + m[7] * y + m[11] * z + m[15] * w};
    }

    private static double[] sub(double[] a, double[] b) {
        return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double norm(double[] a) {
        return Math.sqrt(dot(a, a));
    }
}
