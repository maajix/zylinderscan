package dev.zylinderscan;

import java.util.List;

/** Checks the pose-only, two-sided swing guide against synthetic camera paths (no rendering). */
final class SweepTrackerTest {
    public static void main(String[] args) {
        SyntheticScan.Scene scene = new SyntheticScan.Scene();
        SyntheticScan.Capture capture = new SyntheticScan.Capture();
        capture.frames = 120;
        capture.azimuthFromDeg = -75;
        capture.azimuthToDeg = 75;

        // Full swing -75..+75 from the left, yaw zero at the front view (the tap): both sides done.
        SweepTracker normal = run(scene, capture, false, 8.0, true);
        check(normal.complete(), "left to right with the tap reference reaches both sides: " + normal.left() + "/" + normal.right());
        check(normal.next() == 0, "nothing left to do");

        // Without a tap reference the first pose (-75) is the zero: only the right side counts as reached.
        SweepTracker firstPose = run(scene, capture, false, 8.0, false);
        check(firstPose.right() >= 1 && firstPose.left() < 0.05, "first pose reference: right only");
        check(firstPose.next() == -1, "then it asks for the left side");

        // Right to left works the same (any order).
        SweepTracker reverse = run(scene, capture, true, 8.0, true);
        check(reverse.complete(), "right to left reaches both sides too");

        // Narrow swing -37..+32 (the real demo scan): neither side done, the time limit does not analyse it.
        SyntheticScan.Capture narrow = new SyntheticScan.Capture();
        narrow.frames = 120;
        narrow.azimuthFromDeg = -37;
        narrow.azimuthToDeg = 32;
        SweepTracker small = run(scene, narrow, false, 6.0, true);
        check(!small.complete() && !small.enough(), "-37..+32 is not enough: " + small.left() + "/" + small.right());
        check(Math.abs(small.left() - 37 / SweepTracker.SIDE_TARGET_DEG) < 0.04, "left share " + small.left());
        check(small.next() == -1, "asks for the left side first");

        // Direction hints along a swing from the front: left first, then right once the left is done.
        SweepTracker steps = new SweepTracker(Geo.v(0, 0, -1), Geo.v(0, 1, 0));
        long t = 1_000_000_000L;
        check(steps.update(view(0), Geo.v(0, 1, 0), t) && steps.next() == -1, "start: left");
        for (int deg = 0; deg >= -72; deg -= 2) steps.update(view(deg), Geo.v(0, 1, 0), t += 100_000_000L);
        check(steps.left() >= 1 && steps.next() == 1, "left done: right next");
        check(steps.position() < 0.01, "camera glyph at the left end: " + steps.position());
        for (int deg = -72; deg <= 72; deg += 2) steps.update(view(deg), Geo.v(0, 1, 0), t += 100_000_000L);
        check(steps.complete() && steps.next() == 0, "right done: complete");
        check(!steps.tooFast(t), "20 deg/s is not too fast");

        // Going right first keeps asking for the right side until it is done.
        SweepTracker rightFirst = new SweepTracker(Geo.v(0, 0, -1), Geo.v(0, 1, 0));
        for (int deg = 0; deg <= 30; deg += 2) rightFirst.update(view(deg), Geo.v(0, 1, 0), t += 100_000_000L);
        check(rightFirst.next() == 1, "on the way right: right");

        // 150 degrees in 2 s (75 deg/s) must ask to slow down.
        List<SyntheticScan.Cam> cams = SyntheticScan.plan(scene, capture);
        double[] rsa = Geo.transpose(cams.get(0).rotation());
        double[] up = Geo.mul(rsa, Geo.v(0, 1, 0));
        SweepTracker fast = new SweepTracker();
        boolean warned = false;
        for (int i = 0; i < cams.size(); i++) {
            long ts = 1_000_000_000L + Math.round(i * 2e9 / (cams.size() - 1));
            fast.update(forward(rsa, cams.get(i)), up, ts);
            warned |= fast.tooFast(ts);
        }
        check(warned, "70 deg/s shows the slow-down hint");

        System.out.printf("Sweep checks passed: left %.2f right %.2f, narrow %.2f/%.2f.%n", normal.left(), normal.right(),
                small.left(), small.right());
    }

    /** Viewing direction turned by deg about +y (positive turns the view to the left, -z ahead). */
    private static double[] view(double deg) {
        double a = Math.toRadians(deg);
        return Geo.v(-Math.sin(a), 0, -Math.cos(a));
    }

    private static SweepTracker run(SyntheticScan.Scene scene, SyntheticScan.Capture capture, boolean reverse, double seconds,
            boolean tapReference) {
        List<SyntheticScan.Cam> cams = SyntheticScan.plan(scene, capture);
        int first = reverse ? cams.size() - 1 : 0;
        double[] rsa = Geo.transpose(cams.get(first).rotation());
        double[] up = Geo.mul(rsa, Geo.v(0, 1, 0));
        // The tap view: the camera of the path closest to the front (azimuth 0).
        SyntheticScan.Cam front = cams.get(0);
        for (SyntheticScan.Cam c : cams) if (Math.abs(c.azimuthDeg()) < Math.abs(front.azimuthDeg())) front = c;
        SweepTracker tracker = tapReference ? new SweepTracker(forward(rsa, front), up) : new SweepTracker();
        for (int i = 0; i < cams.size(); i++) {
            SyntheticScan.Cam cam = cams.get(reverse ? cams.size() - 1 - i : i);
            tracker.update(forward(rsa, cam), up, 1_000_000_000L + Math.round(i * seconds * 1e9 / (cams.size() - 1)));
        }
        return tracker;
    }

    /** Viewing direction (-z of the camera) in the frame of the first camera, like ARCore's anchor. */
    private static double[] forward(double[] rsa, SyntheticScan.Cam cam) {
        double[] cameraToAnchor = Geo.matMul(rsa, cam.rotation());
        return Geo.mul(cameraToAnchor, Geo.v(0, 0, -1));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
