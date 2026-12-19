package dev.zylinderscan;

import dev.zylinderscan.ScanGuide.Hint;
import dev.zylinderscan.ScanGuide.Input;

/**
 * Plain-Java checks of the scan guide: hint order, 0.6 s hold, height in cm, the lock search with its
 * timeout, the depth crossing along the tap ray, and the camera geometry.
 */
public final class ScanGuideTest {
    public static void main(String[] args) {
        hints();
        hold();
        heightSteps();
        lockSearch();
        depthCrossing();
        sides();
        geometry();
        swing();
        screwDistance();
        System.out.println("Scan guide checks passed.");
    }

    /** While recording the side to swing to comes after the corrections and before the frame count. */
    private static void swing() {
        Input left = new Input(true, true, 0, 0, 0, 0.30, true, 0, true, false, true, -1);
        expect(Hint.GO_LEFT, ScanGuide.evaluate(left), "left next");
        expect(Hint.GO_RIGHT, ScanGuide.evaluate(new Input(true, true, 0, 0, 0, 0.30, true, 0, true, false, false, 1)),
                "right next");
        expect(Hint.TOO_FAST, ScanGuide.evaluate(new Input(true, true, 0, 0, 0, 0.30, true, 0, true, true, false, 1)),
                "too fast first");
        expect(Hint.LOWER, ScanGuide.evaluate(new Input(true, true, 0, 0, 0, Double.NaN, false, -30, true, false, false, -1)),
                "30 deg from above, estimated lock: lower");
        expect(Hint.CENTER, ScanGuide.evaluate(new Input(true, true, 0.8, 0, 0, 0.30, true, 0, true, false, false, -1)),
                "centre first");
        expect(Hint.MORE_FRAMES, ScanGuide.evaluate(new Input(true, true, 0, 0, 0, 0.30, true, 0, true, false, true, 0)),
                "both sides done, frames missing");
        expect(Hint.OK, ScanGuide.evaluate(new Input(true, true, 0, 0, 0, 0.30, true, 0, false, false, false, -1)),
                "aiming ignores the swing");
        expect(Hint.UPRIGHT, ScanGuide.evaluate(new Input(true, true, 0.8, 0, 0, 0.30, true, 0, true, false, false, -1, true)),
                "sideways before everything but the tap");
        double[] up = {0, 1, 0};
        if (ScanGuide.sideways(new double[]{0, 1, 0}, new double[]{-1, 0, 0}, up)
                || ScanGuide.sideways(new double[]{0, -0.8, 0.6}, new double[]{0.9, 0, 0.44}, up)
                || !ScanGuide.sideways(new double[]{1, 0, 0}, new double[]{0, 1, 0}, up)
                || !ScanGuide.sideways(new double[]{0.6, -0.5, 0.62}, new double[]{0.5, 0.8, 0.33}, up)) {
            throw new AssertionError("upright: image x along gravity; sideways: image y along gravity");
        }
        if (ScanGuide.readingTurn(new double[]{0, 1, 0}, up) != 90
                || ScanGuide.readingTurn(new double[]{0.1, -0.99, 0.05}, up) != -90) {
            throw new AssertionError("reading turn: screen right pointing up turns the card clockwise");
        }
    }

    /** Distance from the snapped head: the real demo tap (r 30.7 px, fx 1316, 9.2 mm) gives 0.197 m. */
    private static void screwDistance() {
        near(0.1972, ScanGuide.screwDistance(1316, 30.7, 9.2, 1, 1), 5e-4, "demo tap");
        near(0.1972 / 0.9, ScanGuide.screwDistance(1316, 30.7, 9.2, 0.9, 1), 5e-4, "off-axis tap");
        // Landscape tap 36 deg from above: head 28.6 px wide, snapped 26.49 px; triangulated 0.2304 m (ARCore scale).
        near(0.2250, ScanGuide.screwDistance(1432.13, 26.49, 9.2, 1, Math.cos(Math.toRadians(35.9))), 5e-4, "from above");
        // Portrait tap 16 deg from above: snapped 30.0 px, triangulated 0.2163 m.
        near(0.2155, ScanGuide.screwDistance(1429.67, 30.006, 9.2, 0.9995, Math.cos(Math.toRadians(15.7))), 1e-3, "slightly above");
        check(Double.isNaN(ScanGuide.screwDistance(1316, 3, 9.2, 1, 1)), "2 m is out of range");
        check(Double.isNaN(ScanGuide.screwDistance(1316, 0, 9.2, 1, 1)), "no radius");
    }

