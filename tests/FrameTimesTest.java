package dev.zylinderscan;

/** Percentiles of the debug frame-time logger. */
public final class FrameTimesTest {
    public static void main(String[] args) {
        FrameTimes times = new FrameTimes();
        long t = 1_000_000_000L;
        // 100 frames 33 ms apart; every tenth frame is saved and its GL work takes 20 ms instead of 2 ms.
        for (int i = 0; i < 100; i++) {
            boolean saved = i % 10 == 0;
            long work = saved ? 20_000_000L : 2_000_000L;
            long update = 10_000_000L;
            times.add(t, update, t + update + work, saved);
            t += 33_000_000L;
        }
        double[][] p = times.percentiles();
        assert times.count() == 100;
        assert Math.abs(p[0][0] - 33) < 0.01 && Math.abs(p[0][1] - 33) < 0.01 : "interval";
        assert Math.abs(p[1][0] - 10) < 0.01 : "update";
        assert Math.abs(p[2][0] - 2) < 0.01 && Math.abs(p[2][1] - 20) < 0.01 : "work";
        assert Math.abs(p[3][0] - 20) < 0.01 : "saved";
        assert Double.isNaN(FrameTimes.p50p95(new float[0], 0)[0]);
        System.out.println("Frame time checks passed: " + times.summary());
    }
}
