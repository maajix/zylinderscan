package dev.zylinderscan;

import java.util.List;

/** Checks the pose-only swing guide against the synthetic -70..+70 degree sweep (no rendering). */
final class SweepTrackerTest {
    public static void main(String[] args) {
        SyntheticScan.Scene scene = new SyntheticScan.Scene();
        SyntheticScan.Capture capture = new SyntheticScan.Capture();
        capture.frames = 120;

        // Normal speed: 140 degrees in 8 s.
        SweepTracker normal = run(scene, capture, false, 8.0);
        check(normal.complete() || normal.progress() > 0.97, "left to right reaches the target, max " + normal.progress());

        // Step changes happen near a third and two thirds of the swing.
        SweepTracker steps = new SweepTracker();
        List<SyntheticScan.Cam> cams = SyntheticScan.plan(scene, capture);
        double[] rsa = Geo.transpose(cams.get(0).rotation());
        double[] up = Geo.mul(rsa, Geo.v(0, 1, 0));
        int lastStep = 0;
        boolean anyFast = false;
        for (int i = 0; i < cams.size(); i++) {
            SyntheticScan.Cam cam = cams.get(i);
            long t = 1_000_000_000L + Math.round(i * 8e9 / (cams.size() - 1));
            steps.update(forward(rsa, cam), up, t);
            anyFast |= steps.tooFast(t);
            int step = steps.step();
            if (step != lastStep) {
                double azimuth = cam.azimuthDeg();
                double expected = step == 1 ? -70 + 140 / 3.0 : -70 + 280 / 3.0;
                check(Math.abs(azimuth - expected) < 6, "step " + step + " at azimuth " + azimuth);
                lastStep = step;
            }
        }
        check(lastStep == 2, "all three steps reached");
        check(!anyFast, "17.5 deg/s is not too fast");

        // Same path in 2 s (70 deg/s) must ask to slow down.
        SweepTracker fast = new SweepTracker();
        boolean warned = false;
        for (int i = 0; i < cams.size(); i++) {
            long t = 1_000_000_000L + Math.round(i * 2e9 / (cams.size() - 1));
            fast.update(forward(rsa, cams.get(i)), up, t);
            warned |= fast.tooFast(t);
        }
        check(warned, "70 deg/s shows the slow-down hint");

        // Right to left counts as no progress.
        SweepTracker reverse = run(scene, capture, true, 8.0);
        check(reverse.progress() < 0.05, "right to left gives no progress, got " + reverse.progress());

        System.out.printf("Sweep checks passed: max yaw %.1f deg, progress %.3f.%n", normal.yaw(), normal.progress());
    }

    private static SweepTracker run(SyntheticScan.Scene scene, SyntheticScan.Capture capture, boolean reverse, double seconds) {
        List<SyntheticScan.Cam> cams = SyntheticScan.plan(scene, capture);
        int first = reverse ? cams.size() - 1 : 0;
        double[] rsa = Geo.transpose(cams.get(first).rotation());
        double[] up = Geo.mul(rsa, Geo.v(0, 1, 0));
        SweepTracker tracker = new SweepTracker();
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
