package dev.zylinderscan;

/** Checks the frame budget against swing paths at 30 fps (yaw only, no rendering). */
final class FrameBudgetTest {
    public static void main(String[] args) {
        // Like the real b13 test scan: left first and past the target, back over the front, then right to the target.
        double[] seen = swing(new double[]{0, -82, 0, 72}, new double[]{6, 10, 7});
        check(seen[1] >= SweepTracker.SIDE_TARGET_DEG - FrameBudget.YAW_BIN_DEG, "right side kept to " + seen[1]);
        check(seen[2] <= FrameBudget.SIDE_BINS && seen[3] <= FrameBudget.SIDE_BINS, "per side " + seen[2] + "/" + seen[3]);
        // Mirrored: right first and far past the target, then left.
        double[] mirrored = swing(new double[]{0, 90, 0, -72}, new double[]{6, 10, 7});
        check(-mirrored[0] >= SweepTracker.SIDE_TARGET_DEG - FrameBudget.YAW_BIN_DEG, "left side kept to " + mirrored[0]);
        // Twice over both sides adds nothing.
        double[] twice = swing(new double[]{0, -74, 74, -74, 74}, new double[]{8, 8, 8, 8});
        check(twice[4] <= FrameBudget.MAX_FRAMES, "total " + twice[4]);
        check(twice[4] >= 2 * FrameBudget.SIDE_BINS - 2, "every bin once: " + twice[4]);
        // Fast (30 deg/s): the 150 ms spacing thins the frames, both sides still get some.
        double[] fast = swing(new double[]{0, -72, 72}, new double[]{30, 30});
        check(fast[2] >= 10 && fast[3] >= 10, "fast swing per side " + fast[2] + "/" + fast[3]);
        System.out.printf(java.util.Locale.ROOT, "FrameBudgetTest: ok (scan path: left to %.0f, right to %.0f, %d+%d frames)%n",
                seen[0], seen[1], (int) seen[2], (int) seen[3]);
    }

    /** Swings through the given yaw corners at deg/s per leg; returns min and max kept yaw, frames left, right, total. */
    private static double[] swing(double[] corners, double[] speeds) {
        FrameBudget budget = new FrameBudget();
        long t = 1_000_000_000L, step = 33_333_333L;
        double min = 0, max = 0;
        int left = 0, right = 0;
        for (int leg = 0; leg + 1 < corners.length; leg++) {
            double from = corners[leg], to = corners[leg + 1], perFrame = speeds[leg] / 30 * Math.signum(to - from);
            for (double yaw = from; perFrame > 0 ? yaw <= to : yaw >= to; yaw += perFrame, t += step) {
                if (!budget.wants(t, yaw)) continue;
                budget.taken(t, yaw);
                min = Math.min(min, yaw);
                max = Math.max(max, yaw);
                if (yaw < 0) left++;
                else right++;
            }
        }
        return new double[]{min, max, left, right, budget.count()};
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
