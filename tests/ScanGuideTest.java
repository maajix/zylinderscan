package dev.zylinderscan;

import dev.zylinderscan.ScanGuide.Hint;
import dev.zylinderscan.ScanGuide.Input;

/** Plain-Java checks of the scan guide: hint order, 0.6 s hold, fallback anchor, and the camera geometry. */
public final class ScanGuideTest {
    public static void main(String[] args) {
        hints();
        hold();
        sides();
        geometry();
        System.out.println("Scan guide checks passed.");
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
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.041, null, null, null, null, null, null, null)), "high");
        expect(Hint.HIGHER, ScanGuide.evaluate(with(g, null, null, -0.05, null, null, null, null, null, null, null)), "low");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, 0.04, null, null, null, null, null, null, null)), "4 cm ok");
        // The user's scan: camera looking down about 24 degrees, height itself just inside the tolerance.
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.03, null, null, -24.0, null, null, null, null)), "pitch down");
        expect(Hint.HIGHER, ScanGuide.evaluate(with(g, null, null, null, null, null, 21.0, null, null, null, null)), "pitch up");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, null, null, -19.9, null, null, null, null)), "pitch ok");
        // Height before distance.
        expect(Hint.LOWER, ScanGuide.evaluate(with(g, null, null, 0.06, 0.45, null, null, null, null, null, null)), "h first");
        expect(Hint.CLOSER, ScanGuide.evaluate(with(g, null, null, null, 0.42, null, null, null, null, null, null)), "far");
        expect(Hint.FARTHER, ScanGuide.evaluate(with(g, null, null, null, 0.20, null, null, null, null, null, null)), "near");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.35, null, null, null, null, null, null)), "35 cm");
        // Fallback anchor: the distance is only assumed, so closer/farther never appear.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.42, false, null, null, null, null, null)), "fallback far");
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, 0.10, false, null, null, null, null, null)), "fallback near");
        expect(Hint.TOO_FAST, ScanGuide.evaluate(with(g, null, null, null, null, null, null, null, true, true, null)), "fast");
        expect(Hint.MORE_FRAMES, ScanGuide.evaluate(with(g, null, null, null, null, null, null, null, null, true, null)), "more");
        expect(Hint.CLOSER, ScanGuide.evaluate(with(g, null, null, null, 0.5, null, null, null, true, null, null)), "geometry first");
        // Before the recording, sweep hints do not apply.
        expect(Hint.OK, ScanGuide.evaluate(with(g, null, null, null, null, null, null, false, true, true, null)), "aiming");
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
        Input high = with(g, null, null, 0.06, null, null, null, null, null, null, null);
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

    private static void near(double expected, double actual, double tolerance, String what) {
        if (!(Math.abs(expected - actual) <= tolerance)) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }
}
