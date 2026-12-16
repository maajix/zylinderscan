package dev.zylinderscan;

import java.util.Arrays;
import java.util.Locale;

/**
 * Debug builds: per-frame timings of the GL thread during a recording.
 * interval: time between two drawn camera frames (the visible preview rate);
 * update: Session.update(), which waits for the camera; work: everything else on the GL thread;
 * saved: work of the frames that were handed to the writer.
 */
final class FrameTimes {
    private float[] interval = new float[512];
    private float[] update = new float[512];
    private float[] work = new float[512];
    private float[] saved = new float[64];
    private int count;
    private int savedCount;
    private long lastStartNs;

    void add(long startNs, long updateNs, long endNs, boolean frameSaved) {
        if (count == interval.length) {
            interval = Arrays.copyOf(interval, count * 2);
            update = Arrays.copyOf(update, count * 2);
            work = Arrays.copyOf(work, count * 2);
        }
        interval[count] = lastStartNs == 0 ? Float.NaN : (startNs - lastStartNs) / 1e6f;
        update[count] = updateNs / 1e6f;
        work[count] = (endNs - startNs - updateNs) / 1e6f;
        count++;
        lastStartNs = startNs;
        if (frameSaved) {
            if (savedCount == saved.length) saved = Arrays.copyOf(saved, savedCount * 2);
            saved[savedCount++] = work[count - 1];
        }
    }

    int count() {
        return count;
    }

    /** p50 and p95 per series in milliseconds, e.g. for logcat and scan.json. */
    double[][] percentiles() {
        return new double[][]{
                p50p95(interval, count), p50p95(update, count), p50p95(work, count), p50p95(saved, savedCount)};
    }

    String summary() {
        double[][] p = percentiles();
        return String.format(Locale.ROOT, "Frame times ms (p50/p95), %d frames: interval %.1f/%.1f, update %.1f/%.1f, "
                        + "GL work %.1f/%.1f, saved-frame work %.1f/%.1f (%d saved)", count,
                p[0][0], p[0][1], p[1][0], p[1][1], p[2][0], p[2][1], p[3][0], p[3][1], savedCount);
    }

    static double[] p50p95(float[] values, int n) {
        float[] sorted = new float[n];
        int m = 0;
        for (int i = 0; i < n; i++) if (!Float.isNaN(values[i])) sorted[m++] = values[i];
        if (m == 0) return new double[]{Double.NaN, Double.NaN};
        Arrays.sort(sorted, 0, m);
        return new double[]{sorted[(int) Math.floor(0.5 * (m - 1))], sorted[(int) Math.ceil(0.95 * (m - 1))]};
    }
}