    /** Lock centred at 30 cm, camera level and at lock height; recording, nothing else wrong. */
    private static Input good() {
        return new Input(true, true, 0, 0, 0, 0.30, true, 0, true, false, false);
    }

    private static Input with(Input b, Double x, Double y, Double h, Double d, Boolean known, Double pitch,
            Boolean recording, Boolean fast, Boolean more, Boolean front) {
        return new Input(true, front != null ? front : b.inFront(), x != null ? x : b.ndcX(), y != null ? y : b.ndcY(),
                h != null ? h : b.heightM(), d != null ? d : b.distanceM(), known != null ? known : b.distanceKnown(),
                pitch != null ? pitch : b.pitchDeg(), recording != null ? recording : b.recording(),
                fast != null ? fast : b.tooFast(), more != null ? more : b.needMoreFrames());
    }

    private static void hints() {
        Input g = good();
        expect(Hint.TAP, ScanGuide.evaluate(Input.unanchored()), "no anchor");
        expect(Hint.OK, ScanGuide.evaluate(g), "all fine");
        expect(Hint.CENTER, ScanGuide.evaluate(with(g, -0.6, null, null, null, null, null, null, null, null, null)), "left");
        expect(Hint.CENTER, ScanGuide.evaluate(with(g, null, 0.51, null, null, null, null, null, null, null, null)), "top");
        expect(Hint.OK, ScanGuide.evaluate(with(g, 0.49, -0.49, null, null, null, null, null, null, null, null)), "inside");
        expect(Hint.CENTER, ScanGuide.evaluate(with(g, null, null, null, null, null, null, null, null, null, false)), "behind");
        // The lock leaving the frame wins over everything else.
        expect(Hint.CENTER, ScanGuide.evaluate(with(g, 0.8, null, 0.10, 0.6, null, -30.0, null, true, null, null)), "order");
        // At 30 cm the tolerance is 30 cm * tan(22 deg) = 12.1 cm.
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.13, null, null, null, null, null, null, null)), "high");
        expect(Hint.HIGHER, ScanGuide.evaluate(with(g, null, null, -0.15, null, null, null, null, null, null, null)), "low");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, 0.11, null, null, null, null, null, null, null)), "11 cm ok");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, -0.11, null, null, null, null, null, null, null)), "-11 cm ok");
        // The b13 test scan: 9 cm above at 27 cm, looking 17 degrees down: no hint.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, 0.09, 0.27, null, -17.0, null, null, null, null)), "tester");
        // Close up the tolerance does not drop under HEIGHT_TOLERANCE_M.
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.065, 0.10, null, null, null, null, null, null)), "6 cm floor");
        // Assumed lock: no height hint (its height is a guess), centring still applies.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, 0.20, Double.NaN, false, null, null, null, null, null)), "fallback high");
        expect(Hint.CENTER, ScanGuide.evaluate(with(g, 0.8, null, 0.20, Double.NaN, false, null, null, null, null, null)), "fallback centre");
        // Looking down 27 degrees, height itself inside the tolerance.
        Hint tilt = ScanGuide.PITCH_RULE_ENABLED ? Hint.LOWER : Hint.OK;
        expect(tilt, ScanGuide.evaluate(with(g, null, null, 0.03, null, null, -27.0, null, null, null, null)), "pitch down");
        expect(ScanGuide.PITCH_RULE_ENABLED ? Hint.HIGHER : Hint.OK,
                ScanGuide.evaluate(with(g, null, null, null, null, null, 26.0, null, null, null, null)), "pitch up");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, null, null, -24.9, null, null, null, null)), "pitch ok");
        // Height before distance.
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.20, 0.45, null, null, null, null, null, null)), "h first");
        expect(Hint.CLOSER, ScanGuide.evaluate(with(g, null, null, null, 0.42, null, null, null, null, null, null)), "far");
        expect(Hint.FARTHER, ScanGuide.evaluate(with(g, null, null, null, 0.20, null, null, null, null, null, null)), "near");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.39, null, null, null, null, null, null)), "39 cm");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.24, null, null, null, null, null, null)), "24 cm");
        // Fallback anchor: the distance is only assumed, so closer/farther never appear.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.42, false, null, null, null, null, null)), "fallback far");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.10, false, null, null, null, null, null)), "fallback near");
        expect(Hint.TOO_FAST, ScanGuide.evaluate(with(g, null, null, null, null, null, null, null, true, true, null)), "fast");
        expect(Hint.MORE_FRAMES, ScanGuide.evaluate(with(g, null, null, null, null, null, null, null, null, true, null)), "more");
        expect(Hint.CLOSER, ScanGuide.evaluate(with(g, null, null, null, 0.5, null, null, null, true, null, null)), "geometry first");
        // Before the recording, sweep hints do not apply.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, null, null, null, false, true, true, null)), "aiming");
    }

    /** "Noch 15 cm tiefer": the height to go in 5 cm steps, with a band so the number does not flicker. */
    private static void heightSteps() {
        if (ScanGuide.stepCm(4.1, 0) != 5) throw new AssertionError("at least one step");
        if (ScanGuide.stepCm(12.4, 0) != 10) throw new AssertionError("12.4 -> 10");
        if (ScanGuide.stepCm(12.6, 0) != 15) throw new AssertionError("12.6 -> 15");
        if (ScanGuide.stepCm(23.8, 0) != 25) throw new AssertionError("23.8 -> 25");
        // Hysteresis: 15 stays down to 11.5 and up to 18.5.
        if (ScanGuide.stepCm(11.6, 15) != 15) throw new AssertionError("15 held at 11.6");
        if (ScanGuide.stepCm(11.4, 15) != 10) throw new AssertionError("15 -> 10 at 11.4");
        if (ScanGuide.stepCm(18.4, 15) != 15) throw new AssertionError("15 held at 18.4");
        if (ScanGuide.stepCm(18.6, 15) != 20) throw new AssertionError("15 -> 20 at 18.6");

        ScanGuide guide = new ScanGuide();
        Input g = good();
        // An earlier real scan: camera 12-24 cm above the lock (tolerance at 30 cm: 12.1 cm).
        expect(Hint.LOWER, guide.update(with(g, null, null, 0.238, null, null, null, null, null, null, null), 0), "high");
        cm(25, guide, "23.8 cm");
        guide.update(with(g, null, null, 0.146, null, null, null, null, null, null, null), 100);
        cm(15, guide, "14.6 cm");
        guide.update(with(g, null, null, 0.135, null, null, null, null, null, null, null), 200);
        cm(15, guide, "13.5 cm held");
        guide.update(with(g, null, null, 0.112, null, null, null, null, null, null, null), 300);
        cm(15, guide, "inside the tolerance during the hold: amount held");
        // Overshoot during the 0.6 s hold: LOWER stays, its amount does not turn into the wrong direction.
        expect(Hint.LOWER, guide.update(with(g, null, null, -0.06, null, null, null, null, null, null, null), 400), "held");
        cm(15, guide, "held amount");
        expect(Hint.HIGHER, guide.update(with(g, null, null, -0.16, null, null, null, null, null, null, null), 1000), "higher");
        cm(15, guide, "16 cm up: Noch 15 cm höher");
        // At 30 cm: +11 cm fits, +13 cm gives "Noch 15 cm tiefer".
        ScanGuide fresh = new ScanGuide();
        expect(Hint.OK, fresh.update(with(g, null, null, 0.11, null, null, null, null, null, null, null), 0), "+11 ok");
        fresh.reset();
        expect(Hint.LOWER, fresh.update(with(g, null, null, 0.13, null, null, null, null, null, null, null), 0), "+13");
        cm(15, fresh, "+13 cm: Noch 15 cm tiefer");
        // Height inside the tolerance and only the tilt rule left: no amount ("Etwas tiefer").
        if (ScanGuide.PITCH_RULE_ENABLED) {
            ScanGuide tilt = new ScanGuide();
            tilt.update(with(g, null, null, 0.14, null, null, -30.0, null, null, null, null), 0);
            cm(15, tilt, "height first");
            expect(Hint.LOWER, tilt.update(with(g, null, null, 0.02, null, null, -30.0, null, null, null, null), 100), "tilt");
            cm(0, tilt, "tilt has no amount");
        }
        expect(Hint.OK, guide.update(g, 1700), "ok");
        cm(0, guide, "no amount when ok");
    }

    private static void cm(int expected, ScanGuide guide, String what) {
        if (guide.heightCm() != expected) throw new AssertionError(what + ": expected " + expected + " cm, got " + guide.heightCm());
    }

    /** Tapped without a measured hit: wait, try each frame, take the first measured point, else assume. */
    private static void lockSearch() {
        double[] ray = {0, 0, 0, 0, 0, -1};
        ScanGuide.LockSearch search = new ScanGuide.LockSearch(ray, 1000);
        if (search.next(Double.NaN, null, 1000) != null) throw new AssertionError("no hit: waits");
        if (search.next(0.05, "depth_image", 1500) != null) throw new AssertionError("too close does not count");
        if (search.next(2.0, "feature_point", 2000) != null) throw new AssertionError("too far does not count");
        ScanGuide.LockSearch.Lock lock = search.next(0.27, "depth_image", 2033);
        if (lock == null || !lock.measured()) throw new AssertionError("measured hit ends the wait");
        if (!"depth_image".equals(lock.method()) || lock.tries() != 4 || lock.waitMs() != 1033) {
            throw new AssertionError("lock record: " + lock);
        }
        near(-0.27, lock.point()[2], 1e-12, "point on the tap ray");

        // Timeout: nothing measured for LOCK_WAIT_MS -> assumed 30 cm along the ray, not earlier.
        ScanGuide.LockSearch none = new ScanGuide.LockSearch(new double[]{1, 2, 3, 1, 0, 0}, 0);
        for (long t = 0; t < ScanGuide.LOCK_WAIT_MS; t += 33) {
            if (none.next(Double.NaN, null, t) != null) throw new AssertionError("gave up early at " + t);
        }
        ScanGuide.LockSearch.Lock assumed = none.next(Double.NaN, null, ScanGuide.LOCK_WAIT_MS);
        if (assumed == null || assumed.measured() || !"assumed".equals(assumed.method())) {
            throw new AssertionError("timeout: " + assumed);
        }
        near(1 + ScanGuide.ASSUMED_DISTANCE_M, assumed.point()[0], 1e-12, "assumed distance");
        if (assumed.waitMs() != ScanGuide.LOCK_WAIT_MS || assumed.tries() != none.tries()) {
            throw new AssertionError("timeout record: " + assumed);
        }
        // A hit in the very frame of the timeout still wins.
        ScanGuide.LockSearch late = new ScanGuide.LockSearch(ray, 0);
        ScanGuide.LockSearch.Lock last = late.next(0.31, "plane", ScanGuide.LOCK_WAIT_MS + 50);
        if (last == null || !last.measured()) throw new AssertionError("late hit");
    }

    /** The surface along the tap ray from depth samples, and hit points that lie on the ray. */
    private static void depthCrossing() {
        int n = 0;
        double[] t = new double[200], gap = new double[200];
        // Door surface at 0.274 m along the ray, depth noise free.
        for (double s = ScanGuide.MIN_ANCHOR_M; s <= ScanGuide.MAX_ANCHOR_M; s += ScanGuide.DEPTH_STEP_M) {
            t[n] = s;
            gap[n++] = 0.274 - s;
        }
        near(0.274, ScanGuide.surfaceAlong(t, gap, n), 1e-9, "crossing");
        // Seen from the side: the samples project onto other pixels, the gap changes faster; still found.
        for (int i = 0; i < n; i++) gap[i] = 1.6 * (0.274 - t[i]);
        near(0.274, ScanGuide.surfaceAlong(t, gap, n), 1e-9, "oblique");
        // A handle in front of the ray hides samples 0.15-0.20 m (they are 6+ cm behind it): no crossing
        // there; the door behind still counts. Missing depth (NaN) is skipped.
        for (int i = 0; i < n; i++) {
            gap[i] = t[i] >= 0.15 && t[i] < 0.20 ? 0.09 - t[i] : 0.274 - t[i];
            if (t[i] > 0.10 && t[i] < 0.12) gap[i] = Double.NaN;
        }
        near(0.274, ScanGuide.surfaceAlong(t, gap, n), 1e-9, "occluder skipped");
        // A long run without depth before an occluder does not widen the tolerance: no crossing at the
        // occluder (12 cm in front of the samples), the door counts.
        for (int i = 0; i < n; i++) {
            gap[i] = t[i] >= 0.20 && t[i] < 0.24 ? 0.08 - t[i] : 0.274 - t[i];
            if (t[i] > 0.10 && t[i] < 0.20) gap[i] = Double.NaN;
        }
        near(0.274, ScanGuide.surfaceAlong(t, gap, n), 1e-9, "no widening after a hole");
        for (int i = 0; i < n; i++) gap[i] = Double.NaN;
        if (!Double.isNaN(ScanGuide.surfaceAlong(t, gap, n))) throw new AssertionError("no depth: no surface");

        double[] ray = {0, 0, 0, 0, 0, -1};
        near(0.30, ScanGuide.alongRay(ray, new double[]{0.004, 0, -0.30}), 1e-12, "on the ray");
        if (!Double.isNaN(ScanGuide.alongRay(ray, new double[]{0.03, 0, -0.30}))) throw new AssertionError("3 cm off");
        if (!Double.isNaN(ScanGuide.alongRay(ray, new double[]{0, 0, 0.30}))) throw new AssertionError("behind");
    }

    private static void sides() {
        if (ScanGuide.side(true, -0.8, 0.1) != ScanGuide.Side.LEFT) throw new AssertionError("left");
        if (ScanGuide.side(true, 0.6, -0.2) != ScanGuide.Side.RIGHT) throw new AssertionError("right");
        if (ScanGuide.side(true, 0.1, 0.7) != ScanGuide.Side.UP) throw new AssertionError("up");
        if (ScanGuide.side(true, 0.1, -0.7) != ScanGuide.Side.DOWN) throw new AssertionError("down");
        if (ScanGuide.side(false, -0.8, 0.1) != ScanGuide.Side.RIGHT) throw new AssertionError("behind");
    }

    private static void hold() {
        ScanGuide guide = new ScanGuide();
        Input g = good();
        Input high = with(g, null, null, 0.14, null, null, null, null, null, null, null);
        Input left = with(g, -0.7, null, null, null, null, null, null, null, null, null);
        expect(Hint.TAP, guide.update(Input.unanchored(), 0), "start");
        expect(Hint.LOWER, guide.update(high, 10), "anchor set: at once");
        expect(Hint.LOWER, guide.update(g, 100), "held 90 ms");
        expect(Hint.LOWER, guide.update(g, 609), "held 599 ms");
        expect(Hint.OK, guide.update(g, 610), "after 600 ms");
        expect(Hint.OK, guide.update(left, 700), "new hint waits");
        expect(Hint.OK, guide.update(left, 1209), "still waits");
        expect(Hint.CENTER, guide.update(left, 1210), "switches");
        // A blip back to the shown hint does not restart its timer.
        expect(Hint.CENTER, guide.update(left, 1300), "same");
        expect(Hint.CENTER, guide.update(g, 1500), "held");
        expect(Hint.OK, guide.update(g, 1810), "released");
        expect(Hint.TAP, guide.update(Input.unanchored(), 1820), "anchor lost: at once");
        guide.reset();
        expect(Hint.OK, guide.update(g, 1830), "after reset");
    }

    private static void geometry() {
        // Camera 30 cm in front of the lock (+z), 5 cm higher, yawed 10 degrees and looking down 24 degrees.
        double[] lock = {0, 0, 0};
        double[] up = {0, 1, 0};
        double[] cam = {0.05, 0.05, 0.30};
        double yaw = Math.toRadians(10), pitch = Math.toRadians(-24);
        double[] forward = {-Math.sin(yaw) * Math.cos(pitch), Math.sin(pitch), -Math.cos(yaw) * Math.cos(pitch)};
        double[] pose = lookPose(cam, forward, up);
        double[] view = ScanGuide.invert(pose);
        double[] projection = frustum(0.05, 0.75, 1.0, 0.75 * 9 / 16);
        double[] vp = ScanGuide.multiply(projection, view);
        double[] inv = ScanGuide.invert(vp);

        near(-24, ScanGuide.pitchDeg(forward, up), 1e-9, "pitch");
        near(0.05, ScanGuide.height(cam, lock, up), 1e-12, "height");
        near(Math.sqrt(0.05 * 0.05 * 2 + 0.09), ScanGuide.distance(cam, lock), 1e-12, "distance");

        // A point on the optical axis lands in the centre.
        double[] ahead = {cam[0] + forward[0] * 0.3, cam[1] + forward[1] * 0.3, cam[2] + forward[2] * 0.3};
        double[] c = ScanGuide.project(vp, ahead);
        near(0, c[0], 1e-9, "axis x");
        near(0, c[1], 1e-9, "axis y");
        if (!(c[2] > 0)) throw new AssertionError("in front");
        double[] behind = {cam[0] - forward[0] * 0.3, cam[1] - forward[1] * 0.3, cam[2] - forward[2] * 0.3};
        if (!(ScanGuide.project(vp, behind)[2] < 0)) throw new AssertionError("behind");

        // Screen -> ray -> screen with the same matrices: the ray hits the point, and the sides are right.
        double[][] points = {{0.03, -0.02, 0}, {-0.04, 0.01, 0.02}, lock};
        for (double[] p : points) {
            double[] s = ScanGuide.project(vp, p);
            double[] ray = ScanGuide.ray(inv, s[0], s[1]);
            double[] rel = {p[0] - ray[0], p[1] - ray[1], p[2] - ray[2]};
            double t = rel[0] * ray[3] + rel[1] * ray[4] + rel[2] * ray[5];
            double[] hit = ScanGuide.along(ray, t);
            near(0, ScanGuide.distance(hit, p), 1e-9, "ray round trip");
            if (t <= 0) throw new AssertionError("ray points away");
        }
        // Camera above the lock and looking down at it: the lock is below the centre (ndc y < 0) if level.
        double[] levelPose = lookPose(cam, new double[]{0, 0, -1}, up);
        double[] levelVp = ScanGuide.multiply(projection, ScanGuide.invert(levelPose));
        double[] l = ScanGuide.project(levelVp, lock);
        if (!(l[1] < 0)) throw new AssertionError("lock below centre when camera is high: " + l[1]);
        if (!(l[0] < 0)) throw new AssertionError("lock left of centre when camera is right: " + l[0]);

        // Point cloud: three points near the tap ray at about 30 cm, two outliers off the ray.
        double[] origin = {cam[0], cam[1], cam[2]};
        double[] dir = {-cam[0], -cam[1], -cam[2]};
        double n = Math.sqrt(dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2]);
        double[] d = {dir[0] / n, dir[1] / n, dir[2] / n};
        float[] cloud = new float[4 * 6];
        double[] depths = {0.29, 0.30, 0.31};
        for (int i = 0; i < 3; i++) put(cloud, i, ScanGuide.along(new double[]{origin[0], origin[1], origin[2], d[0], d[1], d[2]}, depths[i]));
        put(cloud, 3, new double[]{origin[0] + 0.05, origin[1], origin[2] - 0.10}); // about 27 degrees off
        put(cloud, 4, new double[]{origin[0] + 0.004, origin[1], origin[2] + 0.30}); // behind the camera
        put(cloud, 5, ScanGuide.along(new double[]{origin[0], origin[1], origin[2], d[0], d[1], d[2]}, 0.02)); // too close
        near(0.30, ScanGuide.cloudDepth(cloud, 6, origin, d), 1e-6, "cloud median");
        if (!Double.isNaN(ScanGuide.cloudDepth(cloud, 2, origin, d))) throw new AssertionError("two points are not enough");
    }

    private static void put(float[] cloud, int i, double[] p) {
        cloud[4 * i] = (float) p[0];
        cloud[4 * i + 1] = (float) p[1];
        cloud[4 * i + 2] = (float) p[2];
        cloud[4 * i + 3] = 0.9f;
    }

    /** Camera-to-world matrix (OpenGL camera: x right, y up, looking along -z). */
    private static double[] lookPose(double[] eye, double[] forward, double[] up) {
        double[] z = normalize(new double[]{-forward[0], -forward[1], -forward[2]});
        double[] x = normalize(cross(up, z));
        double[] y = cross(z, x);
        return new double[]{x[0], x[1], x[2], 0, y[0], y[1], y[2], 0, z[0], z[1], z[2], 0, eye[0], eye[1], eye[2], 1};
    }

    /** glFrustum-style projection with the given near/far and half extents at the near plane per metre. */
    private static double[] frustum(double near, double far, double halfWidth, double halfHeight) {
        double r = near * halfWidth * 0.5, t = near * halfHeight;
        double[] m = new double[16];
        m[0] = near / r;
        m[5] = near / t;
        m[10] = -(far + near) / (far - near);
        m[11] = -1;
        m[14] = -2 * far * near / (far - near);
        return m;
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] normalize(double[] a) {
        double n = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        return new double[]{a[0] / n, a[1] / n, a[2] / n};
    }

    private static void expect(Hint expected, Hint actual, String what) {
        if (expected != actual) throw new AssertionError(what + ": expected " + expected + ", got " + actual);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void near(double expected, double actual, double tolerance, String what) {
        if (!(Math.abs(expected - actual) <= tolerance)) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }
}
